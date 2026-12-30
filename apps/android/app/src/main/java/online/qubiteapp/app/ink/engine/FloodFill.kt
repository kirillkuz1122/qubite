package online.qubiteapp.app.ink.engine

import kotlin.math.hypot

/**
 * Заливка области: от точки во все стороны до линий. Работает с маской: где линия, там стена.
 *
 * Щели до [gap] точек считаются закрытыми: стены на время утолщаются, область заливается, а потом возвращается вплотную
 * к настоящим линиям и чуть заходит под них, чтобы не было светлой каймы.
 */
class FloodFill(private val width: Int, private val height: Int, private val wall: BooleanArray) {
    enum class Miss { OnLine, Open }
    class Result(val rings: List<FloatArray>?, val miss: Miss?)

    /** [open] — край маски не стена: дотекло до него — область не замкнута. Контуры — в точках маски. */
    fun fill(startX: Int, startY: Int, gap: Int, open: Boolean): Result {
        val start = nearest(startX, startY, wall, 6)
        if (start < 0) return Result(null, Miss.OnLine)
        var seed = start; var tight = wall
        if (gap > 0) {
            // Утолщённые стены могли закрыть маленькую фигуру целиком, и ближайшее свободное место — уже снаружи: оно не наше.
            val own = BooleanArray(width * height).also { flood(start, wall, it) }; val walls = spread(wall, gap)
            val near = nearest(startX, startY, walls, gap + 6)
            if (near >= 0 && own[near]) { seed = near; tight = walls }
        }
        val region = BooleanArray(width * height)
        if (!flood(seed, tight, region) && open) return Result(null, Miss.Open)
        val back = if (tight === wall) region else grow(region, wall, gap).also { nooks(it, tight, open) }
        // Заход под линию ограничен самой стеной: на тонком контуре издалека заливка не вылезает наружу.
        val under = spread(back, UNDER)
        return Result(trace(BooleanArray(back.size) { back[it] || (under[it] && wall[it]) }), null)
    }

    /**
     * Дозалить острые углы и узкие тупики: туда утолщённые стены не пустили, а отступ назад до самого кончика не достаёт. Это всё, что
     * осталось пустым вплотную к заливке [back] и нигде не расширяется. За настоящей щелью место есть — там уже чужая область.
     */
    private fun nooks(back: BooleanArray, tight: BooleanArray, open: Boolean) {
        val shut = BooleanArray(back.size) { wall[it] || back[it] }; val outer = BooleanArray(back.size)
        for (at in shut.indices) if (!shut[at] && !outer[at] && (!tight[at] || open && (at % width == 0 || at % width == width - 1 || at < width || at >= width * (height - 1)))) flood(at, shut, outer)
        for (at in shut.indices) if (outer[at]) shut[at] = true
        val found = BooleanArray(back.size)
        for (at in shut.indices) if (!shut[at] && !found[at] && (at % width > 0 && back[at - 1] || at % width < width - 1 && back[at + 1] || at >= width && back[at - width] || at + width < back.size && back[at + width])) flood(at, shut, found)
        for (at in found.indices) if (found[at]) back[at] = true
    }

    private fun nearest(x: Int, y: Int, walls: BooleanArray, reach: Int): Int {
        var best = -1; var far = Float.MAX_VALUE
        for (dy in -reach..reach) for (dx in -reach..reach) {
            val px = x + dx; val py = y + dy
            if (px !in 0 until width || py !in 0 until height || walls[py * width + px]) continue
            val d = hypot(dx.toFloat(), dy.toFloat())
            if (d < far) { far = d; best = py * width + px }
        }
        return best
    }

    /** Построчная заливка; false — дотекла до края. */
    private fun flood(seed: Int, walls: BooleanArray, region: BooleanArray): Boolean {
        var inside = true
        val stack = ArrayDeque<Int>(); stack.addLast(seed)
        while (stack.isNotEmpty()) {
            val at = stack.removeAt(stack.lastIndex)
            if (region[at] || walls[at]) continue
            val y = at / width; var left = at % width
            while (left > 0 && !walls[y * width + left - 1] && !region[y * width + left - 1]) left--
            var right = at % width
            while (right < width - 1 && !walls[y * width + right + 1] && !region[y * width + right + 1]) right++
            if (left == 0 || right == width - 1 || y == 0 || y == height - 1) inside = false
            for (x in left..right) region[y * width + x] = true
            for (next in intArrayOf(y - 1, y + 1)) if (next in 0 until height) {
                var was = false
                for (x in left..right) { val free = (next * width + x).let { !walls[it] && !region[it] }; if (free && !was) stack.addLast(next * width + x); was = free }
            }
        }
        return inside
    }

