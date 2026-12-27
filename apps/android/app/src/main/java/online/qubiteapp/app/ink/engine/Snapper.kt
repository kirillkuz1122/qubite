package online.qubiteapp.app.ink.engine

import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.round
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Framed
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Tape

/**
 * К чему прилипают фигуры: вершины, середины сторон и центры других фигур, края картинок и текста, узлы клетки, середина листа.
 * Почерк не в счёт: к нему прилипать незачем. Строится один раз на жест.
 *
 * [grid] — шаг клетки (0 — к клетке не прилипать), [sheet] — лист, если у него есть края.
 */
class Snapper(content: Content, skip: Set<UUID>, private val grid: Float, sheet: Box?) {
    /** Куда встала точка. [lineX], [lineY] — по каким линиям выровнялась, [exact] — попала точно в чужую вершину или узел. */
    class Point(val x: Float, val y: Float, val lineX: Float?, val lineY: Float?, val exact: Boolean)
    /** На сколько подвинуть рамку и по каким линиям она выровнялась. */
    class Shift(val dx: Float, val dy: Float, val lineX: Float?, val lineY: Float?)

    private val marks = ArrayList<FloatArray>()
    private val xs = ArrayList<Float>()
    private val ys = ArrayList<Float>()

    init {
        if (sheet != null) { xs += sheet.cx; ys += sheet.cy; if (content.style.margin > 0) xs += content.style.margin }
        for (item in content.items) {
            if (item.id in skip || marks.size > MOST) continue
            when {
                item is InkStroke && item.shape -> {
                    val box = item.bounds.grown(-item.size)
                    if (item.count <= 12) for (i in 0 until item.count) {
                        mark(item.x(i), item.y(i))
                        if (i > 0) mark((item.x(i) + item.x(i - 1)) / 2, (item.y(i) + item.y(i - 1)) / 2)
                    } else { mark(box.cx, box.top); mark(box.right, box.cy); mark(box.cx, box.bottom); mark(box.left, box.cy) }
                    if (item.count > 2) mark(box.cx, box.cy)
                    lines(box)
                }
                item is Framed && item !is Tape -> { val b = item.bounds; mark(b.left, b.top); mark(b.right, b.top); mark(b.right, b.bottom); mark(b.left, b.bottom); mark(b.cx, b.cy); lines(b) }
            }
        }
    }
    private fun mark(x: Float, y: Float) { marks += floatArrayOf(x, y) }
    private fun lines(b: Box) { xs += b.left; xs += b.cx; xs += b.right; ys += b.top; ys += b.cy; ys += b.bottom }

    /** [reach] — с какого расстояния притягивает, единицы листа. */
    fun point(x: Float, y: Float, reach: Float): Point {
        val near = marks.minByOrNull { hypot(it[0] - x, it[1] - y) }?.takeIf { hypot(it[0] - x, it[1] - y) <= reach }
        if (near != null) return Point(near[0], near[1], null, null, true)
        if (grid > 0) {
            val gx = round(x / grid) * grid; val gy = round(y / grid) * grid
            if (hypot(gx - x, gy - y) <= minOf(reach, grid * .45f)) return Point(gx, gy, null, null, true)
        }
        val lx = near(xs, x, reach * .6f); val ly = near(ys, y, reach * .6f)
        return Point(lx ?: x, ly ?: y, lx, ly, false)
    }

    /** Рамка прилипает краем или серединой; к клетке — левым верхним углом. */
    fun box(b: Box, reach: Float): Shift {
        fun best(lines: List<Float>, own: FloatArray, step: Float): Pair<Float, Float?> {
            var by = Float.MAX_VALUE; var line: Float? = null
            for (edge in own) for (one in lines) if (abs(one - edge) < abs(by)) { by = one - edge; line = one }
            if (abs(by) <= reach) return by to line
            if (step > 0) { val d = round(own[0] / step) * step - own[0]; if (abs(d) <= minOf(reach, step * .45f)) return d to null }
            return 0f to null
        }
        val (dx, lx) = best(xs, floatArrayOf(b.left, b.cx, b.right), grid); val (dy, ly) = best(ys, floatArrayOf(b.top, b.cy, b.bottom), grid)
        return Shift(dx, dy, lx, ly)
    }

    private fun near(lines: List<Float>, value: Float, reach: Float) = lines.minByOrNull { abs(it - value) }?.takeIf { abs(it - value) <= reach }

    private companion object { const val MOST = 4_000 }
}
