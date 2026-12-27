package online.qubiteapp.app.ink.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Готовые фигуры: тянут от угла до угла. */
enum class ShapeKind(val title: String) {
    Line("Линия"), Dash("Пунктир"), Arrow("Стрелка"), Rect("Прямоугольник"), Oval("Круг"), Triangle("Треугольник"),
    Corner("Прямой угол"), Rhombus("Ромб"), Slanted("Параллелограмм"), Pentagon("Пятиугольник"), Hexagon("Шестиугольник"), Star("Звезда"),
    Axes("Оси"), Curve("Ровная кривая");

    /** Две точки — концы, а не углы рамки. */
    val straight get() = this == Line || this == Dash || this == Arrow
}

/**
 * Ломаные фигуры по опорным точкам [at] (x, y, x, y…): у кривой их сколько угодно, у остальных две.
 * Единицы — листа; [size] — толщина линии: от неё зависит наконечник.
 */
fun ShapeKind.lines(at: FloatArray, size: Float): List<FloatArray> {
    if (at.size < 4) return emptyList()
    val ax = at[0]; val ay = at[1]; val bx = at[2]; val by = at[3]
    val left = min(ax, bx); val right = max(ax, bx); val top = min(ay, by); val bottom = max(ay, by)
    val cx = (left + right) / 2; val cy = (top + bottom) / 2; val rx = (right - left) / 2; val ry = (bottom - top) / 2
    /** Правильный многоугольник, вписанный в рамку, вершиной вверх. */
    fun regular(n: Int) = FloatArray((n + 1) * 2) { val a = (it / 2 % n) * 2 * PI.toFloat() / n - PI.toFloat() / 2; if (it % 2 == 0) cx + rx * cos(a) else cy + ry * sin(a) }
    return when (this) {
        ShapeKind.Line -> listOf(floatArrayOf(ax, ay, bx, by))
        ShapeKind.Dash -> dashes(ax, ay, bx, by, size)
        ShapeKind.Arrow -> arrow(ax, ay, bx, by, size)
        ShapeKind.Rect -> listOf(floatArrayOf(left, top, right, top, right, bottom, left, bottom, left, top))
        ShapeKind.Oval -> listOf(regular(72))
        ShapeKind.Triangle -> listOf(floatArrayOf(cx, top, right, bottom, left, bottom, cx, top))
        // Прямой угол — там, откуда начали.
        ShapeKind.Corner -> listOf(floatArrayOf(ax, ay, bx, ay, ax, by, ax, ay))
        ShapeKind.Rhombus -> listOf(floatArrayOf(cx, top, right, cy, cx, bottom, left, cy, cx, top))
        ShapeKind.Slanted -> { val d = min(rx * .5f, ry); listOf(floatArrayOf(left + d, top, right, top, right - d, bottom, left, bottom, left + d, top)) }
        ShapeKind.Pentagon -> listOf(regular(5))
        ShapeKind.Hexagon -> listOf(regular(6))
        ShapeKind.Star -> listOf(FloatArray(22) { val i = it / 2 % 10; val a = i * PI.toFloat() / 5 - PI.toFloat() / 2; val k = if (i % 2 == 0) 1f else .4f; if (it % 2 == 0) cx + rx * k * cos(a) else cy + ry * k * sin(a) })
        ShapeKind.Axes -> arrow(left, cy, right, cy, size) + arrow(cx, bottom, cx, top, size)
        ShapeKind.Curve -> listOf(spline(at))
    }
}

private fun arrow(ax: Float, ay: Float, bx: Float, by: Float, size: Float): List<FloatArray> {
    val length = hypot(bx - ax, by - ay)
    if (length < .01f) return emptyList()
    val ux = (bx - ax) / length; val uy = (by - ay) / length
    val head = min(8f + size * 3.2f, length * .45f); val side = head * .42f
    return listOf(floatArrayOf(ax, ay, bx, by), floatArrayOf(bx - ux * head - uy * side, by - uy * head + ux * side, bx, by, bx - ux * head + uy * side, by - uy * head - ux * side))
}

private fun dashes(ax: Float, ay: Float, bx: Float, by: Float, size: Float): List<FloatArray> {
    val length = hypot(bx - ax, by - ay)
    if (length < .01f) return emptyList()
    // Штрих и пробел — целым числом раз, чтобы линия кончалась штрихом. На длинной линии они крупнее: больше сотни не нужно.
    val dash = max(10f + size * 1.5f, length / 160f); val n = max(1, ((length / dash + .7f) / 1.7f).toInt())
    val step = length / (n + (n - 1) * .7f)
    return List(n) { i ->
        val from = i * step * 1.7f / length; val to = (i * step * 1.7f + step) / length
        floatArrayOf(ax + (bx - ax) * from, ay + (by - ay) * from, ax + (bx - ax) * to, ay + (by - ay) * to)
    }
}

