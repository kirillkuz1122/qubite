package online.qubiteapp.app.ink

import kotlin.math.abs
import online.qubiteapp.app.ink.engine.Landing
import online.qubiteapp.app.ink.engine.Stolen
import online.qubiteapp.app.ink.engine.Trio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Щипок тремя пальцами: засчитан с первого раза, но ни касание, ни ладонь за него не сойдут. */
class TrioTest {
    private fun trio(careful: Boolean = false, vararg spread: Float) = Trio(40f).apply { start(careful); for (s in spread) move(3, 0f, 0f, s) }

    @Test fun smallSpreadIsEnoughWithoutThePen() {
        assertTrue(trio(false, 100f, 108f, 117f).pull >= 1); assertTrue(trio(false, 200f, 190f, 165f).pull <= -1)
        assertTrue("касание тремя пальцами дрожит", abs(trio(false, 100f, 104f, 98f).pull) < Trio.SEEN)
        // Пальцы вместе: дрожь в несколько точек — не щипок, хотя размах «вырос вдвое».
        assertEquals(0f, trio(false, 10f, 22f, 38f).pull, .001f)
    }

    @Test fun palmBesideThePenNeedsMore() {
        assertTrue(trio(true, 200f, 235f).pull < 1); assertTrue(trio(true, 200f, 160f).pull > -1)
        assertTrue(trio(true, 100f, 140f).pull >= 1); assertTrue(trio(true, 200f, 130f).pull <= -1)
    }

    /** Пальцы ложатся и отрываются вразнобой: размах скачет, а раздвинуто столько же. */
    @Test fun fingersComeAndGo() {
        val trio = trio(false, 100f, 110f)
        trio.move(4, 0f, 0f, 160f); assertEquals(1.1f, trio.ratio, .001f)
        trio.move(4, 0f, 0f, 176f); assertEquals(1.21f, trio.ratio, .001f)
        assertTrue("один оторвался раньше", trio.holds(2)); trio.move(2, 0f, 0f, 90f); assertEquals(1.21f, trio.ratio, .001f)
        trio.move(2, 0f, 0f, 99f); assertTrue(trio.pull > 1); assertFalse(trio.holds(1))
        assertFalse("ещё не щипок — двумя пальцами двигают лист", trio(false, 100f, 102f).holds(2))
        trio.start(false); assertFalse(trio.on); assertEquals(0f, trio.pull, 0f)
    }

    /** Три пальца почти разом планшет забирает себе: лист видит два и отмену. Поздняя отмена — перо или край экрана, а не щипок. */
    @Test fun pinchTakenByTheTabletIsStillAPinch() {
        val two = listOf(Landing(1_000, 100f, 200f), Landing(1_012, 300f, 200f)); val at = Stolen.place(two, 1_030)!!
        assertEquals(200f, at.x, 0f); assertEquals(200f, at.y, 0f); assertEquals("пальцы от середины", 100f, at.apart, 0f)
        assertNull("отменили позже", Stolen.place(two, 1_200)); assertNull("один палец", Stolen.place(two.take(1), 1_010))
    }
}
