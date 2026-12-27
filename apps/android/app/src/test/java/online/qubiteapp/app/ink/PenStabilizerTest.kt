package online.qubiteapp.app.ink

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Steady
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PenStabilizerTest {
    private val step = 4f // 240 Гц, как у пера

    private fun PenStabilizer.x(i: Int) = line[i * 4]
    private fun PenStabilizer.y(i: Int) = line[i * 4 + 1]
    private fun PenStabilizer.middle() = count / 4 until count * 3 / 4

    /** Провести линию и заодно проверить: застывшее не меняется, а линия всегда доходит до пера. */
    private fun draw(steady: Steady, points: List<Pair<Float, Float>>): PenStabilizer {
        val pen = PenStabilizer().apply { reset(steady) }
        for ((i, p) in points.withIndex()) {
            val fixed = pen.line.copyOf(pen.settled * 4)
            pen.add(p.first, p.second, .5f, i * step)
            for (k in fixed.indices) assertEquals("застывшее сдвинулось", fixed[k], pen.line[k], .001f)
            if (!steady.rope) assertEquals(0f, hypot(pen.x(pen.count - 1) - p.first, pen.y(pen.count - 1) - p.second), .001f)
        }
        pen.finish()
        assertEquals(pen.count, pen.settled)
        return pen
    }

    /** Медленная линия с дрожью ±1 dp длиной 9 dp: чем сильнее, тем ровнее. */
    @Test fun slowTremorGoesAway() {
        val hand = List(1600) { (it * .12f) to sin(it * .12f * 2 * PI.toFloat() / 9) }
        fun rough(strength: Float) = draw(Steady(strength = strength), hand).let { pen -> pen.middle().maxOf { abs(pen.y(it)) } }
        assertTrue(rough(0f) > .95f)
        assertTrue(rough(Steady.CALM.strength) < .35f)
        assertTrue(rough(.75f) < .12f)
        assertTrue(rough(.75f) < rough(.5f) && rough(.5f) < rough(.25f))
    }

    /** Буквы не съёживаются: обычный фильтр той же силы укоротил бы петли. */
    @Test fun lettersKeepTheirSize() {
        val loops = List(500) { i -> val a = i * .09f; (i * .35f + 9 * cos(a)) to 11 * sin(a) }
        for (strength in listOf(.25f, Steady.CALM.strength, .72f)) {
            val pen = draw(Steady(strength = strength), loops)
            val tall = pen.middle().maxOf { pen.y(it) } - pen.middle().minOf { pen.y(it) }
            assertTrue("сила $strength: высота $tall из 22", tall > 20.5f)
        }
    }

    @Test fun cornerStaysSharp() {
        val hand = List(100) { it * .8f to 0f } + List(99) { 79.2f to (it + 1) * .8f }
        fun miss(corners: Float) = draw(Steady(strength = .8f, corners = corners), hand).let { pen -> (0 until pen.count).minOf { hypot(pen.x(it) - 79.2f, pen.y(it)) } }
        assertTrue("срезан на ${miss(.6f)}", miss(.6f) < 1f)
        assertTrue("должен скруглиться", miss(0f) > 2f)
    }

    @Test fun ropeCalmsBigWaves() {
        val hand = List(600) { it * .8f to 6 * sin(it * .8f * 2 * PI.toFloat() / 40) }
        val pen = draw(Steady(rope = true, strength = .7f), hand)
        assertTrue(pen.middle().maxOf { abs(pen.y(it)) } < 3f)
        // Отпустил перо — линия дотянута до него.
        assertEquals(hand.last().first, pen.x(pen.count - 1), .01f)
    }

    /** Написанное можно сгладить заново: из тех же замеров выходит то же самое. */
    @Test fun sameHandGivesSameLine() {
        val hand = List(300) { it * .9f to 5 * sin(it * .07f) + sin(it * .9f) * .4f }
        val pen = draw(Steady.CALM, hand)
        val raw = FloatArray(pen.count * 2) { if (it % 2 == 0) pen.handX(it / 2) else pen.handY(it / 2) }
        val again = PenStabilizer.again(raw, pen.line.copyOf(pen.count * 4), Steady.CALM)
        assertEquals(pen.count, again.count)
        for (i in 0 until pen.count) assertEquals(0f, hypot(pen.x(i) - again.x(i), pen.y(i) - again.y(i)), .2f)
    }

    @Test fun repeatedAndEmptyInputIsSafe() {
        val pen = PenStabilizer().apply { reset(Steady(strength = 1f, taper = 1f)) }
        repeat(5) { pen.add(3f, 4f, .5f, 1000f) }
        pen.finish()
        for (i in 0 until pen.count * 4) assertTrue(pen.line[i].isFinite())
        assertEquals(3f, pen.x(0), 0f); assertEquals(4f, pen.y(0), 0f)
        for (i in 1 until pen.count) assertTrue("время не растёт", pen.line[i * 4 + 3] > pen.line[i * 4 - 1])
    }
}
