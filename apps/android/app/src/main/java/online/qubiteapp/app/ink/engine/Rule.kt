package online.qubiteapp.app.ink.engine

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin
import online.qubiteapp.app.ink.model.InkGeometry

/** Что лежит на листе и направляет перо. */
enum class RuleKind(val title: String) { Ruler("Линейка"), Even("Угольник 45°"), Sharp("Угольник 30° и 60°"), Protractor("Транспортир") }

/**
 * Чертёжный инструмент. ([x], [y]) — на полотне, поэтому он едет вместе с листом; размеры — на экране, поэтому рукой его
 * удобно брать при любом масштабе. [angle] — в радианах, по часовой стрелке.
 */
data class Rule(val kind: RuleKind, val x: Float, val y: Float, val angle: Float = 0f) {
    fun moved(dx: Float, dy: Float) = copy(x = x + dx, y = y + dy)
    /** Повернуть на [by] вокруг точки полотна. */
    fun turned(cx: Float, cy: Float, by: Float): Rule {
        val c = cos(by); val s = sin(by); val dx = x - cx; val dy = y - cy
        return copy(x = cx + dx * c - dy * s, y = cy + dx * s + dy * c, angle = angle + by)
    }
    /** Градусы наклона: от −90 до 90. */
    val degrees: Int get() { var a = round(Math.toDegrees(angle.toDouble())).toInt() % 180; if (a > 90) a -= 180; if (a < -90) a += 180; return -a }
}

/** Куда можно вести перо; координаты — пиксели экрана. */
sealed class Rail {
    /** Ближайшая точка на направляющей. */
    abstract fun put(x: Float, y: Float): Pair<Float, Float>
    /** Что показать у пера: длина или угол. [mm] — сколько пикселей в миллиметре листа. */
    abstract fun label(fromX: Float, fromY: Float, x: Float, y: Float, mm: Float): String

    /** Прямая через (x, y) по направлению [angle]; [from]…[to] — где она кончается. */
    class Line(private val x: Float, private val y: Float, private val angle: Float, private val from: Float = -Float.MAX_VALUE, private val to: Float = Float.MAX_VALUE) : Rail() {
        override fun put(x: Float, y: Float): Pair<Float, Float> {
            val d = ((x - this.x) * cos(angle) + (y - this.y) * sin(angle)).coerceIn(from, to)
            return this.x + d * cos(angle) to this.y + d * sin(angle)
        }
        override fun label(fromX: Float, fromY: Float, x: Float, y: Float, mm: Float) = centimetres(hypot(x - fromX, y - fromY) / mm)
    }

    /** Дуга транспортира: от [start] на [sweep] радиан. */
    class Arc(private val cx: Float, private val cy: Float, private val r: Float, private val start: Float, private val sweep: Float) : Rail() {
        private fun at(x: Float, y: Float): Float {
            var a = (atan2(y - cy, x - cx) - start).mod(2 * PI.toFloat())
            // За концами дуги — ближайший конец.
            if (a > sweep) a = if (a - sweep < 2 * PI.toFloat() - a) sweep else 0f
            return start + a
        }
        override fun put(x: Float, y: Float): Pair<Float, Float> { val a = at(x, y); return cx + r * cos(a) to cy + r * sin(a) }
        override fun label(fromX: Float, fromY: Float, x: Float, y: Float, mm: Float) = "${round(Math.toDegrees(abs(at(x, y) - at(fromX, fromY)).toDouble())).toInt()}°"
    }

    /** Луч из центра транспортира: угол — целыми градусами от основания [zero]. */
    class Ray(private val cx: Float, private val cy: Float, private val zero: Float) : Rail() {
        private fun degrees(x: Float, y: Float) = round(Math.toDegrees((zero - atan2(y - cy, x - cx)).toDouble())).toInt().mod(360)
        override fun put(x: Float, y: Float): Pair<Float, Float> {
            val length = hypot(x - cx, y - cy)
            if (length < 1f) return cx to cy
            val a = zero - Math.toRadians(degrees(x, y).toDouble()).toFloat()
            return cx + length * cos(a) to cy + length * sin(a)
        }
        override fun label(fromX: Float, fromY: Float, x: Float, y: Float, mm: Float) = degrees(x, y).let { if (it > 180) 360 - it else it }.let { "$it°" }
    }

