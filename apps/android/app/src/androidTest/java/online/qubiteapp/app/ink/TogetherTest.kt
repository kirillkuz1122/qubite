package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.LiveNote
import online.qubiteapp.app.shell.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Вместе» на настоящем сервере Qubite рядом с эмулятором (`ci/server.sh`): приложение — планшет Кирилла, Аня ходит
 * на тот же сервер сама. Сервера нет — проверки пропускаются.
 */
@RunWith(AndroidJUnit4::class)
class TogetherTest : TabletTest() {
    /** Человек со своим входом: запросы к серверу от его имени. */
    private class Person(val email: String) {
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
    private fun enter(person: Person) {
        val jar = CookieManager.getInstance(); val done = CountDownLatch(1)
        tools.runOnMainSync { jar.removeAllCookies { for ((name, value) in person.cookies) jar.setCookie(SITE, "$name=$value; Path=/"); jar.flush(); done.countDown() } }
        done.await(10, TimeUnit.SECONDS)
        InkStore.signedIn(app, person.account)
    }
    private fun sync() = assertTrue("обмен с сервером", runBlocking { InkSync.run(app) })
    private fun server(): Boolean = SITE.startsWith("http://localhost") && try { OkHttpClient().newCall(Request.Builder().url("$SITE/api/ready").build()).execute().use { it.isSuccessful } } catch (_: Exception) { false }
    private fun link(owner: Person, book: String, access: String) = owner.ask("POST", "/api/v1/ink/$book/links", JSONObject().put("access", access).put("password", "маятник").put("days", 7)).getString("token")
    private fun join(who: Person, token: String) = who.ask("POST", "/api/v1/ink/join", JSONObject().put("token", token).put("password", "маятник"))
    private fun edit(book: String, use: Desk.() -> Unit) = ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, book)).use { scenario ->
        told(name.methodName) { Desk(scenario).run { until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }; pause(600); use() } }
    }
    private fun shoot(name: String) { SystemClock.sleep(900); tools.uiAutomation.takeScreenshot()?.let { p -> File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { p.compress(Bitmap.CompressFormat.PNG, 100, it) } } }

    @Test fun twoPeopleDrawTogether() {
        assumeTrue("нет сервера рядом", server())
        val me = Person("kirill@qubite.test"); val anya = Person("anya@qubite.test"); enter(me)
        val store = InkStore.of(app); val mine = stroke(circle(300f, 400f, 90f))
        val book = store.create("Задача вдвоём", false, Paper.Grid); val page = book.pages[0].id
        store.save(book.id, page, Content(listOf(mine))); sync()
        assertTrue(store[book.id]!!.created); assertFalse("всё отправлено", store[book.id]!!.waiting)
        assertEquals("edit", join(anya, link(me, book.id, "edit")).getString("access"))

        edit(book.id) {
            val heard = LinkedBlockingQueue<JSONObject>()
            fun hear(type: String): JSONObject { val end = SystemClock.uptimeMillis() + 15_000; while (true) { val o = heard.poll((end - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: throw AssertionError("Аня не дождалась «$type»"); if (o.getString("type") == type) return o } }
            val socket = anya.live(book.id, heard)
            until("в тетради двое") { on { it.live.people.value } == 2 }
            // Аня рисует — видно сразу, с подписью.
            val theirs = stroke(line(200f, 700f, 700f, 760f))
            socket.send(checkNotNull(LiveNote(page, listOf(theirs), emptySet(), "Аня").encode()))
            until("линия Ани на листе") { items.any { it.id == theirs.id } }; shot("v1-vdvoem")
            // Я рисую — Аня видит.
            heard.clear(); pen(line(width * .4f, height * .55f, width * .55f, height * .6f))
            val drawn = checkNotNull(LiveNote.decode(hear(LiveNote.TYPE)))
            assertEquals(page, drawn.page); assertEquals(1, drawn.added.size); assertEquals("Кирилл", drawn.who)
            // «Отменить» убирает только моё.
            on { it.doc.undo() }
            assertEquals(setOf(drawn.added[0].id), checkNotNull(LiveNote.decode(hear(LiveNote.TYPE))).gone)
            assertEquals(setOf(mine.id, theirs.id), items.map { it.id }.toSet())
            // Аня стёрла мой круг и сохранила лист: на сервере и здесь всё сошлось, ничего не воскресло и не удвоилось.
            socket.send(checkNotNull(LiveNote(page, emptyList(), setOf(mine.id), "Аня").encode()))
            until("круг стёрт") { items.none { it.id == mine.id } }
            anya.save(book.id, page, listOf(theirs)); socket.send("""{"type":"saved"}""")
            pen(line(width * .4f, height * .4f, width * .5f, height * .45f))
            val ink = items.first { it.id != mine.id && it.id != theirs.id }
            fun names(all: List<InkItem>) = all.map { when (it.id) { mine.id -> "круг"; theirs.id -> "линия Ани"; drawn.added[0].id -> "отменённая"; ink.id -> "моя линия"; else -> "лишнее" } }.sorted()
            val last = listOf("линия Ани", "моя линия"); assertEquals("на экране", last, names(items))
            until("обмен закончился", 40_000) { !on { it.doc.saving } && store[book.id]?.waiting == false }
            assertEquals("на сервере", last, names(anya.page(book.id, page).second)); assertEquals("на экране после обмена", last, names(items))
            assertEquals("на планшете", last, names(store.content(book.id, page)!!.items))

            // Комментарий Ани: число на кнопке, метка на листе, ответ и «Решено».
            anya.ask("POST", "/api/v1/ink/${book.id}/comments", JSONObject().put("id", UUID.randomUUID().toString()).put("page_id", page).put("parent_id", JSONObject.NULL).put("x", 430).put("y", 720).put("body", "Здесь потерян минус"))
            socket.send("""{"type":"talk"}""")
            press("Комментарии"); assertNotNull(see("Здесь потерян минус")); shot("v2-kommentarii")
            press("Здесь потерян минус"); assertNotNull(see("Ответ")); shot("v3-otvet")
            runBlocking { assertNull(on { it.comments }.add(page, 430f, 720f, "Точно, исправил", on { it.comments }.all.value[0].id)) }
            assertNotNull(see("Точно, исправил")); hear("saved")
            press("Решено"); until("решено на сервере") { !anya.ask("GET", "/api/v1/ink/${book.id}/comments").getJSONArray("items").getJSONObject(0).isNull("resolved_at") }
            press("Закрыть панель")

            // История: сервер отложил прошлый вид листа, его можно вернуть — и это можно отменить.
            press("Ещё"); shoot("v4-menu"); press("История листа"); assertNotNull(see("История листа"))
            assertTrue("сервер отложил прошлый вид", me.ask("GET", "/api/v1/ink/${book.id}/pages/$page/versions").getJSONArray("items").length() > 0)
            shoot("v5-istoriya")
            socket.close(1000, null); until("остался один") { on { it.live.people.value } == 1 }
        }
        store.update(book.id, touch = false) { it.copy(deleted = true) }; sync()
    }

    /** Аня получила тетрадь «только смотреть»: видит лист, но не рисует; хозяин дорисовал — у неё появилось. */
    @Test fun guestOnlyLooks() {
        assumeTrue("нет сервера рядом", server())
        val me = Person("kirill@qubite.test"); val anya = Person("anya@qubite.test"); enter(me)
        val book = InkStore.of(app).create("Конспект для Ани", false, Paper.Lines); val page = book.pages[0].id
        InkStore.of(app).save(book.id, page, Content(listOf(stroke(circle(300f, 400f, 90f))))); InkStore.of(app).update(book.id) { it.copy(folder = "Личное", placeWaiting = true) }; sync()
        join(anya, link(me, book.id, "view"))
        enter(anya); val store = InkStore.of(app); sync()
        assertEquals(Access.View, store[book.id]!!.access); assertEquals("папка хозяина не видна", "", store[book.id]!!.folder)
        edit(book.id) {
            assertNotNull(see("Только смотреть")); assertNull(node("Ластик")); shot("v6-tolko-smotret")
            pen(line(width * .4f, height * .55f, width * .55f, height * .6f)); assertEquals("гость не рисует", 1, items.size)
            me.save(book.id, page, items + stroke(line(100f, 900f, 800f, 900f))); sync()
            until("новое от хозяина") { items.size == 2 }
        }
        assertEquals(403, anya.status("PUT", "/api/v1/ink/${book.id}/pages/$page", JSONObject().put("base_revision", 2).put("position", 1).put("width", 1000).put("height", 1414).put("paper", "lines").put("pdf_page", JSONObject.NULL).put("data", "UUlOSw==")))
        // Убрала у себя — у хозяина осталась.
        store.update(book.id, touch = false) { it.copy(deleted = true) }; sync()
        assertNull(store[book.id]); assertEquals(200, me.status("GET", "/api/v1/ink/${book.id}")); assertEquals(404, anya.status("GET", "/api/v1/ink/${book.id}"))
        me.ask("DELETE", "/api/v1/ink/${book.id}"); enter(me)
    }

    /** Общая доска: дело, документ, проект и рисунок лежат карточками. «Готово» пером уходит в Planner, а новое из Qubite приходит на лист. */
    @Test fun boardKeepsUpWithQubite() {
        assumeTrue("нет сервера рядом", server())
        val me = Person("kirill@qubite.test"); enter(me); val store = InkStore.of(app)
        val (task, project, document) = List(3) { UUID.randomUUID().toString() }
        fun op(id: String, kind: String) = JSONObject().put("op_id", UUID.randomUUID().toString()).put("object_id", id).put("kind", kind)
        fun push(vararg ops: JSONObject) = me.ask("POST", "/api/v1/sync/push", JSONObject().put("device_id", UUID.randomUUID().toString()).put("ops", JSONArray(ops.toList()))).getJSONArray("results").let { all -> for (i in 0 until all.length()) check(all.getJSONObject(i).getString("status") == "applied") { all } }
        fun create(id: String, type: String, title: String, fields: JSONObject = JSONObject()) = op(id, "create").put("object_type", type).put("title", title).put("fields", fields)
        fun there(id: String) = me.ask("POST", "/api/v1/ink/board", JSONObject().put("ids", JSONArray(listOf(id)))).getJSONArray("cards").getJSONObject(0)
        push(create(project, "planner.project", "Пружины"), create(document, "docs.page", "Закон Гука"),
            create(task, "planner.task", "Решить № 5 про пружину", JSONObject().put("project_id", project).put("due_date", "2027-01-15").put("due_time", "16:00")))
        val near = store.create("Чертёж маятника", false, Paper.Grid); store.save(near.id, near.pages[0].id, Content(listOf(stroke(circle(500f, 500f, 260f)), stroke(circle(500f, 960f, 120f))))); InkSync.cover(store, near.id)
        val book = store.create("Доска", true, Paper.Dots); store.save(book.id, book.pages[0].id, Content(emptyList()))

        edit(book.id) {
            press("Вставить"); press("Из Qubite")
            for (title in listOf("Решить № 5 про пружину", "Закон Гука", "Пружины", "Чертёж маятника")) press(title)
            shoot("b1-vybor"); press("Положить на лист: 4")
            until("карточки на листе") { items.size == 4 }; shot("b2-doska")
            fun card(id: String) = items.map { it as Card }.first { it.mate?.id == id }
            /** Середина кольца «готово» на экране. */
            fun ring(): Pair<Float, Float> = card(task).frame.box.let { b -> on { a -> val page = a.doc.pages[0]; (b.left + 31f - a.view.ux(page, 0f)) * a.view.scale to (b.top + 28f - a.view.uy(page, 0f)) * a.view.scale } }
            // Карточки ещё выделены: касание кольца отмечает дело, а не двигает их.
            ring().let { (x, y) -> tap(x, y) }
            until("дело отмечено на листе") { card(task).mate!!.done }; until("дело сделано в Planner") { there(task).getBoolean("done") }
            until("проект это видит") { card(project).mate!!.ready == 1 }
            on { it.view.select(null) }; pause(300); shot("b3-gotovo")
            // Пером: та же точка возвращает дело и не оставляет чернил.
            on { settings.tool = Tool.Write }
            ring().let { (x, y) -> pen(line(x - 6, y, x + 6, y + 4, 4)) }
            until("дело вернулось") { !card(task).mate!!.done && !there(task).getBoolean("done") }; assertEquals("в кольце не рисуют", 4, items.size)

            // Поменяли в Qubite — лист узнал.
            push(op(document, "set_title").put("base_revision", there(document).getLong("revision")).put("title", "Закон Гука и маятник"), op(project, "delete").put("base_revision", there(project).getLong("revision")))
            on { a -> a.lifecycleScope.launch { a.board.refresh() } }
            until("новое название") { card(document).title == "Закон Гука и маятник" }; until("удалённое помечено") { card(project).mate!!.gone }; shot("b4-novoe")
            on { it.doc.undo() }; assertEquals("вставка отменяется целиком", 0, items.size); on { it.doc.redo() }; assertEquals(4, items.size)
        }
        for (id in listOf(book.id, near.id)) store.update(id, touch = false) { it.copy(deleted = true) }; sync()
    }

    /** Сайт внутри приложения: раздел, доступ по ссылке, страница по ссылке, PDF в «Загрузки». */
    @Test fun siteInsideTheApp() {
        assumeTrue("нет сервера рядом", server())
        val me = Person("kirill@qubite.test"); enter(me)
        val store = InkStore.of(app); val book = store.create("Оптика", false, Paper.Grid)
        store.save(book.id, book.pages[0].id, Content(listOf(stroke(circle(300f, 400f, 90f)), stroke(circle(600f, 700f, 140f))))); sync(); InkSync.cover(store, book.id)
        ActivityScenario.launch<MainActivity>(MainActivity.intent(app, "/ink")).use { scenario ->
            fun find(v: View): WebView? = v as? WebView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
            fun js(code: String): String { val done = CountDownLatch(1); var out = ""; scenario.onActivity { find(it.window.decorView)!!.evaluateJavascript(code) { v -> out = v; done.countDown() } }; done.await(10, TimeUnit.SECONDS); return out }
            fun until(what: String, limit: Long = 40_000, ok: () -> Boolean) { val end = SystemClock.uptimeMillis() + limit; while (!ok()) { if (SystemClock.uptimeMillis() > end) { shoot("v-net"); throw AssertionError("не дождались: $what; на странице: ${js("location.href + ' ' + document.body.innerText.slice(0, 400)")}") }; SystemClock.sleep(200) } }
            fun has(text: String) = js("document.body.innerText.includes(${JSONObject.quote(text)})") == "true"
            fun click(text: String) { until("кнопка «$text»") { js("(() => { const top = [...document.querySelectorAll('[role=dialog]')].pop() || document; const b = [...top.querySelectorAll('button, [role=menuitem], [role=radio], [role=switch]')].find((x) => (x.textContent || x.ariaLabel || '').includes(${JSONObject.quote(text)})); if (!b) return false; b.click(); return true })()") == "true" } }
            until("тетрадь в разделе") { has("Оптика") }; shoot("v7-razdel")
            scenario.onActivity { MainActivity.open(it, "/ink/${book.id}?pane=access") }
            until("окно доступа") { has("Кому открыто") }; click("Рисовать"); click("Сделать ссылку")
            until("ссылка") { js("[...document.querySelectorAll('input')].some((x) => x.value.includes('/r/'))") == "true" }; shoot("v8-dostup")
            val address = js("[...document.querySelectorAll('input')].find((x) => x.value.includes('/r/')).value").trim('"')
            // С адресом без окна доступа: иначе оно откроется снова.
            js("location.href = '/ink/${book.id}'"); until("страница открылась заново") { js("location.search + document.readyState") == "\"complete\"" && has("Оптика") }
            click("Ещё"); click("Скачать PDF")
            until("PDF в «Загрузках»") { app.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads.SIZE), "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("Оптика%"), null)?.use { it.moveToFirst() && it.getLong(0) > 5_000 } == true }
            js("location.href = ${JSONObject.quote(address)}"); until("страница по ссылке") { has("Вам открыли тетрадь") }; shoot("v9-po-ssylke")
        }
        store.update(book.id, touch = false) { it.copy(deleted = true) }; sync()
    }
}
