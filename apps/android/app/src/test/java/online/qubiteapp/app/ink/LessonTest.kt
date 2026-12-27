package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Повтор и описание урока. */
class LessonTest {
    /** Штрих длиной [long] мс, законченный в [born]. */
    private fun stroke(born: Long, long: Int, n: Int = 11) = InkStroke(PenKind.Pen, 0, 3f, FloatArray(n * 4) { val i = it / 4; when (it % 4) { 0 -> i * 10f; 1 -> 0f; 2 -> .5f; else -> long * i / (n - 1f) } }, place = Place(born = born))

    @Test fun replaySkipsPausesAndKeepsTheOrder() {
        val a = stroke(10_000, 500); val b = stroke(70_000, 400); val c = stroke(70_600, 300); val old = stroke(0, 200)
        val line = Timeline(listOf(c, a, old, b))
        assertEquals(listOf(old, a, b, c), line.entries.map { it.item })
        val (first, second, third) = line.entries.drop(1)
        assertEquals(0L to 500L, first.from to first.to)
        assertEquals("минута паузы стала короткой", 1_200L to 1_600L, second.from to second.to)
        assertEquals("короткая пауза — как была", 1_900L to 2_200L, third.from to third.to)
        assertEquals(2_200L, line.length)
        // В середине второй линии: первая готова, третьей ещё нет.
        assertEquals(1f, line.part(first, 1_400, false)); assertEquals(.5f, line.part(second, 1_400, false), .01f); assertEquals(0f, line.part(third, 1_400, false)); assertEquals("без времени — всегда", 1f, line.part(line.entries[0], 0, false))
        // По часам урока.
        assertEquals(.5f, line.part(second, 69_800, true), .01f); assertEquals(0f, line.part(third, 69_800, true))
        val half = Timeline.begun(b, .5f); assertEquals(6, half.count); assertEquals(b.x(5), half.x(5), 0f)
    }

    @Test fun mirroredLinesPlayTogether() {
        val one = stroke(5_000, 1_000); val two = stroke(5_000, 1_000)
        val line = Timeline(listOf(one, two))
        assertEquals(1_000L, line.length); assertTrue(line.entries.all { it.from == 0L && it.to == 1_000L })
        assertEquals("текст — сразу", 0L, Timeline(listOf(TextBox("а", 18f, 0, Frame(0f, 0f, 10f, 10f), place = Place(born = 9)))).length)
        assertEquals(0L, Timeline(emptyList()).length)
    }

    @Test fun lessonSurvivesSaving() {
        val lesson = Lesson("l1", 3, "a.m4a", 1_000, 60_000, "Закон Ома", listOf(Lesson.Mark(5_000, "p")), listOf(Lesson.Said(0, "Сила тока \"I\""), Lesson.Said(40_000, "")), Lesson.Summary(listOf("U = I·R"), listOf("Ом" to "единица"), "№ 5", listOf("Что такое R?")))
        assertEquals(lesson, Lesson.of(JSONObject(lesson.toJson().toString())))
        assertEquals(lesson.copy(summary = null), Lesson.of(JSONObject(lesson.copy(summary = null).toJson().toString())))
        assertNull("чужой json", Lesson.of(JSONObject("{\"kind\":\"other\"}"))); assertEquals(61_000, lesson.end)
    }
}
