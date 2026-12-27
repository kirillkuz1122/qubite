package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.hand.Glyph
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Pages
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Моим почерком»: буквы встают на строку, слова не рвутся, пропуски честно названы. */
class ScribeTest {
    /** Буква — рамка: строчная 30 × 30, прописная 40 × 60; снизу — строка. */
    private fun glyph(w: Float, h: Float) = Glyph(listOf(InkStroke(PenKind.Pen, 0, 2f, floatArrayOf(0f, -h, .5f, 0f, w, -h, .5f, 40f, w, 0f, .5f, 80f, 0f, 0f, .5f, 120f))), w)
    private val hand = ("абвгдежзийклмнопрстуфхцчшщъыьэюя".associate { it.toString() to listOf(glyph(30f, 30f), glyph(28f, 32f)) } + "АБВГДЗИКМНОПРСТУ0123456789".associate { it.toString() to listOf(glyph(40f, 60f)) })
    private fun scribe(neat: Boolean = true) = Scribe(hand, Scribe.Look(15f, neat))

    @Test fun lettersStandOnTheLineInOrder() {
        val row = scribe().write("дом")
        assertEquals(3, row.strokes.size)
        val boxes = row.strokes.map { listOf(it).box()!!.grown(-it.size) }
        assertTrue("на строке", boxes.all { kotlin.math.abs(it.bottom) < 1.5f })
        assertTrue("высота строчной — заказанная", boxes.all { it.height in 13f..18f })
        assertTrue("слева направо", boxes[0].right < boxes[1].left && boxes[1].right < boxes[2].left)
        assertTrue(row.width > boxes[2].right)
        // Одинаковые буквы — разные пробы.
        val same = scribe().write("оо").strokes; assertNotEquals(same[0].x(1) - same[0].x(0), same[1].x(1) - same[1].x(0), .3f)
    }

    @Test fun powersAndIndexesAreSmall() {
        val row = scribe().write("м²").strokes.map { listOf(it).box()!!.grown(-it.size) }
        assertTrue("степень выше и мельче", row[1].bottom < row[0].top + 9 && row[1].height < 25f)
        val low = scribe().write("м₀").strokes.map { listOf(it).box()!!.grown(-it.size) }; assertTrue("индекс ниже строки", low[1].bottom > 3f)
        assertEquals("x^(12) — две цифры в степени", 3, scribe().write("м^(12)").strokes.size)
    }

    @Test fun unknownLettersAreNamedAndSignsAreDrawn() {
        assertEquals(listOf("w", "ß"), scribe().missing("дом w — ß = «да»?".replace("?", "")))
        for (sign in "—–−-·•.…,:;=+<>≤≥≠≈→←↔«»\"'()/|*[]{}°√∞×÷%№#&~_") {
            val row = scribe().write(sign.toString())
            assertTrue("знак $sign", row.strokes.isNotEmpty() && row.width > 0 && row.strokes.all { s -> s.points.all(Float::isFinite) })
        }
        assertEquals("прописной Ж нет — строчная крупнее", 1, scribe().write("Ж").strokes.size); assertTrue(scribe().missing("Ж").isEmpty())
    }

    @Test fun fastHandLeansAndJoins() {
        val slow = scribe(true).write("дом").strokes.size; val fast = scribe(false).write("дом").strokes
        assertTrue("наклон вправо", fast.first().let { it.x(0) - it.x(3) > 1.5f }); assertTrue(fast.size >= slow)
    }

    @Test fun textFlowsOverLinesAndSheets() {
        val notes = Note.parse("# Закон Ома\nСила тока на участке цепи прямо пропорциональна напряжению\n- первый пункт\n- второй пункт")
        assertEquals(listOf(Note.Kind.Head, Note.Kind.Text, Note.Kind.Item, Note.Kind.Item), notes.map { it.kind })
        val pages = Pages(scribe(), scribe(), 15f).lay(notes) { n -> Pages.Place(50f, 400f, if (n == 0) 100f else 60f, 200f, 40f) }
        assertTrue("листов ${pages.size}", pages.size in 2..5)
        for (strokes in pages) { val b = strokes.box()!!; assertTrue("$b", b.left > 40f && b.right < 415f && b.top > 20f && b.bottom < 225f) }
        assertTrue("слова целиком", Pages(scribe(), scribe(), 15f).lay(listOf(Note(Note.Kind.Text, "дом дом"))) { Pages.Place(0f, 90f, 40f, 1_000f, 40f) }.single().map { listOf(it).box()!!.cy > 40f }.let { it.count { low -> low } == 3 })
    }
}
