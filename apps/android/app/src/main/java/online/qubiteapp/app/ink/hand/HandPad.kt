package online.qubiteapp.app.ink.hand

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.pow
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.crossesOut
import online.qubiteapp.app.ink.engine.isScribble
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.view.PagePainter

/** Место для письма: стилусом или пальцем, зачеркнул — стёрлось. Координаты штрихов — пиксели этого вида. */
@SuppressLint("ViewConstructor")
class HandPad(context: Context, private val ink: () -> Int, private val rule: () -> Int) : View(context) {
    var strokes: List<InkStroke> = emptyList()
        private set
    /** Штрихи поменялись: написал, зачеркнул, стёр. */
    var onChange: (List<InkStroke>) -> Unit = {}
    /** Перо коснулось: x и y в пикселях, как у [strokes]. */
    var onTouch: (Float, Float) -> Unit = { _, _ -> }

    private val density = resources.displayMetrics.density
    private val pen = PenStabilizer()
    private val painter = PagePainter()
    private var pointer = -1
    private var start = 0L
    private val way = Path()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND; strokeWidth = SIZE * density }
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density }

    init { contentDescription = "Место для письма от руки"; isFocusable = false }

    fun clear() { if (strokes.isEmpty()) return; strokes = emptyList(); onChange(strokes); invalidate() }
    fun undo() { if (strokes.isEmpty()) return; strokes = strokes.dropLast(1); onChange(strokes); invalidate() }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val stylus = e.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS
                // Ладонь легла раньше пера: пишет перо.
                if (pointer >= 0 && !stylus) return true
                requestUnbufferedDispatch(e); parent?.requestDisallowInterceptTouchEvent(true)
                onTouch(e.getX(i), e.getY(i))
                pointer = e.getPointerId(i); start = e.eventTime
                pen.reset(STEADY)
                add(e, i, -1)
            }
            MotionEvent.ACTION_MOVE -> {
                val p = e.findPointerIndex(pointer)
                if (p >= 0) { for (h in 0 until e.historySize) add(e, p, h); add(e, p, -1) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(i) == pointer) finish()
            MotionEvent.ACTION_CANCEL -> { pointer = -1; invalidate() }
        }
        return true
    }

    private fun add(e: MotionEvent, i: Int, h: Int) {
        val finger = e.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER
        val x = if (h < 0) e.getX(i) else e.getHistoricalX(i, h); val y = if (h < 0) e.getY(i) else e.getHistoricalY(i, h)
        val pressure = if (finger) .5f else (if (h < 0) e.getPressure(i) else e.getHistoricalPressure(i, h)).coerceIn(.02f, 1f).pow(.9f)
        pen.add(x / density, y / density, pressure, ((if (h < 0) e.eventTime else e.getHistoricalEventTime(h)) - start).toFloat())
        invalidate()
    }

    private fun finish() {
        pointer = -1
        pen.finish()
        val n = pen.count
        if (n == 0) return
        val points = FloatArray(n * 4) { if (it % 4 < 2) pen.line[it] * density else pen.line[it] }
        val mine = FloatArray(n * 2) { points[it / 2 * 4 + it % 2] }
        val struck = if (isScribble(mine, 24 * density)) strokes.filter { crossesOut(mine, it.outline(), 6 * density) } else emptyList()
        strokes = if (struck.isNotEmpty()) strokes - struck.toSet() else strokes + InkStroke(PenKind.Pen, InkStroke.INK_COLOR, SIZE * density, points)
        onChange(strokes)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        base.color = rule()
        // Две строки: места хватает и на длинную мысль.
        for (part in listOf(.46f, .92f)) canvas.drawLine(16 * density, height * part, width - 16 * density, height * part, base)
        val dark = ink() != DARK
        for (s in strokes) painter.draw(canvas, s, 1f, dark)
        if (pointer < 0 || pen.count == 0) return
        way.rewind()
        for (i in 0 until pen.count) { val x = pen.line[i * 4] * density; val y = pen.line[i * 4 + 1] * density; if (i == 0) way.moveTo(x, y) else way.lineTo(x, y) }
        if (pen.count == 1) way.rLineTo(.1f, 0f)
        line.color = ink(); canvas.drawPath(way, line)
    }

    companion object {
        /** Чернила на светлом: по нему видно, какая сейчас тема. */
        const val DARK = 0xFF1F1A17.toInt()
        private const val SIZE = 2.6f
        /** На письме сглаживаем чуть-чуть: важнее, чтобы буквы остались собой. */
        private val STEADY = Steady(strength = .3f)
    }
}
