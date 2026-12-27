package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented

private fun percent(value: Float) = "${(value * 100).roundToInt()}%"

/** Стабилизация пера: готовые варианты, все ползунки и сразу видно, что стало с последней линией. */
@Composable
fun SteadyPanel(settings: InkSettings, last: InkStroke?, again: (() -> Unit)?, close: () -> Unit) {
    val c = LocalColors.current
    val now = settings.steady
    FloatingPanel(Modifier.padding(8.dp).widthIn(max = 420.dp)) {
        Column(Modifier.heightIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QText("Стабилизация", QText.window, c.ink, Modifier.weight(1f))
                IconButton(DotIcons.Close, "Закрыть", close)
            }
            Preview(last, now, settings.darkPaper)
            Spacer(Modifier.height(12.dp))
            Segmented(listOf(false to "Ровняет следом", true to "Верёвка"), now.rope, { settings.steady = now.copy(rope = it) }, Modifier.fillMaxWidth())
            QText(
                if (now.rope) "Линию тянет за пером на верёвке: для спокойных длинных кривых."
                else "Линия идёт вплотную за пером и выравнивается сразу следом.",
                QText.small, c.mute, Modifier.padding(top = 6.dp, bottom = 10.dp),
            )
            if (!now.rope) {
                val on = Steady.PRESETS.firstOrNull { (_, one) -> same(one, now) }?.first
                Segmented(Steady.PRESETS.map { it.first to it.first }, on ?: "", { name -> settings.steady = Steady.PRESETS.first { it.first == name }.second }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
            }
            QSlider(if (now.rope) "Длина верёвки" else "Сила", now.strength, { settings.steady = settings.steady.copy(strength = it) }, percent(now.strength))
            if (!now.rope) {
                QSlider("Медленная линия", now.slow, { settings.steady = settings.steady.copy(slow = it) }, percent(now.slow))
                QSlider("Быстрая линия", now.fast, { settings.steady = settings.steady.copy(fast = it) }, percent(now.fast))
                QText("На медленной линии видна дрожь руки, на быстрой важнее форма букв. Здесь — сколько силы достаётся каждой.", QText.small, c.mute, Modifier.padding(bottom = 8.dp))
            }
            QSlider("Острые углы", now.corners, { settings.steady = settings.steady.copy(corners = it) }, if (now.corners <= .02f) "скруглять" else percent(now.corners))
            QSlider("Ровный нажим", now.pressure, { settings.steady = settings.steady.copy(pressure = it) }, percent(now.pressure))
            QSlider("Тонкие концы", now.taper, { settings.steady = settings.steady.copy(taper = it) }, percent(now.taper))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (again != null) QButton("Сгладить выделенное", again, kind = ButtonKind.Fill)
                QButton("Как было сначала", { settings.steady = Steady.CALM }, kind = ButtonKind.Quiet)
            }
            if (again == null) QText("Уже написанное тоже можно сгладить: обведите его лассо и откройте это окно.", QText.small, c.dim, Modifier.padding(top = 8.dp))
        }
    }
}

private fun same(a: Steady, b: Steady) = a.rope == b.rope && listOf(a.strength - b.strength, a.slow - b.slow, a.fast - b.fast, a.corners - b.corners, a.pressure - b.pressure, a.taper - b.taper).all { abs(it) < .02f }

/** Последняя написанная линия: серым — как шла рука, цветом — что получится. Пока не писали — пример с дрожью. */
@Composable
private fun Preview(last: InkStroke?, steady: Steady, dark: Boolean) {
    val c = LocalColors.current
    val hand = remember(last) { sample(last) }
    val pen = remember(hand, steady) { PenStabilizer.again(hand.first, hand.second, steady) }
    val shape = RoundedCornerShape(10.dp)
    Canvas(Modifier.fillMaxWidth().height(110.dp).clip(shape).background(Color(if (dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER)).border(1.dp, c.line, shape)) {
        val raw = hand.first
        if (raw.size < 4) return@Canvas
        val xs = raw.indices step 2; val ys = 1 until raw.size step 2
        val left = xs.minOf { raw[it] }; val right = xs.maxOf { raw[it] }; val top = ys.minOf { raw[it] }; val bottom = ys.maxOf { raw[it] }
        val pad = 14.dp.toPx()
        val k = minOf((size.width - 2 * pad) / (right - left).coerceAtLeast(1f), (size.height - 2 * pad) / (bottom - top).coerceAtLeast(1f), 3 * density)
        val ox = (size.width - (right - left) * k) / 2 - left * k; val oy = (size.height - (bottom - top) * k) / 2 - top * k
        val was = Path(); for (i in xs) if (i == 0) was.moveTo(raw[0] * k + ox, raw[1] * k + oy) else was.lineTo(raw[i] * k + ox, raw[i + 1] * k + oy)
        drawPath(was, c.mute.copy(alpha = .55f), style = Stroke(1.dp.toPx(), join = StrokeJoin.Round))
        val ink = Color(Brushes.visible(0, dark))
        for (i in 1 until pen.count) {
            val at = i * PenStabilizer.STRIDE; val from = at - PenStabilizer.STRIDE
            drawLine(ink, Offset(pen.line[from] * k + ox, pen.line[from + 1] * k + oy), Offset(pen.line[at] * k + ox, pen.line[at + 1] * k + oy),
                (1f + 2.4f * pen.line[at + 2]).dp.toPx(), StrokeCap.Round)
        }
    }
}

/** Линия руки в dp и её точки (для нажима и времени). */
private fun sample(last: InkStroke?): Pair<FloatArray, FloatArray> {
    val raw = last?.raw
    if (last != null && raw != null && raw.size >= 16) return FloatArray(raw.size) { raw[it] * last.zoom } to last.points
    val n = 260
    val xy = FloatArray(n * 2); val points = FloatArray(n * 4)
    for (i in 0 until n) {
        val x = i * 1.15f
        xy[i * 2] = x + sin(i * 1.7f) * .5f
        xy[i * 2 + 1] = 26f * sin(x / 38f) + sin(i * .9f) * 1.1f + sin(i * .23f) * 1.6f
        points[i * 4 + 2] = .5f + .25f * sin(i * .05f); points[i * 4 + 3] = i * 7f
    }
    return xy to points
}
