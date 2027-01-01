package org.lineageos.pcfiles.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.lineageos.pcfiles.AppChoice
import org.lineageos.pcfiles.FilesDialog
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.PendingConflict
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.CancelToken
import org.lineageos.pcfiles.core.ConflictAnswer
import org.lineageos.pcfiles.core.ConflictChoice
import org.lineageos.pcfiles.core.DirStats
import org.lineageos.pcfiles.core.DirectoryStats
import org.lineageos.pcfiles.core.FileEntry
import org.lineageos.pcfiles.core.NameProblem
import org.lineageos.pcfiles.core.NameRules
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.drawableToBitmap
import org.lineageos.pcui.scroll.desktopScroll
import org.lineageos.pcui.scroll.desktopVerticalScroll

internal val NAME_PROBLEMS: Map<NameProblem, Int> = mapOf(
    NameProblem.HAS_SLASH to R.string.name_has_slash,
    NameProblem.DOT_NAME to R.string.name_dot,
    NameProblem.TOO_LONG to R.string.name_too_long,
    NameProblem.EXISTS to R.string.name_exists,
)

/** Every dialog of the window, by kind. */
private val DIALOGS: Map<Class<out FilesDialog>, @Composable (FilesViewModel, FilesDialog) -> Unit> = mapOf(
    FilesDialog.NewFolder::class.java to { vm, d -> NewFolderDialog(vm, d as FilesDialog.NewFolder) },
    FilesDialog.Rename::class.java to { vm, d -> RenameDialog(vm, d as FilesDialog.Rename) },
    FilesDialog.Compress::class.java to { vm, d -> CompressDialog(vm, d as FilesDialog.Compress) },
    FilesDialog.RenameBookmark::class.java to { vm, d -> RenameBookmarkDialog(vm, d as FilesDialog.RenameBookmark) },
    FilesDialog.ConfirmDelete::class.java to { vm, d -> ConfirmDeleteDialog(vm, d as FilesDialog.ConfirmDelete) },
    FilesDialog.ConfirmEmptyTrash::class.java to { vm, _ -> ConfirmEmptyTrashDialog(vm) },
    FilesDialog.TrashFailed::class.java to { vm, d -> TrashFailedDialog(vm, d as FilesDialog.TrashFailed) },
    FilesDialog.Properties::class.java to { vm, d -> PropertiesDialog(vm, d as FilesDialog.Properties) },
    FilesDialog.OpenWith::class.java to { vm, d -> OpenWithDialog(vm, d as FilesDialog.OpenWith) },
    FilesDialog.Shortcuts::class.java to { vm, _ -> ShortcutsDialog(vm) },
    FilesDialog.ShareEditor::class.java to { vm, d -> ShareEditorDialog(vm, d as FilesDialog.ShareEditor) },
    FilesDialog.ShareFinder::class.java to { vm, d -> ShareFinderDialog(vm, d as FilesDialog.ShareFinder) },
    FilesDialog.ConfirmForgetShare::class.java to { vm, d -> ConfirmForgetShareDialog(vm, d as FilesDialog.ConfirmForgetShare) },
    FilesDialog.TrustCertificate::class.java to { vm, d -> TrustCertificateDialog(vm, d as FilesDialog.TrustCertificate) },
    FilesDialog.NewVault::class.java to { vm, d -> NewVaultDialog(vm, d as FilesDialog.NewVault) },
    FilesDialog.UnlockVault::class.java to { vm, d -> UnlockVaultDialog(vm, d as FilesDialog.UnlockVault) },
    FilesDialog.Sharing::class.java to { vm, _ -> SharingDialog(vm) },
    FilesDialog.ShareFolder::class.java to { vm, d -> ShareFolderDialog(vm, d as FilesDialog.ShareFolder) },
    FilesDialog.HiddenApps::class.java to { vm, _ -> HiddenAppsDialog(vm) },
)

@Composable
fun FilesDialogs(vm: FilesViewModel) {
    val dialog = vm.dialog
    if (dialog != null) DIALOGS.getValue(dialog.javaClass)(vm, dialog)
    val conflicts by vm.services.jobs.conflicts.collectAsState()
    conflicts.firstOrNull()?.let { ConflictDialog(vm, it) }
}

// Names.

