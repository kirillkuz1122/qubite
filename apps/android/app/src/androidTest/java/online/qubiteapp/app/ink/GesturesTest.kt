package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Жесты, как во всём Qubite (D-1103, D-1140…D-1143): панели и окна тянутся за пальцем и смахиваются. */
@RunWith(AndroidJUnit4::class)
class GesturesTest : TabletTest() {
    /** Палец через систему, как настоящий: его видят и лист, и панели. [stop] — где задержаться посередине. */
    private fun finger(ax: Float, ay: Float, bx: Float, by: Float, ms: Long = 260, middle: (() -> Unit)? = null) {
        val start = SystemClock.uptimeMillis(); val steps = (ms / 16).toInt().coerceAtLeast(4)
        fun send(action: Int, x: Float, y: Float, at: Long) {
            val e = MotionEvent.obtain(start, at, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            assertTrue(tools.uiAutomation.injectInputEvent(e, true)); e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, ax, ay, start)
        for (i in 1..steps) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, ax + (bx - ax) * i / steps, ay + (by - ay) * i / steps, SystemClock.uptimeMillis())
            if (i == steps / 2 && middle != null) middle()
        }
        send(MotionEvent.ACTION_UP, bx, by, SystemClock.uptimeMillis())
        tools.waitForIdleSync(); SystemClock.sleep(700)
    }
    private fun shoot(name: String) { tools.uiAutomation.takeScreenshot()?.let { p -> File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { p.compress(Bitmap.CompressFormat.PNG, 100, it) } } }

    @Test fun sidePanelsFollowTheFinger() = open(listOf(stroke(circle(500f, 500f, 120f))), canvas = false) {
        val far = InkStore.of(app).create("Соседняя тетрадь", false, Paper.Lines)
        try {
            val w = width.toFloat(); val y = height * .6f
            assertNull("панели нет", node("Закрыть панель"))
            // Влево по листу — справа выезжает панель с листами; на полпути она держится за пальцем.
            finger(w * .7f, y, w * .7f - w * .3f, y) { shoot("g1-pravaya-na-polputi") }
            assertNotNull("правая панель открылась", see("Закрыть панель")); assertNotNull(node("Слои"))
            shot("g2-pravaya")
            // Потянули обратно чуть-чуть и отпустили — осталась; смахнули — ушла.
            finger(w * .5f, y, w * .5f + w * .04f, y, ms = 600)
            assertNotNull("чуть сдвинули — вернулась", node("Закрыть панель"))
            finger(w * .4f, y, w * .4f + w * .3f, y)
            assertTrue("смахнули — закрылась", gone("Закрыть панель"))
            // Вправо — слева список рисунков.
            finger(w * .3f, y, w * .3f + w * .3f, y) { shoot("g3-levaya-na-polputi") }
            assertNotNull("левая панель", see("Соседняя тетрадь")); shot("g4-levaya")
            finger(w * .25f, y, w * .02f, y, ms = 200)
            assertTrue("левая закрылась", gone("Соседняя тетрадь"))
            // Вверх и вниз — по-прежнему листают.
            finger(w * .5f, height * .7f, w * .5f + 20, height * .4f)
            assertNull(node("Закрыть панель"))
        } finally { InkStore.of(app).forget(far.id) }
    }

    @Test fun windowsAreSwipedAway() = open(listOf(stroke(circle(500f, 500f, 120f))), canvas = false) {
        press("Ещё"); assertNotNull(see("Бумага")); shot("g5-okno")
        val at = checkNotNull(node("Рисунок")).let { android.graphics.Rect().also(it::getBoundsInScreen) }
        finger(at.exactCenterX(), at.exactCenterY(), at.exactCenterX(), at.exactCenterY() + 30, ms = 500)
        assertNotNull("чуть потянули — вернулось", node("Бумага"))
        finger(at.exactCenterX(), at.exactCenterY(), at.exactCenterX(), at.exactCenterY() + height * .5f) { shoot("g6-okno-tyanetsya") }
        assertTrue("смахнули — закрылось", gone("Бумага"))
        // Нажали мимо.
        press("Ещё"); assertNotNull(see("Бумага")); finger(40f, height * .5f, 41f, height * .5f, ms = 64); assertTrue("нажали мимо — закрылось", gone("Бумага"))
    }

    /** На черновике палец двигает лист, а панель — только от края. */
    @Test fun draftPansAndPanelsWaitAtTheEdge() = open(listOf(stroke(circle(300f, 300f, 80f)))) {
        val w = width.toFloat(); val y = height * .6f
        val before = on { it.view.toScreen(it.doc.pages[0], 0f, 0f).first }
        finger(w * .6f, y, w * .6f - 300, y)
        assertNull("посередине — лист, а не панель", node("Закрыть панель"))
        assertTrue("лист поехал", on { it.view.toScreen(it.doc.pages[0], 0f, 0f).first } < before - 100)
        // Самый край — у Android: там его собственный жест «назад».
        finger(w - 90, y, w - 90 - w * .3f, y)
        assertNotNull("от края — панель", see("Закрыть панель")); assertNull("у черновика нет листов", node("Листы"))
    }

    /** Рисуют пальцем — свайп с листа рисует, а не открывает панель. */
    @Test fun fingerDrawingWins() = open(emptyList(), canvas = false) {
        on { settings.fingerDraws = true; settings.tool = Tool.Write }
        finger(width * .6f, height * .5f, width * .4f, height * .52f)
        until("линия пальцем") { items.size == 1 }
        assertNull(node("Закрыть панель")); assertEquals(1, items.size)
    }

    /** Окошко инструмента не держит: коснулись листа — закрылось само, а линия написана с первой точки. */
    @Test fun popupsLeaveWhenTheHandIsBack() = open(emptyList(), canvas = false) {
        press("Все цвета"); assertNotNull(see("Цвет")); assertNull("крестика нет", node("Закрыть")); shot("g8-okoshko")
        val from = width * .2f to height * .75f
        pen(line(from.first, from.second, width * .4f, height * .78f)); assertTrue("закрылось само", gone("Цвет"))
        assertEquals("линия не потерялась", 1, items.size)
        val start = (items.single() as InkStroke).let { on { a -> (it.x(0) - a.view.ux(a.doc.pages[0], 0f)) * a.view.scale } }
        assertEquals("с первой точки", from.first, start, 12f)
        press("Стабилизация"); assertNotNull(see("Ровняет следом")); finger(width * .3f, height * .8f, width * .3f, height * .6f); assertTrue("повели лист пальцем — тоже", gone("Ровняет следом"))
        press("Вставить"); press("Таблица"); press("Назад"); assertNotNull("шаг назад внутри окошка", see("Фото или картинка"))
        finger(width * .2f, height * .8f, width * .2f + 1, height * .8f, ms = 64); assertTrue("коснулись", gone("Фото или картинка")); assertEquals(1, items.size)
    }
}
