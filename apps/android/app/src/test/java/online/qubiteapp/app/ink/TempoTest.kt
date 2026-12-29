package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.stage.Tempo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Перо Нейта: на короткое можно смотреть, длинное не задерживает. */
class TempoTest {
    /** Сколько займёт работа на [whole] мс живой руки, когда всё уже известно. */
    private fun lasts(whole: Float): Float { var left = whole; var speed = 1f; var time = 0f; while (left > 0) { speed = Tempo.ease(speed, Tempo.speed(left, open = false), 16f); left -= speed * 16; time += 16 }; return time }

    @Test fun shortIsCalmAndLongIsNotLong() {
        assertEquals("одна линия — с обычной скоростью", 1f, Tempo.speed(400f, open = false), 0f)
        val times = listOf(500f, 3_000f, 10_000f, 60_000f).map(::lasts)
        assertTrue("$times", times[0] in 400f..700f && times[1] < 2_200 && times[2] < 4_200 && times[3] < 8_000); assertTrue("два листа почерком", lasts(700_000f) < 17_000); assertTrue("больше работы — дольше", times.zipWithNext().all { (a, b) -> a < b })
    }

    /** Модель ещё пишет: рука идёт следом и не ждёт, пока соберётся очередь. */
    @Test fun handKeepsUpWithTheModel() {
        // Фигура в 350 мс живой руки приходит каждые 150 мс — вдвое быстрее, чем рисует человек.
        var left = 0f; var speed = 1f; var most = 0f
        for (tick in 0 until 1_500) { if (tick % 9 == 0) left += 350f; speed = Tempo.ease(speed, Tempo.speed(left, open = true), 16f); left = maxOf(0f, left - speed * 16); most = maxOf(most, left / speed) }
        assertTrue("отстаёт на $most мс", most < 1_400)
    }
}
