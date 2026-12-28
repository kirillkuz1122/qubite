package online.qubiteapp.app.ink

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.tour.Coach
import online.qubiteapp.app.ink.tour.Topics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Обучение: каждую пробу можно пройти, и лист сам замечает, что получилось. */
@RunWith(AndroidJUnit4::class)
class TourTest : TabletTest() {
    /** Единицы листа — на экран. */
    private fun Desk.at(x: Float, y: Float) = on { it.view.toScreen(it.doc.pages[0], x, y) }
    private fun Desk.wave(y: Float, from: Float = 250f, to: Float = 750f) = List(50) { at(from + (to - from) * it / 49, y + 40 * sin(it / 5f)) }
    private fun Desk.tick(x: Float, y: Float) = pen(at(x, y).let { listOf(it, it) })
    /** Всё, что лежит на листе, — углы на экране. */
    private fun Desk.all() = on { a -> checkNotNull(a.doc.pages[0].items.box()) }.let { at(it.left, it.top) to at(it.right, it.bottom) }
    /** Обвести всё и замереть. */
    private fun Desk.ring() {
        val (a, b) = all(); val x = (a.first + b.first) / 2; val y = (a.second + b.second) / 2; val w = (b.first - a.first) / 2 + 50; val h = (b.second - a.second) / 2 + 50
        pen(List(81) { val t = it * 2 * PI.toFloat() / 80; (x + w * 1.1f * cos(t)) to (y + h * 1.25f * sin(t)) }, hold = 900)
        until("обведённое выделилось") { on { it.view.selection != null } }; pause(500)
    }
    private fun Desk.zigzag() { val (a, b) = all(); pen(List(60) { val k = it / 59f; (a.first + (b.first - a.first) * k) to (if (it / 3 % 2 == 0) a.second - 6 else b.second + 6) }) }
    private fun Desk.kit(name: String) { press("Инструменты"); press(name) }
    /** Место подписи, которая начинается с [part]. */
    private fun place(part: String): Rect {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? = if (n == null) null else n.takeIf { it.isVisibleToUser && it.contentDescription?.startsWith(part) == true } ?: (0 until n.childCount).firstNotNullOfOrNull { find(n.getChild(it)) }
        return Rect().also(checkNotNull(find(screen())) { "нет «$part»" }::getBoundsInScreen)
    }

    /** Как человек выполнил бы каждую пробу. Счёт на листе здесь пропускаем: рукой по осям цифры не написать. */
    private fun Desk.ways(): Map<String, () -> Unit> = mapOf(
        "write" to { pen(wave(300f)); pause(1_000); finger(width * .5f, height * .55f, width * .5f, height * .35f) },
        "pens" to { press("Маркер"); pen(wave(370f)); press("Маркер") },
        "steady" to { press("Стабилизация"); pen(wave(300f)) },
        "colors" to { val row = place("Голубой"); finger(row.exactCenterX() + 60, row.exactCenterY(), row.exactCenterX() - 90, row.exactCenterY(), ms = 500); pen(wave(300f)) },
        "undo" to { val (a, b) = all(); pen(line(a.first, b.second + 30, b.first, b.second + 34)); pause(500); fingers(2, width * .5f, height * .3f, 60f, 60f); pause(700); fingers(3, width * .5f, height * .3f, 70f, 70f) },
        "button" to { press("Ластик"); zigzag() },
        "scribble" to { zigzag() },
        "eraser" to { press("Ластик"); zigzag() },
        "select" to { ring() },
        "move" to {
            ring(); val (a, b) = all(); val x = (a.first + b.first) / 2; val y = (a.second + b.second) / 2; pen(line(x, y, x + 60, y + 90)); pause(700)
            val (_, c) = all(); pen(line(c.first, c.second, c.first + 120, c.second + 70))
        },
        "pinch" to { ring(); fingers(3, width * .5f, height * .35f, 260f, 70f); pause(700); fingers(3, width * .5f, height * .5f, 70f, 260f) },
        "line" to { ring(); press("Линия: толщина, плавность, нажим"); val row = place("Толщина:"); finger(row.left + row.width() * .4f, row.exactCenterY(), row.left + row.width() * .8f, row.exactCenterY(), ms = 500) },
        "marks" to { ring(); press("Копия") },
        "hold" to { val (x, y) = at(500f, 320f); pen(circle(x, y, height * .12f), hold = 900) },
        "shapes" to { press("Фигуры"); pen(at(350f, 250f).let { (x, y) -> line(x, y, x + 260, y + 160) }); tick(800f, 500f) },
        "fill" to { press("Заливка"); tick(500f, 420f) },
        "pick" to { val (x, y) = at(500f, 340f); tap(x, y, hold = 800) },
        "rule" to { kit("Линейка"); pen(at(320f, 330f).let { (x, y) -> line(x, y, x + 400, y) }) },
        "mirror" to { kit(Symmetry.Sides.title); pen(at(560f, 300f).let { (x, y) -> circle(x + 60, y, 60f) }) },
        "layers" to { press("Слои"); press("Скрыть слой") },
        "ask" to { ring(); press("Реши") },
        "type" to { press("Текст"); tick(400f, 300f); type("Текст на листе", "Привет"); press("Готово") },
        "insert" to { press("Вставить"); press("График по формуле"); type("y = a·x² + b", "y = x", top = true); press("Построить") },
        "tape" to { kit("Лента"); val (a, b) = all(); val y = (a.second + b.second) / 2; pen(line(a.first - 10, y, b.first + 10, y)); pause(700); tap((a.first + b.first) / 2, y) },
        "laser" to { kit("Лазерная указка"); pen(wave(380f), hold = 700) },
        "loupe" to { kit("Окно для мелкого письма"); pen(wave(250f)) },
        "sides" to { val y = height * .55f; finger(width * .3f, y, width * .6f, y); pause(500); finger(width * .25f, y, width * .02f, y, ms = 200); pause(700); finger(width * .7f, y, width * .4f, y) },
    )

