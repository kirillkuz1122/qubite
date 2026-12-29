package online.qubiteapp.app.ink.model

import kotlin.math.hypot

/** Попадания ластика, лассо и касания. */
object InkGeometry {
    /** Касается ли отрезок ластика (a→b, радиус [r]) предмета. */
    fun hit(item: InkItem, ax: Float, ay: Float, bx: Float, by: Float, r: Float): Boolean = when (item) {
        is InkStroke -> hit(item, ax, ay, bx, by, r)
        is Area -> sweeps(item.rings, item.bounds, ax, ay, bx, by, r)
        is Framed -> sweeps(listOf(item.frame.corners), item.bounds, ax, ay, bx, by, r)
        is Foreign -> false
    }

    /** Прошёл ли ластик по области внутри контуров [rings] или задел её край. Дырка — не область. */
    private fun sweeps(rings: List<FloatArray>, bounds: Box, ax: Float, ay: Float, bx: Float, by: Float, r: Float): Boolean {
        if (!bounds.touches(Box(minOf(ax, bx) - r, minOf(ay, by) - r, maxOf(ax, bx) + r, maxOf(ay, by) + r))) return false
        if (within(rings, ax, ay) || within(rings, bx, by)) return true
        return rings.any { ring -> sides(ring).any { i -> val next = (i + 2) % ring.size; between(ring[i], ring[i + 1], ring[next], ring[next + 1], ax, ay, bx, by) <= r } }
    }
    private fun sides(ring: FloatArray) = 0..ring.size - 2 step 2

    /** Касается ли отрезок ластика (a→b, радиус [r]) штриха. */
    fun hit(stroke: InkStroke, ax: Float, ay: Float, bx: Float, by: Float, r: Float): Boolean {
        // Толщина линии уже в её рамке.
        if (!stroke.bounds.touches(Box(minOf(ax, bx) - r, minOf(ay, by) - r, maxOf(ax, bx) + r, maxOf(ay, by) + r))) return false
        if (stroke.count == 1) return toSegment(stroke.x(0), stroke.y(0), ax, ay, bx, by) <= r + stroke.half(0)
        for (i in 1 until stroke.count)
            if (between(stroke.x(i - 1), stroke.y(i - 1), stroke.x(i), stroke.y(i), ax, ay, bx, by) <= r + maxOf(stroke.half(i - 1), stroke.half(i))) return true
        return false
    }

    /** Закрашивают ли два предмета общее место; у текста, картинок и таблиц — по рамке. */
    fun meets(a: InkItem, b: InkItem): Boolean = when {
        !a.bounds.touches(b.bounds) -> false
        a is InkStroke -> (0 until a.count).any { i -> val n = maxOf(0, i - 1); hit(b, a.x(n), a.y(n), a.x(i), a.y(i), a.half(i)) }
        b is InkStroke -> meets(b, a)
        a is Area && b is Area -> a.rings.any { ring -> sides(ring).any { i -> val next = (i + 2) % ring.size; hit(b, ring[i], ring[i + 1], ring[next], ring[next + 1], 0f) } } || b.rings.any { within(a.rings, it[0], it[1]) }
        else -> true
    }
    /** Есть ли среди [items] два предмета с общим местом, про которые спрашивает [asks]. */
    fun anyMeet(items: List<InkItem>, asks: (InkItem, InkItem) -> Boolean): Boolean {
        val row = items.sortedBy { it.bounds.left }
        for (i in row.indices) for (j in i + 1..row.lastIndex) {
            if (row[j].bounds.left > row[i].bounds.right) break
            if (asks(row[i], row[j]) && meets(row[i], row[j])) return true
        }
        return false
    }

    /** Стереть точно под ластиком: штрих распадается на уцелевшие куски; null — не задет. */
    fun cut(stroke: InkStroke, ax: Float, ay: Float, bx: Float, by: Float, r: Float): List<InkStroke>? {
        if (!hit(stroke, ax, ay, bx, by, r)) return null
        val dense = densify(stroke, r / 2)
        val pieces = ArrayList<InkStroke>()
        var piece = ArrayList<Float>()
        fun close() {
            if (piece.size >= InkStroke.STRIDE * 2) pieces += stroke.drawn(piece.toFloatArray(), raw = null)
            piece = ArrayList()
        }
        for (i in 0 until dense.size / InkStroke.STRIDE) {
            val at = i * InkStroke.STRIDE
            if (toSegment(dense[at], dense[at + 1], ax, ay, bx, by) <= r + stroke.half(dense[at + 2], dense[at + 3])) close()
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

    /** Предметы, хотя бы наполовину попавшие внутрь петли [loop] (x, y, x, y…). */
    fun <T : InkItem> inside(items: List<T>, loop: FloatArray): List<T> {
        val area = Box.of(loop).takeIf { loop.size >= 6 } ?: return emptyList()
        return items.filter { item ->
            if (!item.bounds.touches(area)) return@filter false
            when (item) {
                is InkStroke -> (if (item.count < 8) densify(item, 10f) else item.points).let { most(it, InkStroke.STRIDE, loop) }
                is Area -> walked(outer(item.rings)).let { it.isNotEmpty() && most(it, 2, loop) }
                is Framed -> contains(loop, item.frame.cx, item.frame.cy)
                else -> false
            }
        }
    }
    /** Внешние контуры заливки: дырка лежит внутри одного из них, а сколько в ней точек — не важно. */
    private fun outer(rings: List<FloatArray>) = if (rings.size < 2) rings else rings.filter { one -> one.size >= 6 && rings.count { it !== one && it.size >= 6 && contains(it, one[0], one[1]) } % 2 == 0 }
    /** Точки вдоль контуров через равные промежутки: у прямой стороны своих точек две, у дуги — сотня. */
    private fun walked(rings: List<FloatArray>): FloatArray {
        fun length(ring: FloatArray, i: Int) = hypot(ring[(i + 2) % ring.size] - ring[i], ring[(i + 3) % ring.size] - ring[i + 1])
        val step = (rings.sumOf { ring -> sides(ring).sumOf { length(ring, it).toDouble() } }.toFloat() / 240).coerceAtLeast(.5f); val out = ArrayList<Float>()
        for (ring in rings) {
            var at = 0f
            for (i in sides(ring)) {
                val long = length(ring, i)
                while (at < long) { out += ring[i] + (ring[(i + 2) % ring.size] - ring[i]) * at / long; out += ring[i + 1] + (ring[(i + 3) % ring.size] - ring[i + 1]) * at / long; at += step }
                at -= long
            }
        }
        return out.toFloatArray()
    }
    private fun most(points: FloatArray, step: Int, loop: FloatArray): Boolean {
        var hits = 0
        for (i in points.indices step step) if (contains(loop, points[i], points[i + 1])) hits++
        return hits * 2 * step >= points.size
    }

    /** Внутри контуров с дырками. */
    fun within(rings: List<FloatArray>, x: Float, y: Float) = rings.count { it.size >= 6 && contains(it, x, y) } % 2 == 1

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
