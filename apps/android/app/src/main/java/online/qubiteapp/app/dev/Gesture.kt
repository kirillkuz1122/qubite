package online.qubiteapp.app.dev

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.engine.Landing
import online.qubiteapp.app.ink.engine.Stolen
import online.qubiteapp.app.ink.engine.Taps
import online.qubiteapp.app.ink.engine.Trio
import org.json.JSONArray

/** Палец в одном кадре: место и ширина пятна — в dp. [tool] — как в MotionEvent: 1 — палец, 2 — перо. */
class Finger(val id: Int, val x: Float, val y: Float, val spot: Float, val press: Float, val tool: Int)

/** Кадр жеста. [what]: d — палец лёг, m — движение, u — оторвался, c — касание забрала система, h — рядом висит перо. [who] — какой палец. */
class Frame(val time: Int, val what: Char, val who: Int, val fingers: List<Finger>)

/**
 * Один жест целиком, от первого пальца до последнего, как его прислал экран; время — мс от начала. По таким записям правится
 * распознавание щипков: на них видно, как человек делает их на самом деле, а не как мы это представляем.
 */
class Gesture(val frames: List<Frame>) {
    /** Больше всего касаний сразу. */
    val most get() = frames.maxOfOrNull { it.fingers.size } ?: 0

    /** Щипок, который забрал планшет: до листа дошли два пальца и отмена. */
    val stolen: Stolen.Place? get() {
        val end = frames.lastOrNull { it.what == 'c' } ?: return null
        return Stolen.place(frames.filter { it.what == 'd' }.mapNotNull { f -> f.fingers.firstOrNull { it.id == f.who }?.let { Landing(f.time.toLong(), it.x, it.y) } }, end.time.toLong())
    }

    /** Кадр — `[время, вид, палец, id, x, y, пятно, нажим, чем, …]`: по шесть чисел на касание. */
    fun toJson() = JSONArray(frames.map { f ->
        JSONArray().put(f.time).put(f.what.toString()).put(f.who).apply { for (one in f.fingers) { put(one.id); put(tenth(one.x)); put(tenth(one.y)); put(tenth(one.spot)); put((one.press * 100).roundToInt()); put(one.tool) } }
    })
    private fun tenth(v: Float) = (v * 10).roundToInt() / 10.0

    /** Почему лист не счёл бы это касанием несколькими пальцами; null — счёл бы. */
    val slip: Taps.Slip? get() {
        val first = frames.firstOrNull { it.what == 'd' } ?: return null; val from = first.fingers.first { it.id == first.who }
        val shift = frames.maxOf { f -> f.fingers.firstOrNull { it.id == from.id }?.let { hypot(it.x - from.x, it.y - from.y) } ?: 0f }
        return Taps.slip(most, (frames.last().time - first.time).toLong(), shift, judge())
    }

    /** Что решил бы лист, случись этот жест на нём: с единицы — вставить, с минус единицы — скопировать, меньше — не понял. */
    fun judge(): Float {
        val trio = Trio(LEAST); var pen = Int.MIN_VALUE / 2; var result = 0f; var ignored = false
        fun look(all: List<Finger>) {
            val cx = all.map { it.x }.average().toFloat(); val cy = all.map { it.y }.average().toFloat()
            trio.move(all.size, cx, cy, all.map { hypot(it.x - cx, it.y - cy) }.average().toFloat())
        }
        fun end() { if (abs(trio.pull) > abs(result)) result = trio.pull; trio.start(careful = false) }
        for (f in frames) {
            val near = f.time - pen < NEAR_MS
            when (f.what) {
                'h' -> pen = f.time
                'd' -> {
                    if (f.fingers.any { it.id == f.who && it.tool != 1 }) { pen = f.time; trio.start(careful = true); ignored = true; continue }
                    if (f.fingers.size >= 3 && abs(result) < 1 && (trio.on || !ignored && !near || f.time < TOGETHER_MS && f.fingers.none { it.spot > PALM })) {
                        if (!trio.on) trio.start(careful = near)
                        ignored = false; look(f.fingers)
                    } else if (near) ignored = true
                }
                'm' -> if (trio.on) { if (near) trio.careful = true; look(f.fingers) }
                'u' -> if (trio.on) { val left = f.fingers.filter { it.id != f.who }; if (trio.holds(left.size)) look(left) else end() }
                'c' -> if (trio.on && !trio.careful) end()
            }
        }
        return result
    }

    companion object {
        // Те же числа, что у листа (InkView).
        private const val LEAST = 26f
        private const val PALM = 130f
        private const val TOGETHER_MS = 600
        private const val NEAR_MS = 250
    }
}

/** Собирает [Gesture] из касаний. */
class Recorder(private val density: Float) {
    private val frames = ArrayList<Frame>()
    private var began = 0L
    private var hovered = 0L
    private var told = 0L

    /** Перо висит над экраном. */
    fun hover(e: MotionEvent) {
        hovered = e.eventTime
        if (frames.isNotEmpty() && e.eventTime - told > HOVER_MS) { told = e.eventTime; frames += Frame((e.eventTime - began).toInt(), 'h', -1, emptyList()) }
    }

    /** Ответ — готовый жест, когда оторвался последний палец. */
    fun touch(e: MotionEvent): Gesture? {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            frames.clear(); began = e.eventTime
            if (began - hovered < RECENT_MS) frames += Frame((hovered - began).toInt(), 'h', -1, emptyList())
        }
        if (began == 0L || frames.size > MOST) return null
        val who = e.getPointerId(e.actionIndex)
        fun fingers(h: Int) = List(e.pointerCount) { i ->
            if (h < 0) Finger(e.getPointerId(i), e.getX(i) / density, e.getY(i) / density, e.getTouchMajor(i) / density, e.getPressure(i), e.getToolType(i))
            else Finger(e.getPointerId(i), e.getHistoricalX(i, h) / density, e.getHistoricalY(i, h) / density, e.getHistoricalTouchMajor(i, h) / density, e.getHistoricalPressure(i, h), e.getToolType(i))
        }
        fun add(time: Long, what: Char, h: Int = -1) { frames += Frame((time - began).toInt(), what, who, fingers(h)) }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> add(e.eventTime, 'd')
            MotionEvent.ACTION_MOVE -> { for (h in 0 until e.historySize) add(e.getHistoricalEventTime(h), 'm', h); add(e.eventTime, 'm') }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> add(e.eventTime, 'u')
            MotionEvent.ACTION_CANCEL -> add(e.eventTime, 'c')
        }
        if (e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL) return null
        return Gesture(frames.toList()).also { frames.clear() }
    }

    private companion object {
        const val HOVER_MS = 50L
        const val RECENT_MS = 2_000L
        /** Рука просто лежит на экране минутами: дальше писать незачем. */
        const val MOST = 6_000
    }
}
