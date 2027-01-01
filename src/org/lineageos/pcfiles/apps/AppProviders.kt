package org.lineageos.pcfiles.apps

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Root
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.lineageos.pcfiles.core.FuseServer
import org.lineageos.pcfiles.core.HiddenRoots
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.ProviderRoot
import org.lineageos.pcfiles.core.ProviderRoots
import org.lineageos.pcfiles.core.ShareDaemon
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareMounts
import org.lineageos.pcfiles.core.ShareResult
import org.lineageos.pcfiles.drawableToBitmap
import org.lineageos.pcfiles.shares.DaemonLink
import org.lineageos.pcfiles.shares.ShareManager

/** What opening an app's root came to. */
sealed interface AppMountResult {
    data class Mounted(val folder: String) : AppMountResult

    data class Failed(val failure: ShareFailure) : AppMountResult
}

/**
 * Other apps' documents providers (README, "Other apps' files"): the roots DocumentsUI lists (Google Drive, the
 * Nextcloud, Dropbox and OneDrive apps, Termux), minus what Files shows itself ([ProviderRoots.isNative]). A root is
 * served like a vault: on its first click pc-sharesd mounts a FUSE folder at ~/mnt/<name> and a [FuseServer] answers
 * with a [ProviderStore]. The list follows installs, removals and the providers' own notices on their roots.
 * Without any such provider nothing is listed and nothing is mounted.
 */
