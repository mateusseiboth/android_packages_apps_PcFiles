package org.lineageos.pcfiles.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import android.net.Uri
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
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.TabSession
import org.lineageos.pcfiles.core.FileEntry

private const val DRAG_LABEL = "pcfiles"
private const val LONG_HOVER_MILLIS = 700L

/** The mime type of a tab in flight between windows. */
const val TAB_MIME = "application/x-pcfiles-tab"

/**
 * Starts a system drag of a tab ([location] as text). Any Files window takes it as a new tab; [owner] tells
 * the source window apart when the drag ends.
 */
fun startTabDrag(view: View, location: Location, label: String, colors: DragColors, owner: Any) {
    val clip = ClipData(ClipDescription(DRAG_LABEL, arrayOf(TAB_MIME)), ClipData.Item(TabSession.encodeLocation(location)))
    // Not DRAG_FLAG_GLOBAL: windows of the same app get the drag anyway, and other apps (the desktop) must not take it.
    view.startDragAndDrop(clip, FileDragShadow(view, label, colors), owner, 0)
}

/** What a window does with tabs dropped on it, and with its own tab when the drag ends. */
interface TabDragHandler {
    /** A tab from another window (or this one) was dropped here. */
    fun onTabDropped(location: Location, isOwn: Boolean)

    /** The drag of this window's own tab ended: [isTaken] when some window took it. */
    fun onOwnTabDragEnded(isTaken: Boolean)

    /** A drag of files that started in this window ended: [isAccepted] when a target took them (the desktop, another app). */
    fun onOwnFileDragEnded(isAccepted: Boolean)
}

/** The local state of a file drag, so its window knows the drag is its own when it ends. */
class FileDrag(val owner: Any)

/** Accepts tabs dragged between Files windows anywhere in the window. */
@Composable
fun Modifier.tabDropTarget(owner: Any, handler: TabDragHandler): Modifier {
    val current by rememberUpdatedState(handler)
    val target = remember {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val drag = event.toAndroidDragEvent()
                if (drag.localState is FileDrag) return false
                val text = drag.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: return false
                val location = TabSession.decodeLocation(text) ?: return false
                current.onTabDropped(location, drag.localState === owner)
                return true
            }

            override fun onEnded(event: DragAndDropEvent) {
                val drag = event.toAndroidDragEvent()
                val state = drag.localState
                if (state === owner) current.onOwnTabDragEnded(drag.result)
                if ((state as? FileDrag)?.owner === owner) current.onOwnFileDragEnded(drag.result)
            }
        }
    }
    // Also joins the drags of this window's own files, only to learn how they ended (the source folder reloads).
    return dragAndDropTarget(
        shouldStartDragAndDrop = { event ->
            event.mimeTypes().contains(TAB_MIME) || (event.toAndroidDragEvent().localState as? FileDrag)?.owner === owner
        },
        target = target,
    )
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