    @Test fun everyLessonCanBeTried() {
        settings.learnt = emptyList(); val books = InkStore.of(app).notebooks.value.size; val pen = settings.pen; val palette = settings.palette.name; val color = settings.color()
        ActivityScenario.launch<EditorActivity>(EditorActivity.practice(app, Coach.TRIED.first().key)).use { scenario -> told(name.methodName) { Desk(scenario).run {
            until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }
            val ways = ways(); val failed = ArrayList<String>()
            for ((i, topic) in Coach.TRIED.withIndex()) {
                assertNotNull("«${topic.title}» не открылся", see("${i + 1} из ${Coach.TRIED.size}", 15_000)); pause(1_200)
                val way = ways[topic.key]
                if (i % 5 == 1) shot("o1-${topic.key}")
                if (way == null) { press("Пропустить"); continue }
                // Одна неудача не прячет остальные.
                val trouble = try { way(); if (see("Получилось!", 12_000) == null) "не заметил, что получилось" else null } catch (error: AssertionError) { error.message } catch (error: IllegalStateException) { error.message }
                if (trouble != null) { failed += "${topic.key}: $trouble"; shoot("o-net-${topic.key}") } else if (i % 5 == 2) shot("o2-${topic.key}")
                if (i < Coach.TRIED.lastIndex) press(if (trouble == null) "Дальше" else "Пропустить", top = true)
            }
            assertEquals("пробы, которые не прошли", emptyList<String>(), failed)
        } } }
        assertTrue("запомнил пройденное: ${settings.learnt}", settings.learnt.size >= Coach.TRIED.size - 1)
        assertEquals("настоящие настройки не тронуты", listOf(pen, palette, color), listOf(settings.pen, settings.palette.name, settings.color()))
        assertEquals("лишних рисунков не появилось", books, InkStore.of(app).notebooks.value.size)
    }

    /** Все уроки листаются, и у каждого своя картинка. */
    @Test fun everyLessonShowsItself() = open(emptyList(), canvas = false) {
        press("Ещё"); press("Как это работает"); assertNotNull(see("Все значки")); shot("o0-uroki")
        for (topic in Topics.all.drop(1).take(4)) { press("Дальше", top = true); assertNotNull(topic.title, see("Показывает: ${topic.title}")) }
        press("Все значки"); assertNotNull(see("Над листом")); shot("o0-znachki"); press("Закрыть", top = true)
    }
}
