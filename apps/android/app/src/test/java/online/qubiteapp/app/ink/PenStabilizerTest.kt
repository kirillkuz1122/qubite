package online.qubiteapp.app.ink

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.PenStabilizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PenStabilizerTest {
    private val step = 4L // 240 Гц, как у пера

    @Test fun firstPointIsKept() {
        val pen = PenStabilizer().apply { reset(1f); add(12f, 34f, 1000) }
        assertEquals(12f, pen.x, 0f); assertEquals(34f, pen.y, 0f)
    }

    /** Медленная линия (30 dp/с) с дрожью ±1 dp: чем сильнее стабилизация, тем ровнее. */
    @Test fun slowTremorIsSmoothed() {
        fun roughness(strength: Float): Float {
            val pen = PenStabilizer().apply { reset(strength) }
            var worst = 0f
            for (i in 0..400) {
                pen.add(i * step * .03f, sin(i * .8f), i * step)
                if (i > 100) worst = maxOf(worst, abs(pen.y))
            }
            return worst
        }
        assertTrue(roughness(PenStabilizer.DEFAULT_STRENGTH) < .5f)
        assertTrue(roughness(1f) < .12f)
        assertTrue(roughness(1f) < roughness(.5f) && roughness(.5f) < roughness(.1f))
    }

    /** Быстрое перо (1500 dp/с) не убегает от линии дальше обещанного. */
    @Test fun fastLineDoesNotLagMoreThanPromised() {
        for (strength in listOf(.1f, PenStabilizer.DEFAULT_STRENGTH, .6f, 1f)) {
            val pen = PenStabilizer().apply { reset(strength) }
            var raw = 0f
            for (i in 0..300) { raw = i * step * 1.5f; pen.add(raw, 0f, i * step) }
            assertTrue("сила $strength: отстала на ${raw - pen.x}", raw - pen.x <= PenStabilizer.lagDp(strength) + .1f)
        }
    }

    /** Прямой угол с обычной скоростью письма остаётся углом. */
    @Test fun cornerIsKept() {
        val pen = PenStabilizer().apply { reset(PenStabilizer.DEFAULT_STRENGTH) }
        var nearest = Float.MAX_VALUE
        var i = 0L
        fun move(x: Float, y: Float) { pen.add(x, y, i++ * step); nearest = minOf(nearest, hypot(pen.x - 60f, pen.y)) }
        var x = 0f
        while (x < 60f) { move(x, 0f); x += .8f }
        repeat(3) { move(60f, 0f) }
        var y = 0f
        while (y < 60f) { move(60f, y); y += .8f }
        assertTrue("срезан на $nearest dp", nearest < 1f)
    }

    @Test fun repeatedTimestampsAreSafe() {
        val pen = PenStabilizer().apply { reset(.5f) }
        repeat(5) { pen.add(it.toFloat(), it.toFloat(), 1000) }
        assertTrue(pen.x.isFinite() && pen.y.isFinite())
    }
}
