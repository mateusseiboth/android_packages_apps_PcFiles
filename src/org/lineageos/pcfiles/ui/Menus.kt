package org.lineageos.pcfiles.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.BookmarkRemove
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.EnhancedEncryption
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.lineageos.pcfiles.FilesDialog
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.MenuTarget
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.ViewSettings
import org.lineageos.pcfiles.core.ClipMode
import org.lineageos.pcfiles.core.FileEntry
import org.lineageos.pcfiles.core.FileTypes
import org.lineageos.pcfiles.core.FilesCommand
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.MenuLayout
import org.lineageos.pcfiles.core.MenuRow
import org.lineageos.pcfiles.core.OfflineFolder
import org.lineageos.pcfiles.core.Place
import org.lineageos.pcfiles.core.ProviderRoot
import org.lineageos.pcfiles.core.PlaceKind
import org.lineageos.pcfiles.core.ServerPaths
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareMounts
import org.lineageos.pcfiles.core.StorageRoots
import org.lineageos.pcfiles.core.SortField
import org.lineageos.pcfiles.core.ViewMode
import org.lineageos.pcfiles.core.folderPath

/** A menu row; [label] is already text (some carry an app's name). */
data class MenuEntry(
    val label: String,
    val icon: ImageVector? = null,
    val shortcut: String? = null,
    val enabled: Boolean = true,
    val checked: Boolean? = null,
    val onClick: () -> Unit,
)

/**
 * A menu as groups of entries, in the order they show; an entry that does not apply is null. The groups are separated
 * by one divider when both have entries ([MenuLayout]), so hiding items never stacks dividers.
 */
typealias MenuGroups = List<List<MenuEntry?>>

/**
 * The rows of a menu, desktop sized: 36 dp rows, the icons in one column (an entry without an icon, or an unchecked
 * option, keeps the column empty so every label starts at the same place), shortcuts on the right in a muted color.
 */
@Composable
fun MenuRows(groups: MenuGroups, onDone: () -> Unit) {
    val rows = MenuLayout.rowsOf(groups)
    val hasIconColumn = rows.any { it is MenuRow.Item && (it.value.icon != null || it.value.checked != null) }
    rows.forEach { row ->
        when (row) {
            is MenuRow.Divider -> HorizontalDivider(Modifier.padding(vertical = 4.dp, horizontal = 12.dp))
            is MenuRow.Item -> MenuRowItem(row.value, hasIconColumn, onDone)
        }
    }
}

@Composable
private fun MenuRowItem(entry: MenuEntry, hasIconColumn: Boolean, onDone: () -> Unit) {
    val icon = entry.icon ?: Icons.Filled.Check.takeIf { entry.checked == true }
    DropdownMenuItem(
        modifier = Modifier.padding(horizontal = 6.dp).heightIn(min = ROW_HEIGHT).widthIn(min = MIN_WIDTH).clip(RoundedCornerShape(8.dp)),
        contentPadding = PaddingValues(horizontal = 12.dp),
        text = { Text(entry.label, style = MaterialTheme.typography.bodyMedium) },
        onClick = {
            onDone()
            entry.onClick()
        },
        enabled = entry.enabled,
        leadingIcon = if (hasIconColumn) {
            { icon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(ICON_SIZE)) } ?: Spacer(Modifier.size(ICON_SIZE)) }
        } else {
            null
        },
        trailingIcon = entry.shortcut?.let { keys ->
            { Text(keys, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        },
    )
}

private val ROW_HEIGHT = 36.dp
private val MIN_WIDTH = 220.dp
private val ICON_SIZE = 18.dp

/** The open context menu, at the click. */
@Composable
fun ContextMenuHost(vm: FilesViewModel) {
    val request = vm.menu ?: return
    val entries = menuEntries(vm, request.target)
    Box(Modifier.offset { request.position }) {
        DropdownMenu(
            expanded = true,
            onDismissRequest = { vm.menu = null },
            shape = MENU_SHAPE,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            MenuRows(entries) { vm.menu = null }
        }
    }
}

