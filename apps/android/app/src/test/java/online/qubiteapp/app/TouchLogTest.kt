package online.qubiteapp.app

import online.qubiteapp.app.dev.TouchLog
import online.qubiteapp.app.dev.TouchLog.Touch
import online.qubiteapp.app.dev.TouchLog.Who
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Живой экран касаний говорит, уживаются ли на этом планшете перо и палец. */
class TouchLogTest {
    private val finger = Touch(0, Who.Finger); private val pen = Touch(5, Who.Pen, .4f)

    @Test fun penTakesTheFinger() {
        for (cancelled in listOf(true, false)) {
            val log = TouchLog(); log.down(1_000, finger); assertNull(log.taken)
            log.hover(1_600, leaves = false); if (cancelled) log.cancel(1_612) else log.up(1_612, finger)
            assertEquals(12L, log.taken); assertFalse(log.together); assertEquals(0, log.stolen)
            assertTrue(log.lines.last().loud); assertEquals("0,612", log.clock(log.lines.last()))
        }
    }

    @Test fun bothAreSeen() {
        val log = TouchLog(); log.down(1_000, finger); for (t in 1_100L..1_600 step 10) log.hover(t, leaves = false)
        log.up(1_605, finger); assertEquals(-1L, log.taken)
        log.down(1_610, pen); log.down(1_650, finger); assertTrue("палец при пере", log.together); assertTrue(log.lines.none { it.loud })
    }

    /** Три пальца без пера и отмена — жест системы. */
    @Test fun systemTakesThreeFingers() {
        val log = TouchLog(); repeat(3) { log.down(1_000L + it * 6, Touch(it, Who.Finger)) }; log.cancel(1_030)
        assertEquals(3, log.most); assertEquals(1, log.stolen); assertNull(log.taken)
    }
}
