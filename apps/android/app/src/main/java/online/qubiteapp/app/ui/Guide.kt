package online.qubiteapp.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** Подпись кнопки, на которую сейчас показывает обучение; null — ни на какую. */
val LocalGuide = compositionLocalOf<String?> { null }

/** Обучение показывает на кнопку [label]: кольцо вокруг неё дышит, а из-за края ряда она выезжает сама. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.pointed(label: String): Modifier {
    if (LocalGuide.current != label) return this
    val c = LocalColors.current; val near = remember { BringIntoViewRequester() }
    val glow by rememberInfiniteTransition(label = "guide").animateFloat(.35f, 1f, infiniteRepeatable(tween(BEAT_MS), RepeatMode.Reverse), label = "glow")
    LaunchedEffect(label) { withFrameNanos { }; near.bringIntoView() }
    return bringIntoViewRequester(near).drawWithContent {
        val wide = 2.5.dp.toPx(); val round = CornerRadius(10.dp.toPx())
        drawRoundRect(c.orange, alpha = .16f * glow, cornerRadius = round)
        drawContent()
        drawRoundRect(c.orange, Offset(wide / 2, wide / 2), Size(size.width - wide, size.height - wide), round, Stroke(wide), glow)
    }
}
private const val BEAT_MS = 650
