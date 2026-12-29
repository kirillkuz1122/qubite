package online.qubiteapp.app.ink.sync

import android.content.Context
import android.graphics.Bitmap
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.InkStroke
import org.json.JSONArray
import org.json.JSONObject

/** Задачи модели про лист: `POST /api/v1/ink/think`, имена — как `InkTask` на сервере. */
object Think {
    class Thought(val text: String, val data: JSONObject?)

    /** [draft] — штрихи с картинок: их черновое чтение по прописям человека помогает модели не путать его буквы. */
    suspend fun ask(context: Context, task: String, images: List<Bitmap> = emptyList(), text: String = "", draft: List<InkStroke> = emptyList()): Thought = withContext(Dispatchers.IO) {
        val all = JSONArray(images.take(4).map { InkSync.base64(InkSync.png(it)) })
        val told = listOf(text, said(context, draft)).filter { it.isNotEmpty() }.joinToString("\n\n")
        val body = JSONObject().put("request_id", UUID.randomUUID().toString()).put("task", task).put("images", all).put("text", told.take(60_000))
        val reply = Api(context).send("POST", "/api/v1/ink/think", body, slow = true)
        Thought(reply.getString("text"), reply.optJSONObject("data"))
    }

    /** Что вышло у планшета, когда он сверил написанное с прописями. */
    fun said(context: Context, strokes: List<InkStroke>): String {
        val read = if (strokes.isEmpty()) "" else MyHand.draft(context, strokes)
        return if (read.isEmpty()) "" else "Планшет сверил каждую букву с прописями этого человека и прочитал:\n$read\nБуквы он различает хорошо, а знаки «+», «·» и «=» — по тому, куда вело перо, это надёжнее картинки: умножают в тетради точкой, крестик — почти всегда плюс. Но слов он не знает и местами ошибается: собери смысл по картинке и этому черновику."
    }
}