/** The entries of each kind of context menu. */
private val MENUS: Map<Class<out MenuTarget>, @Composable (FilesViewModel, MenuTarget) -> MenuGroups> = mapOf(
    MenuTarget.Items::class.java to { vm, _ -> itemEntries(vm, vm.currentPane?.selectedEntries.orEmpty()) },
    MenuTarget.Background::class.java to { vm, _ -> backgroundEntries(vm) },
    MenuTarget.PlaceItem::class.java to { vm, target -> placeEntries(vm, (target as MenuTarget.PlaceItem).place) },
    MenuTarget.Tab::class.java to { vm, target -> tabEntries(vm, (target as MenuTarget.Tab).id) },
    MenuTarget.Folder::class.java to { vm, target -> folderEntries(vm, (target as MenuTarget.Folder).path) },
)

@Composable
private fun menuEntries(vm: FilesViewModel, target: MenuTarget): MenuGroups = MENUS.getValue(target.javaClass)(vm, target)

@Composable
private fun itemEntries(vm: FilesViewModel, entries: List<FileEntry>): MenuGroups {
    if (entries.isEmpty()) return emptyList()
    if (vm.currentTab?.location == Location.Trash) return trashItemEntries(vm, entries)
    val context = LocalContext.current
    val single = entries.singleOrNull()
    val singleFile = single?.takeIf { !it.isDirectory }
    val singleFolder = single?.takeIf { it.isDirectory }
    val folders = entries.filter { it.isDirectory }
    val files = entries.filterNot { it.isDirectory }
    val defaultApp = singleFile?.let { vm.services.launcher.defaultApp(it) }
    val isBookmarked = singleFolder?.let { vm.services.settings.bookmarks.value.has(it.path) } == true
    val open = listOf(
        MenuEntry(
            defaultApp?.let { context.getString(R.string.action_open_with_app, it.label) } ?: context.getString(R.string.action_open),
            if (singleFolder != null) Icons.Filled.FolderOpen else Icons.Filled.FileOpen,
            "Enter",
        ) { vm.openEntries(entries) },
        singleFile?.let { file -> MenuEntry(context.getString(R.string.action_open_with), Icons.Filled.Apps) { vm.requestOpenWith(file) } },
        MenuEntry(context.getString(R.string.action_open_in_new_tab), Icons.Filled.Tab, "Ctrl+Enter") {
            vm.openEntries(folders, inNewTabs = true)
        }.takeIf { folders.isNotEmpty() },
        singleFolder?.let { MenuEntry(context.getString(R.string.action_open_in_new_window), Icons.Filled.WebAsset) { vm.newWindow(it.path) } },
    )
    val clipboard = listOf(
        MenuEntry(context.getString(R.string.action_cut), Icons.Filled.ContentCut, "Ctrl+X") { vm.copyEntries(entries, ClipMode.CUT) },
        MenuEntry(context.getString(R.string.action_copy), Icons.Filled.ContentCopy, "Ctrl+C") { vm.copyEntries(entries, ClipMode.COPY) },
        singleFolder?.takeIf { vm.services.clipboard.value != null }?.let { folder ->
            MenuEntry(context.getString(R.string.action_paste_into), Icons.Filled.ContentPaste) { vm.paste(folder.path) }
        },
    )
    val edit = listOf(
        single?.let { MenuEntry(context.getString(R.string.action_rename), Icons.Filled.DriveFileRenameOutline, "F2") { vm.requestRename(it) } },
        MenuEntry(context.getString(R.string.action_compress), Icons.Filled.Archive) { vm.requestCompress(entries) },
        MenuEntry(context.getString(R.string.action_extract), Icons.Filled.Unarchive) { vm.extract(files) }
            .takeIf { files.isNotEmpty() && files.all { FileTypes.isExtractable(it.name) } },
    )
    val shareAndOrganize = listOf(
        MenuEntry(context.getString(R.string.action_share), Icons.Filled.Share) { vm.share(files) }.takeIf { folders.isEmpty() },
        singleFile?.takeIf { FileTypes.isWallpaperImage(it.name) }?.let { file ->
            MenuEntry(context.getString(R.string.action_set_wallpaper), Icons.Filled.Wallpaper) { vm.setAsWallpaper(file) }
        },
        MenuEntry(context.getString(R.string.action_copy_path), Icons.Filled.Link, "Ctrl+Shift+C") { vm.copyPaths(entries.map { it.path }) },
        singleFolder?.let { folder -> bookmarkEntry(vm, folder.path, isBookmarked) },
        singleFolder?.takeIf { vm.canKeepOffline(it.path) }?.let { folder -> offlineEntry(vm, folder.path) },
        singleFolder?.takeIf { vm.isVaultUnlocked(it.path) }?.let { folder -> lockVaultEntry(vm, folder.path) },
        singleFolder?.let { folder -> networkShareEntry(vm, folder.path) },
    )
    val delete = listOf(
        MenuEntry(context.getString(R.string.action_trash), Icons.Filled.Delete, "Delete") { vm.trash(entries.map { it.path }) },
        MenuEntry(context.getString(R.string.action_delete_forever), Icons.Filled.DeleteForever, "Shift+Delete") { vm.requestDelete(entries) },
    )
    val properties = listOf(
        MenuEntry(context.getString(R.string.action_properties), Icons.Filled.Info, "Ctrl+I") { vm.showProperties(entries) },
    )
    return listOf(open, clipboard, edit, shareAndOrganize, delete, properties)
}

