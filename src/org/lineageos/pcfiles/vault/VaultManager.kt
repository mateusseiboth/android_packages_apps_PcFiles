package org.lineageos.pcfiles.vault

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import org.lineageos.pcfiles.core.FuseServer
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.ShareDaemon
import org.lineageos.pcfiles.core.ShareMounts
import org.lineageos.pcfiles.core.ShareResult
import org.lineageos.pcfiles.core.VaultKdfs
import org.lineageos.pcfiles.core.VaultKeys
import org.lineageos.pcfiles.core.VaultRules
import org.lineageos.pcfiles.core.VaultStore
import org.lineageos.pcfiles.core.Vaults
import org.lineageos.pcfiles.core.WrongVaultPasswordException
import org.lineageos.pcfiles.shares.DaemonLink
import org.lineageos.pcfiles.shares.ShareManager

/** What opening, creating or locking a vault came to. */
sealed interface VaultResult {
    /** Open: its files are in [folder] (~/mnt/<name>). */
    data class Opened(val folder: String) : VaultResult

    data object Locked : VaultResult

    data object WrongPassword : VaultResult

    /** A saved connection or another open vault already has this name in ~/mnt. */
    data object NameTaken : VaultResult

    /** An app still has a file of the vault open. */
    data object Busy : VaultResult

    data object Failed : VaultResult
}

/**
 * The vaults (README, "Vaults"): folders whose files are encrypted with a key that only the password opens. An open
 * vault is served like an SFTP share: pc-sharesd mounts a FUSE folder at ~/mnt/<vault name> and a [FuseServer] answers
 * the kernel with a [VaultStore], which decrypts and encrypts on the way. Nothing decrypted is written to the disk,
 * except a file being written, which lives in this app's private no_backup folder until it is closed and encrypted.
 * A vault locks when the person locks it, when the screen turns off, after [VaultRules.IDLE_LOCK_MILLIS] without use,
 * and when this app's process ends (the mount goes with it).
 */
class VaultManager(
    private val app: Application,
    private val shares: ShareManager,
    private val storageRoot: () -> String?,
    private val onChanged: () -> Unit,
) {
    private class OpenVault(val path: String, val mountName: String, val folder: String, val store: VaultStore)

    private val open = ConcurrentHashMap<String, OpenVault>()
    private val idleCheck = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "pcfiles-vault-idle").apply { isDaemon = true } }
    private val spoolRoot = File(app.noBackupFilesDir, SPOOL_FOLDER)

    /** The paths of the vault folders open now. */
    val unlocked = MutableStateFlow<Set<String>>(emptySet())

    // The screen off locks every vault at once: whoever finds the PC unlocked later finds the vaults closed.
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            thread(isDaemon = true, name = "pcfiles-vault-lock") { lockAll() }
        }
    }

    init {
        shares.addServed { open.values.map { it.mountName }.toSet() }
        app.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        idleCheck.scheduleWithFixedDelay(::lockIdle, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, TimeUnit.SECONDS)
        // A file being written when the process ended stayed here, decrypted: it goes.
        thread(isDaemon = true, name = "pcfiles-vault-spool") { spoolRoot.deleteRecursively() }
    }

    fun isVault(path: String): Boolean = Vaults.isVault(File(path))

    fun isUnlocked(path: String): Boolean = open.containsKey(path)

    /** Where the open vault [path] shows its files, or null while it is locked. */
    fun folderOf(path: String): String? = open[path]?.folder

    /** The vault whose open folder (~/mnt/<name>) holds [path], or null. */
    fun vaultOfFolder(path: String): String? = open.values.firstOrNull { Paths.isInside(path, it.folder) }?.path

    /** Makes the new folder [dir] a vault and opens it. Blocks: the key derivation takes a moment. */
    fun create(dir: String, password: CharArray): VaultResult = runCatching {
        val (kdf, params) = VaultKdfs.preferred()
        mount(dir, Vaults.create(File(dir), password, kdf, params))
    }.onFailure { Log.w(TAG, "vault: could not create $dir: ${it.message}") }.getOrDefault(VaultResult.Failed)

    /** Opens the vault [path] with [password]. Blocks: the key derivation takes a moment. */
    fun unlock(path: String, password: CharArray): VaultResult {
        open[path]?.let { return VaultResult.Opened(it.folder) }
        return try {
            mount(path, Vaults.unlock(File(path), password))
        } catch (_: WrongVaultPasswordException) {
            VaultResult.WrongPassword
        } catch (error: IOException) {
            Log.w(TAG, "vault: could not open $path: ${error.message}")
            VaultResult.Failed
        }
    }

    /**
     * Locks [path]. Asked by the person ([force] false) it waits for apps to close the vault's files ([VaultResult.Busy]);
     * the screen off and the idle timer force it: the folder goes at once and files still open give an error.
     */
    fun lock(path: String, force: Boolean = false): VaultResult {
        val vault = open[path] ?: return VaultResult.Locked
        if (force) vault.store.close()
        val answer = DaemonLink.ask(ShareDaemon.buildUnmountName(vault.mountName, force), startIfNeeded = false)
        val result = answer?.let { ShareDaemon.parseReply(it.result) }
        if (!force && result != ShareResult.Mounted) return VaultResult.Busy
        vault.store.close()
        forget(path)
        return VaultResult.Locked
    }

    fun lockAll() = open.keys.toList().forEach { lock(it, force = true) }

    private fun lockIdle() {
        val now = System.currentTimeMillis()
        open.values.filter { VaultRules.isIdle(it.store.lastUsedMillis, now) }.forEach { lock(it.path, force = true) }
    }

    private fun mount(path: String, keys: VaultKeys): VaultResult {
        val root = storageRoot() ?: return VaultResult.Failed.also { keys.close() }
        val name = VaultRules.mountName(path)
        val isTaken = shares.repository.connections.value.any { it.mountName.equals(name, ignoreCase = true) } ||
            open.values.any { it.mountName.equals(name, ignoreCase = true) }
        if (isTaken) return VaultResult.NameTaken.also { keys.close() }
        val answer = DaemonLink.ask(ShareDaemon.buildFuseMount(name))
        val descriptor = answer?.descriptor
        if (answer?.let { ShareDaemon.parseReply(it.result) } != ShareResult.Mounted || descriptor == null) {
            keys.close()
            return VaultResult.Failed
        }
        val store = VaultStore(File(path), keys, System::currentTimeMillis)
        val folder = Paths.child(Paths.child(root, ShareMounts.FOLDER), name)
        val spool = File(spoolRoot, Integer.toHexString(path.hashCode()))
        val server = FuseServer(store, FileInputStream(descriptor), FileOutputStream(descriptor), spool) { forget(path) }
        open[path] = OpenVault(path, name, folder, store)
        thread(isDaemon = true, name = "pcfiles-vault-$name") { server.run() }
        publish()
        return VaultResult.Opened(folder)
    }

    // The server ended (unmounted, or the kernel let go) or the vault was locked: it is closed either way.
    private fun forget(path: String) {
        val vault = open.remove(path) ?: return
        vault.store.close()
        publish()
    }

    private fun publish() {
        unlocked.value = open.keys.toSet()
        shares.updateServed()
        onChanged()
    }

    private companion object {
        const val TAG = "PcFiles"
        const val SPOOL_FOLDER = "vault-spool"
        const val IDLE_CHECK_SECONDS = 60L
    }
}
