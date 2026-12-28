package online.qubiteapp.app.ink.hand

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.tight

/**
 * Форма написанного: точки вдоль штрихов в том порядке, в каком вело перо, приведённые к одному размеру. Человек пишет букву
 * одним и тем же движением, поэтому движения сравнивать надёжнее, чем пятна на бумаге: «д», похожая на «з», от «з» отличается.
 *
 * [width], [height] и [low] (где низ: 0 — на строке, больше — ниже) — в высотах строчной буквы.
 */
class Shape private constructor(private val xy: FloatArray, val strokes: Int, val width: Float, val height: Float, val low: Float) {
    /** Точка за точкой, в порядке письма: 0 — то же самое, четверть — уже другая буква. */
    private fun along(o: Shape): Float { var sum = 0f; for (i in 0 until N) sum += hypot(xy[i * 2] - o.xy[i * 2], xy[i * 2 + 1] - o.xy[i * 2 + 1]); return sum / N }
    /** Как пятна: порядок и направление штрихов не важны. */
    private fun apart(o: Shape): Float {
        var there = 0f; val back = FloatArray(N) { Float.MAX_VALUE }
        for (i in 0 until N) {
            var near = Float.MAX_VALUE
            for (j in 0 until N) { val dx = xy[i * 2] - o.xy[j * 2]; val dy = xy[i * 2 + 1] - o.xy[j * 2 + 1]; val d = dx * dx + dy * dy; if (d < near) near = d; if (d < back[j]) back[j] = d }
            there += kotlin.math.sqrt(near)
        }
        var here = 0f; for (d in back) here += kotlin.math.sqrt(d)
        return (there + here) / (2 * N)
    }

    /** Насколько одна проба буквы не похожа на другую — чтобы отсеять неудачные. */
    fun unlike(o: Shape) = along(o) + .06f * abs(strokes - o.strokes)

    /** Сколько «стоит» считать написанное этой буквой: форма, размер, пропорции и место на строке. Подобрано на живых строках. */
    fun cost(o: Shape): Float {
        val ordered = along(o) * 1.8f
        // Пятна сравниваем, только если порядок письма не сошёлся: это дороже.
        val form = if (ordered < .35f) ordered else min(ordered, apart(o) * 3.2f + .35f)
        val size = abs(ln((max(width, height) + .15f) / (max(o.width, o.height) + .15f)))
        val ratio = abs(ln((width + .2f) / (height + .2f) * (o.height + .2f) / (o.width + .2f)))
        return form + .12f * abs(strokes - o.strokes) + .3f * max(0f, size - .2f) + .15f * ratio + .25f * max(0f, abs(low - o.low) - .25f)
    }

    /** Форма в [SIZE] байт: ею хранятся общие буквы ([Common]). */
    fun pack(): ByteArray = ByteArray(SIZE) { i -> when (i) { 0 -> strokes.toByte(); 1 -> tight(width); 2 -> tight(height); 3 -> tight(low); else -> (xy[i - 4] * 250).toInt().coerceIn(-127, 127).toByte() } }

    companion object {
        private const val N = 24
        const val SIZE = N * 2 + 4
        private fun tight(v: Float) = (v * 40).toInt().coerceIn(-127, 127).toByte()
        fun unpack(b: ByteArray, at: Int = 0) = Shape(FloatArray(N * 2) { b[at + 4 + it] / 250f }, b[at].toInt(), b[at + 1] / 40f, b[at + 2] / 40f, b[at + 3] / 40f)

        /** Не больше [most] самых разных: сверять с ними быстрее, чем со всеми, а начертания не теряются. */
        fun spread(all: List<Shape>, most: Int): List<Shape> {
            if (all.size <= most) return all
            val out = arrayListOf(all.first()); val far = FloatArray(all.size) { all[it].unlike(all.first()) }
            while (out.size < most) { val next = far.indices.maxBy { far[it] }; out += all[next]; for (i in far.indices) far[i] = min(far[i], all[i].unlike(all[next])) }
            return out
        }

        /** [x] — высота строчной буквы, [base] — где проходит строка. */
        fun of(strokes: List<InkStroke>, x: Float, base: Float): Shape {
            val box = strokes.map { it.tight }.reduce(Box::union)
            var length = 0f; for (s in strokes) for (i in 1 until s.count) length += hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
            val k = 1 / maxOf(box.width, box.height, .001f); val out = FloatArray(N * 2)
            fun put(n: Int, px: Float, py: Float) { out[n * 2] = (px - box.cx) * k; out[n * 2 + 1] = (py - box.cy) * k }
            var n = 0; var gone = 0f; val step = length / (N - 1)
            if (length > 1e-4f) for (s in strokes) for (i in 1 until s.count) {
                val d = hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
                while (n < N && n * step <= gone + d + 1e-4f) { val t = if (d == 0f) 0f else ((n * step - gone) / d).coerceIn(0f, 1f); put(n++, s.x(i - 1) + (s.x(i) - s.x(i - 1)) * t, s.y(i - 1) + (s.y(i) - s.y(i - 1)) * t) }
                gone += d
            }
            val last = strokes.last(); while (n < N) put(n++, last.x(last.count - 1), last.y(last.count - 1))
            return Shape(out, strokes.size, box.width / x, box.height / x, (box.bottom - base) / x)
        }
    }
}
