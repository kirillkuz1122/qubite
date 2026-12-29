package online.qubiteapp.app.dev

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QText

/**
 * Живой экран касаний: перо и пальцы видны такими, какими их отдаёт планшет, рядом журнал и выводы. [done] получает журнал: по нему
 * правят жесты.
 */
@Composable
fun TouchScreen(done: (TouchLog) -> Unit) {
    val c = LocalColors.current; val log = remember { TouchLog() }; var turn by remember { mutableIntStateOf(0) }
    BackHandler { done(log) }
    Box(Modifier.fillMaxSize()) {
        AndroidView({ context -> TouchPad(context, log, c.orange.toArgb(), c.sky.toArgb(), c.line2.toArgb()) { turn++ } }, Modifier.fillMaxSize())
        Column(Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(8.dp).widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FloatingPanel {
                turn // панель читает журнал заново на каждое событие
                Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        QText("Живой экран касаний", QText.window, c.ink, Modifier.weight(1f)); IconButton(DotIcons.Close, "Закрыть", { done(log) }, tint = c.dim)
                    }
                    Fact("Прижмите палец, потом поднесите перо", log.taken?.let { if (it < 0) "видны оба" else "перо отобрало палец" + if (it > 0) " через $it мс" else "" })
                    Fact("Держите перо над экраном и коснитесь пальцем", if (log.together) "палец доходит" else null, "пусто в журнале — не доходит")
                    Fact("Коснитесь всеми пальцами сразу", if (log.stolen > 0) "система забрала касание: ${log.stolen}" else if (log.most > 1) "дошло пальцев: ${log.most}" else null)
                }
            }
        }
        Column(Modifier.align(Alignment.BottomStart).safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            turn
            for (line in log.lines.takeLast(SHOWN)) QText("${log.clock(line)}  ${line.text}", QText.small, if (line.loud) c.orangeInk else c.mute)
        }
    }
}

@Composable
private fun Fact(ask: String, answer: String?, empty: String = "ещё не пробовали") {
    val c = LocalColors.current
    Row(Modifier.fillMaxWidth().padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        QText(ask, QText.small, c.mute, Modifier.weight(1f)); QText(answer ?: empty, QText.small, if (answer == null) c.dim else c.orangeInk)
    }
}

private const val SHOWN = 14

/** Поле: круг на каждое касание, у пера — нажим и тень, пока оно висит. */
@SuppressLint("ViewConstructor")
private class TouchPad(context: Context, private val log: TouchLog, private val finger: Int, private val pen: Int, private val quiet: Int, private val changed: () -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private class Spot(val x: Float, val y: Float, val who: TouchLog.Who, val press: Float)
    private val spots = LinkedHashMap<Int, Spot>()
    private var above: Pair<Float, Float>? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    init { contentDescription = "Поле для касаний" }

    private fun touch(e: MotionEvent, i: Int) = TouchLog.Touch(key(e, i), when (e.getToolType(i)) { MotionEvent.TOOL_TYPE_STYLUS -> TouchLog.Who.Pen; MotionEvent.TOOL_TYPE_ERASER -> TouchLog.Who.Rubber; MotionEvent.TOOL_TYPE_MOUSE -> TouchLog.Who.Mouse; else -> TouchLog.Who.Finger }, e.getPressure(i), e.getTouchMajor(i) / dp)
    /** Перо и палец — разные устройства, и номера у них могут совпасть. */
    private fun key(e: MotionEvent, i: Int) = e.getPointerId(i) + if (e.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER) 0 else 100

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex; val one = touch(e, i)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> { requestUnbufferedDispatch(e); if (one.who != TouchLog.Who.Finger) above = null; log.down(e.eventTime, one) }
            MotionEvent.ACTION_MOVE -> for (k in 0 until e.pointerCount) log.move(e.eventTime, touch(e, k))
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> log.up(e.eventTime, one)
            MotionEvent.ACTION_CANCEL -> log.cancel(e.eventTime)
        }
        for (k in 0 until e.pointerCount) spots[key(e, k)] = Spot(e.getX(k), e.getY(k), touch(e, k).who, e.getPressure(k))
        when (e.actionMasked) { MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> spots.remove(one.id); MotionEvent.ACTION_CANCEL -> spots.clear() }
        changed(); invalidate()
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return true
        val leaves = event.actionMasked == MotionEvent.ACTION_HOVER_EXIT
        above = if (leaves) null else event.x to event.y; log.hover(event.eventTime, leaves); changed(); invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        above?.let { (x, y) -> line.color = pen; canvas.drawCircle(x, y, 14 * dp, line); fill.color = pen; canvas.drawCircle(x, y, 2 * dp, fill) }
        for (one in spots.values) {
            val color = if (one.who == TouchLog.Who.Finger) finger else pen
            line.color = quiet; canvas.drawCircle(one.x, one.y, 34 * dp, line); fill.color = color
            canvas.drawCircle(one.x, one.y, if (one.who == TouchLog.Who.Finger) 24 * dp else (4 + 26 * one.press.coerceIn(0f, 1f)) * dp, fill)
        }
    }
}
