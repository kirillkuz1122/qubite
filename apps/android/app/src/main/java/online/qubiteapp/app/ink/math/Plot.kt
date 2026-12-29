package online.qubiteapp.app.ink.math

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Какой кусок плоскости виден на графике. */
data class Span(val x0: Double, val x1: Double, val y0: Double, val y1: Double) {
    val wide get() = x1 - x0
    val high get() = y1 - y0
    fun moved(dx: Double, dy: Double) = Span(x0 + dx, x1 + dx, y0 + dy, y1 + dy)
    /** Приблизить или отдалить от середины. */
    fun zoomed(k: Double): Span { val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; return Span(cx - wide * k / 2, cx + wide * k / 2, cy - high * k / 2, cy + high * k / 2) }
    /** Клетка по обеим осям одинаковая: круг остаётся кругом. */
    fun squared(width: Float, height: Float): Span { val k = max(wide / width, high / height); val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; return Span(cx - k * width / 2, cx + k * width / 2, cy - k * height / 2, cy + k * height / 2) }
}

/** Кривая по записи: `y = a·x² + b`, `x = y²`, `r = 2·cos(t)`, `x² + y² = 25`, `s = v0·t + a·t²/2`. */
class Plot private constructor(private val kind: Kind, private val expr: Expr, private val x: String, /** Подписи осей. */ val across: String, val up: String) {
    private enum class Kind { Up, Across, Polar, Implicit }

    /** Буквы, которым нужны числа. */
    val params: List<String> get() = expr.names().filter { it != x && !(kind == Kind.Implicit && it == "y") }

    /**
     * Ломаные кривой в окне [span], координаты — самого графика. Разрыв (tg x, 1/x) — новая ломаная, а не отвесная линия.
     * [steps] — сколько отрезков на всю ширину.
     */
    fun trace(span: Span, values: Map<String, Double>, steps: Int = 640): List<DoubleArray> {
        val names = expr.names(); val v = DoubleArray(names.size) { values[names[it]] ?: 1.0 }
        val f = expr.compile(names); val ix = names.indexOf(x)
        fun at(t: Double): Double { if (ix >= 0) v[ix] = t; return f(v) }
        return when (kind) {
            Kind.Up -> sweep(span.x0, span.x1, steps, span.y0, span.y1, ::at) { t, r -> t to r }
            Kind.Across -> sweep(span.y0, span.y1, steps, span.x0, span.x1, ::at) { t, r -> r to t }
            Kind.Polar -> sweep(0.0, 4 * Math.PI, steps * 2, -1e9, 1e9, ::at) { t, r -> r * cos(t) to r * sin(t) }
            Kind.Implicit -> { val iy = names.indexOf("y"); contour(span, steps / 5) { a, b -> if (ix >= 0) v[ix] = a; if (iy >= 0) v[iy] = b; f(v) } }
        }
    }

    private fun sweep(from: Double, to: Double, steps: Int, low: Double, high: Double, f: (Double) -> Double, put: (Double, Double) -> Pair<Double, Double>): List<DoubleArray> {
        val lines = ArrayList<DoubleArray>(); var line = ArrayList<Double>(); var last = Double.NaN; val tall = high - low
        fun close() { if (line.size >= 4) lines += line.toDoubleArray(); line = ArrayList() }
        for (i in 0..steps) {
            val t = from + (to - from) * i / steps; val r = f(t)
            // Скачок через весь экран со сменой знака или за край с обеих сторон — это разрыв.
            if (!r.isFinite()) { close(); last = Double.NaN; continue }
            if (last.isFinite() && ((last > high && r < low) || (last < low && r > high) || (abs(r - last) > tall * 2 && r * last < 0))) close()
            // Далеко за краем — у края: иначе толстая линия уходит в миллионы точек.
            val (x, y) = put(t, r.coerceIn(low - tall * 2, high + tall * 2))
            line.add(x); line.add(y); last = r
        }
        close()
        return lines
    }

