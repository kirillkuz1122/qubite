package online.qubiteapp.app.ink.model

import kotlin.math.hypot

/** Попадания ластика и лассо. */
object InkGeometry {
    /** Касается ли отрезок ластика (a→b, радиус [r]) штриха. */
    fun hit(stroke: InkStroke, ax: Float, ay: Float, bx: Float, by: Float, r: Float): Boolean {
        val reach = r + stroke.size / 2
        val sweep = Box(minOf(ax, bx) - reach, minOf(ay, by) - reach, maxOf(ax, bx) + reach, maxOf(ay, by) + reach)
        if (!stroke.bounds.touches(sweep)) return false
        if (stroke.count == 1) return toSegment(stroke.x(0), stroke.y(0), ax, ay, bx, by) <= reach
        for (i in 1 until stroke.count)
            if (between(stroke.x(i - 1), stroke.y(i - 1), stroke.x(i), stroke.y(i), ax, ay, bx, by) <= reach) return true
        return false
    }

    /** Стереть точно под ластиком: штрих распадается на уцелевшие куски; null — не задет. */
    fun cut(stroke: InkStroke, ax: Float, ay: Float, bx: Float, by: Float, r: Float): List<InkStroke>? {
        if (!hit(stroke, ax, ay, bx, by, r)) return null
        val dense = densify(stroke, r / 2)
        val pieces = ArrayList<InkStroke>()
        var piece = ArrayList<Float>()
        fun close() {
            if (piece.size >= InkStroke.STRIDE * 2) pieces += InkStroke(stroke.pen, stroke.color, stroke.size, piece.toFloatArray(), stroke.shape)
            piece = ArrayList()
        }
        for (i in 0 until dense.size / InkStroke.STRIDE) {
            val at = i * InkStroke.STRIDE
            if (toSegment(dense[at], dense[at + 1], ax, ay, bx, by) <= r + stroke.size / 2) close()
            else for (k in 0 until InkStroke.STRIDE) piece.add(dense[at + k])
        }
        close()
        return pieces
    }

    /** Точки не реже [step]: у ровных фигур их всего две, а стереть надо середину. */
    private fun densify(stroke: InkStroke, step: Float): FloatArray {
        val out = ArrayList<Float>(stroke.points.size)
        for (i in 0 until stroke.count) {
            if (i > 0) {
                val gap = hypot(stroke.x(i) - stroke.x(i - 1), stroke.y(i) - stroke.y(i - 1))
                val extra = (gap / step.coerceAtLeast(.5f)).toInt().coerceAtMost(2_000)
                for (n in 1..extra) {
                    val part = n / (extra + 1f)
                    for (k in 0 until InkStroke.STRIDE) {
                        val a = stroke.points[(i - 1) * InkStroke.STRIDE + k]
                        out.add(a + (stroke.points[i * InkStroke.STRIDE + k] - a) * part)
                    }
                }
            }
            for (k in 0 until InkStroke.STRIDE) out.add(stroke.points[i * InkStroke.STRIDE + k])
        }
        return out.toFloatArray()
    }

    /** Штрихи, хотя бы наполовину попавшие внутрь петли [loop] (x, y, x, y…). */
    fun inside(strokes: List<InkStroke>, loop: FloatArray): List<InkStroke> {
        if (loop.size < 6) return emptyList()
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in loop.indices step 2) { l = minOf(l, loop[i]); r = maxOf(r, loop[i]); t = minOf(t, loop[i + 1]); b = maxOf(b, loop[i + 1]) }
        val area = Box(l, t, r, b)
        return strokes.filter { s ->
            if (!s.bounds.touches(area)) return@filter false
            val dense = if (s.count < 8) densify(s, 10f) else s.points
            val n = dense.size / InkStroke.STRIDE
            var hits = 0
            for (i in 0 until n) if (contains(loop, dense[i * InkStroke.STRIDE], dense[i * InkStroke.STRIDE + 1])) hits++
            hits * 2 >= n
        }
    }

    fun contains(loop: FloatArray, x: Float, y: Float): Boolean {
        var inside = false
        var j = loop.size - 2
        for (i in loop.indices step 2) {
            val yi = loop[i + 1]; val yj = loop[j + 1]
            if ((yi > y) != (yj > y) && x < (loop[j] - loop[i]) * (y - yi) / (yj - yi) + loop[i]) inside = !inside
            j = i
        }
        return inside
    }

    fun toSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val length = dx * dx + dy * dy
        val t = if (length == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / length).coerceIn(0f, 1f)
        return hypot(ax + t * dx - px, ay + t * dy - py)
    }

    private fun between(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float): Float {
        fun side(px: Float, py: Float, qx: Float, qy: Float, rx: Float, ry: Float) = (qx - px) * (ry - py) - (qy - py) * (rx - px)
        if ((side(ax, ay, bx, by, cx, cy) > 0) != (side(ax, ay, bx, by, dx, dy) > 0) &&
            (side(cx, cy, dx, dy, ax, ay) > 0) != (side(cx, cy, dx, dy, bx, by) > 0)) return 0f
        return minOf(minOf(toSegment(ax, ay, cx, cy, dx, dy), toSegment(bx, by, cx, cy, dx, dy)),
            minOf(toSegment(cx, cy, ax, ay, bx, by), toSegment(dx, dy, ax, ay, bx, by)))
    }
}
