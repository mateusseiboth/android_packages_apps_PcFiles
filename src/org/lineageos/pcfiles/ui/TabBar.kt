package org.lineageos.pcfiles.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.MenuTarget
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.FilesCommand
import org.lineageos.pcfiles.core.FolderTab
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.folderPath

private val TAB_SHAPE = RoundedCornerShape(12.dp)

private val TAB_MAX_WIDTH = 220.dp

/** Dragged this far off the tab strip (any direction), a tab leaves for a window of its own. */
private val DETACH_DISTANCE = 56.dp

/** The gap between tabs; a tab passing another slides it by its own width plus this. */
private val TAB_GAP = 4.dp

/** The lift of the tab being dragged. */
private val DRAG_ELEVATION = 10.dp

private const val SLIDE_MILLIS = 160

/** The line that shows where a dropped tab goes. */
private val DROP_MARKER_WIDTH = 3.dp

/** The tab in hand, shared by the chips so the others know where to make room. */
private class TabDrag {
    var id by mutableLongStateOf(-1L)
    var from by mutableIntStateOf(0)
    var steps by mutableIntStateOf(0)
    var slot by mutableFloatStateOf(0f)

    /** Right edge of the last tab; dragging past it (plus the margin) leaves the bar. */
    var contentEnd by mutableFloatStateOf(0f)

    fun start(id: Long, from: Int, slot: Float) {
        this.id = id
        this.from = from
        this.slot = slot
        steps = 0
    }

    fun stop() {
        id = -1L
        steps = 0
    }

    /** How far (in px) tab [index] makes way for the tab in hand. */
    fun shiftOf(index: Int): Float = when {
        id < 0 -> 0f
        steps > 0 && index in (from + 1)..(from + steps) -> -slot
        steps < 0 && index in (from + steps) until from -> slot
        else -> 0f
    }
}

/** Where the chips are (root pixels) and where root pixels start in the window, for drops and new windows. */
private class StripGeometry {
    val chips = mutableMapOf<Long, Rect>()
    var rootInWindow = Offset.Zero
    var rootLeft = 0f

    /** Whether the tab over the strip is this window's own (its slots leave it out). */
    var isOwnOver = false

    /** The slot a tab dropped at [x] (root pixels) goes to among [tabs]. */
    fun indexAt(tabs: List<FolderTab>, x: Float): Int = tabs.count { tab -> chips[tab.id]?.let { it.center.x < x } ?: false }

    /** Where the drop marker for slot [index] among [tabs] goes, in the strip's pixels. */
    fun markerAt(tabs: List<FolderTab>, index: Int, gap: Float): Float? {
        val rects = tabs.mapNotNull { chips[it.id] }
        val x = rects.getOrNull(index)?.let { it.left - gap / 2 } ?: rects.lastOrNull()?.let { it.right + gap / 2 } ?: return null
        return x - rootLeft
    }

    /** Where the pointer holds the tab (window pixels) once it is the first tab of a new window. */
    fun gripOf(id: Long, firstId: Long, pointer: Offset): Offset {
        val chip = chips[id] ?: Rect.Zero
        val first = chips[firstId] ?: chip
        return rootInWindow + Offset(first.left + pointer.x, chip.top + pointer.y)
    }
}

private val TAB_ICONS: Map<Location, ImageVector> = mapOf(Location.Recent to Icons.Filled.History, Location.Trash to Icons.Filled.Delete)

/**
 * The tab strip, always on top like a browser's, with the "+" after the last tab. Drag a tab off the bar to move
 * it to a new window; tabs of any Files window dropped on the strip go where they are let go.
 */
