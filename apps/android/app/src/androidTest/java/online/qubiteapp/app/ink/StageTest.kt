package online.qubiteapp.app.ink

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.stage.Easel
import online.qubiteapp.app.ink.stage.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Программа рисует на листе: песочница для её кода, стилус, один шаг отмены. */
@RunWith(AndroidJUnit4::class)
class StageTest : TabletTest() {
    /** Волна слева направо, которую рука вела бы [ms] мс. */
    private fun wave(y: Float, ms: Float = 500f) = InkStroke(PenKind.Pen, InkStroke.INK_COLOR, 3.2f, FloatArray(60 * 4) { val i = it / 4; when (it % 4) { 0 -> 160f + i * 11; 1 -> y + 9 * kotlin.math.sin(i * .5f); 2 -> .5f; else -> ms * i / 59 } })
    private val area = Box(140f, 100f, 840f, 900f)

    /** Строка за строкой, без сети и окна; зациклившуюся программу обрываем, и следующая рисует как ни в чём не бывало. */
    @Test fun easelRunsTheProgram() { runBlocking {
        val easel = checkNotNull(Easel.open(app)) { "песочницы нет" }
        assertEquals(400f, (easel.feed("size(400);").shapes.single() as Shape.Size).high)
        assertEquals(0, easel.feed("const a = [100, 100], b = at(a, 0, 300);").shapes.size)
        for (part in listOf("for (let i = 0; i < 3; i++) {", "  line(a, b, {color: blue});")) assertEquals("ждёт конца цикла", 0, easel.feed(part).shapes.size)
        assertEquals(3, easel.feed("}").shapes.size)
        val end = (easel.feed("line(a, b);").shapes.single() as Shape.Line).points; assertEquals(400f, end[end.size - 2], .5f)
        assertTrue("одна строка с ошибкой", easel.feed("nothing(1);").error.contains("nothing")); assertEquals("не мешает следующей", 1, easel.feed("circle(a, 40, {fill: orange});").shapes.size)
        // Как в Artist.picture, завершаем поток после if, который ещё может получить else.
        val pending = easel.feed("if ([typeof fetch, typeof XMLHttpRequest, typeof setTimeout, typeof window, typeof Android].every(t => t === 'undefined')) circle(a, 9);")
        assertEquals("", pending.error)
        assertTrue("ждёт возможного else", pending.shapes.isEmpty())
        val finished = easel.feed(null)
        assertEquals("", finished.error)
        assertEquals("ни сети, ни таймеров, ни моста", 1, finished.shapes.size)
        assertEquals(0, easel.feed("if (false) circle(a, 9);").shapes.size)
        assertEquals(0, easel.feed("else circle(a, 10);").shapes.size)
        assertEquals("выполнилась ветка else", 1, easel.feed(null).shapes.size)
        assertEquals("программа не ответила", easel.feed("while (true) {}").error); assertEquals(0, easel.feed("line(a, b);").shapes.size)
        checkNotNull(Easel.open(app)) { "вторая не открылась" }.use { assertEquals(1, it.feed("line([0, 0], [50, 50]);").shapes.size) }
    } }

    /** Человек пишет, пока рисуют: обоим не мешает, а отмена у каждого своя. */
    @Test fun drawingIsOneStep() = open(emptyList(), canvas = false) {
        on { val page = it.doc.pages[0]; it.view.stage.run { open(); aim(page, area) } }; shoot("r1-dumaet", 700)
        on { val page = it.doc.pages[0]; it.view.stage.add(page, List(8) { i -> wave(180f + i * 70) }) }; shoot("r2-vedet", 200)
        pen(line(width * .2f, height * .82f, width * .4f, height * .84f)); on { it.view.stage.end() }
        until("перо ушло", 40_000) { !on { it.view.stage.busy } }; shot("r3-gotovo"); assertEquals(9, items.size)
        on { it.doc.undo() }; assertTrue("свой штрих отдельно от рисунка: ${items.size}", items.size == 8 || items.size == 1); on { it.doc.undo() }; assertEquals(0, items.size)
        on { it.doc.redo(); it.doc.redo() }; assertEquals(9, items.size)
    }

    /** Отменили, не дождавшись, — остального не будет. */
    @Test fun undoStopsTheDrawing() = open(emptyList(), canvas = false) {
        on { val page = it.doc.pages[0]; it.view.stage.run { open(); aim(page, area); add(page, List(10) { i -> wave(150f + i * 60, 1_400f) }) } }
        until("первые линии на листе") { items.isNotEmpty() }; on { it.doc.undo() }; assertEquals(0, items.size); assertTrue(on { it.view.stage.unwanted })
        on { val page = it.doc.pages[0]; it.view.stage.add(page, listOf(wave(800f))); it.view.stage.end() }; until("сцена пуста") { !on { it.view.stage.busy } }; assertEquals(0, items.size)
    }

    @Test fun touchShowsTheRestAtOnce() = open(emptyList(), canvas = false) {
        val editor = on { it }
        val page = on { it.doc.pages[0] }
        on { it.view.stage.run { open(); aim(page, area); repeat(2) { add(page, List(60) { i -> wave(150f + i * 13, 1_500f) }) } } }
        // onActivity ждёт простоя очереди. На занятом эмуляторе к этому времени перо уже закончило.
        // Считаем штрихи и касаемся листа в одном кадре, без ожидания простоя между ними.
        var before = 0
        var after = 0
        until("рисует") {
            tools.runOnMainSync {
                before = page.items.size
                if (before in 1..119) {
                    val (x, y) = editor.view.toScreen(page, area.cx, area.top + 60)
                    tapInFrame(editor, x, y)
                    after = page.items.size
                }
            }
            before > 0
        }
        assertTrue("до касания нарисована только часть: $before", before in 1..119)
        assertEquals("коснулись — всё сразу", 120, after)
        assertEquals(120, items.size)
        on { it.view.stage.end() }; until("перо ушло") { !on { it.view.stage.busy } }
    }

    /** Лист, заведённый ради рисунка, уходит вместе с ним и возвращается с ним же. */
    @Test fun sheetComesAndGoesWithTheDrawing() = open(listOf(wave(300f)), canvas = false) {
        fun sheets() = on { it.doc.pages.size }
        on { val s = it.view.stage; s.open(); val page = s.sheet(it.doc.pages[0], Paper.Grid); s.aim(page, area); s.add(page, List(3) { i -> wave(200f + i * 80) }); s.end() }
        until("дорисовано", 40_000) { !on { it.view.stage.busy } }; assertEquals(2, sheets()); assertEquals(3, on { it.doc.pages[1].items.size })
        on { it.doc.undo() }; until("листа нет") { sheets() == 1 }; assertEquals("старое на месте", 1, items.size)
        on { it.doc.redo() }; assertEquals(2, sheets()); assertEquals(3, on { it.doc.pages[1].items.size })
        on { val s = it.view.stage; s.open(); s.sheet(it.doc.pages[1], Paper.Grid); s.end() }; until("чистый не остаётся") { sheets() == 2 && !on { it.view.stage.busy } }
        assertNotNull(on { it.doc.pages[1].items.firstOrNull() })
    }
}
