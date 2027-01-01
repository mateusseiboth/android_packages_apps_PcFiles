package org.lineageos.pcfiles

import android.app.Application
import android.content.Context
import android.net.Uri
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.lineageos.pcfiles.core.FileClipboard
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.ShareMounts
import org.lineageos.pcfiles.core.StorageRoots
import org.lineageos.pcfiles.core.TrashCans
import org.lineageos.pcfiles.core.UndoHistory
import org.lineageos.pcfiles.apps.AppProviders
import org.lineageos.pcfiles.cloud.OfflineManager
import org.lineageos.pcfiles.server.ServerManager
import org.lineageos.pcfiles.shares.ShareManager
import org.lineageos.pcfiles.vault.VaultManager

class FilesApplication : Application() {
    /**
     * Lazy, not set in onCreate: Android publishes the content providers before Application.onCreate runs, so the
     * system's file picker can call CloudDocumentsProvider.queryRoots on a binder thread first (#559 log).
     */
    val services: FilesServices by lazy { FilesServices(this) }

    override fun onCreate() {
        super.onCreate()
        services
    }
}

val Context.services: FilesServices get() = (applicationContext as FilesApplication).services

/** What every window shares: storage, settings, the clipboard, running operations and undo. */
class FilesServices(val app: Application) {
    val storage = StorageAccess(app)
    val settings = FilesSettings(app)
    val roots = MutableStateFlow(storage.readRoots())

    /** Phones and cameras on USB (MTP), listed under Devices; they open in DocumentsUI. */
    val mtp = MtpDevices(app)
    val mtpDevices = MutableStateFlow<List<MtpDevice>>(emptyList())
    val clipboard = MutableStateFlow<FileClipboard?>(null)

    /** Android's clipboard, shared with the desktop: Copy and Cut publish there, a focused window reads it. */
    val systemClipboard = SystemClipboard(app, ::rootPaths)
    val undo = MutableStateFlow(UndoHistory.EMPTY)

    /** Folders an operation changed; open tabs showing them reload. */
    val changes = MutableSharedFlow<Set<String>>(extraBufferCapacity = 32)
    val jobs = FileJobs(this)
    val thumbnails = Thumbnails(app)
    val launcher = FileLauncher(app)
    val recent = RecentSource(app)

    /** The network shares: saved connections, and what is mounted under ~/mnt. */
    val shares = ShareManager(app, ::onSharesChanged)

    /** Folders of the connections kept on this device (README, "Cloud storage"). */
    val offline = OfflineManager(app, shares, { StorageRoots.primary(roots.value)?.path }) { changes.tryEmit(setOf(it)) }

    /** Folders this PC shares on the network (README, "Sharing folders"); off until switched on. */
    val server = ServerManager(app)

    /** Encrypted vault folders; an open one is served at ~/mnt/<name> (README, "Vaults"). */
    val vaults = VaultManager(app, shares, { StorageRoots.primary(roots.value)?.path }, ::onSharesChanged)

    /** Other apps' documents providers (Google Drive, Termux...); an opened root is served at ~/mnt/<name> (README, "Other apps' files"). */
    val apps = AppProviders(app, shares, { StorageRoots.primary(roots.value)?.path }) { changes.tryEmit(it) }

    init {
        storage.watch { roots.value = storage.readRoots() }
        mtp.watch { mtpDevices.value = mtp.read() }
        Thread({ mtpDevices.value = mtp.read() }, "pcfiles-mtp-roots").start()
        Thread(shares::refresh, "pcfiles-shares-refresh").start()
        Thread({ server.refresh() }, "pcfiles-server-refresh").start()
    }

    /** Tabs showing ~/mnt reload when a share comes or goes. */
    private fun onSharesChanged() {
        StorageRoots.primary(roots.value)?.let { changes.tryEmit(setOf(Paths.child(it.path, ShareMounts.FOLDER))) }
    }

    fun trashCans(): TrashCans = TrashCans(roots.value.map { it.path }, ZoneId.systemDefault(), System::currentTimeMillis)

    fun rootPaths(): List<String> = roots.value.map { it.path }

    /** The path a dropped or shared URI names: ours, or another app's (the desktop's, the media store's). */
    fun pathOfUri(uri: Uri): String? {
        val rootPaths = rootPaths()
        return FileShareProvider.pathOf(uri, rootPaths) ?: ContentPaths.read(app.contentResolver, uri, rootPaths)
    }
}