    /** Расширить [from] до стен не больше чем на [by] шагов по 4 направлениям: тонкие и диагональные линии не перешагивает. */
    private fun grow(from: BooleanArray, wall: BooleanArray, by: Int): BooleanArray {
        val out = from.copyOf()
        val dist = IntArray(from.size) { if (from[it]) 0 else -1 }
        val queue = IntArray(from.size)
        var head = 0; var tail = 0
        for (at in from.indices) {
            if (!from[at]) continue
            val x = at % width; val y = at / width
            val edge = (x > 0 && !from[at - 1] && !wall[at - 1]) ||
                (x < width - 1 && !from[at + 1] && !wall[at + 1]) ||
                (y > 0 && !from[at - width] && !wall[at - width]) ||
                (y < height - 1 && !from[at + width] && !wall[at + width])
            if (edge) queue[tail++] = at
        }
        while (head < tail) {
            val at = queue[head++]
            val d = dist[at]
            if (d >= by) continue
            val x = at % width; val y = at / width
            if (x > 0) { val n = at - 1; if (dist[n] < 0 && !wall[n]) { dist[n] = d + 1; out[n] = true; queue[tail++] = n } }
            if (x < width - 1) { val n = at + 1; if (dist[n] < 0 && !wall[n]) { dist[n] = d + 1; out[n] = true; queue[tail++] = n } }
            if (y > 0) { val n = at - width; if (dist[n] < 0 && !wall[n]) { dist[n] = d + 1; out[n] = true; queue[tail++] = n } }
            if (y < height - 1) { val n = at + width; if (dist[n] < 0 && !wall[n]) { dist[n] = d + 1; out[n] = true; queue[tail++] = n } }
        }
        return out
    }

    /** Утолстить на [by] точек: сначала по строкам, потом по столбцам. */
    private fun spread(from: BooleanArray, by: Int): BooleanArray {
        val rows = BooleanArray(from.size)
        for (y in 0 until height) { var last = -by - 1
            for (x in 0 until width) { if (from[y * width + x]) last = x; if (x - last <= by) rows[y * width + x] = true }
            last = width + by + 1
            for (x in width - 1 downTo 0) { if (from[y * width + x]) last = x; if (last - x <= by) rows[y * width + x] = true }
        }
        val all = rows.copyOf()
        for (x in 0 until width) { var last = -by - 1
            for (y in 0 until height) { if (rows[y * width + x]) last = y; if (y - last <= by) all[y * width + x] = true }
            last = height + by + 1
            for (y in height - 1 downTo 0) { if (rows[y * width + x]) last = y; if (last - y <= by) all[y * width + x] = true }
        }
        return all
    }

    /** Контуры области: обход границ между закрашенным и пустым. Внешние и дырки вместе, рисовать по чётности. */
    private fun trace(region: BooleanArray): List<FloatArray> {
        fun at(x: Int, y: Int) = x in 0 until width && y in 0 until height && region[y * width + x]
        // Горизонтальные границы: над клеткой пусто — идём вправо. Каждую проходим один раз.
        val seen = BooleanArray((width + 1) * (height + 1))
        val rings = ArrayList<FloatArray>()
        for (y in 0 until height) for (x in 0 until width) {
            if (!at(x, y) || at(x, y - 1) || seen[y * (width + 1) + x]) continue
            val ring = ArrayList<Float>()
            var cx = x; var cy = y; var dx = 1; var dy = 0
            do {
                if (dx == 1) seen[cy * (width + 1) + cx] = true
                ring.add(cx.toFloat()); ring.add(cy.toFloat())
                cx += dx; cy += dy
                // Область — справа от хода. Клетки впереди: слева и справа от направления.
                val ahead = when { dx == 1 -> at(cx, cy - 1) to at(cx, cy); dx == -1 -> at(cx - 1, cy) to at(cx - 1, cy - 1); dy == 1 -> at(cx, cy) to at(cx - 1, cy); else -> at(cx - 1, cy - 1) to at(cx, cy - 1) }
                if (ahead.first) { val t = dx; dx = dy; dy = -t } else if (!ahead.second) { val t = dx; dx = -dy; dy = t }
            } while (cx != x || cy != y || dx != 1)
            if (ring.size >= 16) rings += round(simplifyInk((ring + ring[0] + ring[1]).toFloatArray(), .9f))
        }
        return rings
    }

    /** Чуть срезать уголки: ступеньки точек становятся плавной линией, а углы фигур остаются углами. Последняя точка [ring] повторяет первую. */
    private fun round(ring: FloatArray): FloatArray {
        val n = ring.size / 2 - 1
        if (n < 3) return ring.copyOf(n * 2)
        val out = FloatArray(n * 4)
        for (i in 0 until n) {
            val ax = ring[i * 2]; val ay = ring[i * 2 + 1]; val bx = ring[i * 2 + 2]; val by = ring[i * 2 + 3]
            val cut = minOf(.25f, 1f / hypot(bx - ax, by - ay).coerceAtLeast(1e-3f))
            out[i * 4] = ax + (bx - ax) * cut; out[i * 4 + 1] = ay + (by - ay) * cut
            out[i * 4 + 2] = bx - (bx - ax) * cut; out[i * 4 + 3] = by - (by - ay) * cut
        }
        return out
    }

    private companion object {
        /** На столько точек заливка заходит под линию. */
        const val UNDER = 2
    }
}