/** Add or remove the folder's bookmark, with its icon and shortcut. */
@Composable
private fun bookmarkEntry(vm: FilesViewModel, path: String, isBookmarked: Boolean): MenuEntry {
    val context = LocalContext.current
    return MenuEntry(
        context.getString(if (isBookmarked) R.string.action_remove_bookmark else R.string.action_add_bookmark),
        if (isBookmarked) Icons.Filled.BookmarkRemove else Icons.Filled.BookmarkAdd,
        "Ctrl+D",
    ) { vm.toggleBookmark(path) }
}

/** Share a folder on the network, or change how it is shared; null for a folder that cannot be shared. */
@Composable
private fun networkShareEntry(vm: FilesViewModel, path: String): MenuEntry? {
    val context = LocalContext.current
    val relative = StorageRoots.primary(vm.roots)?.path?.let { ServerPaths.relativeOf(path, it) } ?: return null
    val existing = vm.services.server.status.value.shares.firstOrNull { it.path == relative }
    return MenuEntry(
        context.getString(if (existing == null) R.string.action_share_on_network else R.string.action_sharing_options),
        Icons.Filled.Lan,
    ) { vm.dialog = FilesDialog.ShareFolder(path, existing) }
}

/** Lock an open vault: its folder in ~/mnt goes away until the password is typed again. */
@Composable
private fun lockVaultEntry(vm: FilesViewModel, vaultPath: String): MenuEntry {
    val context = LocalContext.current
    return MenuEntry(context.getString(R.string.action_lock_vault), Icons.Filled.Lock) { vm.lockVault(vaultPath) }
}

@Composable
private fun trashItemEntries(vm: FilesViewModel, entries: List<FileEntry>): MenuGroups {
    val context = LocalContext.current
    return listOf(
        listOf(
            MenuEntry(context.getString(R.string.action_restore), Icons.Filled.Restore) { vm.restore(entries) },
            MenuEntry(context.getString(R.string.action_delete_forever), Icons.Filled.DeleteForever, "Delete") { vm.requestDelete(entries) },
        ),
        listOf(MenuEntry(context.getString(R.string.action_properties), Icons.Filled.Info) { vm.showProperties(entries) }),
    )
}

