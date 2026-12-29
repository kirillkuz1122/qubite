package online.qubiteapp.app.shell

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.sin
import kotlinx.coroutines.delay
import online.qubiteapp.app.ui.DotTitle
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.NarrowPitch
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText

/**
 * Пока страница не показала ни одной строки (D-1239): та же заставка, что лежит в самом сайте, поэтому одна незаметно сменяет другую.
 * Долго — говорит словами, совсем долго — предлагает повторить или порисовать: рисованию сеть не нужна.
 */
@Composable
fun Waiting(again: () -> Unit, draw: () -> Unit) {
    val c = LocalColors.current; var stage by remember { mutableIntStateOf(0) }; var tries by remember { mutableIntStateOf(0) }
    LaunchedEffect(tries) { stage = 0; delay(3_000); stage = 1; delay(9_000); stage = 2; delay(13_000); stage = 3 }
    Box(Modifier.fillMaxSize().background(c.bg).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            DotTitle("qubite", c.ink, NarrowPitch)
            Wave()
            QText(
                when (stage) { 0 -> ""; 1 -> "Загружаю…"; 2 -> "Сеть медленная, ещё немного…"; else -> "Всё ещё загружаю. Можно подождать, попробовать заново или пока порисовать." },
                QText.body.copy(textAlign = TextAlign.Center), c.mute, Modifier.widthIn(max = 320.dp).heightIn(min = 44.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (stage == 3) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { QButton("Повторить", { tries++; again() }); QButton("Рисование", draw) }
        }
    }
}

/** Три точки волной: ждём, а не зависли. */
@Composable
private fun Wave() {
    val c = LocalColors.current
    val time by rememberInfiniteTransition(label = "wait").animateFloat(0f, 1f, infiniteRepeatable(tween(1_200, easing = LinearEasing), RepeatMode.Restart), label = "wave")
    Canvas(Modifier.size(34.dp, 16.dp)) {
        for (i in 0..2) { val up = max(0f, sin((time - i * .125f) * 2 * Math.PI.toFloat())); drawCircle(c.orange, 3.dp.toPx(), Offset((3 + i * 14).dp.toPx(), (11 - 5 * up).dp.toPx()), 1f - .5f * up) }
    }
}
