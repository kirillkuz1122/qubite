package online.qubiteapp.app.ink.agent

import online.qubiteapp.app.ink.model.Box
import org.json.JSONArray
import org.json.JSONObject

/** Дело на листе, о котором договорились с Нейтом (`InkAct` на сервере): написать, нарисовать, выделить, посчитать… */
data class Order(val kind: Kind, val title: String, val body: String) {
    /** [key] — имя на сервере, [sign] — служебная строка, которой он о деле просит, [doing] — что он сейчас делает. */
    enum class Kind(val key: String, val sign: String, val doing: String) {
        Write("write", "@лист", "Пишу"), Scheme("scheme", "@схема", "Рисую"), Table("table", "@таблица", "Черчу"), Graph("graph", "@график", "Строю"), Picture("picture", "@рисунок", "Рисую"),
        Mark("mark", "@выдели", "Выделяю"), Sheet("sheet", "@новый лист", "Беру новый лист"), Erase("erase", "@сотри", "Стираю"), Code("code", "@код", "Считаю"), Look("look", "@посмотри", "Смотрю, что вышло"),
        Color("color", "@цвет", "Перекрашиваю"), Tape("tape", "@лента", "Клею ленту"), Sticker("sticker", "@стикер", "Клею стикер"), Tool("tool", "@инструмент", "Меняю инструмент");
        /** Остаётся на листе как рисунок с названием: его можно показать, стереть и вспомнить. */
        val drawn get() = this == Scheme || this == Table || this == Graph || this == Picture
    }

    /** Как назвать его человеку. */
    val name get() = when (kind) {
        Kind.Graph -> "График ${body.lineSequence().first()}"
        Kind.Write -> body.lineSequence().map { it.trim('#', '*', '-', ' ') }.firstOrNull { it.isNotEmpty() }.orEmpty().let { if (it.length > 42) it.take(40).trimEnd() + "…" else it }
        Kind.Mark -> phrases.let { if (it.size > 1) "«${it.first()}» и ещё ${it.size - 1}" else "«${it.firstOrNull().orEmpty()}»" }
        Kind.Color -> title.ifEmpty { body.ifEmpty { "цвет" } }
        Kind.Tape -> title.ifEmpty { "Лента" }
        Kind.Sticker -> title.ifEmpty { "Стикер" }
        Kind.Tool -> title.ifEmpty { "Инструмент" }
        else -> title.ifEmpty { if (kind == Kind.Scheme) "Схема" else if (kind == Kind.Table) "Таблица" else "Рисунок" }
    }
    /** Что выделить: каждое место — своей строкой. */
    val phrases get() = body.lines().map { it.trim().trim('-', '•', '«', '»', '"', '*', ' ') }.filter { it.isNotEmpty() }
    /** Служебной строкой, как он сам её пишет: по прошлым репликам он помнит, что уже сделал. */
    fun told() = listOf(if (kind == Kind.Graph) "${kind.sign} $body" else "${kind.sign} $title".trim(), if (kind == Kind.Graph) "" else body).filter { it.isNotEmpty() }.joinToString("\n")
    fun toJson(): JSONObject = JSONObject().put("kind", kind.key).put("title", title).put("body", body)

    companion object {
        /** null — дело из новой версии сервера: этого мы ещё не умеем. */
        fun of(o: JSONObject): Order? = Kind.entries.firstOrNull { it.key == o.optString("kind") }?.let { Order(it, o.optString("title").trim(), o.optString("body").trim()) }
    }
}

/**
 * Сделанное дело: лист и место на нём; [note] — что ответила программа, [problem] — почему не вышло. [from]…[to] — время его линий: по
 * нему Нейт находит и стирает только своё.
 */
data class Done(val order: Order, val page: String = "", val box: Box? = null, val note: String = "", val problem: String = "", val from: Long = 0, val to: Long = 0) {
    val ok get() = problem.isEmpty()
    fun toJson(): JSONObject = order.toJson().put("page", page).put("note", note).put("problem", problem).put("from", from).put("to", to).apply { box?.let { put("box", JSONArray(listOf(it.left, it.top, it.right, it.bottom))) } }

    companion object {
        fun of(o: JSONObject): Done? = Order.of(o)?.let { order ->
            val box = o.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { b -> Box(b.getDouble(0).toFloat(), b.getDouble(1).toFloat(), b.getDouble(2).toFloat(), b.getDouble(3).toFloat()) }
            Done(order, o.optString("page"), box, o.optString("note"), o.optString("problem"), o.optLong("from"), o.optLong("to"))
        }
    }
}
