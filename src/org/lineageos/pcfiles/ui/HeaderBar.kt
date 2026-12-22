package org.lineageos.pcfiles.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.FocusTarget
import org.lineageos.pcfiles.JobState
import org.lineageos.pcfiles.JobTexts
import org.lineageos.pcfiles.MenuTarget
import org.lineageos.pcfiles.PaneState
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.ViewSettings
import org.lineageos.pcfiles.core.Breadcrumbs
import org.lineageos.pcfiles.core.Crumb
import org.lineageos.pcfiles.core.CrumbKind
import org.lineageos.pcfiles.core.FilesCommand
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.ViewMode
import org.lineageos.pcfiles.core.folderPath

private val FIELD_SHAPE = RoundedCornerShape(20.dp)

private val VIEW_TOGGLES: Map<ViewMode, Pair<ImageVector, Int>> = mapOf(
    ViewMode.GRID to (Icons.AutoMirrored.Filled.ViewList to R.string.action_list_view),
    ViewMode.LIST to (Icons.Filled.GridView to R.string.action_grid_view),
)

private val NEXT_MODE: Map<ViewMode, ViewMode> = mapOf(ViewMode.GRID to ViewMode.LIST, ViewMode.LIST to ViewMode.GRID)

@Composable
fun HeaderBar(vm: FilesViewModel, view: ViewSettings, focus: HeaderFocus) {
    val tab = vm.currentTab ?: return
    val pane = vm.paneFor(tab.id)
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!view.sidebarVisible) {
            ToolButton(Icons.Filled.Menu, R.string.action_sidebar) { vm.run(FilesCommand.TOGGLE_SIDEBAR) }
        }
        ToolButton(Icons.AutoMirrored.Filled.ArrowBack, R.string.action_back, enabled = tab.history.canGoBack) { vm.run(FilesCommand.BACK) }
        ToolButton(Icons.AutoMirrored.Filled.ArrowForward, R.string.action_forward, enabled = tab.history.canGoForward) {
            vm.run(FilesCommand.FORWARD)
        }
        ToolButton(Icons.Filled.ArrowUpward, R.string.action_up, enabled = vm.canGoUp()) { vm.run(FilesCommand.UP) }
        // The list view fills the window with rows, leaving no empty space to right click for Reload (#486).
        ToolButton(Icons.Filled.Refresh, R.string.action_reload) { vm.run(FilesCommand.RELOAD) }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).height(40.dp)) {
            CenterField(vm, pane, view, focus)
        }
        Spacer(Modifier.width(8.dp))
        ToolButton(Icons.Filled.Search, R.string.action_search) { vm.toggleSearch() }
        Spacer(Modifier.width(4.dp))
        ViewSwitch(view.viewMode) { vm.setViewMode(it) }
        Spacer(Modifier.width(4.dp))
        ViewMenu(vm, view)
        JobsButton(vm)
        MainMenu(vm)
    }
}

/** Focus targets of the header's text fields. */
class HeaderFocus(val location: FocusRequester, val search: FocusRequester)

/** The search field while searching, the location field after Ctrl+L, the path bar otherwise. */
@Composable
private fun CenterField(vm: FilesViewModel, pane: PaneState, view: ViewSettings, focus: HeaderFocus) {
    val search = pane.search
    if (search != null) return SearchField(vm, search, view, focus.search)
    if (vm.isEditingLocation) return LocationField(vm, focus.location)
    PathBar(vm, pane)
}

