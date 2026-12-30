package online.qubiteapp.app.ink.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.ln
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ui.BigSheet
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.Head
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.Unfold

/** Что делают кнопка пера и жесты пальцев. */
@Composable
fun PenPanel(settings: InkSettings, wide: Boolean, check: () -> Unit, close: () -> Unit) = Sheet("Кнопка пера и жесты", close, wide) {
    val c = LocalColors.current
    QSwitch("Круговое меню под пером", "8 иконок по кругу вместо плоской полосы", settings.radialMenu) { settings.radialMenu = it }
    if (settings.radialMenu) QSwitch("Закрывать колесо при отпускании", "Выбор только ведением пера без нажатий", settings.radialCloseOnLift) { settings.radialCloseOnLift = it }
    Choose("Задержать перо на месте", settings.penHold) { settings.penHold = it }
    Choose("Держать палец", settings.longPress, held = true) { settings.longPress = it }
    if (settings.longPress.tool != null && settings.longPress != Deed.Pick || settings.longPress == Deed.Last) QText("«${settings.longPress.title}» — пока держите: палец убрали, и в руке снова прежнее. Сначала прижмите палец, потом подносите перо: когда перо уже рядом, планшет пальцев не видит.", QText.small, c.mute, Modifier.padding(bottom = 8.dp))
    Choose("Коснуться двумя пальцами", settings.twoFingers) { settings.twoFingers = it }
    Choose("Коснуться тремя пальцами", settings.threeFingers) { settings.threeFingers = it }
    Choose("Коснуться четырьмя пальцами", settings.fourFingers) { settings.fourFingers = it }
    QText("Кнопка на стилусе. У некоторых планшетов её забирает сама система — тогда эти две строки не сработают.", QText.small, c.mute, Modifier.padding(top = 12.dp, bottom = 4.dp))
    Choose("Держать кнопку пера", settings.penButton, held = true) { settings.penButton = it }
    Choose("Щёлкнуть кнопкой над экраном", settings.penClick) { settings.penClick = it }
    Spacer(Modifier.height(12.dp))
    QButton("Проверить перо: нажим, наклон, задержка", check, Modifier.fillMaxWidth())
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choose(label: String, now: Deed, /** Действует, пока держат: только тогда линию есть кому вести. */ held: Boolean = false, pick: (Deed) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Unfold(label, now.title, open, { open = it }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (deed in Deed.entries) if (held || deed != Deed.Straight) Chip(deed.title, deed == now, Role.RadioButton) { pick(deed); open = false }
        }
    }
}

/** Замеры пера за последний штрих. */
private class Reading(val pressure: Float, val tilt: Int, val turn: Int, val above: Float?, val button: Boolean, val rate: Int, val lag: Int, val tool: String)

/** Проверка пера: рисуйте — видно, что планшет получает от стилуса на самом деле. */
@Composable
fun PenCheck(settings: InkSettings, close: () -> Unit) = BigSheet(close, wide = true) {
    val c = LocalColors.current
    var now by remember { mutableStateOf<Reading?>(null) }
    var usual by remember { mutableStateOf<Float?>(null) }
    var fitted by remember { mutableStateOf(false) }
    Head("Проверка пера", close)
    Column(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        QText("Проведите несколько линий: слабо, как обычно и сильно. Наклоните перо, нажмите кнопку, подержите его над экраном.", QText.small, c.mute)
        val r = now
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Fact("Нажим", r?.let { "${(it.pressure * 100).roundToInt()}%" }, Modifier.weight(1f))
            Fact("Наклон", r?.let { "${it.tilt}°" }, Modifier.weight(1f))
            Fact("Поворот", r?.let { "${it.turn}°" }, Modifier.weight(1f))
            Fact("Над экраном", r?.let { it.above?.let { v -> "%.1f".format(v) } ?: "касается" }, Modifier.weight(1f))
            Fact("Кнопка", r?.let { if (it.button) "нажата" else "нет" }, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Fact("Чем пишут", r?.tool, Modifier.weight(1f))
            Fact("Замеров в секунду", r?.let { if (it.rate > 0) "${it.rate}" else "…" }, Modifier.weight(1f))
            Fact("От замера до рисования", r?.let { "${it.lag} мс" }, Modifier.weight(1f))
        }
        AndroidView({ context -> PenField(context, c.ink.toArgb(), c.orange.toArgb(), { now = it }) { usual = it; fitted = false } }, Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp)).background(c.panel))
        usual?.let { middle ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                QText(if (fitted) "Готово: ваш обычный нажим даёт среднюю толщину." else "Ваш обычный нажим — ${(middle * 100).roundToInt()}%.", QText.small, c.mute, Modifier.weight(1f))
                // Отклик считается как нажим^(1,8 − 1,6·s): подбираем s, чтобы обычный нажим стал серединой.
                QButton("Подстроить под мою руку", { settings.sensitivity = ((1.8f - ln(.5f) / ln(middle.coerceIn(.05f, .95f))) / 1.6f).coerceIn(0f, 1f); fitted = true }, kind = ButtonKind.Fill, enabled = !fitted)
            }
        }
    }
}

