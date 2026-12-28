package online.qubiteapp.app.ink.tour

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ui.LocalColors

/** Чьей рукой написаны слова в картинках: человека, если программа её уже знает, иначе — образцом. */
@Composable
fun tourHand(): State<Hand?> { val context: Context = LocalContext.current.applicationContext; return produceState<Hand?>(null) { value = withContext(Dispatchers.IO) { MyHand.sample(context) } } }

private class Ready(val draw: Stage.() -> Unit, val seconds: Float)

/**
 * Живая картинка на листе бумаги, по кругу. Пока [busy] — рука ведёт по настоящему листу, — замирает: кадры нужнее перу. Кому
 * движение в системе выключили, тому показан её конец.
 */
@Composable
fun Show(topic: Topic, hand: Hand?, modifier: Modifier = Modifier, busy: () -> Boolean = { false }) {
    val c = LocalColors.current; val context = LocalContext.current; val measurer = rememberTextMeasurer(TEXTS); val shape = RoundedCornerShape(12.dp); val waits by rememberUpdatedState(busy)
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val ready by produceState<Ready?>(null, topic, hand) { value = hand?.let { withContext(Dispatchers.Default) { Making(it).run { val draw = topic.scene.make(this); Ready(draw, seconds) } } } }
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(ready) {
        val now = ready ?: return@LaunchedEffect
        t = if (still) now.seconds * END else 0f; var last = 0L
        while (!still) {
            if (waits()) { last = 0L; delay(PAUSE_MS); continue }
            withFrameNanos { if (last != 0L) t = (t + ((it - last) / 1e9f).coerceAtMost(.1f)) % now.seconds; last = it }
        }
    }
    Canvas(modifier.aspectRatio(Stage.WIDE / Stage.HIGH).clip(shape).background(Color(if (c.dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER)).border(1.dp, c.line, shape).semantics { contentDescription = "Показывает: ${topic.title}" }) {
        val k = size.width / Stage.WIDE
        scale(k, k, Offset.Zero) {
            val grid = if (c.dark) Color(0x14FFFFFF) else Color(0x222E93D1)
            var x = CELL / 2; while (x < Stage.WIDE) { drawLine(grid, Offset(x, 0f), Offset(x, Stage.HIGH), .6f); x += CELL }
            var y = CELL / 2; while (y < Stage.HIGH) { drawLine(grid, Offset(0f, y), Offset(Stage.WIDE, y), .6f); y += CELL }
            ready?.draw?.invoke(Stage(this, t, c, measurer))
        }
    }
}

private const val CELL = 16f
/** Сколько надписей помнит мерка: меньше — их пришлось бы мерить каждый кадр. */
private const val TEXTS = 48
/** Мгновение, на котором у сценки уже всё видно. */
private const val END = .82f
private const val PAUSE_MS = 120L
