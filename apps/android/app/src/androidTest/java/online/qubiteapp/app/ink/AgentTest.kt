package online.qubiteapp.app.ink

import androidx.test.ext.junit.runners.AndroidJUnit4
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.view.Stickers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Нейт в тетради: панель справа, просьбы в одно касание, вся тетрадь словами; и наклейки. Модель поддельная, сервер настоящий. */
@RunWith(AndroidJUnit4::class)
class AgentTest : ServerTest() {
    private fun ask(text: String) { type("Спроси Нейта", text); press("Спросить") }
    private fun printed(text: String, y: Float) = TextBox(text, 24f, InkStroke.INK_COLOR, Frame.of(Box(60f, y, 700f, y + 60f)))
    /** Задача на двух листах: напечатанное агент узнаёт словами, написанное — картинкой. */
    private fun book(store: InkStore): String {
        val book = store.create("Физика", false, Paper.Grid); val second = PageInfo.blank(2.0, Paper.Grid)
        store.save(book.id, book.pages[0].id, Content(listOf(printed("Закон Гука: F = k · x", 80f), printed("Пружина k = 200 Н/м растянута на 3 см. Найти силу", 180f), stroke(List(60) { (80f + it * 8) to (330f + it % 5 * 9f) }), stroke(List(60) { (80f + it * 8) to (420f + it % 7 * 6f) }))))
        store.update(book.id) { it.copy(pages = it.pages + second) }
        store.save(book.id, second.id, Content(listOf(printed("Второй закон Ньютона: F = m · a", 80f))))
        return book.id
    }
    private fun Desk.lasso() { settings.tool = Tool.Lasso; val box = items.filterIsInstance<InkStroke>().box()!!; val (a, b) = on { v -> (box.left - v.view.ux(v.doc.pages[0], 0f)) * v.view.scale to (box.top - v.view.uy(v.doc.pages[0], 0f)) * v.view.scale }
        val w = box.width * on { it.view.scale }; val h = box.height * on { it.view.scale }
        pen(listOf(a - 30 to b - 24, a + w + 30 to b - 24, a + w + 30 to b + h + 24, a - 30 to b + h + 24, a - 30 to b - 20)); assertEquals(2, on { it.view.selection?.items?.size }) }

    @Test fun neitKnowsTheWholeNotebook() {
        assumeTrue("нет сервера рядом", server())
        enter(Person("kirill@qubite.test")); val store = InkStore.of(app); val id = book(store)
        edit(id) {
            press("Нейт, агент в тетради"); assertNotNull(see("Я Нейт")); shot("n1-neit")
            press("О чём тетрадь"); assertNotNull("думает", see("О чём тетрадь"))
            assertNotNull("знает словами оба листа", heard("Это про пружину: картинки нет, листов в тетради 2, прошлых реплик 0.")); shot("n2-otvet")
            // Перо пишет, пока панель открыта: лист отъехал, а не закрыт.
            val was = items.size; settings.tool = Tool.Write; pen(line(width * .2f, height * .7f, width * .4f, height * .72f)); assertEquals(was + 1, items.size)
            ask("а почему?"); assertNotNull("помнит разговор и смотрит на лист", heard("вижу лист, листов в тетради 2, прошлых реплик 1"))
            ask("поставь дело"); assertNotNull("главный агент ответил", heard("Готово: дело «Решить № 5 про пружину» в Планере.")); shot("n3-poruchenie")
            press("Закрыть панель"); assertTrue(gone("Спроси Нейта"))
        }
        // Разговор живёт рядом с тетрадью.
        edit(id) { press("Нейт, агент в тетради"); assertNotNull("разговор на месте", heard("прошлых реплик 1")); press("Начать разговор заново"); assertNotNull(see("Я Нейт")) }
        store.forget(id)
    }

    @Test fun oneTapOnTheSelection() {
        assumeTrue("нет сервера рядом", server())
        enter(Person("kirill@qubite.test")); val store = InkStore.of(app); val id = book(store)
        edit(id) {
            lasso(); for (label in listOf("Нейт", "Цвет выделенного", "Копия", "Удалить")) assertNotNull(label, see(label)); shot("n4-vydeleno")
            press("Нейт"); for (label in listOf("Реши", "Проверь", "Подскажи", "Объясни", "Спросить…")) assertNotNull(label, see(label)); shot("n4b-neit-menu")
            press("Реши"); assertNotNull("говорит про обведённое", heard("вижу обведённое")); assertNotNull(see("Говорим про обведённое")); shot("n5-reshil")
            press("Проверь"); assertNotNull(heard("200 · 0,03 = 6, а не 60")); shot("n6-proveril")
            assertEquals("пометки — своим слоем", listOf("Слой 1", "Проверка"), on { it.doc.pages[0].content!!.layers.map { l -> l.name } })
            press("Подскажи"); assertNotNull(see("Вспомни, как сила связана с удлинением."))
            press("На лист"); until("ответ на листе") { items.any { it is TextBox && it.text.startsWith("Вспомни") } }
            press("Говорить про всю тетрадь"); assertNotNull(see("О чём тетрадь"))
        }
        store.forget(id)
    }