@Composable
private fun backgroundEntries(vm: FilesViewModel): MenuGroups {
    val context = LocalContext.current
    val location = vm.currentTab?.location ?: return emptyList()
    val view = vm.services.settings.view.value
    val folder = location.folderPath
    val vault = folder?.let(vm::vaultOfMount)
    val trash = listOf(
        MenuEntry(context.getString(R.string.action_empty_trash), Icons.Filled.DeleteSweep) { vm.requestEmptyTrash() }.takeIf { location == Location.Trash },
    )
    val create = listOf(
        folder?.let {
            MenuEntry(context.getString(R.string.action_new_folder), Icons.Filled.CreateNewFolder, "Ctrl+Shift+N") { vm.run(FilesCommand.NEW_FOLDER) }
        },
        folder?.takeIf { vault == null }?.let { MenuEntry(context.getString(R.string.action_new_vault), Icons.Filled.EnhancedEncryption) { vm.requestNewVault(it) } },
        folder?.let { MenuEntry(context.getString(R.string.action_paste), Icons.Filled.ContentPaste, "Ctrl+V", enabled = vm.canPaste()) { vm.paste(it) } },
    )
    val display = listOf(
        MenuEntry(context.getString(R.string.action_select_all), Icons.Filled.SelectAll, "Ctrl+A") { vm.run(FilesCommand.SELECT_ALL) },
        MenuEntry(context.getString(R.string.action_show_hidden), shortcut = "Ctrl+H", checked = view.showHidden) {
            vm.run(FilesCommand.SHOW_HIDDEN)
        },
        MenuEntry(context.getString(R.string.action_reload), Icons.Filled.Refresh, "F5") { vm.run(FilesCommand.RELOAD) },
    )
    val folderEntries = listOf(
        vault?.let { lockVaultEntry(vm, it) },
        folder?.let { MenuEntry(context.getString(R.string.action_open_in_new_window), Icons.Filled.WebAsset, "Ctrl+N") { vm.newWindow(it) } },
        folder?.let { MenuEntry(context.getString(R.string.action_properties), Icons.Filled.Info, "Ctrl+I") { vm.showFolderProperties(it) } },
    )
    return listOf(trash, create, display, folderEntries)
}

@Composable
private fun placeEntries(vm: FilesViewModel, place: Place): MenuGroups {
    val context = LocalContext.current
    val folder = place.location.folderPath
    val open = listOf(
        MenuEntry(context.getString(R.string.action_open), Icons.Filled.FolderOpen) { vm.openPlace(place) },
        MenuEntry(context.getString(R.string.action_open_in_new_tab), Icons.Filled.Tab) { vm.openPlace(place, newTab = true) },
        folder?.takeIf { place.share == null && place.app == null }?.let { MenuEntry(context.getString(R.string.action_open_in_new_window), Icons.Filled.WebAsset) { vm.newWindow(it) } },
    )
    val bookmark = listOf(
        MenuEntry(context.getString(R.string.action_rename_bookmark), Icons.Filled.Edit) {
            vm.dialog = FilesDialog.RenameBookmark(folder.orEmpty(), place.label.orEmpty())
        },
        MenuEntry(context.getString(R.string.action_remove_bookmark), Icons.Filled.BookmarkRemove) { folder?.let(vm::toggleBookmark) },
    ).takeIf { place.kind == PlaceKind.BOOKMARK }.orEmpty()
    val share = place.share?.let { shareEntries(vm, it) }.orEmpty()
    val offline = place.offline?.let { offlineFolderEntries(vm, it) }.orEmpty()
    val app = place.app?.let { appRootEntries(vm, it) }.orEmpty()
    val device = listOf(
        place.root?.takeIf { place.isEjectable }?.let { root -> MenuEntry(context.getString(R.string.action_eject), Icons.Filled.Eject) { vm.eject(root) } },
        MenuEntry(context.getString(R.string.action_empty_trash), Icons.Filled.DeleteSweep) { vm.requestEmptyTrash() }.takeIf { place.kind == PlaceKind.TRASH },
        folder?.takeIf { vm.isVaultUnlocked(it) }?.let { lockVaultEntry(vm, it) },
    )
    val properties = listOf(
        folder?.takeIf { place.share == null && place.app == null }?.let { MenuEntry(context.getString(R.string.action_properties), Icons.Filled.Info) { vm.showFolderProperties(it) } },
    )
    return listOf(open, bookmark, share, app, offline, device, properties)
}

/** Let go of an open root of another app, and hide a root from the sidebar; an audio CD also rips and ejects. */
@Composable
private fun appRootEntries(vm: FilesViewModel, root: ProviderRoot): List<MenuEntry?> {
    val context = LocalContext.current
    val isMounted = vm.services.apps.folderOf(root.key) != null
    val isAudioCd = vm.isAudioCd(root)
    return listOf(
        MenuEntry(context.getString(R.string.action_rip_to_music), Icons.Filled.Album) { vm.ripAudioCd(root) }.takeIf { isAudioCd },
        MenuEntry(context.getString(R.string.action_eject), Icons.Filled.Eject) { vm.ejectAudioCd(root) }.takeIf { isAudioCd },
        MenuEntry(context.getString(R.string.action_disconnect), Icons.Filled.LinkOff) { vm.disconnectAppRoot(root) }.takeIf { isMounted },
        MenuEntry(context.getString(R.string.action_hide_from_sidebar), Icons.Filled.VisibilityOff) { vm.hideAppRoot(root) },
    )
}