class AppProviders(
    private val app: Application,
    private val shares: ShareManager,
    private val storageRoot: () -> String?,
    private val onFoldersChanged: (Set<String>) -> Unit,
) {
    private class Mounted(val root: ProviderRoot, val name: String, val folder: String, val store: ProviderStore)

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val pool = Executors.newCachedThreadPool { task -> Thread(task, "pcfiles-provider").apply { isDaemon = true } }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "pcfiles-providers").apply { isDaemon = true } }
    private val open = ConcurrentHashMap<String, Mounted>()
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val observed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var nextRefresh: ScheduledFuture<*>? = null

    @Volatile
    private var lastRefresh = 0L

    /** Every browsable root of the other apps, hidden ones too. */
    val roots = MutableStateFlow<List<ProviderRoot>>(emptyList())

    /** Keys of the roots the person hid from the sidebar. */
    val hidden = MutableStateFlow(HiddenRoots.parse(prefs.getString(KEY_HIDDEN, "").orEmpty()))

    /** The folder of each mounted root, by key. */
    val mounted = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Keys of the roots being mounted. */
    val working = MutableStateFlow<Set<String>>(emptySet())

    /** Each root's icon, by key. */
    val icons = MutableStateFlow<Map<String, Bitmap>>(emptyMap())

    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = scheduleRefresh(PACKAGE_DELAY_MILLIS)
    }

    init {
        shares.addServed { open.values.map { it.name }.toSet() + pending }
        val filter = IntentFilter().apply {
            PACKAGE_ACTIONS.forEach(::addAction)
            addDataScheme("package")
        }
        app.registerReceiver(packages, filter, Context.RECEIVER_NOT_EXPORTED)
        // Copies left by a process that ended while reading or writing: nothing is mounted yet.
        scheduler.execute { File(app.cacheDir, SPOOL_FOLDER).deleteRecursively() }
        scheduleRefresh(0)
    }

    /** A new window looks again when the list is old: an app opened since then may have left its stopped state. */
    fun refreshIfStale() {
        if (SystemClock.elapsedRealtime() - lastRefresh > STALE_MILLIS) scheduleRefresh(0)
    }

    /** The ~/mnt folder of each root: where it is mounted, or where it will be. */
    fun folderNames(): Map<String, String> {
        val mine = open.values.map { it.name }.toSet()
        val taken = shares.repository.connections.value.map { it.mountName }.toSet() + (shares.otherServed() - mine - pending)
        val planned = ProviderRoots.mountNames(roots.value.filterNot { open.containsKey(it.key) }, taken + mine)
        return planned + open.mapValues { it.value.name }
    }

    fun folderOf(key: String): String? = open[key]?.folder

    /** Blocks: the provider is asked for its root folder, then pc-sharesd mounts it. */
    fun mount(root: ProviderRoot): AppMountResult {
        open[root.key]?.let { return AppMountResult.Mounted(it.folder) }
        val home = storageRoot() ?: return AppMountResult.Failed(ShareFailure.FAILED)
        val name = folderNames()[root.key] ?: ProviderRoots.mountNames(listOf(root), shares.otherServed()).getValue(root.key)
        working.update { it + root.key }
        pending += name
        try {
            return mountAs(root, name, Paths.child(Paths.child(home, ShareMounts.FOLDER), name))
        } catch (error: ShareException) {
            Log.w(TAG, "${root.key}: ${error.message}")
            return AppMountResult.Failed(error.failure)
        } catch (error: IOException) {
            Log.w(TAG, "${root.key}: ${error.message}")
            return AppMountResult.Failed(ShareFailure.UNREACHABLE)
        } finally {
            pending -= name
            working.update { it - root.key }
        }
    }

    /** Blocks. An app still using a file of the folder keeps it mounted, unless [force]. */
    fun unmount(key: String, force: Boolean = false): Boolean {
        val mount = open[key] ?: return true
        val answer = DaemonLink.ask(ShareDaemon.buildUnmountName(mount.name, force), startIfNeeded = false)
        val isDone = answer?.let { ShareDaemon.parseReply(it.result) } == ShareResult.Mounted
        if (!isDone && !force) return false
        forget(key)
        return true
    }

    /** Blocks: a mounted root is let go first. */
    fun hide(key: String) {
        unmount(key)
        saveHidden(hidden.value + key)
    }

    fun show(key: String) = saveHidden(hidden.value - key)

    private fun saveHidden(keys: Set<String>) {
        hidden.value = keys
        prefs.edit().putString(KEY_HIDDEN, HiddenRoots.encode(keys)).apply()
    }

    private fun mountAs(root: ProviderRoot, name: String, folder: String): AppMountResult {
        val link = ProviderLink(app.contentResolver, root.authority, pool)
        val spool = File(app.cacheDir, "$SPOOL_FOLDER/${Integer.toHexString(root.key.hashCode())}")
        val store = try {
            ProviderStore.open(link, app.contentResolver, root, spool) { path -> onStoreChanged(folder, path) }
        } catch (error: IOException) {
            link.close()
            throw error
        }
        val answer = DaemonLink.ask(ShareDaemon.buildFuseMount(name))
        val descriptor = answer?.descriptor
        val result = answer?.let { ShareDaemon.parseReply(it.result) }
        if (result != ShareResult.Mounted || descriptor == null) {
            store.close()
            return AppMountResult.Failed((result as? ShareResult.Failed)?.failure ?: ShareFailure.FAILED)
        }
        val server = FuseServer(store, FileInputStream(descriptor), FileOutputStream(descriptor), spool) { forget(root.key) }
        open[root.key] = Mounted(root, name, folder, store)
        thread(isDaemon = true, name = "pcfiles-app-$name") { server.run() }
        publish()
        return AppMountResult.Mounted(folder)
    }

    private fun onStoreChanged(folder: String, path: String) =
        onFoldersChanged(setOf(folder + path.takeIf { it != "/" }.orEmpty()))

    // The server ended (unmounted, or the kernel let go) or the root was let go: closed either way.
    private fun forget(key: String) {
        val mount = open.remove(key) ?: return
        mount.store.close()
        publish()
    }

    private fun publish() {
        mounted.value = open.mapValues { it.value.folder }
        shares.updateServed()
        storageRoot()?.let { onFoldersChanged(setOf(Paths.child(it, ShareMounts.FOLDER))) }
    }

    // The list of roots.

    @Synchronized
    private fun scheduleRefresh(delayMillis: Long) {
        nextRefresh?.cancel(false)
        nextRefresh = scheduler.schedule(::refresh, delayMillis, TimeUnit.MILLISECONDS)
    }

    private fun refresh() {
        lastRefresh = SystemClock.elapsedRealtime()
        val found = runCatching { discover() }.onFailure { Log.w(TAG, "document providers: ${it.message}") }.getOrNull() ?: return
        roots.value = found
        open.values.filter { mount -> found.none { it.key == mount.root.key } }.forEach { unmount(it.root.key, force = true) }
    }

    private fun discover(): List<ProviderRoot> {
        val providers = app.packageManager.queryIntentContentProviders(Intent(DocumentsContract.PROVIDER_INTERFACE), 0)
            .mapNotNull { it.providerInfo }.filter(::isUsable)
        providers.forEach(::observeRoots)
        val loading = providers.map { info -> info.authority to pool.submit(Callable { readRoots(info) }) }
        return ProviderRoots.browsable(loading.flatMap { (authority, roots) -> runCatching { roots.get() }.getOrNull() ?: previousRoots(authority) })
    }

    /** A provider that did not answer this time keeps the roots it had: its open folder stays mounted. */
    private fun previousRoots(authority: String): List<ProviderRoot> = roots.value.filter { it.authority == authority }

    /** The same rules as DocumentsUI's ProvidersCache; a stopped app is asked once it has been opened. */
    private fun isUsable(info: ProviderInfo): Boolean =
        info.exported && info.grantUriPermissions &&
            info.readPermission == Manifest.permission.MANAGE_DOCUMENTS && info.writePermission == Manifest.permission.MANAGE_DOCUMENTS &&
            info.applicationInfo.flags and ApplicationInfo.FLAG_STOPPED == 0 &&
            !ProviderRoots.isNative(info.authority, info.packageName, app.packageName)

    /** Null when the provider fails or does not answer in time. */
    private fun readRoots(info: ProviderInfo): List<ProviderRoot>? {
        val link = ProviderLink(app.contentResolver, info.authority, pool)
        return try {
            link.call(ROOTS_MILLIS) { client, signal ->
                client.query(DocumentsContract.buildRootsUri(info.authority), null, null, signal)?.use { cursor ->
                    cursor.rows().mapNotNull { readRoot(it, info) }.toList()
                }.orEmpty()
            }
        } catch (error: IOException) {
            Log.w(TAG, "${info.authority}: no roots: ${error.message}")
            null
        } finally {
            link.close()
        }
    }

    private fun readRoot(cursor: Cursor, info: ProviderInfo): ProviderRoot? {
        val rootId = cursor.text(Root.COLUMN_ROOT_ID) ?: return null
        val flags = cursor.number(Root.COLUMN_FLAGS)?.toInt() ?: 0
        val has = { flag: Int -> flags and flag != 0 }
        val label = app.packageManager.getApplicationLabel(info.applicationInfo).toString()
        val root = ProviderRoot(
            authority = info.authority,
            rootId = rootId,
            documentId = cursor.text(Root.COLUMN_DOCUMENT_ID),
            title = cursor.text(Root.COLUMN_TITLE)?.takeIf { it.isNotBlank() } ?: label,
            summary = cursor.text(Root.COLUMN_SUMMARY).orEmpty(),
            packageName = info.packageName,
            isLocalOnly = has(Root.FLAG_LOCAL_ONLY),
            isAdvanced = has(ROOT_FLAG_ADVANCED),
            supportsCreate = has(Root.FLAG_SUPPORTS_CREATE),
        )
        loadIcon(info, cursor.number(Root.COLUMN_ICON)?.toInt() ?: 0)?.let { icon -> icons.update { it + (root.key to icon) } }
        return root
    }

    private fun loadIcon(info: ProviderInfo, iconRes: Int): Bitmap? = runCatching {
        val pm = app.packageManager
        val drawable = iconRes.takeIf { it != 0 }?.let { pm.getDrawable(info.packageName, it, info.applicationInfo) }
            ?: info.applicationInfo.loadIcon(pm)
        drawableToBitmap(drawable, ICON_PX)
    }.getOrNull()

    /** A provider tells when its roots change (an account added or removed). */
    private fun observeRoots(info: ProviderInfo) {
        if (!observed.add(info.authority)) return
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                val since = SystemClock.elapsedRealtime() - lastRefresh
                scheduleRefresh((MIN_REFRESH_GAP_MILLIS - since).coerceAtLeast(ROOTS_DELAY_MILLIS))
            }
        }
        runCatching { app.contentResolver.registerContentObserver(DocumentsContract.buildRootsUri(info.authority), true, observer) }
            .onFailure { Log.w(TAG, "${info.authority}: cannot watch its roots: ${it.message}") }
    }

    private companion object {
        const val TAG = "PcFiles"
        const val PREFS = "files"
        const val KEY_HIDDEN = "hidden_app_roots"
        const val SPOOL_FOLDER = "app-spool"
        const val ROOTS_MILLIS = 5_000L
        const val ICON_PX = 96
        const val STALE_MILLIS = 30_000L
        const val PACKAGE_DELAY_MILLIS = 1_000L
        const val ROOTS_DELAY_MILLIS = 500L
        const val MIN_REFRESH_GAP_MILLIS = 5_000L

        /** Root.FLAG_ADVANCED (hidden): roots DocumentsUI also leaves out. */
        const val ROOT_FLAG_ADVANCED = 1 shl 16

        val PACKAGE_ACTIONS = listOf(
            Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_CHANGED, Intent.ACTION_PACKAGE_REPLACED,
        )
    }
}
