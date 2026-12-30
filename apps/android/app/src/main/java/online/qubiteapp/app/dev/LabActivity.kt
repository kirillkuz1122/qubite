package online.qubiteapp.app.dev

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.shell.VersionRow
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.DotTitle
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.NarrowPitch
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.SystemBars

/** «Для разработки»: что планшет отдаёт на самом деле и как человек делает жесты — по записям правится их распознавание. */
class LabActivity : ComponentActivity() {
    private var trial by mutableStateOf<Trial?>(null)
    private var live by mutableStateOf(false)
    private val app get() = application as QubiteApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { QubiteTheme { Screen() } }
    }

    @Composable
    private fun Screen() {
        val c = LocalColors.current; val settings = remember { InkSettings.of(this) }; val saved by GestureLog.saved.collectAsState()
        SystemBars(c.dark)
        Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
            val now = trial
            if (live) TouchScreen { log -> live = false; GestureLog.keep(app, log) } else if (now != null) Show(now) else Column(Modifier.widthIn(max = 680.dp).fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { DotTitle("ДЛЯ РАЗРАБОТКИ", c.ink, NarrowPitch) }
                    IconButton(DotIcons.Back, "Назад", { finish() })
                }
                Spacer(Modifier.height(16.dp))
                SheetRow(DotIcons.Eye, "Живой экран касаний", "Что планшет видит на самом деле: перо, пальцы, нажим, отмены", { live = true })
                Spacer(Modifier.height(16.dp))
                QText("Покажите жесты так, как делаете их сами: по записям программа научится понимать именно вас. Записываются только касания, без рисунков, и уходят на ваш сервер Qubite.", QText.body, c.mute)
                Spacer(Modifier.height(16.dp))
                for (one in Trial.entries) {
                    val had = remember(saved) { GestureLog.count(this@LabActivity, one.key) }
                    SheetRow(when (one) { Trial.Copy -> DotIcons.Copy; Trial.Paste -> DotIcons.Paste; Trial.Four -> DotIcons.EyeOff; Trial.Zoom -> DotIcons.Loupe; Trial.Other -> DotIcons.Paper }, one.title, if (had == 0) "Показать ${one.goal} раз" else "Записано: $had. Чем больше, тем точнее", { trial = one })
                }
                Spacer(Modifier.height(8.dp))
                QSwitch("Записывать щипки, пока рисую", "Где программа не поняла — станет видно почему", settings.tapes) { settings.tapes = it }
                Spacer(Modifier.height(8.dp))
                VersionRow(app)
            }
        }
    }

    /** Весь экран — под пальцы; сверху просьба и счёт. */
    @Composable
    private fun Show(trial: Trial) {
        val c = LocalColors.current; val shots = remember(trial) { mutableStateListOf<Shot>() }
        val hint = HINTS[(shots.size * HINTS.size / trial.goal).coerceAtMost(HINTS.lastIndex)]; val current = remember(trial) { arrayOf(hint) }; current[0] = hint
        fun done() { GestureLog.save(app, shots.toList()); this.trial = null }
        BackHandler { done() }
        Box(Modifier.fillMaxSize()) {
            AndroidView({ context ->
                GesturePad(context, c.orange.toArgb(), c.line2.toArgb()) { gesture ->
                    // Случайное касание одним пальцем — не щипок.
                    if (trial != Trial.Other && gesture.most < 2) return@GesturePad
                    val pull = gesture.judge()
                    val said = if (gesture.stolen != null || trial == Trial.Four && gesture.frames.last().what == 'c') "stolen" else if (abs(pull) >= 1) (if (pull > 0) "paste" else "copy")
                        else if (trial == Trial.Four) (if (gesture.most != 4) "fingers" else gesture.slip?.name?.lowercase() ?: Trial.Four.key) else "none"
                    shots += Shot(trial.key, current[0], said, gesture)
                    if (shots.size >= trial.goal) done()
                }
            }, Modifier.fillMaxSize())
            Column(Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(8.dp).widthIn(max = 620.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FloatingPanel {
                    Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QText("${shots.size} из ${trial.goal}", QText.ui, c.ink)
                        QButton("Убрать последний", { shots.removeAt(shots.lastIndex) }, kind = ButtonKind.Quiet, enabled = shots.isNotEmpty())
                        QButton("Готово", ::done, kind = ButtonKind.Fill)
                    }
                }
                val center = QText.body.copy(textAlign = TextAlign.Center)
                QText(trial.ask, center, c.ink); QText(hint, center, c.orangeInk)
                shots.lastOrNull()?.let { last ->
                    val right = when (trial) { Trial.Copy, Trial.Paste, Trial.Four -> last.said == trial.key; else -> last.said != "copy" && last.said != "paste" }
                    val why = if (trial != Trial.Four) {
                        if (last.gesture.most == 4 && last.gesture.slip == null) "это касание четырьмя пальцами. Для скрытия панелей выберите «Четыре пальца»" else null
                    } else if (last.said == "fingers") "планшет отдал пальцев: ${last.gesture.most}" else last.gesture.slip?.says
                    QText(if (last.said == "stolen") "Этот жест забрал планшет: выключите в его настройках жест тремя пальцами" else if (right) "Сейчас программа поняла верно" else "Сейчас программа не поняла" + (why?.let { ": $it" } ?: " — такие записи и нужны"), QText.small.copy(textAlign = TextAlign.Center), if (right) c.mute else c.orangeInk)
                }
            }
        }
    }

    companion object {
        fun open(context: Context) = context.startActivity(Intent(context, LabActivity::class.java))
        /** Жест бывает разный: просим по очереди. */
        private val HINTS = listOf("как обычно", "держа перо в руке", "быстро", "медленно", "ближе к краю экрана")
    }
}

/** Поле под пальцы: где они сейчас и каким был последний жест. */
@SuppressLint("ViewConstructor")
private class GesturePad(context: Context, private val accent: Int, private val quiet: Int, private val whole: (Gesture) -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private val recorder = Recorder(dp)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 4 * dp }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    /** След каждого пальца: x, y, x, y… */
    private val trails = HashMap<Int, ArrayList<Float>>()
    private val down = HashSet<Int>()

    init { contentDescription = "Поле для жестов" }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val id = e.getPointerId(e.actionIndex)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { requestUnbufferedDispatch(e); trails.clear(); down.clear(); down += id }
            MotionEvent.ACTION_POINTER_DOWN -> { trails.remove(id); down += id }
        }
        for (i in 0 until e.pointerCount) trails.getOrPut(e.getPointerId(i)) { ArrayList() }.apply { add(e.getX(i)); add(e.getY(i)) }
        when (e.actionMasked) { MotionEvent.ACTION_POINTER_UP -> down -= id; MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> down.clear() }
        recorder.touch(e)?.let { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); whole(it) }
        invalidate()
        return true
    }
    override fun onHoverEvent(event: MotionEvent): Boolean { if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) recorder.hover(event); return true }

    override fun onDraw(canvas: Canvas) {
        for ((id, way) in trails) {
            val on = id in down; line.color = if (on) accent else quiet; dot.color = line.color
            for (i in 2 until way.size - 1 step 2) canvas.drawLine(way[i - 2], way[i - 1], way[i], way[i + 1], line)
            canvas.drawCircle(way[way.size - 2], way[way.size - 1], (if (on) 22 else 6) * dp, dot)
        }
    }
}