@Composable
private fun PathBar(vm: FilesViewModel, pane: PaneState) {
    val tab = vm.currentTab ?: return
    val roots by vm.services.roots.collectAsState()
    val location = tab.location
    val scroll = rememberScrollState()
    val crumbs = location.folderPath?.let { Breadcrumbs.build(it, tab.trail, roots) }
    LaunchedEffect(crumbs) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier.fillMaxWidth().fillMaxHeight().clip(FIELD_SHAPE).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { if (location is Location.Folder) vm.startLocationEdit() }
            .horizontalScroll(scroll).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (crumbs == null) {
            CrumbChip(locationTitle(location, roots), isCurrent = true, isBeyond = false, onClick = {})
            return@Row
        }
        crumbs.forEachIndexed { index, crumb ->
            if (index > 0) Icon(Icons.Filled.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp).alpha(0.6f))
            CrumbButton(vm, crumb)
        }
        if (pane.isLoading) Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun CrumbButton(vm: FilesViewModel, crumb: Crumb) {
    var isDropHover by remember { mutableStateOf(false) }
    val label = CRUMB_NAMES[crumb.kind]?.let { stringResource(it) } ?: crumb.label
    val icon = DEVICE_ICON.takeIf { crumb.kind == CrumbKind.FILE_SYSTEM }
    Box(
        Modifier.fileDropTarget(onHover = { isDropHover = it }) { uris -> vm.drop(uris, crumb.path) }
            .otherButtons(
                onSecondary = { position -> vm.openMenu(MenuTarget.Folder(crumb.path), position) },
                onMiddle = { vm.openTab(Location.Folder(crumb.path), select = false) },
            )
            .background(if (isDropHover) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, FIELD_SHAPE),
    ) {
        CrumbChip(label, crumb.isCurrent, crumb.isBeyond, icon) { vm.navigate(Location.Folder(crumb.path)) }
    }
}

@Composable
private fun CrumbChip(label: String, isCurrent: Boolean, isBeyond: Boolean, icon: ImageVector? = null, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.height(32.dp).clip(RoundedCornerShape(16.dp))
            .background(if (isHovered) MaterialTheme.colorScheme.surfaceContainerHighest else if (isCurrent) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .hoverable(interaction).clickable(onClick = onClick).padding(horizontal = 10.dp)
            .alpha(if (isBeyond) 0.55f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let {
            Icon(it, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 260.dp),
        )
    }
}

@Composable
private fun LocationField(vm: FilesViewModel, focus: FocusRequester) {
    var value by remember { mutableStateOf(vm.locationText().let { TextFieldValue(it, TextRange(0, it.length)) }) }
    var hadFocus by remember { mutableStateOf(false) }
    CompactField(
        value = value,
        onValueChange = { value = it },
        focus = focus,
        onFocus = { isFocused ->
            vm.isTyping = isFocused
            // The field reports "not focused" when it appears; it closes only when the focus leaves it.
            if (!isFocused && hadFocus) vm.isEditingLocation = false
            hadFocus = hadFocus || isFocused
        },
        imeAction = ImeAction.Go,
        onSubmit = { vm.submitLocation(value.text) },
        hint = R.string.hint_location,
    )
}

@Composable
private fun SearchField(vm: FilesViewModel, query: String, view: ViewSettings, focus: FocusRequester) {
    var value by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    if (value.text != query) value = TextFieldValue(query, TextRange(query.length))
    val isFolder = vm.currentTab?.location is Location.Folder
    CompactField(
        value = value,
        onValueChange = {
            value = it
            vm.setSearchQuery(it.text)
        },
        focus = focus,
        onFocus = { vm.isTyping = it },
        imeAction = ImeAction.Search,
        onSubmit = { vm.focusRequests.trySend(FocusTarget.CONTENT) },
        hint = R.string.hint_search,
        leading = Icons.Filled.Search,
        trailing = {
            if (isFolder) {
                FilterChip(
                    selected = view.searchSubfolders,
                    onClick = { vm.setSearchSubfolders(!view.searchSubfolders) },
                    label = { Text(stringResource(R.string.search_subfolders)) },
                    modifier = Modifier.height(30.dp),
                )
            }
            IconButton(onClick = vm::closeSearch, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_close_search), modifier = Modifier.size(18.dp))
            }
        },
    )
}

@Composable
private fun CompactField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    focus: FocusRequester,
    onFocus: (Boolean) -> Unit,
    imeAction: ImeAction,
    onSubmit: () -> Unit,
    hint: Int,
    leading: ImageVector? = null,
    trailing: @Composable () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().fillMaxHeight().clip(FIELD_SHAPE).background(colors.surfaceContainerHigh).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.let {
            Icon(it, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.text.isEmpty()) Text(stringResource(hint), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = imeAction),
                keyboardActions = KeyboardActions(onGo = { onSubmit() }, onSearch = { onSubmit() }, onDone = { onSubmit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { onFocus(it.isFocused) },
            )
        }
        trailing()
    }
}

