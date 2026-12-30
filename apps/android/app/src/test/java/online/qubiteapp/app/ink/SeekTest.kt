package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.agent.Said
import online.qubiteapp.app.ink.agent.Seek
import online.qubiteapp.app.ink.model.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Маркер Нейта: слова с листа находятся там, где они написаны. */
class SeekTest {
    private val sheet = listOf("Закон Гука", "Сила упругости пропорциональна", "удлинению пружины: F = k·x", "k — жёсткость, Н/м", "Задача 5. x = 3 см").mapIndexed { n, text -> Said(text, Box(100f, 100f + n * 60, 100f + text.length * 10, 140f + n * 60)) }
    private fun rows(phrase: String) = Seek.find(phrase, sheet).map { ((it.top - 100) / 60).toInt() }

    @Test fun wordsAreFoundWhereTheyStand() {
        assertEquals(listOf(0), rows("Закон Гука")); assertEquals(Box(100f, 100f, 200f, 140f), Seek.find("закон гука.", sheet).single())
        assertEquals("перешло на другую строку", listOf(1, 2), rows("Сила упругости пропорциональна удлинению"))
        val formula = Seek.find("F = kx", sheet).single(); assertTrue("только формула: $formula", formula.left in 285f..295f && formula.right > 355f)
        assertEquals(listOf(3), rows("жесткость")); assertEquals("слово целиком", 100f + 4 * 10, Seek.find("жёсткост", sheet).single().left, .5f)
    }

    /** Рукопись читает программа: буква-другая бывает не та. */
    @Test fun misreadLettersDoNotMatter() { assertEquals(listOf(1), rows("Сила упрутости пропорцональна")); assertEquals(listOf(4), rows("Задача 5: x=3см")) }

    @Test fun strangeWordsAreNotFound() { for (phrase in listOf("Закон Ома", "ma", "x", "", "напряжённость электрического поля", "ил")) assertEquals(phrase, emptyList<Int>(), rows(phrase)) }

    /** Перенос с короткой строки на более длинную не падает и находит обе строки. */
    @Test fun crossLineShortToLongDoesNotCrash() {
        val lines = listOf(
            Said("Закон", Box(100f, 100f, 150f, 140f)),
            Said("сохранения энергии", Box(100f, 160f, 280f, 200f)),
        )
        val boxes = Seek.find("Закон сохранения энергии", lines)
        assertEquals(2, boxes.size)
        // Короткая фраза (< 5 знаков) обрывается посреди слова на второй строке — не ложное срабатывание.
        val partial = listOf(Said("а", Box(0f, 0f, 20f, 20f)), Said("бвгд", Box(0f, 30f, 80f, 50f)))
        assertEquals(emptyList<Box>(), Seek.find("а б", partial))
    }
}
