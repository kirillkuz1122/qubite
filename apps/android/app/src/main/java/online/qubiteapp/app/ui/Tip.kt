package online.qubiteapp.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import kotlin.math.max
import kotlinx.coroutines.delay

/**
 * Подпись кнопки-значка: перо повисело над ней или палец на ней задержали — под кнопкой написано, что она делает. Класть внутрь
 * кнопки. [touch] — её касания, [held] — задержали, [release] — подпись прочитали.
 */
@Composable
fun Tip(label: String, touch: InteractionSource, held: Boolean, release: () -> Unit) {
    val hovered by touch.collectIsHoveredAsState(); val pressed by touch.collectIsPressedAsState()
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(hovered, pressed, held) {
        when {
            held -> { shown = true; if (!pressed) { delay(READ_MS); shown = false; release() } }
            hovered && !pressed -> { delay(HOVER_MS); shown = true }
            else -> shown = false
        }
    }
    if (shown) Bubble(label)
}

/** Подпись под тем, внутри чего она лежит. */
@Composable
fun Bubble(text: String) {
    val c = LocalColors.current; val gap = with(LocalDensity.current) { 8.dp.roundToPx() }; val shape = RoundedCornerShape(8.dp)
    val seen = remember { Animatable(0f) }
    LaunchedEffect(Unit) { seen.animateTo(1f, Motion.sheet) }
    Popup(remember(gap) { Under(gap) }) {
        QText(text, QText.small, c.ink, Modifier.graphicsLayer { alpha = seen.value.coerceIn(0f, 1f) }.widthIn(max = 260.dp).clip(shape).background(c.panel2).border(1.dp, c.line2, shape).padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

/** Под кнопкой, а не помещается — над ней; за край экрана не выходит. */
private class Under(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(gap, max(gap, windowSize.width - popupContentSize.width - gap))
        val low = anchorBounds.bottom + gap
        return IntOffset(x, if (low + popupContentSize.height > windowSize.height) anchorBounds.top - gap - popupContentSize.height else low)
    }
}

private const val HOVER_MS = 600L
private const val READ_MS = 1_600L