private val SWITCH_MODES: List<Triple<ViewMode, ImageVector, Int>> = listOf(
    Triple(ViewMode.GRID, Icons.Filled.GridView, R.string.action_grid_view),
    Triple(ViewMode.LIST, Icons.AutoMirrored.Filled.ViewList, R.string.action_list_view),
)

/** Grid or list as a two-segment pill; the active segment is filled. */
@Composable
private fun ViewSwitch(current: ViewMode, onSelect: (ViewMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.height(40.dp).clip(PILL_SHAPE).background(colors.surfaceContainerHigh).padding(3.dp)) {
        SWITCH_MODES.forEach { (mode, icon, label) ->
            val isActive = mode == current
            val text = stringResource(label)
            Box(
                Modifier.fillMaxHeight().width(40.dp).clip(PILL_SHAPE)
                    .background(if (isActive) colors.secondaryContainer else Color.Transparent)
                    .clickable { onSelect(mode) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = text, modifier = Modifier.size(20.dp), tint = if (isActive) colors.onSecondaryContainer else colors.onSurfaceVariant)
            }
        }
    }
}

/** A round tonal icon button with a tooltip, for the header. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolButton(icon: ImageVector, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    val text = stringResource(label)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) {
        FilledTonalIconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.padding(horizontal = 2.dp).size(40.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContainerColor = Color.Transparent,
            ),
        ) { Icon(icon, contentDescription = text, modifier = Modifier.size(20.dp)) }
    }
}

@Composable
private fun ViewMenu(vm: FilesViewModel, view: ViewSettings) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        ToolButton(Icons.Filled.Tune, R.string.action_view_options) { isOpen = true }
        DropdownMenu(
            expanded = isOpen,
            onDismissRequest = { isOpen = false },
            shape = MENU_SHAPE,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            MenuRows(viewMenuEntries(vm, view)) { isOpen = false }
        }
    }
}

@Composable
private fun MainMenu(vm: FilesViewModel) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        ToolButton(Icons.Filled.MoreVert, R.string.action_more) { isOpen = true }
        DropdownMenu(
            expanded = isOpen,
            onDismissRequest = { isOpen = false },
            shape = MENU_SHAPE,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            MenuRows(mainMenuEntries(vm)) { isOpen = false }
        }
    }
}

/** A ring with the progress of running operations; the popup lists them, each with a cancel button. */
@Composable
private fun JobsButton(vm: FilesViewModel) {
    val jobs by vm.services.jobs.jobs.collectAsState()
    var isOpen by remember { mutableStateOf(false) }
    if (jobs.isEmpty()) return
    val fractions = jobs.mapNotNull { it.fraction }
    Box {
        IconButton(onClick = { isOpen = true }) {
            if (fractions.isEmpty()) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 3.dp)
            } else {
                CircularProgressIndicator(progress = { fractions.average().toFloat() }, modifier = Modifier.size(22.dp), strokeWidth = 3.dp)
            }
        }
        DropdownMenu(
            expanded = isOpen,
            onDismissRequest = { isOpen = false },
            shape = MENU_SHAPE,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.width(340.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
                jobs.forEach { job -> JobRow(vm, job) }
            }
        }
    }
}

@Composable
private fun JobRow(vm: FilesViewModel, job: JobState) {
    val context = LocalContext.current
    val locale = currentLocale()
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(JobTexts.title(context, job), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            val fraction = job.fraction
            if (fraction == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            }
            jobDetail(context, job, locale)?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = { vm.services.jobs.cancel(job.id) }) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_cancel))
        }
    }
}

private fun jobDetail(context: Context, job: JobState, locale: Locale): String? {
    val progress = job.progress ?: return null
    if (progress.bytesTotal > 0) {
        return context.getString(
            R.string.job_bytes, formatSize(context, progress.bytesDone, locale), formatSize(context, progress.bytesTotal, locale),
        )
    }
    if (progress.itemsTotal > 0) return context.getString(R.string.job_items, progress.itemsDone, progress.itemsTotal)
    return null
}