@Composable
private fun Fact(label: String, value: String?, modifier: Modifier) {
    val c = LocalColors.current; val shape = RoundedCornerShape(12.dp)
    Column(modifier.clip(shape).background(c.panel).border(1.dp, c.line, shape).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        QText(label, QText.micro, c.mute, maxLines = 1); QText(value ?: "—", QText.window, c.ink, maxLines = 1)
    }
}

/** Поле для проверки: линия толщиной по нажиму, внизу — график нажима. */
@SuppressLint("ViewConstructor")
private class PenField(context: Context, ink: Int, accent: Int, private val tell: (Reading) -> Unit, private val usual: (Float) -> Unit) : View(context) {
    private class Dot(val x: Float, val y: Float, val pressure: Float, val start: Boolean)
    private val dots = ArrayList<Dot>()
    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private val graph = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; strokeWidth = 2 * dp; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private var samples = 0
    private var began = 0L
    /** Время последнего замера: сколько прошло до кадра — это задержка приложения. */
    private var last = 0L
    private var lag = 0f
    private val pressures = ArrayList<Float>()

    init { contentDescription = "Поле для проверки пера" }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { requestUnbufferedDispatch(e); if (dots.size > 6_000) dots.clear(); samples = 0; began = e.eventTime; add(e.x, e.y, e.pressure, true) }
            MotionEvent.ACTION_MOVE -> { for (h in 0 until e.historySize) add(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalPressure(h), false); add(e.x, e.y, e.pressure, false) }
            MotionEvent.ACTION_UP -> if (pressures.size > 80) usual(pressures.sorted()[pressures.size / 2])
        }
        report(e, null)
        invalidate()
        return true
    }
    override fun onHoverEvent(e: MotionEvent): Boolean { report(e, e.getAxisValue(MotionEvent.AXIS_DISTANCE)); return true }

    private fun add(x: Float, y: Float, pressure: Float, start: Boolean) { dots += Dot(x, y, pressure, start); samples++; pressures += pressure; if (pressures.size > 4_000) pressures.subList(0, 1_000).clear() }

    private fun report(e: MotionEvent, above: Float?) {
        last = e.eventTime
        val time = e.eventTime - began
        tell(Reading(e.pressure, Math.toDegrees(e.getAxisValue(MotionEvent.AXIS_TILT).toDouble()).roundToInt(), Math.toDegrees(e.orientation.toDouble()).roundToInt(), above,
            e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0, if (above == null && time > 150) (samples * 1000L / time).toInt() else 0, lag.roundToInt(),
            when (e.getToolType(0)) { MotionEvent.TOOL_TYPE_STYLUS -> e.device?.name?.takeIf { it.length < 24 } ?: "стилус"; MotionEvent.TOOL_TYPE_ERASER -> "ластик пера"; MotionEvent.TOOL_TYPE_MOUSE -> "мышь"; else -> if (e.isFromSource(InputDevice.SOURCE_STYLUS)) "стилус" else "палец" }))
    }

    override fun onDraw(canvas: Canvas) {
        for (i in dots.indices) {
            val b = dots[i]; val a = if (b.start || i == 0) b else dots[i - 1]
            line.strokeWidth = (1f + 11f * b.pressure) * dp
            canvas.drawLine(a.x, a.y, b.x + .1f, b.y, line)
        }
        // Последние замеры нажима — лентой внизу.
        val seen = pressures.takeLast((width / (2 * dp)).toInt()); val low = height - 10 * dp; val high = 64 * dp
        for (i in 1 until seen.size) canvas.drawLine((i - 1) * 2 * dp, low - seen[i - 1] * high, i * 2 * dp, low - seen[i] * high, graph)
        if (last > 0) { lag += ((android.os.SystemClock.uptimeMillis() - last).coerceIn(0, 100) - lag) * .15f; last = 0 }
    }
}
