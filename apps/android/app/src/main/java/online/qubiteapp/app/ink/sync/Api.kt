package online.qubiteapp.app.ink.sync

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.model.InkStore
import org.json.JSONObject

/** Ответ сервера с ошибкой: [code] — машинный код (`conflict`, `unauthenticated`…). */
class ApiException(val status: Int, val code: String, message: String) : IOException(message)

/**
 * Запросы к серверу Qubite от имени того, кто вошёл в приложении. Сессия — та же cookie, что у сайта внутри
 * приложения; аккаунт называем явно, чтобы чужая сессия не приняла наши рисунки (D-894).
 */
class Api(context: Context, /** Кто вошёл. */ val account: String? = InkStore.account(context)) {
    private val cookies = CookieManager.getInstance()

    val signedIn get() = account != null && cookie("qubite_session") != null

    private fun cookie(name: String): String? = cookies.getCookie(SITE)?.split(';')?.map { it.trim() }
        ?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    private fun request(method: String, path: String, body: RequestBody?) = Request.Builder().url(SITE + path).method(method, body).apply {
        cookies.getCookie(SITE)?.let { header("Cookie", it) }
        cookie("qubite_csrf")?.let { header("X-CSRF-Token", it) }
        account?.let { header("X-Qubite-Account", it) }
        header("User-Agent", "QubiteAndroid/${BuildConfig.VERSION_NAME}")
    }.build()

    private fun <T> call(request: Request, slow: Boolean = false, read: (okhttp3.Response) -> T): T = run((if (slow) patient else client).newCall(request), read)

    private fun <T> run(call: Call, read: (okhttp3.Response) -> T): T =
        call.execute().use { response ->
            // Сервер продлевает сессию: новые cookie — обратно сайту.
            response.headers("Set-Cookie").forEach { cookies.setCookie(SITE, it) }
            if (!response.isSuccessful) {
                val error = try { JSONObject(response.body.string()) } catch (_: Exception) { JSONObject() }
                throw ApiException(response.code, error.optString("error"), error.optString("message").ifEmpty { "Сервер ответил ${response.code}" })
            }
            read(response)
        }

    fun bytes(path: String): ByteArray = call(request("GET", path, null)) { it.body.bytes() }
    fun get(path: String): JSONObject = call(request("GET", path, null)) { JSONObject(it.body.string()) }
    fun send(method: String, path: String, body: JSONObject, slow: Boolean = false): JSONObject =
        call(request(method, path, body.toString().toRequestBody(JSON)), slow) { JSONObject(it.body.string().ifEmpty { "{}" }) }
    /** Кусок файла или всё, что обрывают на полпути: отменили — запрос обрывается сразу, а не когда уйдёт до конца. */
    suspend fun put(path: String, body: RequestBody): JSONObject = guarded(patient.newCall(request("PUT", path, body))) { JSONObject(it.body.string()) }
    /** Скачать в [to], продолжив с того, что там уже есть; [got] — сколько байт на месте. */
    suspend fun load(path: String, to: File, got: (Long) -> Unit) {
        val had = to.length()
        guarded(patient.newCall(request("GET", path, null).newBuilder().apply { if (had > 0) header("Range", "bytes=$had-") }.build())) { response ->
            val going = response.code == 206; var done = if (going) had else 0L
            FileOutputStream(to, going).use { out ->
                val input = response.body.byteStream(); val part = ByteArray(64 * 1024)
                while (true) { val n = input.read(part); if (n < 0) break; out.write(part, 0, n); done += n; got(done) }
            }
        }
    }
    private suspend fun <T> guarded(call: Call, read: (okhttp3.Response) -> T): T = coroutineScope {
        val guard = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        withContext(Dispatchers.IO) { run(call, read) }.also { guard.cancel() }
    }
    /** Ответ потоком событий: [heard] получает имя и данные каждого, не на главном потоке. Отменили — запрос обрывается. */
    suspend fun stream(path: String, body: JSONObject, heard: (String, JSONObject) -> Unit) = guarded(patient.newCall(request("POST", path, body.toString().toRequestBody(JSON)))) { response ->
        val source = response.body.source(); var name = ""
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.startsWith("event:")) name = line.substring(6).trim() else if (line.startsWith("data:")) heard(name, JSONObject(line.substring(5)))
        }
    }
    /** Уже удалено — тоже успех. */
    fun delete(path: String) = try { call(request("DELETE", path, null)) { } } catch (error: ApiException) { if (error.status != 404) throw error else Unit }
    fun upload(path: String, file: File, type: String) = call(request("PUT", path, file.asRequestBody(type.toMediaType())), slow = true) { }
    /** Живое соединение; сайт обязан назвать себя, иначе сервер не пустит. */
    fun socket(path: String, listener: WebSocketListener): WebSocket = live.newWebSocket(request("GET", path, null).newBuilder().header("Origin", SITE).build(), listener)
    fun download(path: String, to: File) = call(request("GET", path, null), slow = true) { response ->
        val temp = File(to.path + ".tmp")
        temp.outputStream().use { response.body.byteStream().copyTo(it) }
        if (!temp.renameTo(to)) throw IOException("не удалось сохранить файл")
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
        /** Для PDF и вопроса агенту: модель может думать пару минут. */
        private val patient = client.newBuilder().readTimeout(5, TimeUnit.MINUTES).writeTimeout(5, TimeUnit.MINUTES).build()
        private val live = client.newBuilder().readTimeout(0, TimeUnit.SECONDS).pingInterval(30, TimeUnit.SECONDS).build()
    }
}
