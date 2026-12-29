package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.engine.lines
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.pointed

/**
 * Окошко под панелью инструментов: заголовок и содержимое с прокруткой. Крестика нет: коснулся листа — оно закрылось само, а
 * линия уже пишется ([online.qubiteapp.app.ink.view.InkView.onHand]). [back] — шаг назад внутри окошка.
 */
@Composable
fun Pane(title: String, back: (() -> Unit)? = null, wide: Int = 392, extra: @Composable RowScope.() -> Unit = {}, content: @Composable () -> Unit) {
    val c = LocalColors.current
    FloatingPanel(Modifier.padding(8.dp).width(wide.dp)) {
        Column(Modifier.heightIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                if (back != null) IconButton(DotIcons.Back, "Назад", back, Modifier.offset(x = (-12).dp))
                QText(title, QText.window, c.ink, Modifier.weight(1f))
                extra()
            }
            content()
        }
    }
}

/** Плитка выбора с рисунком и подписью. */
@Composable
private fun Tile(title: String, on: Boolean, modifier: Modifier, pick: () -> Unit, draw: @Composable () -> Unit) {
    val c = LocalColors.current; val shape = RoundedCornerShape(10.dp)
    Column(
        modifier.pointed(title).clip(shape).background(if (on) c.panel2 else Color.Transparent).border(1.dp, if (on) c.orange else c.line, shape)
            .clickable(role = Role.RadioButton, onClick = pick).semantics { contentDescription = title; selected = on }.padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { draw(); QText(title, QText.micro, if (on) c.ink else c.mute, maxLines = 1) }
}

@Composable
fun ShapesPanel(settings: InkSettings) = Pane("Фигуры") {
    val c = LocalColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in ShapeKind.entries.chunked(4)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in row) Tile(SHORT[kind] ?: kind.title, settings.shape == kind, Modifier.weight(1f), { settings.shape = kind; settings.tool = Tool.Shape }) { Sample(kind, if (settings.shape == kind) c.orange else c.ink) }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    QText("Тяните от угла до угла. Пока у фигуры видны точки, её можно поправить; коснитесь в стороне — она встанет на лист. Линии встают сразу.", QText.small, c.mute, Modifier.padding(top = 12.dp, bottom = 8.dp))
    QSwitch("Прилипать к фигурам", "К углам, серединам и краям соседних", settings.snaps) { settings.snaps = it }
    QSwitch("Прилипать к клетке", null, settings.snapsToGrid) { settings.snapsToGrid = it }
}

/** Длинные названия на плитке не помещаются. */
internal val SHORT = mapOf(ShapeKind.Triangle to "Треуг.", ShapeKind.Corner to "Угол 90°", ShapeKind.Rect to "Прямоуг.", ShapeKind.Slanted to "Параллел.", ShapeKind.Pentagon to "5 углов", ShapeKind.Hexagon to "6 углов", ShapeKind.Curve to "Кривая")