    /** «Нарисуй»: линии идут, пока программа ещё пишется; схема, таблица и график — следом; всё это — один шаг отмены. */
    @Test fun neitDrawsOnTheSheet() {
        assumeTrue("нет сервера рядом", server())
        enter(Person("kirill@qubite.test")); val store = InkStore.of(app); val id = book(store)
        edit(id) {
            val had = items.size; fun all() = on { it.doc.pages.flatMap { page -> page.items } }
            press("Нейт, агент в тетради"); ask("нарисуй пружину"); assertNotNull("сразу говорит, что делает", heard("Рисую, как растягивается пружина.")); shoot("n7-dumaet", 0)
            until("линии идут, пока он пишет", 60_000) { items.size > had + 6 }; shoot("n8-risuet", 0)
            assertNotNull(see("Рисую: Пружина", 100) ?: see("Пружина", 60_000)); for (label in listOf("Закон Гука", "Что здесь что", "График y = 2x")) assertNotNull(label, see(label, 60_000))
            until("перо ушло", 90_000) { !on { it.view.stage.busy } }; shot("n9-narisoval")
            val made = all(); assertTrue("заливка, схема, таблица и график", made.any { it is Area } && made.any { it is Scheme } && made.any { it is Table } && made.any { it is Graph })
            assertEquals("не поместилось — новый лист", 3, on { it.doc.pages.size }); assertTrue("своё не тронуто", on { it.doc.pages[2].items.size } == 1)
            press("Что здесь что"); pause(900); shot("n10-pokazal")
            press("Отменить"); until("одним шагом, вместе с листом") { all().size == had + 1 && on { it.doc.pages.size } == 2 }
        }
        store.forget(id)
    }

    /** Несколько дел и два круга: посчитал программой и ответил, провёл маркером по словам, написал на листе. */
    @Test fun neitCountsMarksAndWrites() {
        assumeTrue("нет сервера рядом", server())
        enter(Person("kirill@qubite.test")); val store = InkStore.of(app); val id = book(store)
        edit(id) {
            val had = items.size
            press("Нейт, агент в тетради"); ask("посчитай программой сумму от 1 до 100"); assertNotNull(heard("Посчитал: 5050")); assertNotNull("продолжил сам", heard("Вышло 5050."))
            ask("выдели главное"); until("маркер на листе", 40_000) { items.any { it is InkStroke && it.pen == PenKind.Highlighter } }
            until("перо ушло", 40_000) { !on { it.view.stage.busy } }; assertNotNull(heard("Выделил: «закон гука")); shot("n11-vydelil")
            val line = items.filterIsInstance<InkStroke>().single { it.pen == PenKind.Highlighter }; val words = items.filterIsInstance<TextBox>().first(); assertTrue("по словам: ${line.bounds} — ${words.bounds}", line.bounds.touches(words.bounds) && line.bounds.width < 500f)
            val before = items.size; ask("напиши закон"); assertNotNull(heard("Написал: Закон Гука", 60_000)); until("перо ушло", 40_000) { !on { it.view.stage.busy } }; assertTrue("почерком или печатно", items.size > before)
            press("Отменить"); press("Отменить"); until("каждый ответ — свой шаг") { items.size == had }
        }
        store.forget(id)
    }

    /** Без сети и входа панель не молчит: говорит, что случилось, а вычисление считает сама. */
    @Test fun neitWorksWithoutTheServer() = open(listOf(stroke(circle(300f, 300f, 90f))), canvas = false) {
        press("Нейт, агент в тетради"); ask("2+2*2"); assertNotNull(heard("6")); assertNull(node("Нет связи с Qubite. Спроси ещё раз, когда появится сеть."))
    }

    // ------------------------------------------------------------ наклейки

    @Test fun stickersAreOneTapAway() = open(listOf(stroke(circle(300f, 300f, 90f))), canvas = false) {
        settings.stickers = emptyList()
        press("Вставить"); press("Наклейки и украшения"); assertNotNull(see("Помощники")); assertNotNull(see("Нейт")); shot("k1-nakleiki")
        press("Пометки"); press("Верно"); until("наклейка на листе") { items.size == 2 }
        val put = items.last() as Picture; assertTrue("файл в тетради", on { it.doc.files }.resolve(put.file).exists()); assertEquals(listOf("done"), settings.stickers)
        assertTrue("размером с пятую часть листа: ${put.frame.width}", put.frame.width in 60f..220f)
        press("Вставить"); press("Наклейки и украшения"); assertNotNull(see("Недавние")); press("Верно"); until("вторая такая же") { items.size == 3 }
        assertEquals("файл один", put.file, (items.last() as Picture).file)
    }

    /** Все наклейки на листах: смотрим глазами. */
    @Test fun allStickersOnTheSheet() {
        val store = InkStore.of(app); val book = store.create("Наклейки", false, Paper.Grid)
        val groups = Stickers.groups(app); assertTrue("разделов ${groups.size}, наклеек ${groups.sumOf { it.all.size }}", groups.size == 6 && groups.sumOf { it.all.size } > 80)
        val sheets = groups.flatMap { it.all }.let { all -> assertEquals("имена не повторяются", all.size, all.map { it.name }.toSet().size); all }
        val pages = ArrayList<List<InkItem>>(); var now = ArrayList<InkItem>(); var x = 30f; var y = 30f; var high = 0f
        for (one in sheets) {
            if (x + one.width > 980f) { x = 30f; y += high + 16f; high = 0f }
            if (y + one.height > 1_390f) { pages += now; now = ArrayList(); x = 30f; y = 30f; high = 0f }
            now += Picture(one.save(store.files(book.id)), Frame.of(Box(x, y, x + one.width, y + one.height))); x += one.width + 16f; high = maxOf(high, one.height)
        }
        pages += now
        val more = pages.drop(1).mapIndexed { n, _ -> PageInfo.blank(n + 2.0, Paper.Grid) }; store.update(book.id) { it.copy(pages = it.pages + more) }
        store[book.id]!!.pages.zip(pages) { page, items -> store.save(book.id, page.id, Content(items)) }
        for (n in pages.indices) edit(book.id) { on { it.view.showPage(n); it.view.fitWidth() }; pause(900); on { it.view.showPage(n) }; shot("k2-vse-$n") }
        store.forget(book.id)
    }
}
