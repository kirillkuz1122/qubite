package online.qubiteapp.app.ink.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.objects
import org.json.JSONObject

/** Комментарий к месту на листе; [parent] — на что это ответ. */
class Comment(val id: String, val page: String, val parent: String?, val x: Float, val y: Float, val author: String, val mine: Boolean, val text: String, val time: Long, val done: Boolean)

private fun time(value: String) = OffsetDateTime.parse(value).toInstant().toEpochMilli()

/** Комментарии тетради живут на сервере; без сети видно то, что пришло последним. Действия отвечают текстом ошибки, null — вышло. */
class Comments(context: Context, book: String) {
    private val api = Api(context)
    private val path = "/api/v1/ink/$book/comments"
    private val list = MutableStateFlow<List<Comment>>(emptyList())
    val all: StateFlow<List<Comment>> = list

    suspend fun load() = act { }
    suspend fun add(page: String, x: Float, y: Float, text: String, parent: String? = null) = act {
        api.send("POST", path, JSONObject().put("id", UUID.randomUUID().toString()).put("page_id", page).put("parent_id", parent ?: JSONObject.NULL)
            .put("x", x.toDouble()).put("y", y.toDouble()).put("body", text))
    }
    suspend fun done(id: String, done: Boolean) = act { api.send("PATCH", "$path/$id", JSONObject().put("resolved", done)) }
    suspend fun remove(id: String) = act { api.delete("$path/$id") }

    /** Сделать и сразу перечитать список. */
    private suspend fun act(what: () -> Unit): String? = withContext(Dispatchers.IO) {
        try {
            what()
            list.value = api.get(path).getJSONArray("items").objects().map { o ->
                Comment(o.getString("id"), o.getString("page_id"), if (o.isNull("parent_id")) null else o.getString("parent_id"), o.getDouble("x").toFloat(), o.getDouble("y").toFloat(),
                    o.getString("author"), o.getBoolean("mine"), o.getString("body"), time(o.getString("created_at")), !o.isNull("resolved_at"))
            }
            null
        } catch (error: IOException) { Log.i("QubiteTalk", "комментарии: ${error.message}"); said(error) }
    }
}

/** Прошлые виды листа: сервер хранит их не чаще раза в десять минут. */
class Past(val revision: Long, val time: Long)

class History(context: Context, book: String, page: String) {
    private val api = Api(context)
    private val path = "/api/v1/ink/$book/pages/$page/versions"

    @Throws(IOException::class)
    suspend fun all(): List<Past> = withContext(Dispatchers.IO) { api.get(path).getJSONArray("items").objects().map { Past(it.getLong("revision"), time(it.getString("saved_at"))) } }
    /** [pixels] — какой ширины картинка нужна. */
    suspend fun picture(past: Past, pixels: Int): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bytes = api.bytes("$path/${past.revision}/preview")
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            var sample = 1; while (size.outWidth / (sample * 2) >= pixels) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: IOException) { null }
    }
    @Throws(IOException::class)
    suspend fun content(past: Past): Content = withContext(Dispatchers.IO) { InkCodec.decode(Base64.decode(api.get("$path/${past.revision}").getString("data"), Base64.DEFAULT)) }
}

/** Ошибка словами: сервер уже пишет по-русски, у сети — свой текст. */
fun said(error: IOException) = if (error is ApiException) error.message.orEmpty() else "Нет связи с Qubite. Попробуйте ещё раз."
