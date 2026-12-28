package online.qubiteapp.app.ink.hand

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import online.qubiteapp.app.ink.model.InkStroke

/**
 * Новые буквы из настоящих. Человек не пишет букву дважды одинаково, поэтому готовые пробы в длинном тексте выдают программу
 * повторами. Смесь двух-трёх проб — буква, которой ещё не было, но написать её он мог; среднее многих проб — та же буква, только
 * ровная и красивая: дрожь и случайные промахи взаимно гасятся.
 *
 * Штрих здесь — [N] точек через равное расстояние: x, y, нажим, время.
 */
object Morph {
    const val N = 48
    /** Дальше этого — тот же знак, но написан другим движением: смешивать нельзя, выйдет клякса. */
    private const val KIN = .17f

    fun even(s: InkStroke): FloatArray {
        val out = FloatArray(N * 4); var length = 0f; for (i in 1 until s.count) length += hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
        fun put(n: Int, i: Int, j: Int, t: Float) { for (k in 0..3) out[n * 4 + k] = s.points[i * 4 + k] + (s.points[j * 4 + k] - s.points[i * 4 + k]) * t }
        var n = 0; var gone = 0f; val step = length / (N - 1)
        if (length > 1e-4f) for (i in 1 until s.count) {
            val d = hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
            while (n < N && n * step <= gone + d + 1e-5f) { put(n, i - 1, i, if (d == 0f) 0f else ((n * step - gone) / d).coerceIn(0f, 1f)); n++ }
            gone += d
        }
        while (n < N) { put(n, s.count - 1, s.count - 1, 0f); n++ }
        return out
    }

    fun kin(a: Piece, b: Piece) = a !== b && a.strokes.size == b.strokes.size && a.shape.unlike(b.shape) < KIN

    /**
     * Какому месту [b] отвечает каждая точка [a]: ближе и в ту же сторону, не возвращаясь назад. Без этого углы одной буквы
     * попадали бы на середину линии другой, и смесь выходила бы скруглённой.
     */
    private fun match(a: FloatArray, b: FloatArray): FloatArray {
        fun way(p: FloatArray, i: Int, k: Int) = p[min(N - 1, i + 1) * 4 + k] - p[max(0, i - 1) * 4 + k]
        val cost = Array(N) { FloatArray(N) { Float.MAX_VALUE } }
        for (i in 0 until N) for (j in max(0, i - REACH)..min(N - 1, i + REACH)) {
            val dx = a[i * 4] - b[j * 4]; val dy = a[i * 4 + 1] - b[j * 4 + 1]; val ux = way(a, i, 0); val uy = way(a, i, 1); val vx = way(b, j, 0); val vy = way(b, j, 1)
            val turn = 1 - (ux * vx + uy * vy) / (hypot(ux, uy) * hypot(vx, vy) + 1e-6f)
            val own = dx * dx + dy * dy + .04f * turn
            val before = if (i == 0 && j == 0) 0f else min(min(if (i > 0) cost[i - 1][j] else Float.MAX_VALUE, if (j > 0) cost[i][j - 1] else Float.MAX_VALUE), if (i > 0 && j > 0) cost[i - 1][j - 1] else Float.MAX_VALUE)
            if (before < Float.MAX_VALUE) cost[i][j] = before + own
        }
        val sum = FloatArray(N); val count = IntArray(N); var i = N - 1; var j = N - 1
        while (true) {
            sum[i] += j.toFloat(); count[i]++
            if (i == 0 && j == 0) break
            val up = if (i > 0) cost[i - 1][j] else Float.MAX_VALUE; val left = if (j > 0) cost[i][j - 1] else Float.MAX_VALUE; val both = if (i > 0 && j > 0) cost[i - 1][j - 1] else Float.MAX_VALUE
            if (both <= up && both <= left) { i--; j-- } else if (up <= left) i-- else j--
        }
        val raw = FloatArray(N) { sum[it] / count[it] }
        return FloatArray(N) { if (it == 0 || it == N - 1) raw[it] else (raw[it - 1] + 2 * raw[it] + raw[it + 1]) / 4 }
    }
    private const val REACH = 14