/** Гладкая кривая через все точки (сплайн Катмулла — Рома, центростремительный: без петель на близких точках). */
fun spline(at: FloatArray): FloatArray {
    val n = at.size / 2
    if (n < 3) return at
    val closed = n > 3 && hypot(at[0] - at[n * 2 - 2], at[1] - at[n * 2 - 1]) < 1f
    fun x(i: Int) = when { i in 0 until n -> at[i * 2]; closed -> at[(i + n - 1).mod(n - 1) * 2]; i < 0 -> 2 * at[0] - at[2]; else -> 2 * at[n * 2 - 2] - at[n * 2 - 4] }
    fun y(i: Int) = when { i in 0 until n -> at[i * 2 + 1]; closed -> at[(i + n - 1).mod(n - 1) * 2 + 1]; i < 0 -> 2 * at[1] - at[3]; else -> 2 * at[n * 2 - 1] - at[n * 2 - 3] }
    val out = ArrayList<Float>()
    out.add(at[0]); out.add(at[1])
    for (i in 0 until n - 1) {
        val px = floatArrayOf(x(i - 1), x(i), x(i + 1), x(i + 2)); val py = floatArrayOf(y(i - 1), y(i), y(i + 1), y(i + 2))
        val t = FloatArray(4)
        for (k in 1..3) t[k] = t[k - 1] + max(.001f, kotlin.math.sqrt(hypot(px[k] - px[k - 1], py[k] - py[k - 1])))
        val steps = (hypot(px[2] - px[1], py[2] - py[1]) / 4f).toInt().coerceIn(6, 60)
        for (s in 1..steps) {
            val u = t[1] + (t[2] - t[1]) * s / steps
            fun blend(p: FloatArray): Float {
                fun mix(a: Float, b: Float, from: Float, to: Float) = (a * (to - u) + b * (u - from)) / (to - from)
                val a1 = mix(p[0], p[1], t[0], t[1]); val a2 = mix(p[1], p[2], t[1], t[2]); val a3 = mix(p[2], p[3], t[2], t[3])
                val b1 = mix(a1, a2, t[0], t[2]); val b2 = mix(a2, a3, t[1], t[3])
                return mix(b1, b2, t[1], t[2])
            }
            out.add(blend(px)); out.add(blend(py))
        }
    }
    return out.toFloatArray()
}

/** Несколько опорных точек, через которые пройдёт такая же, но ровная кривая. Замкнутая остаётся замкнутой. */
fun curveNodes(drawn: FloatArray): FloatArray {
    if (drawn.size < 6) return drawn
    var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
    for (i in drawn.indices step 2) { l = min(l, drawn[i]); r = max(r, drawn[i]); t = min(t, drawn[i + 1]); b = max(b, drawn[i + 1]) }
    val size = hypot(r - l, b - t)
    val ring = drawn.size > 40 && hypot(drawn[0] - drawn[drawn.size - 2], drawn[1] - drawn[drawn.size - 1]) < size * .12f
    val line = drawn.copyOf()
    if (ring) { line[line.size - 2] = line[0]; line[line.size - 1] = line[1] }
    // Мелкая дрожь не должна стать узлами: допуск растёт, пока узлов не станет немного.
    var tolerance = size * .02f; var nodes = simplifyInk(line, tolerance)
    while (nodes.size / 2 > 14) { tolerance *= 1.35f; nodes = simplifyInk(line, tolerance) }
    // Слишком близкие соседние узлы дают изломы.
    val kept = ArrayList<Float>()
    for (i in 0 until nodes.size / 2) {
        val last = i == nodes.size / 2 - 1
        if (kept.size >= 2 && hypot(nodes[i * 2] - kept[kept.size - 2], nodes[i * 2 + 1] - kept[kept.size - 1]) < size * .05f) { if (!last || kept.size <= 2) continue; kept.removeAt(kept.size - 1); kept.removeAt(kept.size - 1) }
        kept.add(nodes[i * 2]); kept.add(nodes[i * 2 + 1])
    }
    return if (kept.size >= 4) kept.toFloatArray() else floatArrayOf(drawn[0], drawn[1], drawn[drawn.size - 2], drawn[drawn.size - 1])
}

/** Почти ровная линия — ровная: углы кратны 15°. [x], [y] — конец, начало в ([ax], [ay]). */
fun levelled(ax: Float, ay: Float, x: Float, y: Float, within: Float = .06f): Pair<Float, Float> {
    val length = hypot(x - ax, y - ay)
    if (length < .01f) return x to y
    val step = PI.toFloat() / 12; val angle = kotlin.math.atan2(y - ay, x - ax); val near = kotlin.math.round(angle / step) * step
    return if (abs(angle - near) > within) x to y else ax + length * cos(near) to ay + length * sin(near)
}

/** Почти квадратная рамка — квадратная. */
fun squared(ax: Float, ay: Float, x: Float, y: Float): Pair<Float, Float> {
    val w = abs(x - ax); val h = abs(y - ay); val side = max(w, h)
    if (side < 1f || abs(w - h) > side * .08f) return x to y
    return ax + (if (x < ax) -side else side) to ay + (if (y < ay) -side else side)
}