@Composable
private fun NameDialog(
    title: Int,
    confirm: Int,
    initial: String,
    selection: IntRange,
    check: (String) -> NameProblem?,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(selection.first, selection.last + 1))) }
    val focus = remember { FocusRequester() }
    val problem = check(value.text)
    val canConfirm = problem == null
    val hint = NAME_PROBLEMS[problem]?.let { stringResource(it) }
        ?: stringResource(R.string.name_hidden).takeIf { value.text.startsWith(".") }
    LaunchedEffect(Unit) { focus.requestFocus() }
    DialogFrame(
        icon = Icons.Filled.Edit,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                isError = problem != null && problem != NameProblem.EMPTY,
                supportingText = hint?.let { text -> { Text(text) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canConfirm) onConfirm(value.text) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(value.text) }, enabled = canConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun NewFolderDialog(vm: FilesViewModel, dialog: FilesDialog.NewFolder) = NameDialog(
    title = R.string.dialog_new_folder,
    confirm = R.string.action_create,
    initial = dialog.suggested,
    selection = dialog.suggested.indices,
    check = { vm.checkName(dialog.dir, it) },
    onConfirm = { vm.createFolder(dialog.dir, it) },
    onDismiss = { vm.dialog = null },
)

@Composable
private fun RenameDialog(vm: FilesViewModel, dialog: FilesDialog.Rename) {
    val entry = dialog.entry
    NameDialog(
        title = if (entry.isDirectory) R.string.dialog_rename_folder else R.string.dialog_rename_file,
        confirm = R.string.action_rename_short,
        initial = entry.name,
        selection = NameRules.editRange(entry.name, entry.isDirectory),
        check = { vm.checkName(entry.parent, it, current = entry.name) },
        onConfirm = { vm.rename(entry, it) },
        onDismiss = { vm.dialog = null },
    )
}

@Composable
private fun CompressDialog(vm: FilesViewModel, dialog: FilesDialog.Compress) = NameDialog(
    title = R.string.dialog_compress,
    confirm = R.string.action_create,
    initial = dialog.suggested,
    selection = NameRules.editRange(dialog.suggested, isDirectory = false),
    check = { vm.checkName(dialog.dir, it) },
    onConfirm = { vm.compress(dialog.paths, dialog.dir, it) },
    onDismiss = { vm.dialog = null },
)

@Composable
private fun RenameBookmarkDialog(vm: FilesViewModel, dialog: FilesDialog.RenameBookmark) = NameDialog(
    title = R.string.dialog_rename_bookmark,
    confirm = R.string.action_rename_short,
    initial = dialog.label,
    selection = dialog.label.indices,
    check = { null },
    onConfirm = { vm.renameBookmark(dialog.path, it) },
    onDismiss = { vm.dialog = null },
)

// Confirmations.

@Composable
private fun Confirm(title: String, text: String?, confirm: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    DialogFrame(
        icon = Icons.Filled.DeleteForever,
        accent = Accent.ERROR,
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = text?.let { { Text(it) } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun ConfirmDeleteDialog(vm: FilesViewModel, dialog: FilesDialog.ConfirmDelete) {
    val count = dialog.paths.size
    val title = if (count == 1) {
        stringResource(R.string.dialog_delete_one, dialog.firstName)
    } else {
        pluralStringResource(R.plurals.dialog_delete_many, count, count)
    }
    Confirm(title, stringResource(R.string.dialog_delete_text), R.string.action_delete, { vm.delete(dialog.paths) }, { vm.dialog = null })
}

@Composable
private fun ConfirmEmptyTrashDialog(vm: FilesViewModel) = Confirm(
    stringResource(R.string.dialog_empty_trash),
    stringResource(R.string.dialog_delete_text),
    R.string.action_empty_trash_short,
    vm::emptyTrash,
    { vm.dialog = null },
)

@Composable
private fun ConfirmForgetShareDialog(vm: FilesViewModel, dialog: FilesDialog.ConfirmForgetShare) = Confirm(
    stringResource(R.string.dialog_forget_share, dialog.connection.name),
    stringResource(R.string.dialog_forget_share_text),
    R.string.action_remove,
    { vm.forgetShare(dialog.connection) },
    { vm.dialog = null },
)

@Composable
private fun TrashFailedDialog(vm: FilesViewModel, dialog: FilesDialog.TrashFailed) = Confirm(
    pluralStringResource(R.plurals.dialog_trash_failed, dialog.paths.size, dialog.paths.size),
    stringResource(R.string.dialog_trash_failed_text),
    R.string.action_delete,
    { vm.delete(dialog.paths.filter { it.isNotEmpty() }) },
    { vm.dialog = null },
)

// Properties.

@Composable
private fun PropertiesDialog(vm: FilesViewModel, dialog: FilesDialog.Properties) {
    val context = LocalContext.current
    val locale = currentLocale()
    val entries = dialog.entries
    val single = entries.singleOrNull()
    val roots = vm.roots
    val stats by produceState<DirStats?>(null, entries) {
        val cancel = CancelToken()
        val job = launch(Dispatchers.IO) { DirectoryStats.measure(entries.map { File(it.path) }, cancel) { value = it } }
        awaitDispose {
            cancel.cancel()
            job.cancel()
        }
    }
    val rows = buildList {
        add(R.string.property_type to (single?.let { "${kindName(context, it)} (${it.mime})" } ?: pluralStringResource(R.plurals.size_items, entries.size, entries.size)))
        add(R.string.property_size to sizeText(context, entries, stats, locale))
        entries.firstOrNull()?.let { add(R.string.property_location to locationName(context, it.locationPath, roots)) }
        single?.trash?.let { add(R.string.property_trashed_on to formatFullDate(it.deletedAt, locale)) }
        single?.let { add(R.string.property_modified to formatFullDate(it.modified, locale)) }
        single?.let { entry -> accessedAt(entry)?.let { add(R.string.property_accessed to formatFullDate(it, locale)) } }
        entries.firstOrNull()?.let { entry ->
            vm.services.storage.space(entry.parent)?.let { space ->
                add(R.string.property_free_space to context.getString(R.string.property_free_of, formatSize(context, space.free, locale), formatSize(context, space.total, locale)))
            }
        }
    }
    DialogFrame(
        icon = Icons.Filled.Info,
        onDismissRequest = { vm.dialog = null },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                single?.let { FileThumbnail(it, 48.dp, showPreview = true) }
                Spacer(Modifier.width(12.dp))
                Text(single?.name ?: pluralStringResource(R.plurals.size_items, entries.size, entries.size), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            SelectionContainer {
                Column(Modifier.desktopVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    rows.forEach { (label, value) -> PropertyRow(stringResource(label), value) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_close)) } },
    )
}

private fun sizeText(context: Context, entries: List<FileEntry>, stats: DirStats?, locale: Locale): String {
    val single = entries.singleOrNull()
    if (single != null && !single.isDirectory) {
        return context.getString(R.string.property_size_bytes, formatSize(context, single.size, locale), single.size)
    }
    val counted = stats ?: return context.getString(R.string.property_counting)
    val items = formatItems(context, counted.files + counted.folders)
    return context.getString(R.string.property_size_items, items, formatSize(context, counted.bytes, locale))
}

private fun accessedAt(entry: FileEntry): Long? = runCatching {
    Files.readAttributes(File(entry.path).toPath(), BasicFileAttributes::class.java).lastAccessTime().toMillis()
}.getOrNull()

@Composable
private fun PropertyRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(140.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

// Open with.

@Composable
private fun OpenWithDialog(vm: FilesViewModel, dialog: FilesDialog.OpenWith) {
    DialogFrame(
        icon = Icons.AutoMirrored.Filled.OpenInNew,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.dialog_open_with, dialog.entry.name), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            if (dialog.apps.isEmpty()) {
                Text(stringResource(R.string.dialog_open_with_none))
                return@DialogFrame
            }
            val appList = rememberLazyListState()
            LazyColumn(Modifier.heightIn(max = 420.dp).desktopScroll(appList), state = appList) {
                items(dialog.apps, key = { it.key }) { app -> AppRow(app) { vm.openWith(dialog.entry, app) } }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun AppRow(app: AppChoice, onClick: () -> Unit) {
    val density = LocalDensity.current
    val icon = remember(app.key) { drawableToBitmap(app.icon, with(density) { 40.dp.roundToPx() }).asImageBitmap() }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(icon, contentDescription = null, modifier = Modifier.size(36.dp))
        Spacer(Modifier.width(14.dp))
        Text(app.label, style = MaterialTheme.typography.bodyLarge)
    }
}

// Conflicts.

private val CONFLICT_CHOICES = listOf(ConflictChoice.SKIP, ConflictChoice.KEEP_BOTH, ConflictChoice.REPLACE)

@Composable
private fun ConflictDialog(vm: FilesViewModel, pending: PendingConflict) {
    val context = LocalContext.current
    val locale = currentLocale()
    val conflict = pending.conflict
    var applyToAll by remember(pending) { mutableStateOf(false) }
    val labels = mapOf(
        ConflictChoice.SKIP to R.string.action_skip,
        ConflictChoice.KEEP_BOTH to R.string.action_keep_both,
        ConflictChoice.REPLACE to if (conflict.isFolderMerge) R.string.action_merge else R.string.action_replace,
    )
    fun answer(choice: ConflictChoice) = vm.services.jobs.answer(pending, ConflictAnswer(choice, applyToAll))
    val folderName = Paths.name(conflict.target.parent)
    DialogFrame(
        icon = Icons.Filled.ContentCopy,
        onDismissRequest = {},
        title = {
            Text(
                stringResource(if (conflict.isFolderMerge) R.string.conflict_merge_title else R.string.conflict_replace_title, conflict.target.name),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (conflict.isFolderMerge) R.string.conflict_merge_text else R.string.conflict_replace_text, folderName))
                ConflictSide(R.string.conflict_original, conflict.target, context, locale)
                ConflictSide(R.string.conflict_new, conflict.source, context, locale)
                Row(Modifier.clickable { applyToAll = !applyToAll }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = applyToAll, onCheckedChange = { applyToAll = it })
                    Text(stringResource(R.string.conflict_apply_to_all))
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { answer(ConflictChoice.CANCEL) }) { Text(stringResource(R.string.action_cancel)) }
                CONFLICT_CHOICES.forEach { choice ->
                    TextButton(onClick = { answer(choice) }) { Text(stringResource(labels.getValue(choice))) }
                }
            }
        },
    )
}

@Composable
private fun ConflictSide(label: Int, entry: FileEntry, context: Context, locale: Locale) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FileThumbnail(entry, 40.dp, showPreview = true)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "${formatEntrySize(context, entry, locale)}, ${formatFullDate(entry.modified, locale)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// Keyboard shortcuts.

private val SHORTCUT_ROWS: List<Pair<String, Int>> = listOf(
    "Ctrl+T" to R.string.action_new_tab,
    "Ctrl+W" to R.string.action_close_tab,
    "Ctrl+Shift+T" to R.string.action_reopen_tab,
    "Ctrl+Tab" to R.string.shortcut_next_tab,
    "Alt+1..9" to R.string.shortcut_tab_number,
    "Ctrl+N" to R.string.action_new_window,
    "Alt+Left, Backspace" to R.string.action_back,
    "Alt+Right" to R.string.action_forward,
    "Alt+Up" to R.string.action_up,
    "Alt+Home" to R.string.place_home,
    "Ctrl+L" to R.string.shortcut_location,
    "Ctrl+F" to R.string.action_search,
    "Ctrl+C" to R.string.action_copy,
    "Ctrl+Shift+C" to R.string.action_copy_path,
    "Ctrl+X" to R.string.action_cut,
    "Ctrl+V" to R.string.action_paste,
    "Ctrl+A" to R.string.action_select_all,
    "F2" to R.string.action_rename,
    "Ctrl+Shift+N" to R.string.action_new_folder,
    "Delete" to R.string.action_trash,
    "Shift+Delete" to R.string.action_delete_forever,
    "Ctrl+I" to R.string.action_properties,
    "Ctrl+Z" to R.string.action_undo,
    "Ctrl+D" to R.string.action_add_bookmark,
    "Ctrl+H" to R.string.action_show_hidden,
    "Ctrl+1, Ctrl+2" to R.string.shortcut_views,
    "Ctrl++, Ctrl+-, Ctrl+0" to R.string.shortcut_zoom,
    "F5" to R.string.action_reload,
    "F9" to R.string.action_sidebar,
)

@Composable
private fun ShortcutsDialog(vm: FilesViewModel) {
    DialogFrame(
        icon = Icons.Filled.Keyboard,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.action_shortcuts)) },
        text = {
            val shortcutList = rememberLazyListState()
            LazyColumn(Modifier.heightIn(max = 480.dp).desktopScroll(shortcutList), state = shortcutList, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(SHORTCUT_ROWS) { (keys, label) ->
                    Row(Modifier.fillMaxWidth()) {
                        Text(stringResource(label), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text(keys, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_close)) } },
    )
}

/** Shown instead of the folders while the app cannot read the user's files. */
@Composable
fun AccessScreen(vm: FilesViewModel) {
    CenteredColumn {
        IconTile(Icons.Filled.Lock, Accent.PRIMARY, size = 96.dp, shape = RoundedCornerShape(32.dp))
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.access_title), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.access_text), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        FilledTonalButton(onClick = vm::openAccessSettings) { Text(stringResource(R.string.action_allow_access)) }
    }
}
