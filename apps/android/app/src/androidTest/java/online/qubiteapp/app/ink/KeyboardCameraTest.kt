package online.qubiteapp.app.ink

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.screen.EditorActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Экранная клавиатура в боковом Нейте не уводит лист на первый или в пустоту: его точка, лист и масштаб на месте. */
@RunWith(AndroidJUnit4::class)
class KeyboardCameraTest : TabletTest() {
    private fun book(): String {
        val store = InkStore.of(app)
        val book = store.create("Проверка клавиатуры", false, Paper.Grid)
        val second = PageInfo.blank(2.0, Paper.Grid)
        val third = PageInfo.blank(3.0, Paper.Grid)
        store.update(book.id) { it.copy(pages = it.pages + second + third) }
        store.save(book.id, book.pages[0].id, Content(listOf(stroke(listOf(120f to 160f, 420f to 160f)))))
        store.save(book.id, second.id, Content(listOf(stroke(listOf(120f to 220f, 420f to 220f)))))
        store.save(book.id, third.id, Content(listOf(stroke(listOf(120f to 280f, 420f to 280f)))))
        return book.id
    }

    @Test fun keyboardInNeitKeepsTheSheetPointAndZoom() {
        val id = book()
        try {
            ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, id)).use { scenario ->
                told(name.methodName) {
                    Desk(scenario).run {
                        until("три листа открылись") {
                            on { it.view.width > 0 && it.doc.pages.size == 3 && it.doc.pages.all { page -> page.content != null } }
                        }
                        pause(600)
                        // Второй лист, приближение и сдвиг — как у человека.
                        on { it.view.showPage(1) }
                        pause(1_200)
                        fingers(2, width * .5f, height * .5f, 140f, 230f)
                        pause(300)
                        finger(width * .55f, height * .55f, width * .45f, height * .45f)
                        pause(600)
                        val sheet = on { it.doc.pages[1].info.id }
                        assertEquals("на втором листе", sheet, on { it.view.pageAt(width / 2f, height / 2f)?.info?.id })
                        val scale = on { it.view.scale }
                        val point = on { v -> v.doc.pages[1].let { v.view.ux(it, width / 2f) to v.view.uy(it, height / 2f) } }
                        val top = on { it.view.topInset }
                        assertTrue("верхняя панель учтена", top > 0)

                        // Открываем Нейт справа: вид с выбранным масштабом остаётся на месте.
                        press("Нейт, агент в тетради")
                        assertNotNull(see("Спроси Нейта"))
                        pause(800)
                        fun same(what: String) {
                            assertEquals("$what: масштаб", scale, on { it.view.scale }, 1e-4f)
                            assertEquals("$what: лист", sheet, on { it.view.pageAt(width / 2f, height / 2f)?.info?.id })
                            val now = on { v -> v.doc.pages[1].let { v.view.ux(it, width / 2f) to v.view.uy(it, height / 2f) } }
                            assertEquals("$what: точка по x", point.first, now.first, .5f)
                            assertEquals("$what: точка по y", point.second, now.second, .5f)
                        }
                        same("при открытой панели")

                        // Верхний ряд с safeDrawingPadding меряет себя вместе с клавиатурой и отдаёт её высоту как свою.
                        val keyboard = minOf(height - 1, top + height / 5)
                        on { it.view.topInset = keyboard }
                        pause(300)
                        same("клавиатура открыта")
                        assertNotNull("под серединой экрана лист, а не пустота", on { it.view.pageAt(width / 2f, height / 2f) })

                        // И разросшаяся на весь экран высота ряда (клавиатура ещё выше) — тоже не повод сбрасывать вид.
                        on { it.view.topInset = height }
                        pause(300)
                        same("клавиатура во весь экран")
                        assertNotNull("лист не пустая область", on { it.view.pageAt(width / 2f, height / 2f) })

                        // Клавиатуру убрали — остались на том же месте.
                        on { it.view.topInset = top }
                        pause(300)
                        same("клавиатура закрыта")

                        // Ручное перемещение по-прежнему двигает лист.
                        val x = on { v -> v.view.toScreen(v.doc.pages[1], 0f, 0f).first }
                        finger(width * .25f, height * .55f, width * .35f, height * .55f)
                        val moved = on { v -> v.view.toScreen(v.doc.pages[1], 0f, 0f).first }
                        assertTrue("лист едет пальцем: $x → $moved", moved > x + 20f)
                    }
                }
            }
        } finally {
            InkStore.of(app).forget(id)
        }
    }
}
