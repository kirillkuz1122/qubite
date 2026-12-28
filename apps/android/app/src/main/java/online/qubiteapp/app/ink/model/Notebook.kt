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

/** Что можно в тетради: своя — всё, чужая — сколько разрешил хозяин. По возрастанию. */
enum class Access(val key: String) {
    View("view"), Comment("comment"), Edit("edit"), Owner("owner");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Owner }
}

/** Лист в корзине: когда его убрали. */
data class Gone(val page: PageInfo, val time: Long)

data class Notebook(
    val id: String, val title: String, val canvas: Boolean, val updated: Long, val pages: List<PageInfo>,
    /** Листы, удалённые здесь, но ещё не на сервере. */
    val gone: List<String> = emptyList(),
    /** Тетрадь уже есть на сервере. */
    val created: Boolean = false,
    /** Название, папка или корзина поменялись здесь, а сервер ещё не знает. */
    val placeWaiting: Boolean = false,
    /** Удалить насовсем. */
    val deleted: Boolean = false,
    val pdf: Boolean = false,
    val pdfSent: Boolean = false,
    /** Файлы тетради, которые ещё не на сервере. */
    val newFiles: List<String> = emptyList(),
    val folder: String = "",
    /** Когда тетрадь убрали в корзину; 0 — она не там. */
    val trashed: Long = 0,
    /** Корзина листов. */
    val trash: List<Gone> = emptyList(),
    /** Чужую тетрадь открыли по ссылке. */
    val access: Access = Access.Owner,
    /** Какую версию тетради на сервере уже забрали. */
    val seen: Long = 0,
) {
    val mine get() = access == Access.Owner
    /** Прописи и библиотека рисунков: их завело приложение, поэтому ID считается из имени (UUID версии 3). Среди рисунков им не место. */
    val service get() = id.getOrNull(14) == '3'
    val waiting get() = !created || placeWaiting || deleted || gone.isNotEmpty() || (pdf && !pdfSent) || newFiles.isNotEmpty() || pages.any { it.waiting }
    /** Лежит на полке, а не в корзине. */
    val shown get() = !deleted && trashed == 0L

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("canvas", canvas).put("updated", updated)
        .put("gone", JSONArray(gone)).put("created", created).put("placeWaiting", placeWaiting).put("deleted", deleted)
        .put("pdf", pdf).put("pdfSent", pdfSent).put("newFiles", JSONArray(newFiles)).put("folder", folder).put("trashed", trashed).put("access", access.key).put("seen", seen)
        .put("trash", JSONArray(trash.map { json(it.page).put("time", it.time) })).put("pages", JSONArray(pages.map(::json)))

    companion object {
        /** Сколько корзина ждёт, мс: столько же, сколько на сервере. */
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

        private fun json(page: PageInfo) = JSONObject().put("id", page.id).put("position", page.position).put("width", page.width.toDouble()).put("height", page.height.toDouble())
            .put("paper", page.paper.key).put("pdfPage", page.pdfPage ?: JSONObject.NULL).put("revision", page.revision)
            .put("edits", page.edits).put("sent", page.sent).put("read", page.read)
        private fun page(o: JSONObject) = PageInfo(o.getString("id"), o.getDouble("position"), o.getDouble("width").toFloat(), o.getDouble("height").toFloat(),
            Paper.of(o.getString("paper")), if (o.isNull("pdfPage")) null else o.getInt("pdfPage"), o.getLong("revision"), o.getLong("edits"), o.getLong("sent"), o.optLong("read"))

        fun fromJson(o: JSONObject): Notebook = Notebook(
            o.getString("id"), o.getString("title"), o.getBoolean("canvas"), o.getLong("updated"), o.getJSONArray("pages").objects().map(::page),
            o.getJSONArray("gone").strings(), o.getBoolean("created"),
            // До 0.3 ждало только название.
            o.optBoolean("placeWaiting", o.optBoolean("titleWaiting")), o.getBoolean("deleted"), o.getBoolean("pdf"), o.getBoolean("pdfSent"),
            o.optJSONArray("newFiles")?.strings().orEmpty(), o.optString("folder"), o.optLong("trashed"),
            o.optJSONArray("trash")?.objects().orEmpty().map { Gone(page(it), it.optLong("time")) }, Access.of(o.optString("access")), o.optLong("seen"),
        )
    }
}

fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