    companion object {
        fun centimetres(mm: Float) = if (mm < 10) "${round(mm).toInt()} мм" else String.format(Locale.ROOT, "%.1f см", mm / 10).replace('.', ',')
    }
}

/**
 * Инструмент на экране: [ox], [oy] — где его точка, [dp] — пикселей в dp. Ось u идёт вдоль основания, v — вниз от него.
 * Линейка бесконечная: верхний край с делениями — v = 0. У угольников и транспортира тело выше основания (v < 0).
 */
class RuleOnScreen(val rule: Rule, val ox: Float, val oy: Float, private val dp: Float) {
    private val c = cos(rule.angle); private val s = sin(rule.angle)
    fun x(u: Float, v: Float) = ox + u * c - v * s
    fun y(u: Float, v: Float) = oy + u * s + v * c
    fun u(x: Float, y: Float) = (x - ox) * c + (y - oy) * s
    fun v(x: Float, y: Float) = -(x - ox) * s + (y - oy) * c

    /** Углы тела угольника в осях u, v; у других инструментов пусто. */
    val corners: FloatArray = when (rule.kind) {
        RuleKind.Even -> floatArrayOf(0f, 0f, LEG * dp, 0f, 0f, -LEG * dp)
        RuleKind.Sharp -> floatArrayOf(0f, 0f, LONG * dp, 0f, 0f, -LONG * dp * .57735f)
        else -> FloatArray(0)
    }

    /** Палец взялся за инструмент. */
    fun holds(x: Float, y: Float): Boolean {
        val u = u(x, y); val v = v(x, y)
        return when (rule.kind) {
            RuleKind.Ruler -> v in 0f..WIDE * dp
            RuleKind.Protractor -> v <= 14 * dp && hypot(u, v) <= RADIUS * dp
            else -> InkGeometry.contains(corners, u, v)
        }
    }

    /** Направляющая для пера, которое коснулось здесь; null — далеко от краёв. */
    fun rail(x: Float, y: Float): Rail? {
        val u = u(x, y); val v = v(x, y); val near = NEAR * dp
        return when (rule.kind) {
            RuleKind.Ruler -> when {
                v < -near || v > WIDE * dp + near -> null
                v < WIDE * dp / 2 -> Rail.Line(ox, oy, rule.angle)
                else -> Rail.Line(x(0f, WIDE * dp), y(0f, WIDE * dp), rule.angle)
            }
            RuleKind.Protractor -> {
                val r = hypot(u, v)
                when {
                    r <= CENTER * dp -> Rail.Ray(ox, oy, rule.angle)
                    v <= near && abs(r - RADIUS * dp) <= near -> Rail.Arc(ox, oy, RADIUS * dp, rule.angle + PI.toFloat(), PI.toFloat())
                    abs(v) <= near && r <= RADIUS * dp + near -> Rail.Line(ox, oy, rule.angle, -RADIUS * dp, RADIUS * dp)
                    else -> null
                }
            }
            else -> {
                var best: Rail? = null; var nearest = if (InkGeometry.contains(corners, u, v)) Float.MAX_VALUE else near
                for (i in 0 until 3) {
                    val ax = corners[i * 2]; val ay = corners[i * 2 + 1]; val bx = corners[(i * 2 + 2) % 6]; val by = corners[(i * 2 + 3) % 6]
                    val far = InkGeometry.toSegment(u, v, ax, ay, bx, by)
                    if (far <= nearest) { nearest = far; best = Rail.Line(x(ax, ay), y(ax, ay), rule.angle + atan2(by - ay, bx - ax), 0f, hypot(bx - ax, by - ay)) }
                }
                best
            }
        }
    }

    companion object {
        /** Размеры на экране, dp: ширина линейки, катет угольника 45°, длинный катет угольника 30°, радиус транспортира. */
        const val WIDE = 68f
        const val LEG = 300f
        const val LONG = 360f
        const val RADIUS = 190f
        /** Вокруг центра транспортира: отсюда ведут луч под нужным углом. */
        const val CENTER = 34f
        private const val NEAR = 24f
        /** Миллиметр в единицах листа: A4 шириной 210 мм — это 1000. */
        const val MM = 1000f / 210f
    }
}
