package online.qubiteapp.app.ink

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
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
import online.qubiteapp.app.ink.screen.shown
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
        pen(List(81) { val t = it * 2 * PI.toFloat() / 80; (x + w * 1.1f * cos(t)) to (y + h * 1.25f * sin(t)) }, hold = 1_300)
        until("обведённое выделилось") { on { it.view.selection != null } }; pause(500)
    }
    private fun Desk.zigzag() { val (a, b) = all(); pen(List(60) { val k = it / 59f; (a.first + (b.first - a.first) * k) to (if (it / 3 % 2 == 0) a.second - 6 else b.second + 6) }) }
    private fun Desk.kit(name: String) { press("Инструменты"); press(name) }
    /** Зажать кнопку, довести до пункта выпавшего списка и отпустить. */
    private fun Desk.choose(button: String, item: String) {
        val from = checkNotNull(see(button)).let { Rect().also(it::getBoundsInScreen) }; var to = from; val start = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) { val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }; tools.uiAutomation.injectInputEvent(e, true); e.recycle() }
        send(MotionEvent.ACTION_DOWN, from.exactCenterX(), from.exactCenterY())
        try {
            until("список под кнопкой «$button»") { node(item, top = true)?.let { n -> to = Rect().also(n::getBoundsInScreen); to.top > from.bottom - 20 } == true }; SystemClock.sleep(700)
            node(item, top = true)?.getBoundsInScreen(to)
            for (i in 1..12) { SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, from.exactCenterX() + (to.exactCenterX() - from.exactCenterX()) * i / 12, from.exactCenterY() + (to.exactCenterY() - from.exactCenterY()) * i / 12) }
            SystemClock.sleep(250); if (button == "Ручка") shoot("o3-spisok-$item", 0)
        } finally { send(MotionEvent.ACTION_UP, to.exactCenterX(), to.exactCenterY()) }
        tools.waitForIdleSync(); SystemClock.sleep(700)
    }
    /** Пером ведут кривую линию, а второй рукой прижимают палец. */
    private fun Desk.second() {
        val (x, y) = at(350f, 420f); val path = List(30) { (x + it * 14f) to (y - it * 5f + 9 * sin(it * 1.3f)) }; val hand = at(180f, 250f)
        touch(MotionEvent.ACTION_DOWN, listOf(path[0]), MotionEvent.TOOL_TYPE_STYLUS); for (p in path.drop(1)) touch(MotionEvent.ACTION_MOVE, listOf(p), MotionEvent.TOOL_TYPE_STYLUS)
        touch(MotionEvent.ACTION_POINTER_DOWN, listOf(path.last(), hand), MotionEvent.TOOL_TYPE_STYLUS, 1, MotionEvent.TOOL_TYPE_FINGER)
        val end = path.last().let { (a, b) -> a + 160 to b + 60 }; for (p in line(path.last().first, path.last().second, end.first, end.second, 10)) touch(MotionEvent.ACTION_MOVE, listOf(p, hand), MotionEvent.TOOL_TYPE_STYLUS, 0, MotionEvent.TOOL_TYPE_FINGER)
        touch(MotionEvent.ACTION_POINTER_UP, listOf(end, hand), MotionEvent.TOOL_TYPE_STYLUS, 1, MotionEvent.TOOL_TYPE_FINGER); touch(MotionEvent.ACTION_UP, listOf(end), MotionEvent.TOOL_TYPE_STYLUS)
    }
    /** Место подписи, которая начинается с [part]. */
    private fun place(part: String): Rect {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? = if (n == null) null else n.takeIf { it.isVisibleToUser && it.contentDescription?.startsWith(part) == true } ?: (0 until n.childCount).firstNotNullOfOrNull { find(n.getChild(it)) }
        return Rect().also(checkNotNull(find(screen())) { "нет «$part»" }::getBoundsInScreen)
    }

    /** Как человек выполнил бы каждую пробу. Счёт на листе здесь пропускаем: рукой по осям цифры не написать. */
    private fun Desk.ways(): Map<String, () -> Unit> = mapOf(
        "write" to { pen(wave(300f)); pause(1_000); finger(width * .5f, height * .55f, width * .5f, height * .35f) },
        "pens" to { choose("Ручка", "Маркер"); pen(wave(370f)) },
        "lean" to { choose("Ручка", "Карандаш"); tilt = 1.2f; pen(wave(300f)); tilt = 0f },
        "rest" to {
            val (x, y) = at(500f, 420f); touch(MotionEvent.ACTION_DOWN, listOf(x to y), MotionEvent.TOOL_TYPE_STYLUS); until("меню под пером") { count("Закрыть круговое меню") > 0 }; pause(600)
            val marker = checkNotNull(node("Маркер", top = true)).let { Rect().also(it::getBoundsInScreen) }; val to = marker.exactCenterX() to marker.exactCenterY()
            for (one in line(x, y, to.first, to.second, 12)) touch(MotionEvent.ACTION_MOVE, listOf(one), MotionEvent.TOOL_TYPE_STYLUS); shoot("o3-palitra", 0)
            touch(MotionEvent.ACTION_UP, listOf(to), MotionEvent.TOOL_TYPE_STYLUS); pause(800); pen(wave(300f))
        },
        "steady" to { press("Ручка"); press("Стабилизация: ${settings.steady.shown()}"); pen(wave(300f)) },
        "colors" to { val row = place("Голубой"); finger(row.exactCenterX() + 60, row.exactCenterY(), row.exactCenterX() - 90, row.exactCenterY(), ms = 500); pen(wave(300f)) },
        "undo" to { val (a, b) = all(); pen(line(a.first, b.second + 30, b.first, b.second + 34)); pause(500); fingers(2, width * .5f, height * .3f, 60f, 60f); pause(700); fingers(3, width * .5f, height * .3f, 70f, 70f) },
        "button" to { press("Ластик"); zigzag() },
        "scribble" to { zigzag() },
        "eraser" to { press("Ластик"); zigzag() },
        "both" to { second() },
        "whole" to { fingers(2, width * .5f, height * .45f, 120f, 420f); pause(700); fingers(2, width * .5f, height * .45f, 420f, 90f) },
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
        "fill" to {
            val (x, y) = at(500f, 420f); val orange = place("Оранжевый"); finger(orange.exactCenterX(), orange.exactCenterY(), x, y, ms = 700); pause(1_500)
            val (a, b) = at(330f, 410f); val green = place("Зелёный"); finger(green.exactCenterX(), green.exactCenterY(), a, b, ms = 700)
        },
        "pick" to { val (x, y) = at(500f, 340f); tap(x, y, hold = 800) },
        "rule" to { kit("Линейка"); pen(at(320f, 330f).let { (x, y) -> line(x, y, x + 400, y) }) },
        "mirror" to { kit(Symmetry.Sides.title); pen(at(560f, 300f).let { (x, y) -> circle(x + 60, y, 60f) }) },
        "layers" to { finger(width * .7f, height * .55f, width * .4f, height * .55f); press("Слои", top = true); press("Скрыть слой") },
        "ask" to { ring(); choose("Нейт", "Реши") },
        "type" to { kit("Текст"); tick(400f, 300f); type("Текст на листе", "Привет"); press("Готово") },
        "insert" to { choose("Вставить", "График"); type("y = a·x² + b", "y = x", top = true); press("Построить") },
        "tape" to { kit("Лента"); val (a, b) = all(); val y = (a.second + b.second) / 2; pen(line(a.first - 10, y, b.first + 10, y)); pause(700); tap((a.first + b.first) / 2, y) },
        "laser" to { kit("Лазерная указка"); pen(wave(380f), hold = 700) },
        "loupe" to { kit("Окно для мелкого письма"); pen(wave(250f)) },
        "sides" to { val y = height * .55f; finger(width * .3f, y, width * .6f, y); pause(500); finger(width * .25f, y, width * .02f, y, ms = 200); pause(700); finger(width * .7f, y, width * .4f, y) },
    )

    @Test fun everyLessonCanBeTried() {
        settings.fullBar = false; settings.learnt = emptyList(); val books = InkStore.of(app).notebooks.value.size; val pen = settings.pen; val palette = settings.palette.name; val color = settings.color()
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
                if (i < Coach.TRIED.lastIndex) {
                    if (count("Закрыть круговое меню") > 0) press("Закрыть круговое меню")
                    press(if (trouble == null || see("Дальше", 300) != null) "Дальше" else "Пропустить", top = true)
                }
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
