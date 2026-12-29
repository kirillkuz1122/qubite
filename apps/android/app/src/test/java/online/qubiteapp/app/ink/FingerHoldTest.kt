package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.engine.FingerHold
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Пока держу палец»: инструмент возвращается, когда палец убрали, а не когда его отобрал планшет. */
class FingerHoldTest {
    private fun held() = FingerHold().apply { begin() }

    @Test fun fingerGoesAndToolComesBack() {
        val hold = held(); assertTrue(hold.on); assertFalse("палец виден — время не решает", hold.doubtful)
        hold.lifted(1_000, cancelled = false); assertTrue("вдруг это подходит перо", hold.check(1_200, writes = false))
        assertFalse(hold.check(1_400, writes = false))
    }

    /** Lenovo: перо подошло — палец отменён, хотя лежит. Стираем в несколько движений, убрали перо — вернулось прежнее. */
    @Test fun tabletTakesTheFingerWhenThePenComes() {
        for (cancelled in listOf(true, false)) {
            val hold = held()
            hold.lifted(1_000, cancelled); hold.pen(1_040); assertTrue(hold.check(1_800, writes = true))
            hold.pen(2_000); assertTrue("подняли между движениями", hold.check(2_700, writes = false)); hold.pen(2_750)
            assertTrue(hold.check(3_600, writes = false)); assertFalse("перо убрали", hold.check(3_700, writes = false))
        }
        // Перо успело показаться раньше отмены.
        val hold = held(); hold.pen(1_000); hold.lifted(1_008, cancelled = false); assertTrue(hold.check(1_700, writes = false))
    }

    /** Планшет, который отдаёт и перо, и палец: поднял палец — сразу прежний инструмент. */
    @Test fun bothAreSeen() {
        val hold = held(); for (t in 1_000L..2_000 step 10) hold.pen(t)
        hold.lifted(2_005, cancelled = false); assertFalse(hold.on)
    }
}