@Composable
fun TabBar(vm: FilesViewModel) {
    val tabs = vm.tabs.tabs
    if (tabs.isEmpty()) return
    val drag = remember { TabDrag() }
    val geometry = remember { StripGeometry() }
    var dropSlot by remember { mutableStateOf<Int?>(null) }
    val gap = with(LocalDensity.current) { TAB_GAP.toPx() }
    val markerWidth = with(LocalDensity.current) { DROP_MARKER_WIDTH.toPx() }
    val markerColor = MaterialTheme.colorScheme.primary
    // Its own tab leaves its slot, so the slots are counted without it.
    val slotsFor = { isOwn: Boolean -> tabs.filterNot { isOwn && it.id == vm.draggedTabId } }
    Row(
        Modifier.fillMaxWidth().height(44.dp)
            .onGloballyPositioned {
                geometry.rootInWindow = it.positionInWindow() - it.positionInRoot()
                geometry.rootLeft = it.positionInRoot().x
            }
            .tabStripDropTarget(
                vm,
                vm.tabDrops,
                indexAt = { x, isOwn -> geometry.isOwnOver = isOwn; geometry.indexAt(slotsFor(isOwn), x) },
                onHover = { dropSlot = it },
            )
            .drawWithContent {
                drawContent()
                val slot = dropSlot ?: return@drawWithContent
                val x = geometry.markerAt(slotsFor(geometry.isOwnOver), slot, gap) ?: return@drawWithContent
                drawRect(markerColor, topLeft = Offset(x - markerWidth / 2, size.height * 0.25f), size = Size(markerWidth, size.height * 0.65f))
            }
            .padding(start = 8.dp, end = 8.dp, top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { index, tab ->
            TabChip(vm, drag, geometry, tab, index, tabs.lastIndex, tab.id == vm.tabs.selectedId, Modifier.weight(1f, fill = false).widthIn(max = TAB_MAX_WIDTH))
            Spacer(Modifier.width(TAB_GAP))
        }
        IconButton(onClick = { vm.run(FilesCommand.NEW_TAB) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.action_new_tab), modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun TabChip(vm: FilesViewModel, drag: TabDrag, geometry: StripGeometry, tab: FolderTab, index: Int, lastIndex: Int, isSelected: Boolean, modifier: Modifier) {
    val roots by vm.services.roots.collectAsState()
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    var isDropHover by remember { mutableStateOf(false) }
    var offset by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var left by remember { mutableFloatStateOf(0f) }
    // Once the tab is in a system drag, the rest of this gesture (until the system cancels it) changes nothing.
    var isHandedOff by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val gap = with(density) { TAB_GAP.toPx() }
    val elevation = with(density) { DRAG_ELEVATION.toPx() }
    val isInHand = drag.id == tab.id
    // The others slide aside as the tab in hand passes them; when it lets go the order changes and they snap back to rest.
    val shift = remember { Animatable(0f) }
    val shiftTarget = drag.shiftOf(index)
    LaunchedEffect(shiftTarget, drag.id) {
        if (drag.id < 0) shift.snapTo(0f) else shift.animateTo(shiftTarget, tween(SLIDE_MILLIS))
    }
    val detachDistance = with(LocalDensity.current) { DETACH_DISTANCE.toPx() }
    var width by remember { mutableIntStateOf(1) }
    val androidView = LocalView.current
    val colors = MaterialTheme.colorScheme
    val background = listOf(isSelected to colors.surfaceContainerHighest, isDropHover to colors.primaryContainer, isHovered to colors.surfaceContainerHigh)
        .firstOrNull { it.first }?.second ?: Color.Transparent
    val title = locationTitle(tab.location, roots)
    val folder = tab.location.folderPath
    Row(
        modifier.height(36.dp).widthIn(min = 96.dp)
            .onGloballyPositioned {
                left = it.positionInParent().x
                geometry.chips[tab.id] = it.boundsInRoot()
                if (index == lastIndex) drag.contentEnd = left + it.size.width
            }
            .zIndex(if (isInHand) 1f else 0f)
            .graphicsLayer {
                translationX = if (isInHand) offset else shift.value
                translationY = if (isInHand) offsetY else 0f
                shadowElevation = if (isInHand) elevation else 0f
                scaleX = if (isInHand) 1.03f else 1f
                scaleY = scaleX
                shape = TAB_SHAPE
                clip = false
            }
            .onSizeChanged { width = it.width.coerceAtLeast(1) }
            .clip(TAB_SHAPE).background(background)
            .hoverable(interaction)
            .clickable { vm.selectTab(tab.id) }
            .otherButtons(
                onSecondary = { position -> vm.openMenu(MenuTarget.Tab(tab.id), position) },
                onMiddle = { vm.closeTab(tab.id) },
            )
            .pointerInput(tab.id, index, detachDistance) {
                detectDragGestures(
                    onDragStart = {
                        isHandedOff = false
                        vm.selectTab(tab.id)
                        drag.start(tab.id, index, width + gap)
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        if (isHandedOff) return@detectDragGestures
                        offset += amount.x
                        offsetY += amount.y
                        drag.steps = (offset / drag.slot).roundToInt().coerceIn(-index, lastIndex - index)
                        val pointerX = left + offset + change.position.x
                        val isOffBar = abs(offsetY) > detachDistance || pointerX < -detachDistance || pointerX > drag.contentEnd + detachDistance
                        if (isOffBar) {
                            isHandedOff = true
                            offset = 0f
                            offsetY = 0f
                            drag.stop()
                            val grip = geometry.gripOf(tab.id, vm.tabs.tabs.first().id, change.position)
                            val serial = vm.startTabDrag(tab.id)
                            val state = TabInFlight(vm, grip.x.roundToInt(), grip.y.roundToInt())
                            startTabDrag(androidView, tab, serial, title, DragColors(colors.primaryContainer.toArgb(), colors.onPrimaryContainer.toArgb()), state)
                        }
                    },
                    onDragEnd = {
                        val steps = drag.steps
                        val from = offset
                        scope.launch {
                            // Settles into its slot, then the order changes and everything is at rest.
                            animate(from, steps * drag.slot, animationSpec = tween(SLIDE_MILLIS)) { value, _ -> offset = value }
                            offset = 0f
                            offsetY = 0f
                            drag.stop()
                            if (steps != 0) vm.moveTab(tab.id, index + steps)
                        }
                    },
                    onDragCancel = {
                        offset = 0f
                        offsetY = 0f
                        drag.stop()
                    },
                )
            }
            .fileDropTarget(enabled = folder != null, onHover = { isDropHover = it }, onLongHover = { vm.selectTab(tab.id) }) { uris ->
                folder?.let { vm.drop(uris, it) }
            }
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            TAB_ICONS[tab.location] ?: Icons.Filled.Folder,
            contentDescription = null,
            tint = if (isSelected) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (isSelected) colors.onSurface else colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.alpha(if (isHovered || isSelected) 1f else 0f)) {
            IconButton(onClick = { vm.closeTab(tab.id) }, modifier = Modifier.size(26.dp)) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_close_tab), modifier = Modifier.size(14.dp))
            }
        }
    }
}
