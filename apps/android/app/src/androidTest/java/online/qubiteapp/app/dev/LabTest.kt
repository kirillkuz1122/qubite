package online.qubiteapp.app.dev

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.TabletTest
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.objects
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** «Для разработки»: щипки человека ложатся файлами служебной тетради, а оттуда уходят на сервер. */
@RunWith(AndroidJUnit4::class)
class LabTest : TabletTest() {
    private val store get() = InkStore.of(app)
    private val id get() = GestureLog.id(app)

    /** Три пальца через систему, как настоящие: были в [from] от середины, стали в [to]. */
    private fun three(from: Float, to: Float) {
        val screen = app.resources.displayMetrics; val cx = screen.widthPixels * .5f; val cy = screen.heightPixels * .62f; val start = SystemClock.uptimeMillis()
        fun at(r: Float) = List(3) { i -> val a = 2 * PI.toFloat() * i / 3 + .3f; (cx + r * cos(a)) to (cy + r * sin(a)) }
        fun send(action: Int, all: List<Pair<Float, Float>>, index: Int = 0) {
            val props = Array(all.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val coords = Array(all.size) { i -> MotionEvent.PointerCoords().apply { x = all[i].first; y = all[i].second; pressure = .6f; size = 1f } }
            val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), all.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            check(tools.uiAutomation.injectInputEvent(e, true)) { "касание не прошло" }; e.recycle(); SystemClock.sleep(8)
        }
        send(MotionEvent.ACTION_DOWN, at(from).take(1)); for (n in 2..3) send(MotionEvent.ACTION_POINTER_DOWN, at(from).take(n), n - 1)
        for (i in 1..12) send(MotionEvent.ACTION_MOVE, at(from + (to - from) * i / 12))
        for (n in 3 downTo 2) send(MotionEvent.ACTION_POINTER_UP, at(to).take(n), n - 1); send(MotionEvent.ACTION_UP, at(to).take(1))
        tools.waitForIdleSync(); SystemClock.sleep(400)
    }
    private fun records(): List<JSONObject> = store.files(id).listFiles { f -> f.extension == "json" }.orEmpty().map { JSONObject(it.readText()) }
    private fun recorded(): JSONObject { val end = SystemClock.uptimeMillis() + 15_000; while (records().isEmpty()) { check(SystemClock.uptimeMillis() < end) { "записи нет" }; SystemClock.sleep(200) }; return records().single() }

    // Тело в скобках: последний вызов отдаёт не Unit, а JUnit принимает только тесты без ответа.
    @Test fun shownGesturesAreKept() { told(name.methodName) {
        store.forget(id)
        ActivityScenario.launch<LabActivity>(Intent(app, LabActivity::class.java)).use {
            assertNotNull(see(Trial.Paste.title)); shoot("l1-dlya-razrabotki")
            press(Trial.Paste.title); assertNotNull(see("0 из 20")); three(90f, 300f); assertNotNull("жест записан", see("1 из 20")); assertNotNull(heard("поняла верно"))
            three(300f, 90f); assertNotNull(see("2 из 20")); assertNotNull(heard("не поняла")); shoot("l2-zapis")
            press("Убрать последний"); assertNotNull(see("1 из 20")); press("Готово"); assertNotNull(heard("Записано: "))
        }
        val file = recorded(); assertEquals("gestures", file.getString("kind"))
        val shot = file.getJSONArray("shots").objects().single(); assertEquals("paste", shot.getString("kind")); assertEquals("paste", shot.getString("said"))
        assertTrue("все касания на месте: ${shot.getJSONArray("frames").length()}", shot.getJSONArray("frames").length() >= 12)
        assertTrue("среди рисунков её не видно, но на сервер уйдёт", store[id]!!.let { it.service && it.newFiles.size == 1 })
        store.forget(id)
    } }

    /** «Записывать, пока рисую»: щипок на листе попадает в записи вместе с тем, что лист понял. */
    @Test fun gesturesOnTheSheetAreKeptToo() {
        store.forget(id); settings.tapes = true
        try { open(emptyList()) { fingers(3, width * .5f, height * .5f, 300f, 120f); fingers(2, width * .5f, height * .5f, 150f, 300f) } } finally { settings.tapes = false }
        val shot = recorded().getJSONArray("shots").objects().single(); assertEquals("два пальца — не щипок, их не пишем", "live", shot.getString("kind")); assertEquals("copy", shot.getString("said"))
        store.forget(id)
    }
}
