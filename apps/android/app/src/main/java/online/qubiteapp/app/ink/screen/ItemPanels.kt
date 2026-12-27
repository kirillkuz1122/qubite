package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Box as Area
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Pictures
import online.qubiteapp.app.ink.view.crop
import online.qubiteapp.app.ink.view.retable
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText

/** Окно почти во весь экран: заголовок, содержимое, кнопки. */
@Composable
private fun Wide(title: String, close: () -> Unit, actions: @Composable () -> Unit, content: @Composable () -> Unit) {
    val c = LocalColors.current
    Box(Modifier.fillMaxSize().background(c.veil).pointerInput(Unit) { detectTapGestures { close() } }.safeDrawingPadding().imePadding().padding(12.dp), contentAlignment = Alignment.Center) {
        FloatingPanel(Modifier.widthIn(max = 1_000.dp).fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { QText(title, QText.window, c.ink, Modifier.weight(1f)); actions(); IconButton(DotIcons.Close, "Закрыть", close) }
                Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            }
        }
    }
}

/** Обрезать картинку: тянут углы, стороны или всю рамку. Файл не меняется, поэтому обрезанное можно вернуть. */
@Composable
fun CropPanel(view: InkView, item: Picture, close: () -> Unit) {
    val c = LocalColors.current; val density = LocalDensity.current
    var crop by remember(item) { mutableStateOf(item.crop) }
    val picture by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.file) { value = withContext(Dispatchers.IO) { view.doc.file(item.file)?.let { Pictures.get(it, 1_600) }?.asImageBitmap() } }
    Wide("Обрезать", close, {
        QButton("Целиком", { crop = Picture.WHOLE }, kind = ButtonKind.Quiet)
        QButton("Готово", { if (crop != item.crop) view.crop(item, crop); close() }, kind = ButtonKind.Fill)
    }) {
        val image = picture ?: return@Wide
        BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            val k = with(density) { minOf(maxWidth.toPx() / image.width, maxHeight.toPx() / image.height) }
            val w = image.width * k; val h = image.height * k; val reach = with(density) { 36.dp.toPx() }
            // Что взяли: −1 — левый/верхний край, 1 — правый/нижний, 0 — не край. Обе нули — вся рамка.
            var grip by remember { mutableStateOf(0 to 0) }
            Canvas(
                Modifier.size(with(density) { w.toDp() }, with(density) { h.toDp() }).semantics { contentDescription = "Рамка обрезки" }.pointerInput(image) {
                    detectDragGestures(onDragStart = { at ->
                        fun side(v: Float, low: Float, high: Float) = if (abs(v - low) < reach && abs(v - low) <= abs(v - high)) -1 else if (abs(v - high) < reach) 1 else 0
                        grip = side(at.x, crop.left * w, crop.right * w) to side(at.y, crop.top * h, crop.bottom * h)
                    }) { change, by ->
                        change.consume()
                        val dx = by.x / w; val dy = by.y / h; val (gx, gy) = grip; val least = .05f
                        crop = if (gx == 0 && gy == 0) { val mx = dx.coerceIn(-crop.left, 1 - crop.right); val my = dy.coerceIn(-crop.top, 1 - crop.bottom); crop.moved(mx, my) }
                        else Area(
                            if (gx < 0) (crop.left + dx).coerceIn(0f, crop.right - least) else crop.left, if (gy < 0) (crop.top + dy).coerceIn(0f, crop.bottom - least) else crop.top,
                            if (gx > 0) (crop.right + dx).coerceIn(crop.left + least, 1f) else crop.right, if (gy > 0) (crop.bottom + dy).coerceIn(crop.top + least, 1f) else crop.bottom,
                        )
                    }
                },
            ) {
                drawImage(image, dstOffset = IntOffset.Zero, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
                val l = crop.left * size.width; val t = crop.top * size.height; val r = crop.right * size.width; val b = crop.bottom * size.height
                val shade = Color(0x99000000)
                drawRect(shade, Offset.Zero, Size(size.width, t)); drawRect(shade, Offset(0f, b), Size(size.width, size.height - b))
                drawRect(shade, Offset(0f, t), Size(l, b - t)); drawRect(shade, Offset(r, t), Size(size.width - r, b - t))
                drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(2.dp.toPx()))
                for (x in listOf(l, (l + r) / 2, r)) for (y in listOf(t, (t + b) / 2, b)) if (hypot(x - (l + r) / 2, y - (t + b) / 2) > 1f) { drawCircle(Color.White, 9.dp.toPx(), Offset(x, y)); drawCircle(c.orange, 6.dp.toPx(), Offset(x, y)) }
            }
        }
    }
}

/** Таблица: печатать в клетках, добавлять и убирать строки и столбцы. */
@Composable
fun TablePanel(view: InkView, item: Table, close: () -> Unit) {
    val c = LocalColors.current
    val rows = remember(item) { mutableStateListOf<List<String>>().apply { addAll(item.cells) } }
    var widths by remember(item) { mutableStateOf(item.widths) }
    var head by remember(item) { mutableStateOf(item.head) }
    Wide("Таблица", close, { QButton("Готово", { view.retable(item, rows.toList(), widths, head); close() }, kind = ButtonKind.Fill) }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            QSwitch("Первая строка — заголовок", null, head) { head = it }
            Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (column in widths.indices) Row(Modifier.width(CELL.dp), horizontalArrangement = Arrangement.Center) {
                        IconButton(DotIcons.Minus, "Уже: столбец ${column + 1}", { widths = widths.mapIndexed { i, w -> if (i == column) (w * .85f).coerceAtLeast(widths.sum() * .04f) else w } })
                        IconButton(DotIcons.Plus, "Шире: столбец ${column + 1}", { widths = widths.mapIndexed { i, w -> if (i == column) w * 1.18f else w } })
                        IconButton(DotIcons.Trash, "Убрать столбец ${column + 1}", { widths = widths.filterIndexed { i, _ -> i != column }; for (r in rows.indices) rows[r] = rows[r].filterIndexed { i, _ -> i != column } }, enabled = widths.size > 1)
                    }
                }
                rows.forEachIndexed { r, row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        row.forEachIndexed { column, cell -> QField(cell, { text -> rows[r] = rows[r].mapIndexed { i, old -> if (i == column) text else old } }, if (head && r == 0) "Заголовок" else "", Modifier.width(CELL.dp), singleLine = false) }
                        IconButton(DotIcons.Trash, "Убрать строку ${r + 1}", { rows.removeAt(r) }, enabled = rows.size > 1)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("Строка", { rows.add(List(widths.size) { "" }) }, enabled = rows.size < 60)
                QButton("Столбец", { widths = widths + widths.average().toFloat(); for (r in rows.indices) rows[r] = rows[r] + "" }, enabled = widths.size < 12)
            }
            QText("Пустые клетки можно заполнить пером прямо на листе. Цвет клетки — инструментом «Заливка».", QText.small, c.mute)
        }
    }
}

private const val CELL = 168
