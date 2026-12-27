package online.qubiteapp.app.ink.screen

import android.graphics.Color as Argb
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented

/** Цвет: палитры, любой цвет, пипетка и недавние. */
@Composable
fun ColorPanel(settings: InkSettings, close: () -> Unit) {
    val c = LocalColors.current
    val now = settings.shade
    val palette = settings.palette
    FloatingPanel(Modifier.padding(8.dp).width(392.dp)) {
        Column(Modifier.heightIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QText("Цвет", QText.window, c.ink, Modifier.weight(1f))
                IconButton(DotIcons.Pipette, "Пипетка: взять цвет с листа", { settings.tool = Tool.Pick; close() })
                IconButton(DotIcons.Close, "Закрыть", close)
            }
            Segmented(settings.palettes.map { it.name to it.name }, palette.name, { name -> settings.palette = settings.palettes.first { it.name == name } }, Modifier.fillMaxWidth())
            if (palette.colors.isEmpty()) QText("Подберите цвет ниже и нажмите «В мою палитру».", QText.small, c.mute)
            else Swatches(palette.colors, now, settings.darkPaper) { settings.shade = it }
            Mixer(now) { settings.shade = it }
            val own = now in settings.ownColors
            if (now != 0) QButton(if (own) "Убрать из моей палитры" else "В мою палитру", {
                settings.ownColors = if (own) settings.ownColors - now else (settings.ownColors + now).takeLast(24)
                if (!own) settings.palette = settings.palettes.last()
            }, Modifier.fillMaxWidth(), if (own) ButtonKind.Quiet else ButtonKind.Plain)
            if (settings.recentColors.isNotEmpty()) {
                QText("Недавние", QText.small, c.mute)
                Swatches(settings.recentColors, now, settings.darkPaper) { settings.shade = it }
            }
        }
    }
}

/** Кружки по восемь в ряд. */
@Composable
private fun Swatches(colors: List<Int>, now: Int, dark: Boolean, pick: (Int) -> Unit) = Column {
    for (row in colors.chunked(8)) Row { for (one in row) Swatch(one, one == now, dark, 44) { pick(one) } }
}

private fun hsv(color: Int) = FloatArray(3).also { Argb.colorToHSV(color, it) }

/** Любой цвет: насыщенность и яркость квадратом, тон полосой, точное значение — кодом. */
@Composable
private fun Mixer(color: Int, send: (Int) -> Unit) {
    val c = LocalColors.current
    val shown = Brushes.visible(color, false)
    var mix by remember { mutableStateOf(hsv(shown)) }
    var code by remember { mutableStateOf("") }
    LaunchedEffect(shown) {
        // Тон серого цвета неизвестен: сохраняем тот, что был на полосе.
        if (Argb.HSVToColor(mix) != shown) mix = hsv(shown).also { if (it[1] == 0f) it[0] = mix[0] }
        code = String.format(Locale.ROOT, "%06X", shown and 0xFFFFFF)
    }
    val put by rememberUpdatedState { h: Float, s: Float, v: Float -> mix = floatArrayOf(h, s, v); send(Argb.HSVToColor(mix)) }
    val shape = RoundedCornerShape(10.dp)
    Canvas(
        Modifier.fillMaxWidth().height(132.dp).clip(shape).border(1.dp, c.line, shape).semantics { contentDescription = "Насыщенность и яркость" }
            .pointerInput(Unit) { detectTapGestures { put(mix[0], (it.x / size.width).coerceIn(0f, 1f), 1 - (it.y / size.height).coerceIn(0f, 1f)) } }
            .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); put(mix[0], (change.position.x / size.width).coerceIn(0f, 1f), 1 - (change.position.y / size.height).coerceIn(0f, 1f)) } },
    ) {
        drawRect(Color(Argb.HSVToColor(floatArrayOf(mix[0], 1f, 1f))))
        drawRect(Brush.horizontalGradient(listOf(Color.White, Color.Transparent)))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        val at = Offset(mix[1] * size.width, (1 - mix[2]) * size.height)
        drawCircle(Color.White, 10.dp.toPx(), at, style = Stroke(3.dp.toPx())); drawCircle(Color.Black, 11.5.dp.toPx(), at, style = Stroke(1.dp.toPx()))
    }
    Canvas(
        Modifier.fillMaxWidth().height(36.dp).semantics { contentDescription = "Тон" }
            .pointerInput(Unit) { detectTapGestures { put((it.x / size.width).coerceIn(0f, .999f) * 360, mix[1].coerceAtLeast(.05f), mix[2].coerceAtLeast(.05f)) } }
            .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); put((change.position.x / size.width).coerceIn(0f, .999f) * 360, mix[1].coerceAtLeast(.05f), mix[2].coerceAtLeast(.05f)) } },
    ) {
        val bar = 14.dp.toPx(); val y = (size.height - bar) / 2
        drawRoundRect(Brush.horizontalGradient(List(13) { Color(Argb.HSVToColor(floatArrayOf(it * 30f % 360, 1f, 1f))) }), Offset(0f, y), androidx.compose.ui.geometry.Size(size.width, bar), androidx.compose.ui.geometry.CornerRadius(bar / 2))
        val at = Offset((mix[0] / 360 * size.width).coerceIn(9.dp.toPx(), size.width - 9.dp.toPx()), size.height / 2)
        drawCircle(Color(Argb.HSVToColor(floatArrayOf(mix[0], 1f, 1f))), 11.dp.toPx(), at); drawCircle(Color.White, 11.dp.toPx(), at, style = Stroke(3.dp.toPx())); drawCircle(Color.Black, 12.5.dp.toPx(), at, style = Stroke(1.dp.toPx()))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(Color(shown)).border(1.dp, c.line2, CircleShape))
        Spacer(Modifier.width(12.dp))
        QText("#", QText.body, c.mute)
        Spacer(Modifier.width(4.dp))
        QField(code, { text ->
            code = text.uppercase(Locale.ROOT).filter { it in "0123456789ABCDEF" }.take(6)
            if (code.length == 6) send(code.toInt(16) or (0xFF shl 24))
        }, "Код цвета", Modifier.width(130.dp))
    }
}
