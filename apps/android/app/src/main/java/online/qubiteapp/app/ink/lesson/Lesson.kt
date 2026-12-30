package online.qubiteapp.app.ink.lesson

import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.model.strings
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Урок: звук, закладки, расшифровка и пересказ. [start] — когда началась запись (мс с 1970): по нему написанное находит свои
 * слова, потому что каждый штрих тоже помнит время. Все остальные времена — от начала записи.
 */
data class Lesson(
    val id: String, val rev: Int, val sound: String, val start: Long, val length: Long, val title: String,
    val marks: List<Mark> = emptyList(), val said: List<Said> = emptyList(), val summary: Summary? = null,
    /** Звук уже полностью расшифрован (на устройстве через TinyASR или на сервере). */
    val transcribed: Boolean = false,
    /** Сколько миллисекунд уже пройдено серверной расшифровкой кусками (для надёжного продолжения без пропусков). */
    val remoteOffsetMs: Long = 0L,
) {
    /** Важный момент: [page] — на каком листе писали. */
    data class Mark(val at: Long, val page: String)
    data class Said(val at: Long, val text: String)
    data class Summary(val main: List<String>, val terms: List<Pair<String, String>>, val homework: String, val questions: List<String>)

    val end get() = start + length
    val text get() = said.joinToString("\n") { it.text }

    fun toJson(): JSONObject = JSONObject().put("kind", KIND).put("lesson", id).put("rev", rev).put("sound", sound).put("start", start).put("length", length).put("title", title)
        .put("marks", JSONArray(marks.map { JSONObject().put("at", it.at).put("page", it.page) })).put("said", JSONArray(said.map { JSONObject().put("at", it.at).put("text", it.text) }))
        .put("done", transcribed)
        .put("remote_at", remoteOffsetMs)
        .put("summary", summary?.let { s -> JSONObject().put("main", JSONArray(s.main)).put("terms", JSONArray(s.terms.map { JSONArray(listOf(it.first, it.second)) })).put("homework", s.homework).put("questions", JSONArray(s.questions)) } ?: JSONObject.NULL)

    companion object {
        const val KIND = "lesson"
        fun of(o: JSONObject): Lesson? {
            if (o.optString("kind") != KIND) return null
            val length = o.getLong("length")
            val said = o.optJSONArray("said")?.objects().orEmpty().map { Said(it.getLong("at"), it.optString("text")) }
            val legacyChunked = said.isNotEmpty() && said.withIndex().all { (i, s) -> s.at == i * 40_000L }
            val done = if (o.has("done")) o.optBoolean("done") else length > 0 && legacyChunked && said.size * 40_000L >= length
            val remoteAt = if (o.has("remote_at")) o.optLong("remote_at", 0L).coerceAtLeast(0L) else if (legacyChunked) said.size * 40_000L else 0L
            return Lesson(
                o.getString("lesson"), o.getInt("rev"), o.getString("sound"), o.getLong("start"), length, o.optString("title"),
                o.optJSONArray("marks")?.objects().orEmpty().map { Mark(it.getLong("at"), it.optString("page")) }, said,
                o.optJSONObject("summary")?.let { s -> Summary(s.getJSONArray("main").strings(), s.getJSONArray("terms").let { a -> List(a.length()) { i -> a.getJSONArray(i).let { it.getString(0) to it.getString(1) } } }, s.optString("homework"), s.getJSONArray("questions").strings()) },
                transcribed = done,
                remoteOffsetMs = remoteAt,
            )
        }
    }
}

/**
 * Уроки тетради. Лежат её обычными файлами: звук `<uuid>.m4a` и описание `<uuid>.json`, поэтому сами приезжают на другие
 * устройства. Файл под своим именем не меняется: новая закладка — новое описание с большим [Lesson.rev], читаем последнее.
 */
object Lessons {
    fun all(store: InkStore, notebook: String): List<Lesson> = store.files(notebook).listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { file ->
        try { Lesson.of(JSONObject(file.readText())) } catch (error: JSONException) { Log.w("QubiteLesson", "описание урока ${file.name} не читается", error); null } catch (_: IOException) { null }
    }.groupBy { it.id }.map { (_, all) -> all.maxBy { it.rev } }.sortedByDescending { it.start }

    fun sound(store: InkStore, notebook: String, lesson: Lesson): File? = store.file(notebook, lesson.sound)?.takeIf { it.exists() }

    /** Записать следующее описание; возвращает его. */
    fun save(store: InkStore, notebook: String, lesson: Lesson): Lesson {
        val next = lesson.copy(rev = lesson.rev + 1); val name = "${UUID.randomUUID()}.json"
        val folder = store.files(notebook).apply { mkdirs() }; val temp = File(folder, "$name.tmp")
        temp.writeText(next.toJson().toString())
        if (!temp.renameTo(File(folder, name))) throw IOException("Урок не сохранился")
        store.update(notebook) { it.copy(newFiles = it.newFiles + name) }
        return next
    }
}
