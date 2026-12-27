package online.qubiteapp.app.ink.sync

import android.content.Context
import android.graphics.Bitmap
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.MyHand
import org.json.JSONArray
import org.json.JSONObject

/** Задачи модели про лист: `POST /api/v1/ink/think`, имена — как `InkTask` на сервере. */
object Think {
    class Thought(val text: String, val data: JSONObject?)

    /** [hand] — приложить образцы почерка: с ними читается заметно точнее. */
    suspend fun ask(context: Context, task: String, images: List<Bitmap> = emptyList(), text: String = "", hand: Boolean = true): Thought = withContext(Dispatchers.IO) {
        val sheet = if (hand && images.isNotEmpty()) MyHand.sheet(context) else null
        val all = JSONArray(images.take(if (sheet == null) 4 else 3).map { InkSync.base64(InkSync.png(it)) })
        if (sheet != null) all.put(InkSync.base64(sheet))
        val body = JSONObject().put("request_id", UUID.randomUUID().toString()).put("task", task).put("images", all).put("hand", sheet != null).put("text", text.take(60_000))
        val reply = Api(context).send("POST", "/api/v1/ink/think", body, slow = true)
        Thought(reply.getString("text"), reply.optJSONObject("data"))
    }
}