/** Keep a folder of a connection on this device, or stop keeping it. */
@Composable
private fun offlineEntry(vm: FilesViewModel, path: String): MenuEntry {
    val context = LocalContext.current
    val isOffline = vm.isOffline(path)
    return MenuEntry(
        context.getString(if (isOffline) R.string.action_stop_offline else R.string.action_keep_offline),
        Icons.Filled.CloudDone,
    ) { vm.toggleOffline(path) }
}

/** Sync now, the charger rule and stopping, for an offline folder of the sidebar. */
@Composable
private fun offlineFolderEntries(vm: FilesViewModel, folder: OfflineFolder): List<MenuEntry?> {
    val context = LocalContext.current
    return listOf(
        MenuEntry(context.getString(R.string.action_sync_now), Icons.Filled.Refresh) { vm.syncOffline(folder) },
        MenuEntry(context.getString(R.string.action_offline_charging), checked = folder.onlyWhileCharging) {
            vm.setOfflineWhileCharging(folder, !folder.onlyWhileCharging)
        },
        MenuEntry(context.getString(R.string.action_stop_offline), Icons.Filled.CloudOff) { vm.stopOffline(folder) },
    )
}

/** Connect or disconnect, edit and forget a saved share. */
@Composable
private fun shareEntries(vm: FilesViewModel, share: ShareConnection): List<MenuEntry?> {
    val context = LocalContext.current
    val isMounted = share.id in vm.services.shares.mounted.value
    val toggle = if (isMounted) {
        MenuEntry(context.getString(R.string.action_disconnect), Icons.Filled.LinkOff) { vm.disconnectShare(share) }
    } else {
        MenuEntry(context.getString(R.string.action_connect), Icons.Filled.Link) { vm.connectShare(share) }
    }
    val root = StorageRoots.primary(vm.roots)?.path?.let { ShareMounts.pathFor(it, share) }
    val keep = root?.takeIf { isMounted && vm.canKeepOffline(it) }?.let { offlineEntry(vm, it) }
    return listOf(
        toggle,
        keep,
        MenuEntry(context.getString(R.string.action_edit_connection), Icons.Filled.Edit) { vm.dialog = FilesDialog.ShareEditor(share, share) },
        MenuEntry(context.getString(R.string.action_forget_connection), Icons.Filled.Delete) { vm.requestForgetShare(share) },
    )
}

@Composable
private fun folderEntries(vm: FilesViewModel, path: String): MenuGroups {
    val context = LocalContext.current
    val isBookmarked = vm.services.settings.bookmarks.value.has(path)
    return listOf(
        listOf(
            MenuEntry(context.getString(R.string.action_open_in_new_tab), Icons.Filled.Tab) { vm.openTab(Location.Folder(path)) },
            MenuEntry(context.getString(R.string.action_open_in_new_window), Icons.Filled.WebAsset) { vm.newWindow(path) },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_paste_into), Icons.Filled.ContentPaste, enabled = vm.services.clipboard.value != null) {
                vm.paste(path)
            },
            MenuEntry(context.getString(R.string.action_copy_path), Icons.Filled.Link) { vm.copyPaths(listOf(path)) },
            bookmarkEntry(vm, path, isBookmarked),
        ),
        listOf(MenuEntry(context.getString(R.string.action_properties), Icons.Filled.Info) { vm.showFolderProperties(path) }),
    )
}

