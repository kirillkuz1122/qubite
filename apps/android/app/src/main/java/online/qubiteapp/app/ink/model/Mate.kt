package online.qubiteapp.app.ink.model

import java.time.LocalDate
import java.time.format.DateTimeParseException
import org.json.JSONObject

/**
 * Что из Qubite лежит на листе живой карточкой: документ, дело, проект, событие или другой рисунок. Здесь — то, что было видно в
 * последний раз; свежее приносит [online.qubiteapp.app.ink.sync.Board]. [by] — кто положил: чужого состояния сервер не покажет.
 */
data class Mate(
    val kind: Kind, val id: String, val by: String,
    /** Дело сделано, проект в архиве. */
    val done: Boolean = false,
    /** Срок дела или день события, `2026-12-28`, и время `16:00`; пусто — нет. */
    val date: String = "", val time: String = "",
    /** Дел в проекте (из них [ready] сделано) или листов в тетради. */
    val count: Int = 0, val ready: Int = 0,
    /** Удалено в Qubite. */
    val gone: Boolean = false,
    /** Когда это узнали, мс: на двух планшетах верна карточка поновее. */
    val at: Long = 0,
) {
    enum class Kind(val key: String, val title: String, private val address: String) {
        Task("planner.task", "Дело", "/planner?task="), Doc("docs.page", "Документ", "/docs/"), Project("planner.project", "Проект", "/planner/project/"),
        Event("calendar.event", "Событие", "/calendar?event="), Ink("ink.notebook", "Рисунок", "/ink/");

        /** Страница сайта с этим объектом. */
        fun path(id: String) = address + id
        companion object { fun of(key: String) = entries.firstOrNull { it.key == key } }
    }

    val path get() = kind.path(id)
    fun late(today: LocalDate = LocalDate.now()) = kind == Kind.Task && !done && !gone && date.isNotEmpty() && date < today.toString()

    /** Строка под названием; [note] — начало документа, заметка к делу, место события. */
    fun line(note: String, today: LocalDate = LocalDate.now()): String = when {
        gone -> "Удалено в Qubite"
        kind == Kind.Doc -> note.ifBlank { "Пустой документ" }
        kind == Kind.Ink -> if (count == 0) "Черновик" else "Листов: $count"
        kind == Kind.Project -> if (done) "В архиве" else if (count == 0) "Дел пока нет" else "$ready из $count ${if (count % 10 == 1 && count % 100 != 11) "дела" else "дел"}"
        else -> listOf(if (done) "Сделано" else day(today), note).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { "Без срока" }
    }

    /** «Пт, 15 янв, 16:00». Не «завтра»: карточка остаётся на листе и на его картинке надолго. */
    private fun day(today: LocalDate): String {
        val d = try { LocalDate.parse(date) } catch (_: DateTimeParseException) { return "" }
        return "${WEEK[d.dayOfWeek.value - 1]}, ${d.dayOfMonth} ${MONTHS[d.monthValue - 1]}" + (if (d.year == today.year) "" else " ${d.year}") + if (time.isEmpty()) "" else ", $time"
    }

    fun toJson(): JSONObject = JSONObject().put("kind", kind.key).put("id", id).put("by", by).put("done", done).put("date", date).put("time", time).put("count", count).put("ready", ready).put("gone", gone).put("at", at)

    companion object {
        /** null — вид из более новой версии: останется обычная ссылка. */
        fun of(o: JSONObject): Mate? = Kind.of(o.optString("kind"))?.let { kind ->
            Mate(kind, o.getString("id"), o.optString("by"), o.optBoolean("done"), o.optString("date"), o.optString("time"), o.optInt("count"), o.optInt("ready"), o.optBoolean("gone"), o.optLong("at"))
        }
        private val WEEK = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
        private val MONTHS = listOf("янв", "фев", "мар", "апр", "мая", "июн", "июл", "авг", "сен", "окт", "ноя", "дек")
    }
}
