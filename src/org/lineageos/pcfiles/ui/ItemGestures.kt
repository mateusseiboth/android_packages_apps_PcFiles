package org.lineageos.pcfiles.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.sign

data class Mods(val ctrl: Boolean, val shift: Boolean)

/** What happens in an area of items; [index] is null over empty space. Positions are the area's pixels. */
class ItemGestureHandlers(
    val onPress: (index: Int?, mods: Mods) -> Unit,
    val onClick: (index: Int?, mods: Mods) -> Unit,
    val onDoubleClick: (index: Int) -> Unit,
    val onMiddleClick: (index: Int?) -> Unit,
    val onSecondaryClick: (index: Int?, position: Offset) -> Unit,
    val onDragItem: (index: Int) -> Unit,
    val onBand: (start: Offset, end: Offset, mods: Mods) -> Unit,
    val onBandEnd: () -> Unit,
    val onZoom: (steps: Int) -> Unit,
)

/**
 * Desktop pointer handling for the list and the grid: one handler for the whole area, which finds the
 * item under the pointer with [hitTest]. Mouse drags never scroll the list (the wheel does); on items
 * they start a drag and drop, on empty space a selection rectangle. Touch keeps scrolling, and a long press
 * opens the context menu, as the secondary click does (#283).
 */
@Composable
fun Modifier.itemGestures(hitTest: (Offset) -> Int?, handlers: ItemGestureHandlers): Modifier {
    val currentHitTest by rememberUpdatedState(hitTest)
    val currentHandlers by rememberUpdatedState(handlers)
    return pointerInput(Unit) {
        coroutineScope {
            val tracker = PressTracker(viewConfiguration, this, { currentHitTest(it) }, { currentHandlers })
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    tracker.handle(event)
                }
            }
        }
    }
}

private class PressTracker(
    private val config: ViewConfiguration,
    private val scope: CoroutineScope,
    private val hitTest: (Offset) -> Int?,
    private val handlers: () -> ItemGestureHandlers,
) {
    private var isTracking = false
    private var isBanding = false
    private var isMouse = false
    private var pressIndex: Int? = null
    private var pressPosition = Offset.Zero
    private var pressMods = Mods(ctrl = false, shift = false)
    private var lastClickIndex: Int? = null
    private var lastClickTime = 0L
    private var longPress: Job? = null

    private val byType: Map<PointerEventType, (PointerEvent) -> Unit> = mapOf(
        PointerEventType.Press to ::onPress,
        PointerEventType.Move to ::onMove,
        PointerEventType.Release to ::onRelease,
        PointerEventType.Scroll to ::onScroll,
    )

    fun handle(event: PointerEvent) {
        byType[event.type]?.invoke(event)
    }

    private fun onPress(event: PointerEvent) {
        val change = event.changes.firstOrNull() ?: return
        val index = hitTest(change.position)
        isMouse = change.type == PointerType.Mouse
        if (event.buttons.isSecondaryPressed) {
            change.consume()
            isTracking = false
            return handlers().onSecondaryClick(index, change.position)
        }
        if (event.buttons.isTertiaryPressed) {
            change.consume()
            isTracking = false
            return handlers().onMiddleClick(index)
        }
        isTracking = true
        isBanding = false
        pressIndex = index
        pressPosition = change.position
        pressMods = Mods(event.keyboardModifiers.isCtrlPressed, event.keyboardModifiers.isShiftPressed)
        handlers().onPress(index, pressMods)
        if (isMouse) change.consume() else startLongPress()
    }

    /** A finger held still on the spot opens the menu; moving or lifting it first cancels this. */
    private fun startLongPress() {
        longPress?.cancel()
        longPress = scope.launch {
            delay(config.longPressTimeoutMillis)
            if (!isTracking || isBanding) return@launch
            isTracking = false
            handlers().onSecondaryClick(pressIndex, pressPosition)
        }
    }

    private fun onMove(event: PointerEvent) {
        val change = event.changes.firstOrNull() ?: return
        if (!isTracking || !change.pressed) return
        val isPastSlop = (change.position - pressPosition).getDistance() > config.touchSlop
        if (!isMouse && isPastSlop) {
            isTracking = false
            longPress?.cancel()
            return
        }
        val index = pressIndex
        if (!isBanding && isPastSlop && index != null) {
            isTracking = false
            change.consume()
            return handlers().onDragItem(index)
        }
        if (!isBanding && isPastSlop) isBanding = true
        if (isBanding) handlers().onBand(pressPosition, change.position, pressMods)
        change.consume()
    }

    private fun onRelease(event: PointerEvent) {
        longPress?.cancel()
        if (!isTracking) return
        isTracking = false
        if (isBanding) return handlers().onBandEnd()
        val now = event.changes.firstOrNull()?.uptimeMillis ?: 0L
        val index = pressIndex
        val isDouble = index != null && index == lastClickIndex && now - lastClickTime < config.doubleTapTimeoutMillis
        if (isDouble) {
            lastClickIndex = null
            return handlers().onDoubleClick(index!!)
        }
        lastClickIndex = index
        lastClickTime = now
        handlers().onClick(index, pressMods)
    }

    /** Ctrl and the wheel zoom; the plain wheel scrolls as usual. */
    private fun onScroll(event: PointerEvent) {
        if (!event.keyboardModifiers.isCtrlPressed) return
        val change = event.changes.firstOrNull() ?: return
        val steps = -sign(change.scrollDelta.y).toInt()
        if (steps != 0) handlers().onZoom(steps)
        change.consume()
    }
}

/**
 * Right and middle clicks on a single control (place, tab, crumb); [onSecondary] gets the click's
 * position in the window, for the context menu.
 */
@Composable
fun Modifier.otherButtons(onSecondary: (IntOffset) -> Unit = {}, onMiddle: () -> Unit = {}): Modifier {
    val currentSecondary by rememberUpdatedState(onSecondary)
    val currentMiddle by rememberUpdatedState(onMiddle)
    val origin = remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin.value = it.positionInRoot() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull()?.takeIf { event.type == PointerEventType.Press } ?: continue
                if (event.buttons.isSecondaryPressed) {
                    change.consume()
                    val at = origin.value + change.position
                    currentSecondary(IntOffset(at.x.toInt(), at.y.toInt()))
                }
                if (event.buttons.isTertiaryPressed) {
                    change.consume()
                    currentMiddle()
                }
            }
        }
    }
}
