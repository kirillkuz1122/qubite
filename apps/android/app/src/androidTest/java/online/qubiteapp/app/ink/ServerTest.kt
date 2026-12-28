package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.test.core.app.ActivityScenario
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.sync.InkSync
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue

/**
 * Проверки на настоящем сервере Qubite рядом с эмулятором (`ci/server.sh`): в нём Кирилл (owner), Аня и поддельная модель
 * (`ci/model.py`). Сервера нет — проверки пропускаются.
 */
abstract class ServerTest : TabletTest() {
    /** Человек со своим входом: запросы к серверу от его имени. */
    protected class Person(val email: String) {
        private val http = OkHttpClient()
        val cookies = HashMap<String, String>()
        val account: String
        init { account = ask("POST", "/api/auth/login", JSONObject().put("email", email).put("password", "пароль-для-проверки")).getJSONObject("account").getString("id") }

        private fun request(method: String, path: String, body: JSONObject?) = Request.Builder().url(SITE + path).apply {
            if (cookies.isNotEmpty()) header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            cookies["qubite_csrf"]?.let { header("X-CSRF-Token", it); header("X-Qubite-Account", account) }
            header("Origin", SITE)
        }.method(method, body?.toString()?.toRequestBody("application/json".toMediaType()) ?: if (method == "GET") null else ByteArray(0).toRequestBody()).build()
        fun ask(method: String, path: String, body: JSONObject? = null): JSONObject = http.newCall(request(method, path, body)).execute().use { r ->
            for (one in r.headers("Set-Cookie")) { val (name, value) = one.substringBefore(';').split('=', limit = 2); cookies[name] = value }
            val text = r.body.string()
            check(r.isSuccessful) { "$method $path: ${r.code} $text" }
            JSONObject(text.ifEmpty { "{}" })
        }
        fun status(method: String, path: String, body: JSONObject? = null) = http.newCall(request(method, path, body)).execute().use { it.code }
        fun live(book: String, heard: LinkedBlockingQueue<JSONObject>): WebSocket = http.newWebSocket(request("GET", "/api/v1/ink/$book/live", null), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { heard += JSONObject(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { heard += JSONObject().put("type", "failure").put("why", "${response?.code} $t") }
        })
        fun page(book: String, page: String): Pair<Long, List<InkItem>> = ask("GET", "/api/v1/ink/$book/pages/$page").let { it.getLong("revision") to InkCodec.decode(Base64.getDecoder().decode(it.getString("data"))).items }
        /** Сохранить лист, как это сделал бы второй планшет. */
        fun save(book: String, page: String, items: List<InkItem>) {
            repeat(5) {
                val now = ask("GET", "/api/v1/ink/$book/pages/$page")
                val body = JSONObject().put("base_revision", now.getLong("revision")).put("position", now.getDouble("position")).put("width", now.getDouble("width"))
                    .put("height", now.getDouble("height")).put("paper", now.getString("paper")).put("pdf_page", JSONObject.NULL).put("data", Base64.getEncoder().encodeToString(InkCodec.encode(Content(items))))
                // Первый планшет успел сохранить раньше — берём новую версию и пробуем снова.
                val code = status("PUT", "/api/v1/ink/$book/pages/$page", body)
                if (code == 200) return
                check(code == 409) { "лист не сохранился: $code" }
            }
            error("лист не сохранился: всё время занят")
        }
    }

    /** Войти в приложении этим человеком. */
    protected fun enter(person: Person) {
        val jar = CookieManager.getInstance(); val done = CountDownLatch(1)
        tools.runOnMainSync { jar.removeAllCookies { for ((name, value) in person.cookies) jar.setCookie(SITE, "$name=$value; Path=/"); jar.flush(); done.countDown() } }
        done.await(10, TimeUnit.SECONDS)
        InkStore.signedIn(app, person.account)
    }
    /** Следующие проверки — снова без входа и обмена. */
    @After fun leave() { val done = CountDownLatch(1); tools.runOnMainSync { CookieManager.getInstance().removeAllCookies { done.countDown() } }; done.await(10, TimeUnit.SECONDS) }
    protected fun sync() = assertTrue("обмен с сервером", runBlocking { InkSync.run(app) })
    protected fun server(): Boolean = SITE.startsWith("http://localhost") && try { OkHttpClient().newCall(Request.Builder().url("$SITE/api/ready").build()).execute().use { it.isSuccessful } } catch (_: Exception) { false }
    protected fun link(owner: Person, book: String, access: String) = owner.ask("POST", "/api/v1/ink/$book/links", JSONObject().put("access", access).put("password", "маятник").put("days", 7)).getString("token")
    protected fun join(who: Person, token: String) = who.ask("POST", "/api/v1/ink/join", JSONObject().put("token", token).put("password", "маятник"))
    protected fun edit(book: String, use: Desk.() -> Unit) = ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, book)).use { scenario ->
        told(name.methodName) { Desk(scenario).run { until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }; pause(600); use() } }
    }
    protected fun shoot(name: String) { SystemClock.sleep(900); tools.uiAutomation.takeScreenshot()?.let { p -> File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { p.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
}