    /** Середина написанного: [k] 0 — по ширине, 1 — по высоте. */
    private fun middle(strokes: List<FloatArray>, k: Int): Float { var sum = 0f; for (s in strokes) for (i in k until s.size step 4) sum += s[i]; return sum / (strokes.size * N) }

    /** [a] на своём месте, к ней подмешаны [others], каждая со своим весом. Вес самой [a] — остаток. */
    fun mix(a: Piece, others: List<Pair<Piece, Float>>): List<FloatArray> {
        val rest = 1 - others.sumOf { it.second.toDouble() }.toFloat(); val out = a.even.map { own -> FloatArray(own.size) { own[it] * rest } }
        for ((o, weight) in others) {
            // Смешиваем форму, а не место: где та проба стояла на строке, здесь неважно.
            val dx = middle(a.even, 0) - middle(o.even, 0); val dy = middle(a.even, 1) - middle(o.even, 1)
            for ((n, own) in a.even.withIndex()) {
                val b = FloatArray(N * 4) { o.even[n][it] + when (it % 4) { 0 -> dx; 1 -> dy; else -> 0f } }; val at = match(own, b)
                for (i in 0 until N) { val low = at[i].toInt().coerceIn(0, N - 1); val high = min(N - 1, low + 1); val t = at[i] - low; for (k in 0..3) out[n][i * 4 + k] += (b[low * 4 + k] + (b[high * 4 + k] - b[low * 4 + k]) * t) * weight }
            }
        }
        return out
    }

    /**
     * Красивая буква: среднее самого частого начертания, без дрожи. null — проб нет. Пробы из клеток весят больше: их писали
     * старательно.
     */
    fun mean(all: List<Piece>): List<FloatArray>? {
        val heart = all.maxByOrNull { one -> all.filter { kin(one, it) }.sumOf { (KIN - one.shape.unlike(it.shape)).toDouble() } + (if (one.live) 0.0 else .02) - one.cost * .05 } ?: return null
        val near = all.filter { kin(heart, it) }.sortedBy { heart.shape.unlike(it.shape) }.take(14)
        if (near.isEmpty()) return heart.even.map(::smooth)
        val weights = (near + heart).map { if (it.live) 1f else 1.8f }; val total = weights.sum()
        return mix(heart, near.mapIndexed { i, one -> one to weights[i] / total }).map(::smooth)
    }

    /** Убрать дрожь, но не углы: где перо круто повернуло, там человек этого и хотел. */
    private fun smooth(s: FloatArray): FloatArray {
        var now = s
        repeat(3) {
            val next = now.copyOf()
            for (i in 1 until N - 1) {
                val a = max(0, i - 2); val b = min(N - 1, i + 2)
                val ux = s[i * 4] - s[a * 4]; val uy = s[i * 4 + 1] - s[a * 4 + 1]; val vx = s[b * 4] - s[i * 4]; val vy = s[b * 4 + 1] - s[i * 4 + 1]
                val sharp = 1 - (ux * vx + uy * vy) / (hypot(ux, uy) * hypot(vx, vy) + 1e-6f)
                val by = .5f * (1 - sharp / .9f).coerceIn(0f, 1f)
                for (k in 0..2) next[i * 4 + k] = now[i * 4 + k] * (1 - by) + (now[(i - 1) * 4 + k] + now[(i + 1) * 4 + k]) / 2 * by
            }
            now = next
        }
        return now
    }

    /** Наклон письма: на сколько уходит вправо линия, поднявшись на единицу. Считаем по почти отвесным кускам. */
    fun slant(strokes: List<FloatArray>): Pair<Float, Float> {
        var sum = 0f; var weight = 0f
        for (s in strokes) for (i in 2 until N step 2) {
            val dx = s[i * 4] - s[(i - 2) * 4]; val dy = s[i * 4 + 1] - s[(i - 2) * 4 + 1]
            if (abs(dy) > abs(dx) * 1.6f && abs(dy) > .03f) { sum += -dx / dy * abs(dy); weight += abs(dy) }
        }
        return (if (weight > 0) sum / weight else 0f) to weight
    }
}