    /** Где F(x, y) меняет знак: отрезок на каждую клетку сетки. */
    private fun contour(span: Span, n: Int, f: (Double, Double) -> Double): List<DoubleArray> {
        val m = n; val dx = span.wide / n; val dy = span.high / m; val out = ArrayList<DoubleArray>()
        var row = DoubleArray(n + 1) { f(span.x0 + it * dx, span.y0) }
        for (j in 0 until m) {
            val y = span.y0 + j * dy; val next = DoubleArray(n + 1) { f(span.x0 + it * dx, y + dy) }
            for (i in 0 until n) {
                val x = span.x0 + i * dx; val a = row[i]; val b = row[i + 1]; val c = next[i + 1]; val d = next[i]
                if (!(a.isFinite() && b.isFinite() && c.isFinite() && d.isFinite())) continue
                val cross = ArrayList<Double>(8)
                fun edge(p: Double, q: Double, ax: Double, ay: Double, bx: Double, by: Double) { if ((p > 0) != (q > 0)) { val t = p / (p - q); cross.add(ax + (bx - ax) * t); cross.add(ay + (by - ay) * t) } }
                edge(a, b, x, y, x + dx, y); edge(b, c, x + dx, y, x + dx, y + dy); edge(c, d, x + dx, y + dy, x, y + dy); edge(d, a, x, y + dy, x, y)
                if (cross.size >= 4) out += doubleArrayOf(cross[0], cross[1], cross[2], cross[3])
                if (cross.size == 8) out += doubleArrayOf(cross[4], cross[5], cross[6], cross[7])
            }
            row = next
        }
        return out
    }

    companion object {
        /** [x] — от какой величины график: `t` у пути. Чисел для букв здесь ещё нет: их спрашивают в [params]. */
        fun of(text: String, x: String = "x"): Plot {
            val parts = plainMath(text).split('=')
            if (parts.size > 2) throw ExprError("Знак «=» должен быть один")
            if (parts.size == 1) return Plot(Kind.Up, Expr.parse(parts[0], setOf(x)), x, x, "y")
            val left = parts[0].trim(); val right = parts[1]; val known = setOf(x)
            val alone = Regex("\\p{L}\\w*(\\s*\\(\\s*\\p{L}\\w*\\s*\\))?").matches(left)
            // f(x) = … — то же, что y = …
            val head = left.substringBefore('(').trim()
            if (alone) {
                val body = Expr.parse(right, known); val names = body.names()
                if (head == x && x !in names && ("y" in names || names.isEmpty())) return Plot(Kind.Across, body, "y", x, "y")
                // Радиус слева — полярная запись, даже когда угла справа нет: r = 3 — окружность. Большая R бывает и сопротивлением.
                val angle = names.firstOrNull { it in ANGLES }
                if (x !in names && (head in listOf("r", "ρ") || head == "R" && angle != null)) return Plot(Kind.Polar, body, angle ?: ANGLES[1], "x", "y")
                if (head != x && head !in names) return Plot(Kind.Up, body, x, x, Expr.pretty(head))
            }
            return Plot(Kind.Implicit, Expr.Op('-', Expr.parse(left, known), Expr.parse(right, known)), x, x, "y")
        }
        private val ANGLES = listOf("t", "φ", "θ", "ϕ", "α")

        /** Ровный шаг делений: 1, 2 или 5 с нулями — не меньше [least]. */
        fun tick(least: Double): Double {
            if (!(least > 0) || !least.isFinite()) return 1.0
            val power = 10.0.pow(floor(log10(least)))
            return power * listOf(1.0, 2.0, 5.0, 10.0).first { it * power >= least * .999 }
        }
        fun ticks(from: Double, to: Double, step: Double): List<Double> = (ceil(from / step - 1e-9).toLong()..floor(to / step + 1e-9).toLong()).take(200).map { it * step }

        /** Окно, в котором видно всё главное: по высоте — без улетающих вверх ветвей, с осью x, если она рядом. */
        fun fit(plots: List<Plot>, values: Map<String, Double>, from: Double, to: Double): Span {
            val x0 = min(from, to); val x1 = max(from, to).let { if (it - x0 < 1e-9) x0 + 10 else it }
            val even = Span(x0, x1, -(x1 - x0) * .35, (x1 - x0) * .35)
            // У круга и других неявных кривых высота — как ширина.
            if (plots.any { it.kind != Kind.Up }) return even
            val ys = plots.flatMap { plot ->
                val names = plot.expr.names(); val v = DoubleArray(names.size) { values[names[it]] ?: 1.0 }; val f = plot.expr.compile(names); val ix = names.indexOf(plot.x)
                (0..200).map { i -> if (ix >= 0) v[ix] = x0 + (x1 - x0) * i / 200; f(v) }.filter { it.isFinite() }
            }.sorted()
            if (ys.isEmpty()) return even
            var low = ys.first(); var high = ys.last()
            // Крайние пять процентов в десять раз дальше остальных — это ветви у разрыва.
            val a = ys[ys.size / 20]; val b = ys[ys.size - 1 - ys.size / 20]
            if (high - low > (b - a) * 10 && b > a) { low = a; high = b }
            if (low > 0 && low < (high - low) * .6) low = 0.0
            if (high < 0 && -high < (high - low) * .6) high = 0.0
            if (high - low < 1e-9) { low -= 1; high += 1 }
            val pad = (high - low) * .1
            return Span(x0, x1, low - pad, high + pad)
        }
    }
}
