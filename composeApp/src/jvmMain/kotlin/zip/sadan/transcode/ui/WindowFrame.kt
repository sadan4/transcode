package zip.sadan.transcode.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.jetbrains.JBR
import java.awt.Cursor
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window
import java.awt.event.MouseEvent

private val TitleBarHeight = 36.dp
private val ResizeEdge = 5.dp
private val ResizeCorner = 12.dp

/**
 * Client-side window decorations for an undecorated window: a title bar that drags the window,
 * maximizes on double-click and holds minimize/maximize/close buttons, plus edge handles that
 * resize the window while it is floating.
 */
@Composable
fun FrameWindowScope.WindowFrame(
    state: WindowState,
    title: String,
    onMinimize: () -> Unit,
    onCloseRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val floating = state.placement == WindowPlacement.Floating
    Box(
        modifier
            .fillMaxSize()
            .then(
                if (floating) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                } else {
                    Modifier
                },
            ).padding(if (floating) 1.dp else 0.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            TitleBar(state, title, onMinimize, onCloseRequest)
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
        }
        if (floating && window.isResizable) ResizeHandles(window)
    }
}

private fun WindowState.toggleMaximized() {
    placement =
        if (placement == WindowPlacement.Maximized) {
            WindowPlacement.Floating
        } else {
            WindowPlacement.Maximized
        }
}

@Composable
private fun FrameWindowScope.TitleBar(
    state: WindowState,
    title: String,
    onMinimize: () -> Unit,
    onCloseRequest: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().height(TitleBarHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .windowMoveArea(window, onDoubleClick = state::toggleMaximized),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    title,
                    Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            TitleButton(onClick = onMinimize) { MinimizeGlyph() }
            TitleButton(onClick = state::toggleMaximized) {
                if (state.placement == WindowPlacement.Maximized) {
                    RestoreGlyph()
                } else {
                    MaximizeGlyph()
                }
            }
            TitleButton(
                onClick = onCloseRequest,
                hoverColor = Color(0xFFC42B1C),
                hoverContent = Color.White,
            ) {
                CloseGlyph()
            }
        }
    }
}

@Composable
private fun TitleButton(
    onClick: () -> Unit,
    hoverColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
    hoverContent: Color = LocalContentColor.current,
    glyph: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .width(46.dp)
            .fillMaxHeight()
            .background(if (hovered) hoverColor else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides if (hovered) hoverContent else LocalContentColor.current,
        ) {
            glyph()
        }
    }
}

@Composable
private fun Glyph(draw: androidx.compose.ui.graphics.drawscope.DrawScope.(color: Color, stroke: Float) -> Unit) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(10.dp)) { draw(color, 1.dp.toPx()) }
}

@Composable
private fun MinimizeGlyph() =
    Glyph { color, stroke ->
        drawLine(color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), stroke)
    }

@Composable
private fun MaximizeGlyph() =
    Glyph { color, stroke ->
        drawRect(
            color,
            topLeft = Offset(stroke / 2, stroke / 2),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(stroke),
        )
    }

@Composable
private fun RestoreGlyph() =
    Glyph { color, stroke ->
        val inset = size.width * 0.25f
        val box = Size(size.width - inset - stroke, size.height - inset - stroke)
        drawRect(
            color,
            topLeft = Offset(stroke / 2, inset + stroke / 2),
            size = box,
            style = Stroke(stroke),
        )
        // back window: only the parts not hidden behind the front one
        drawLine(color, Offset(inset, inset), Offset(inset, stroke / 2), stroke)
        drawLine(color, Offset(inset, stroke / 2), Offset(size.width - stroke / 2, stroke / 2), stroke)
        drawLine(
            color,
            Offset(size.width - stroke / 2, stroke / 2),
            Offset(size.width - stroke / 2, size.height - inset),
            stroke,
        )
        drawLine(
            color,
            Offset(size.width - stroke / 2, size.height - inset),
            Offset(size.width - inset, size.height - inset),
            stroke,
        )
    }

@Composable
private fun CloseGlyph() =
    Glyph { color, stroke ->
        drawLine(color, Offset.Zero, Offset(size.width, size.height), stroke)
        drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), stroke)
    }

private fun pointerOnScreen(): Point? = MouseInfo.getPointerInfo()?.location

/**
 * Drags [window] once the pointer moves past touch slop, and calls [onDoubleClick] on a double
 * click. Clicks that don't move never start a drag, so double-click detection keeps working.
 */