@Composable
private fun tabEntries(vm: FilesViewModel, id: Long): MenuGroups {
    val context = LocalContext.current
    return listOf(
        listOf(
            MenuEntry(context.getString(R.string.action_new_tab), Icons.Filled.Tab, "Ctrl+T") { vm.run(FilesCommand.NEW_TAB) },
            MenuEntry(context.getString(R.string.action_reopen_tab), Icons.Filled.History, "Ctrl+Shift+T", enabled = vm.tabs.closed.isNotEmpty()) {
                vm.run(FilesCommand.REOPEN_TAB)
            },
            MenuEntry(context.getString(R.string.action_move_tab_to_window), Icons.Filled.WebAsset, enabled = vm.tabs.tabs.size > 1) {
                vm.detachTab(id)
            },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_close_other_tabs), Icons.Filled.ClearAll, enabled = vm.tabs.tabs.size > 1) { vm.closeOtherTabs(id) },
            MenuEntry(context.getString(R.string.action_close_tab), Icons.Filled.Close, "Ctrl+W") { vm.closeTab(id) },
        ),
    )
}

/** Sorting, zoom and hidden files. */
@Composable
fun viewMenuEntries(vm: FilesViewModel, view: ViewSettings): MenuGroups {
    val context = LocalContext.current
    val sorts = listOf(SortField.NAME, SortField.SIZE, SortField.TYPE, SortField.MODIFIED).map { field ->
        MenuEntry(context.getString(COLUMN_NAMES.getValue(field)), checked = view.sort.field == field) { vm.setSortField(field) }
    }
    return listOf(
        sorts + MenuEntry(context.getString(R.string.action_sort_reversed), checked = view.sort.descending) { vm.setSortDescending(!view.sort.descending) },
        listOf(
            MenuEntry(context.getString(R.string.action_list_view), shortcut = "Ctrl+1", checked = view.viewMode == ViewMode.LIST) {
                vm.setViewMode(ViewMode.LIST)
            },
            MenuEntry(context.getString(R.string.action_grid_view), shortcut = "Ctrl+2", checked = view.viewMode == ViewMode.GRID) {
                vm.setViewMode(ViewMode.GRID)
            },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_zoom_in), Icons.Filled.ZoomIn, "Ctrl++") { vm.run(FilesCommand.ZOOM_IN) },
            MenuEntry(context.getString(R.string.action_zoom_out), Icons.Filled.ZoomOut, "Ctrl+-") { vm.run(FilesCommand.ZOOM_OUT) },
            MenuEntry(context.getString(R.string.action_zoom_reset), shortcut = "Ctrl+0") { vm.run(FilesCommand.ZOOM_RESET) },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_show_hidden), shortcut = "Ctrl+H", checked = view.showHidden) {
                vm.run(FilesCommand.SHOW_HIDDEN)
            },
        ),
    )
}

/** Windows, tabs, undo and help. */
@Composable
fun mainMenuEntries(vm: FilesViewModel): MenuGroups {
    val context = LocalContext.current
    val folder = vm.currentFolder
    val isBookmarked = folder?.let { vm.services.settings.bookmarks.value.has(it) } == true
    return listOf(
        listOf(
            MenuEntry(context.getString(R.string.action_new_window), Icons.AutoMirrored.Filled.OpenInNew, "Ctrl+N") { vm.run(FilesCommand.NEW_WINDOW) },
            MenuEntry(context.getString(R.string.action_new_tab), Icons.Filled.Tab, "Ctrl+T") { vm.run(FilesCommand.NEW_TAB) },
            MenuEntry(context.getString(R.string.action_new_folder), Icons.Filled.CreateNewFolder, "Ctrl+Shift+N", enabled = folder != null) {
                vm.run(FilesCommand.NEW_FOLDER)
            },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_undo), Icons.AutoMirrored.Filled.Undo, "Ctrl+Z",
                enabled = vm.services.undo.value.steps.isNotEmpty()) { vm.run(FilesCommand.UNDO) },
            folder?.let { bookmarkEntry(vm, it, isBookmarked) },
            MenuEntry(context.getString(R.string.action_sidebar), shortcut = "F9", checked = vm.services.settings.view.value.sidebarVisible) {
                vm.run(FilesCommand.TOGGLE_SIDEBAR)
            },
            MenuEntry(context.getString(R.string.action_bookmarks_in_pickers), checked = vm.services.settings.bookmarksInPickers.value) {
                vm.setBookmarksInPickers(!vm.services.settings.bookmarksInPickers.value)
            },
        ),
        listOf(
            MenuEntry(context.getString(R.string.action_shortcuts), Icons.Filled.Keyboard) {
                vm.dialog = FilesDialog.Shortcuts
            },
        ),
    )
}
