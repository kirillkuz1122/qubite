package online.qubiteapp.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.dev.Finger
import online.qubiteapp.app.dev.Frame
import online.qubiteapp.app.dev.Gesture
import online.qubiteapp.app.ink.engine.Taps
import online.qubiteapp.app.ink.screen.fenced
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Записи жестов для разработки: по ним видно, что понял бы лист. */
class GestureTest {
    /** [count] пальцев по кругу: были в [from] dp от середины, стали в [to]; ложатся через [gap] мс друг за другом. */
    private fun fingers(count: Int, from: Float, to: Float, gap: Int = 8, before: List<Frame> = emptyList(), spot: Float = 12f): Gesture {
        fun at(i: Int, r: Float) = Finger(i, 400 + r * cos(2 * PI.toFloat() * i / count), 500 + r * sin(2 * PI.toFloat() * i / count), spot, .5f, 1)
        val down = List(count) { n -> Frame(n * gap, 'd', n, List(n + 1) { at(it, from) }) }; val start = count * gap
        val move = List(20) { n -> Frame(start + n * 12, 'm', 0, List(count) { at(it, from + (to - from) * (n + 1) / 20) }) }
        val up = List(count) { n -> Frame(start + 260 + n * 10, 'u', n, List(count - n) { at(it + n, to) }) }
        return Gesture(before + down + move + up)
    }

    @Test fun pinchAndSpreadAreToldApart() {
        assertTrue("развели — вставить", fingers(3, 60f, 160f).judge() >= 1); assertTrue("свели — скопировать", fingers(3, 160f, 60f).judge() <= -1)
        assertEquals("двумя пальцами меняют масштаб", 0f, fingers(2, 60f, 200f).judge(), 0f); assertTrue("пальцы просто лежат", kotlin.math.abs(fingers(3, 100f, 104f).judge()) < 1)
        // Перо только что висело рядом: небольшому движению и руке, которая легла не разом, не верим.
        val pen = listOf(Frame(-40, 'h', -1, emptyList()))
        assertTrue(kotlin.math.abs(fingers(3, 100f, 125f, before = pen).judge()) < 1); assertTrue(fingers(3, 60f, 160f, before = pen).judge() >= 1)
        assertEquals("ладонь", 0f, fingers(3, 60f, 160f, before = pen, spot = 150f).judge(), 0f)
    }

    /** Как в записях с планшета Lenovo: два пальца, пара кадров и отмена без единого пальца. */
    @Test fun gestureTakenByTheTabletIsKnown() {
        val whole = fingers(3, 200f, 90f); val two = whole.frames.filter { it.what == 'd' }.take(2)
        fun taken(ms: Int) = Gesture(two + Frame(20, 'm', 0, two[1].fingers) + Frame(ms, 'c', 0, listOf(Finger(0, 0f, 0f, 0f, 1f, 0))))
        assertTrue(taken(28).stolen!!.apart > 100f); assertEquals("сам жест до листа не дошёл", 0f, taken(28).judge(), 0f)
        assertNull("отменило перо", taken(300).stolen); assertNull("дошёл целиком", whole.stolen)
    }

    /** Четырьмя пальцами касаются дольше, и рука чуть сжимается: это всё ещё касание. Щипок и удержание — нет. */
    @Test fun fourFingersTapIsForgiven() {
        assertNull(fingers(4, 150f, 138f, gap = 20).slip); assertEquals(Taps.Slip.Pinch, fingers(4, 160f, 80f).slip); assertEquals(Taps.Slip.Long, fingers(4, 150f, 150f, gap = 70).slip)
        assertEquals("двум пальцам столько не прощаем", Taps.Slip.Long, fingers(2, 100f, 100f, gap = 20).slip)
    }

    @Test fun gestureIsKeptAsItWas() {
        val one = fingers(3, 60f, 160f); assertEquals(3, one.most)
        val json = one.toJson(); assertEquals(one.frames.size, json.length())
        val third = json.getJSONArray(2); assertEquals("время, вид, палец и по шесть чисел на касание", 3 + 3 * 6, third.length()); assertEquals("d", third.getString(1)); assertEquals(1, third.getInt(8))
    }

    /** Схема знаками в ответе агента — отдельным блоком: в нём столбцы держатся ровно. */
    @Test fun codeInTheAnswerIsSeparate() {
        assertEquals(listOf("Вот схема:" to false, "какой?  какая?\n  шар  лента" to true, "Род одинаковый." to false), fenced("Вот схема:\n\n```\nкакой?  какая?\n  шар  лента\n```\n\nРод одинаковый."))
        assertEquals(listOf("просто текст" to false), fenced("просто текст")); assertEquals("ответ ещё идёт", listOf("x = 5" to true), fenced("```kotlin\nx = 5"))
    }
}