private fun Modifier.windowMoveArea(
    window: Window,
    onDoubleClick: () -> Unit,
) = pointerInput(window) {
    var lastUpMillis = Long.MIN_VALUE / 2
    awaitEachGesture {
        val down = awaitFirstDown()
        if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        if (down.uptimeMillis - lastUpMillis <= viewConfiguration.doubleTapTimeoutMillis) {
            lastUpMillis = Long.MIN_VALUE / 2
            onDoubleClick()
            return@awaitEachGesture
        }
        val pointerAtDown = pointerOnScreen() ?: return@awaitEachGesture
        val windowAtDown = window.location
        while (true) {
            val change =
                awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                    ?: return@awaitEachGesture
            if (!change.pressed) {
                lastUpMillis = change.uptimeMillis
                return@awaitEachGesture
            }
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                break
            }
        }
        // Let the window manager move the window where JBR supports it (Linux, including
        // Wayland).
        if (JBR.isWindowMoveSupported()) {
            JBR.getWindowMove().startMovingTogetherWithMouse(window, MouseEvent.BUTTON1)
            return@awaitEachGesture
        }
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            change.consume()
            val p = pointerOnScreen() ?: continue
            window.setLocation(
                windowAtDown.x + p.x - pointerAtDown.x,
                windowAtDown.y + p.y - pointerAtDown.y,
            )
        }
    }
}

private enum class Edge(
    val left: Boolean = false,
    val top: Boolean = false,
    val right: Boolean = false,
    val bottom: Boolean = false,
    cursor: Int,
) {
    N(top = true, cursor = Cursor.N_RESIZE_CURSOR),
    S(bottom = true, cursor = Cursor.S_RESIZE_CURSOR),
    W(left = true, cursor = Cursor.W_RESIZE_CURSOR),
    E(right = true, cursor = Cursor.E_RESIZE_CURSOR),
    NW(left = true, top = true, cursor = Cursor.NW_RESIZE_CURSOR),
    NE(right = true, top = true, cursor = Cursor.NE_RESIZE_CURSOR),
    SW(left = true, bottom = true, cursor = Cursor.SW_RESIZE_CURSOR),
    SE(right = true, bottom = true, cursor = Cursor.SE_RESIZE_CURSOR),
    ;

    val icon = PointerIcon(Cursor.getPredefinedCursor(cursor))
}

@Composable
private fun BoxScope.ResizeHandles(window: Window) {
    fun Modifier.handle(
        edge: Edge,
        w: Dp?,
        h: Dp?,
    ) = this
        .then(if (w == null) Modifier.fillMaxWidth() else Modifier.width(w))
        .then(if (h == null) Modifier.fillMaxHeight() else Modifier.height(h))
        .pointerHoverIcon(edge.icon)
        .resizeOnDrag(window, edge)
    Box(Modifier.align(Alignment.TopCenter).handle(Edge.N, null, ResizeEdge))
    Box(Modifier.align(Alignment.BottomCenter).handle(Edge.S, null, ResizeEdge))
    Box(Modifier.align(Alignment.CenterStart).handle(Edge.W, ResizeEdge, null))
    Box(Modifier.align(Alignment.CenterEnd).handle(Edge.E, ResizeEdge, null))
    Box(Modifier.align(Alignment.TopStart).handle(Edge.NW, ResizeCorner, ResizeCorner))
    Box(Modifier.align(Alignment.TopEnd).handle(Edge.NE, ResizeCorner, ResizeCorner))
    Box(Modifier.align(Alignment.BottomStart).handle(Edge.SW, ResizeCorner, ResizeCorner))
    Box(Modifier.align(Alignment.BottomEnd).handle(Edge.SE, ResizeCorner, ResizeCorner))
}

private fun Modifier.resizeOnDrag(
    window: Window,
    edge: Edge,
) = pointerInput(window, edge) {
    awaitEachGesture {
        val down = awaitFirstDown()
        if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        down.consume()
        val start = pointerOnScreen() ?: return@awaitEachGesture
        val b = window.bounds
        val min = window.minimumSize
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            change.consume()
            val p = pointerOnScreen() ?: continue
            val dx = p.x - start.x
            val dy = p.y - start.y
            var x = b.x
            var y = b.y
            var w = b.width
            var h = b.height
            if (edge.right) w = maxOf(min.width, b.width + dx)
            if (edge.left) {
                w = maxOf(min.width, b.width - dx)
                x = b.x + b.width - w
            }
            if (edge.bottom) h = maxOf(min.height, b.height + dy)
            if (edge.top) {
                h = maxOf(min.height, b.height - dy)
                y = b.y + b.height - h
            }
            window.setBounds(x, y, w, h)
        }
    }
}
