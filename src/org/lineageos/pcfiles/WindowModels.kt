package org.lineageos.pcfiles

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.Job
import org.lineageos.pcfiles.core.FileEntry
import org.lineageos.pcfiles.core.ListingKind
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.Place
import org.lineageos.pcfiles.core.Selection
import org.lineageos.pcfiles.core.ServerShare
import org.lineageos.pcfiles.core.ServerCertificate
import org.lineageos.pcfiles.core.ShareConnection

/** A snackbar text: a string, or a plural when [quantity] is set. */
data class UiMessage(
    @param:StringRes val text: Int = 0,
    val args: List<Any> = emptyList(),
    @param:PluralsRes val plural: Int = 0,
    val quantity: Int = 0,
)

enum class PaneError { NOT_FOUND, NO_ACCESS }

/** What one tab shows. Compose state, changed on the main thread only. */
class PaneState(val tabId: Long) {
    var location by mutableStateOf<Location?>(null)
    var entries by mutableStateOf<List<FileEntry>>(emptyList())
    var isLoading by mutableStateOf(false)
    var isSearching by mutableStateOf(false)
    var error by mutableStateOf<PaneError?>(null)
    var selection by mutableStateOf(Selection.NONE)

    /** Null: no search bar; "" open and empty. */
    var search by mutableStateOf<String?>(null)

    /** An item to scroll to (new folder, pasted items). */
    var reveal by mutableStateOf<String?>(null)

    internal var raw: List<FileEntry> = emptyList()
    internal var pendingSelect: List<String> = emptyList()
    internal var loadJob: Job? = null
    internal var searchJob: Job? = null
    internal var reloadJob: Job? = null
    internal var watcher: FolderWatcher? = null

    val paths: List<String> get() = entries.map { it.path }
    val selectedEntries: List<FileEntry> get() = entries.filter { selection.isSelected(it.path) }
    val isSearchActive: Boolean get() = !search.isNullOrBlank()

    val kind: ListingKind
        get() {
            val base = location?.let { KINDS[it.javaClass] } ?: ListingKind.FOLDER
            return if (base == ListingKind.FOLDER && isSearchActive) ListingKind.SEARCH else base
        }

    private companion object {
        val KINDS: Map<Class<out Location>, ListingKind> = mapOf(
            Location.Folder::class.java to ListingKind.FOLDER,
            Location.Recent::class.java to ListingKind.RECENT,
            Location.Trash::class.java to ListingKind.TRASH,
        )
    }
}

sealed interface FilesDialog {
    data class NewFolder(val dir: String, val suggested: String) : FilesDialog

    data class Rename(val entry: FileEntry) : FilesDialog

    data class ConfirmDelete(val paths: List<String>, val firstName: String) : FilesDialog

    data object ConfirmEmptyTrash : FilesDialog

    data class TrashFailed(val paths: List<String>) : FilesDialog

    data class Properties(val entries: List<FileEntry>) : FilesDialog

    data class OpenWith(val entry: FileEntry, val apps: List<AppChoice>) : FilesDialog

    data class Compress(val paths: List<String>, val dir: String, val suggested: String) : FilesDialog

    data class RenameBookmark(val path: String, val label: String) : FilesDialog

    data object Shortcuts : FilesDialog

    /** The connection form: [existing] is the saved connection being changed, [draft] what the form starts with. */
    data class ShareEditor(val existing: ShareConnection?, val draft: ShareConnection?) : FilesDialog

    /** The servers found on the network; the one picked goes into [draft]. */
    data class ShareFinder(val draft: ShareConnection, val existing: ShareConnection?) : FilesDialog

    data class ConfirmForgetShare(val connection: ShareConnection) : FilesDialog

    /**
     * A server showed a TLS certificate the system does not trust: the person may trust it. [isChanged]: another one
     * was trusted for that server before. [openAfter]: the share's folder opens once it connects.
     */
    data class TrustCertificate(val connection: ShareConnection, val certificate: ServerCertificate, val isChanged: Boolean, val openAfter: Boolean) :
        FilesDialog

    /** A new vault folder in [dir]: its name and password. */
    data class NewVault(val dir: String, val suggested: String) : FilesDialog

    /** The password of the vault folder [path]; [inNewTab] opens it in a new tab once open. */
    data class UnlockVault(val path: String, val inNewTab: Boolean, val isWrongPassword: Boolean = false) : FilesDialog

    /** Sharing folders on the network: the switch, the computer's name, the account and the shared folders. */
    data object Sharing : FilesDialog

    /** Share the folder [path] on the network, or change [existing], the way it is shared now. */
    data class ShareFolder(val path: String, val existing: ServerShare?) : FilesDialog

    /** Other apps' roots hidden from the sidebar, to show them again. */
    data object HiddenApps : FilesDialog
}

/** Where a right click happened. */
sealed interface MenuTarget {
    data object Items : MenuTarget

    data object Background : MenuTarget

    data class PlaceItem(val place: Place) : MenuTarget

    data class Tab(val id: Long) : MenuTarget

    /** A folder named by a crumb of the path bar. */
    data class Folder(val path: String) : MenuTarget
}

/** A context menu at [position] (window pixels). */
data class ContextMenuRequest(val target: MenuTarget, val position: IntOffset)

enum class FocusTarget { CONTENT, LOCATION, SEARCH }
