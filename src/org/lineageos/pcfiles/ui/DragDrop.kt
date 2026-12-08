package org.lineageos.pcfiles.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.PersistableBundle
import android.view.DragEvent
import android.view.View
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lineageos.pcfiles.FileShareProvider
import org.lineageos.pcfiles.core.FolderTab
import org.lineageos.pcfiles.core.TabSession
import org.lineageos.pcfiles.core.FileEntry

private const val DRAG_LABEL = "pcfiles"
private const val LONG_HOVER_MILLIS = 700L

/** The mime type of a tab in flight between windows. */
const val TAB_MIME = "application/x-pcfiles-tab"

/** The clip extra with the number of the tab drag, so the source learns which window took it. */
private const val EXTRA_TAB_DRAG = "org.lineageos.pcfiles.extra.TAB_DRAG"

/**
 * The local state of a tab drag (only its source window sees it): whose tab it is, and where the pointer holds
 * it, in pixels from the window's top left corner, so a new window opens with the tab under the pointer.
 */
class TabInFlight(val owner: Any, val gripX: Int, val gripY: Int)

/**
 * Starts a system drag of [tab] (its history as text, see [TabSession.encodeTab]). Every Files window sees it
 * and its tab strip takes it; [serial] lets the source tell that another window took it.
 */
fun startTabDrag(view: View, tab: FolderTab, serial: Long, label: String, colors: DragColors, state: TabInFlight) {
    val description = ClipDescription(DRAG_LABEL, arrayOf(TAB_MIME))
    description.extras = PersistableBundle().apply { putLong(EXTRA_TAB_DRAG, serial) }
    val clip = ClipData(description, ClipData.Item(TabSession.encodeTab(tab)))
    // Across the windows of this app only: other apps (the desktop) never see a tab.
    view.startDragAndDrop(clip, FileDragShadow(view, label, colors), state, View.DRAG_FLAG_GLOBAL_SAME_APPLICATION)
}

/** A tab dragged from a Files window: what it shows, the drag's number and whether it is this window's own. */
class DroppedTab(val tab: FolderTab, val serial: Long, val isOwn: Boolean)

/** The tab a drag carries, or null when it is not a Files tab. */
private fun readDroppedTab(drag: DragEvent, owner: Any): DroppedTab? {
    val description = drag.clipDescription ?: return null
    if (description.label?.toString() != DRAG_LABEL || !description.hasMimeType(TAB_MIME)) return null
    val text = drag.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: return null
    val tab = TabSession.decodeTab(text, id = 0L) ?: return null
    val serial = description.extras?.getLong(EXTRA_TAB_DRAG, -1L) ?: -1L
    return DroppedTab(tab, serial, (drag.localState as? TabInFlight)?.owner === owner)
}

/** What a window does with tabs dropped on its strip, and with its own tab when the drag ends. */
interface TabDragHandler {
    /** A tab from another window (or this one) was dropped on the strip, to go at [index]. */
    fun onTabDropped(dropped: DroppedTab, index: Int)

    /**
     * The drag of this window's own tab ended: [isTaken] when some strip took it. Otherwise [bounds] is where a
     * window of its own goes (screen pixels), with the tab under the drop point.
     */
    fun onOwnTabDragEnded(isTaken: Boolean, bounds: Rect)

    /** A drag of files that started in this window ended: [isAccepted] when a target took them (the desktop, another app). */
    fun onOwnFileDragEnded(isAccepted: Boolean)
}

/** The local state of a file drag, so its window knows the drag is its own when it ends. */
class FileDrag(val owner: Any)

/**
 * Follows the drags this window started, to learn how they ended. A tab dropped outside every tab strip (this
 * window's folder view, another window's, the desktop) ends untaken, and the system reports where it was let go.
 */
@Composable
fun Modifier.tabDropTarget(owner: Any, handler: TabDragHandler): Modifier {
    val current by rememberUpdatedState(handler)
    val activity = LocalContext.current as? Activity
    val target = remember {
        object : DragAndDropTarget {
            // Tabs are taken only by a tab strip (tabStripDropTarget).
            override fun onDrop(event: DragAndDropEvent): Boolean = false

            override fun onEnded(event: DragAndDropEvent) {
                val drag = event.toAndroidDragEvent()
                val state = drag.localState
                (state as? TabInFlight)?.takeIf { it.owner === owner }?.let { tab ->
                    current.onOwnTabDragEnded(drag.result, activity?.let { buildWindowBounds(it, drag, tab) } ?: Rect())
                }
                if ((state as? FileDrag)?.owner === owner) current.onOwnFileDragEnded(drag.result)
            }
        }
    }
    return dragAndDropTarget(
        shouldStartDragAndDrop = { event ->
            val state = event.toAndroidDragEvent().localState
            (state as? TabInFlight)?.owner === owner || (state as? FileDrag)?.owner === owner
        },
        target = target,
    )
}

/** Keeps this much of a new window (pixels) on the screen, so its caption can be grabbed. */
private const val MIN_VISIBLE_PX = 120

/**
 * The bounds of a window for a tab let go at the drag's end point (window pixels, given to the source only
 * when no target took it): the source window's size, placed so the pointer holds the new window's first tab.
 */
private fun buildWindowBounds(activity: Activity, drag: DragEvent, tab: TabInFlight): Rect {
    val origin = IntArray(2).also { activity.window.decorView.getLocationOnScreen(it) }
    val size = activity.windowManager.currentWindowMetrics.bounds
    val screen = activity.windowManager.maximumWindowMetrics.bounds
    val left = (origin[0] + drag.x.toInt() - tab.gripX)
        .coerceIn(screen.left - size.width() + MIN_VISIBLE_PX, (screen.right - MIN_VISIBLE_PX).coerceAtLeast(screen.left))
    val top = (origin[1] + drag.y.toInt() - tab.gripY)
        .coerceIn(screen.top, (screen.bottom - MIN_VISIBLE_PX).coerceAtLeast(screen.top))
    return Rect(left, top, left + size.width(), top + size.height())
}