@Composable
internal fun Sample(kind: ShapeKind, color: Color) = Canvas(Modifier.size(44.dp, 32.dp)) {
    val w = size.width; val h = size.height; val pad = 3.dp.toPx()
    val at = when {
        kind == ShapeKind.Curve -> floatArrayOf(pad, h * .8f, w * .3f, h * .15f, w * .62f, h * .8f, w - pad, h * .2f)
        kind.straight -> floatArrayOf(pad, h - pad, w - pad, pad)
        kind == ShapeKind.Oval || kind == ShapeKind.Star || kind == ShapeKind.Pentagon || kind == ShapeKind.Hexagon -> floatArrayOf(w / 2 - h / 2 + pad, pad, w / 2 + h / 2 - pad, h - pad)
        kind == ShapeKind.Corner -> floatArrayOf(pad, h - pad, w - pad, pad)
        else -> floatArrayOf(pad, pad, w - pad, h - pad)
    }
    // Наконечники и пунктир рассчитаны на единицы листа: рисуем в них и увеличиваем.
    val k = density / 1.6f
    for (line in kind.lines(FloatArray(at.size) { at[it] / k }, 1f)) {
        val path = Path().apply { moveTo(line[0] * k, line[1] * k); for (i in 2 until line.size step 2) lineTo(line[i] * k, line[i + 1] * k) }
        drawPath(path, color, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Всё, что кладут на лист, чтобы рисовать точнее, и редкие инструменты. */
@Composable
fun KitPanel(settings: InkSettings, view: InkView, loupe: () -> Unit, pen: () -> Unit, close: () -> Unit) = Pane("Инструменты") {
    val c = LocalColors.current
    if (!settings.fullBar) {
        SheetRow(DotIcons.Lasso, "Лассо", "Обвести и двигать. Без него — обведите пером и замрите", { settings.tool = Tool.Lasso; close() })
        SheetRow(DotIcons.Text, "Текст", "Печатать прямо на листе", { settings.tool = Tool.Text; close() })
        SheetRow(DotIcons.Fill, "Заливка", "Или перетащите цвет из ряда внутрь контура", { settings.tool = Tool.Fill; close() })
    }
    QText("Чертить по краю", QText.small, c.mute, Modifier.padding(top = if (settings.fullBar) 0.dp else 12.dp, bottom = 8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (kind in RuleKind.entries) Tile(when (kind) { RuleKind.Ruler -> "Линейка"; RuleKind.Even -> "45°"; RuleKind.Sharp -> "30° и 60°"; RuleKind.Protractor -> "Трансп." }, view.rule?.kind == kind, Modifier.weight(1f), {
            val again = view.rule?.kind == kind
            view.lay(if (again) null else kind); if (!again) close()
        }) { RuleSketch(kind, if (view.rule?.kind == kind) c.orange else c.ink) }
    }
    QText("Двигайте одним пальцем, поворачивайте двумя, коснитесь — выровняется. Перо у края идёт ровно; из центра транспортира — под целым углом.", QText.small, c.mute, Modifier.padding(top = 8.dp, bottom = 12.dp))
    QText("Симметрия", QText.small, c.mute, Modifier.padding(bottom = 8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in Symmetry.entries.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in row) Tile(kind.title, settings.symmetry == kind, Modifier.weight(1f), { view.mirror(kind) }) {}
        }
    }
    Spacer(Modifier.height(12.dp))
    SheetRow(DotIcons.Tape, "Лента", "Закрыть ответ полоской; коснулись — открылась", { settings.tool = Tool.Tape; close() })
    if (settings.tool == Tool.Tape) QSlider("Ширина ленты", (settings.tapeSize - 14f) / 106f, { settings.tapeSize = 14f + it * 106f }, "${(settings.tapeSize / 4.76f).roundToInt()} мм")
    SheetRow(DotIcons.Laser, "Лазерная указка", "Светится и гаснет, на листе не остаётся", { settings.tool = Tool.Laser; close() })
    SheetRow(DotIcons.Loupe, "Окно для мелкого письма", "Пишете крупно внизу — на листе мелко", { loupe(); close() })
    SheetRow(DotIcons.Pen, "Кнопка пера и жесты", "Что делают кнопка, два и три пальца, задержка", { pen(); close() })
}

@Composable
internal fun RuleSketch(kind: RuleKind, color: Color) = Canvas(Modifier.size(44.dp, 32.dp)) {
    val w = size.width; val h = size.height; val line = Stroke(1.8.dp.toPx(), join = StrokeJoin.Round)
    val path = Path()
    when (kind) {
        RuleKind.Ruler -> { path.moveTo(0f, h * .3f); path.lineTo(w, h * .3f); path.lineTo(w, h * .75f); path.lineTo(0f, h * .75f); path.close(); for (i in 1..6) { path.moveTo(w * i / 7, h * .3f); path.lineTo(w * i / 7, h * if (i % 2 == 0) .55f else .45f) } }
        RuleKind.Even -> { path.moveTo(w * .2f, 0f); path.lineTo(w * .2f, h); path.lineTo(w * .2f + h, h); path.close() }
        RuleKind.Sharp -> { path.moveTo(w * .06f, h * .3f); path.lineTo(w * .06f, h * .95f); path.lineTo(w * .95f, h * .95f); path.close() }
        RuleKind.Protractor -> { path.arcTo(androidx.compose.ui.geometry.Rect(w / 2 - h * .85f, h * .1f, w / 2 + h * .85f, h * 1.8f), 180f, 180f, true); path.close() }
    }
    drawPath(path, color, style = line)
}
