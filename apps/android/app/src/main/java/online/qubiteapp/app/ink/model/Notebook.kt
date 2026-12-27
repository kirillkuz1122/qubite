package online.qubiteapp.app.ink.model

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class Paper(val key: String, val title: String) {
    Grid("grid", "Клетка"), Lines("lines", "Линия"), Dots("dots", "Точки"), Blank("blank", "Чистый");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Blank }
}

/**
 * Лист тетради. [edits] растёт с каждой правкой, [sent] — какая правка уже на сервере: пока они не равны, лист ждёт отправки.
 * [read] — для какой правки распознан рукописный текст.
 */
data class PageInfo(
    val id: String, val position: Double, val width: Float, val height: Float, val paper: Paper,
    val pdfPage: Int? = null, val revision: Long = 0, val edits: Long = 1, val sent: Long = 0, val read: Long = 0,
) {
    val waiting get() = edits != sent

    companion object {
        /** A4: 1000 единиц в ширину. */
        const val WIDTH = 1000f
        const val HEIGHT = 1414f
        fun blank(position: Double, paper: Paper, width: Float = WIDTH, height: Float = HEIGHT) =
            PageInfo(UUID.randomUUID().toString(), position, width, height, paper)
    }
}

data class Notebook(
    val id: String, val title: String, val canvas: Boolean, val updated: Long, val pages: List<PageInfo>,
    /** Листы, удалённые здесь, но ещё не на сервере. */
    val gone: List<String> = emptyList(),
    /** Тетрадь уже есть на сервере. */
    val created: Boolean = false,
    val titleWaiting: Boolean = false,
    val deleted: Boolean = false,
    val pdf: Boolean = false,
    val pdfSent: Boolean = false,
    /** Файлы тетради, которые ещё не на сервере. */
    val newFiles: List<String> = emptyList(),
) {
    val waiting get() = !created || titleWaiting || deleted || gone.isNotEmpty() || (pdf && !pdfSent) || newFiles.isNotEmpty() || pages.any { it.waiting }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("canvas", canvas).put("updated", updated)
        .put("gone", JSONArray(gone)).put("created", created).put("titleWaiting", titleWaiting).put("deleted", deleted)
        .put("pdf", pdf).put("pdfSent", pdfSent).put("newFiles", JSONArray(newFiles))
        .put("pages", JSONArray(pages.map {
            JSONObject().put("id", it.id).put("position", it.position).put("width", it.width.toDouble()).put("height", it.height.toDouble())
                .put("paper", it.paper.key).put("pdfPage", it.pdfPage ?: JSONObject.NULL).put("revision", it.revision)
                .put("edits", it.edits).put("sent", it.sent).put("read", it.read)
        }))

    companion object {
        fun fromJson(o: JSONObject): Notebook = Notebook(
            o.getString("id"), o.getString("title"), o.getBoolean("canvas"), o.getLong("updated"),
            o.getJSONArray("pages").objects().map {
                PageInfo(it.getString("id"), it.getDouble("position"), it.getDouble("width").toFloat(), it.getDouble("height").toFloat(),
                    Paper.of(it.getString("paper")), if (it.isNull("pdfPage")) null else it.getInt("pdfPage"),
                    it.getLong("revision"), it.getLong("edits"), it.getLong("sent"), it.optLong("read"))
            },
            o.getJSONArray("gone").let { a -> List(a.length()) { a.getString(it) } },
            o.getBoolean("created"), o.getBoolean("titleWaiting"), o.getBoolean("deleted"), o.getBoolean("pdf"), o.getBoolean("pdfSent"),
            o.optJSONArray("newFiles")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
        )
    }
}

fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