/**
 * Takes Files tabs dropped on a tab strip. [indexAt] turns the drop point (x in root pixels) into the position
 * the tab goes to, given whether it is this window's own tab; [onHover] follows that position while a tab is
 * over the strip, null when it leaves.
 */
@Composable
fun Modifier.tabStripDropTarget(
    owner: Any,
    handler: TabDragHandler,
    indexAt: (x: Float, isOwn: Boolean) -> Int,
    onHover: (Int?) -> Unit,
): Modifier {
    val current by rememberUpdatedState(handler)
    val currentIndexAt by rememberUpdatedState(indexAt)
    val currentHover by rememberUpdatedState(onHover)
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = hover(event)

            override fun onMoved(event: DragAndDropEvent) = hover(event)

            override fun onExited(event: DragAndDropEvent) = currentHover(null)

            override fun onEnded(event: DragAndDropEvent) = currentHover(null)

            override fun onDrop(event: DragAndDropEvent): Boolean {
                currentHover(null)
                val drag = event.toAndroidDragEvent()
                val dropped = readDroppedTab(drag, owner) ?: return false
                current.onTabDropped(dropped, currentIndexAt(drag.x, dropped.isOwn))
                return true
            }

            private fun hover(event: DragAndDropEvent) {
                val drag = event.toAndroidDragEvent()
                val isOwn = (drag.localState as? TabInFlight)?.owner === owner
                // The event is in the Compose view's pixels, which are the root's.
                currentHover(currentIndexAt(drag.x, isOwn))
            }
        }
    }
    return dragAndDropTarget(shouldStartDragAndDrop = { event -> TAB_MIME in event.mimeTypes() }, target = target)
}

/**
 * Starts a system drag of [entries] as content URIs: other windows of the app and other apps can take
 * them. Called while the mouse button is down.
 */
fun startFileDrag(view: View, entries: List<FileEntry>, label: String, colors: DragColors, owner: Any) {
    if (entries.isEmpty()) return
    val uris = entries.map { FileShareProvider.uriFor(it.path) }
    val description = ClipDescription(DRAG_LABEL, entries.map { it.mime }.distinct().toTypedArray())
    val clip = ClipData(description, ClipData.Item(uris.first()))
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ or View.DRAG_FLAG_GLOBAL_URI_WRITE
    view.startDragAndDrop(clip, FileDragShadow(view, label, colors), FileDrag(owner), flags)
}

data class DragColors(val background: Int, val text: Int)

/** A pill with the item's name or the count of items, under the pointer. */
private class FileDragShadow(view: View, private val label: String, colors: DragColors) : View.DragShadowBuilder(view) {
    private val density = view.resources.displayMetrics.density
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.text
        textSize = 14 * density
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.background }
    private val padding = 12 * density
    private val width = (text.measureText(label) + 2 * padding).toInt().coerceAtMost((320 * density).toInt())
    private val height = (36 * density).toInt()

    override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
        outShadowSize.set(width, height)
        outShadowTouchPoint.set((-8 * density).toInt().coerceAtLeast(0), height / 2)
    }

    override fun onDrawShadow(canvas: Canvas) {
        val radius = height / 2f
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), radius, radius, fill)
        val baseline = height / 2f - (text.descent() + text.ascent()) / 2
        canvas.save()
        canvas.clipRect(padding, 0f, width - padding, height.toFloat())
        canvas.drawText(label, padding, baseline, text)
        canvas.restore()
    }
}

/**
 * Takes dropped items: [onDrop] gets their URIs. [onHover] lights the target up; [onLongHover] runs when
 * the drag rests on it (a tab switches to itself, so items can go into another tab's folder).
 */
@Composable
fun Modifier.fileDropTarget(
    enabled: Boolean = true,
    onHover: (Boolean) -> Unit = {},
    onLongHover: (() -> Unit)? = null,
    onDrop: (List<Uri>) -> Unit,
): Modifier {
    val activity = LocalContext.current as? Activity
    val scope = rememberCoroutineScope()
    val currentDrop by rememberUpdatedState(onDrop)
    val currentHover by rememberUpdatedState(onHover)
    val currentLongHover by rememberUpdatedState(onLongHover)
    val target = remember {
        object : DragAndDropTarget {
            private var hoverJob: Job? = null

            override fun onEntered(event: DragAndDropEvent) {
                currentHover(true)
                hoverJob?.cancel()
                hoverJob = scope.launch {
                    delay(LONG_HOVER_MILLIS)
                    currentLongHover?.invoke()
                }
            }

            override fun onExited(event: DragAndDropEvent) = stopHover()

            override fun onEnded(event: DragAndDropEvent) = stopHover()

            override fun onDrop(event: DragAndDropEvent): Boolean {
                stopHover()
                val drag = event.toAndroidDragEvent()
                activity?.requestDragAndDropPermissions(drag)
                val clip = drag.clipData ?: return false
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                if (uris.isEmpty()) return false
                currentDrop(uris)
                return true
            }

            private fun stopHover() {
                hoverJob?.cancel()
                currentHover(false)
            }
        }
    }
    if (!enabled) return this
    return dragAndDropTarget(shouldStartDragAndDrop = { event -> event.mimeTypes().let { it.isNotEmpty() && TAB_MIME !in it } }, target = target)
}
