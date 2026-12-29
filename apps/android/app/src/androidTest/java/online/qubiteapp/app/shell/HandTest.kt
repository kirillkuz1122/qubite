package online.qubiteapp.app.shell

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.hand.HandPad
import online.qubiteapp.app.ink.sync.Api
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Письмо от руки в поле сайта: мост открывает место для письма, написанное уходит странице событием. */
@RunWith(AndroidJUnit4::class)
class HandTest {
    private val app = ApplicationProvider.getApplicationContext<QubiteApp>()
    private val tools = InstrumentationRegistry.getInstrumentation()

    private fun <T : View> find(root: View, kind: Class<T>): T? {
        if (kind.isInstance(root)) return kind.cast(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i), kind)?.let { return it }
        return null
    }
    private fun shot(name: String) {
        SystemClock.sleep(900)
        val picture = tools.uiAutomation.takeScreenshot() ?: return
        File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun penWritesIntoTheSite() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun <T> on(use: (MainActivity) -> T): T { var out: T? = null; scenario.onActivity { out = use(it) }; @Suppress("UNCHECKED_CAST") return out as T }
            fun root(a: MainActivity) = a.window.decorView
            fun js(code: String): String {
                val done = CountDownLatch(1); var answer = ""
                on { find(root(it), WebView::class.java)!!.evaluateJavascript(code) { v -> answer = v; done.countDown() } }
                done.await(10, TimeUnit.SECONDS)
                return answer
            }
            fun until(limit: Long, ok: () -> Boolean): Boolean { val end = SystemClock.uptimeMillis() + limit; while (!ok()) { if (SystemClock.uptimeMillis() > end) return false; SystemClock.sleep(200) }; return true }
            // Сайт открывается по сети. Нет её — проверять нечего: мост отвечает только своему сайту.
            assumeTrue("сайт не открылся", until(60_000) { js("document.readyState + location.origin").contains("complete$SITE") })
            // На своём планшете с входом проверка дошла бы до настоящей модели и потратила её бюджет.
            assumeFalse("в приложении кто-то вошёл", Api(app).signedIn)
            js("window.__hand = []; addEventListener('qubite:hand', (e) => __hand.push(e.detail)); QubiteAndroid.writeByHand()")
            assertTrue("место для письма не открылось", until(10_000) { on { find(root(it), HandPad::class.java)?.let { pad -> pad.width > 0 } == true } })
            // Сайт поджался над панелью, как над клавиатурой.
            assertTrue("сайт не поджался", until(10_000) { on { find(root(it), WebView::class.java)!!.height < root(it).height * 4 / 5 } })

            var clock = SystemClock.uptimeMillis()
            fun pen(points: List<Pair<Float, Float>>) {
                fun send(action: Int, at: Pair<Float, Float>) {
                    clock += 8
                    val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS })
                    val coords = arrayOf(MotionEvent.PointerCoords().apply { x = at.first; y = at.second; pressure = .6f; size = 1f })
                    val e = MotionEvent.obtain(clock, clock, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
                    on { find(root(it), HandPad::class.java)!!.dispatchTouchEvent(e) }; e.recycle()
                }
                send(MotionEvent.ACTION_DOWN, points.first()); points.drop(1).forEach { send(MotionEvent.ACTION_MOVE, it) }; send(MotionEvent.ACTION_UP, points.last())
            }
            val h = on { find(root(it), HandPad::class.java)!!.height }.toFloat()
            // «10»: палочка и круг.
            pen(List(20) { 300f to h * .2f + h * .5f * it / 19 })
            pen(List(41) { val a = 2 * PI.toFloat() * it / 40; 300f + h * .5f + h * .22f * sin(a) to h * .45f - h * .25f * cos(a) })
            assertEquals(2, on { find(root(it), HandPad::class.java)!!.strokes.size })
            shot("t10-pismo")
            // Первый раз скачивается словарь почерка, поэтому ждём долго; точное чтение без входа недоступно.
            val read = until(90_000) { js("JSON.stringify(__hand)").contains("text\\\":\\\"") && !js("JSON.stringify((__hand.at(-1) || {}).text || '')").contains("\"\\\"\\\"\"") }
            Log.i("QubiteHand", "прочитано: ${js("JSON.stringify(__hand)")}")
            shot("t11-prochitano")
            js("QubiteAndroid.closeHand()")
            assertTrue("панель не закрылась", until(5_000) { on { find(root(it), HandPad::class.java) == null } })
            assertTrue("написанное не дошло до сайта", read)
        }
    }
}
