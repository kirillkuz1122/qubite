package online.qubiteapp.app.ink.agent

import android.content.Context
import android.util.Log
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.Lessons
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Reading

/**
 * Тетрадь словами: чтобы агент знал её всю, а не только то, на что смотрит. Рукопись читается заранее, для поиска, и помнится
 * по строкам ([Reading]); напечатанное, таблицы, формулы графиков и уроки добавляются как есть.
 */
class Notes(val text: String, /** Сколько в тетради слов по существу: пусто — показать агенту сам лист. */ val said: Int) {
    companion object {
        /** Сервер берёт до ста тысяч знаков; уроку — не больше трети. */
        private const val MOST = 90_000
        private const val LESSONS = 30_000
        private const val READ_MS = 9_000L

        /**
         * [open] — номер открытого листа. [whole] — спрашивают про всю тетрадь: непрочитанные строки сначала дочитать, а не
         * просто сказать, что они есть; [doing] расскажет об этом человеку.
         */
        suspend fun of(context: Context, store: InkStore, notebook: String, sheets: List<List<InkItem>>, canvas: Boolean, open: Int, whole: Boolean, doing: (String) -> Unit): Notes = withContext(Dispatchers.IO) {
            val book = store[notebook]; val ink = sheets.map { it.filterIsInstance<InkStroke>() }
            var read = Reading.known(context, ink)
            val unread = read.indices.filter { n -> read[n].any { it.second == null } }
            if (whole && unread.isNotEmpty()) {
                doing("Читаю листы")
                // Человек ждёт ответа: сколько успели, столько и знаем, остальное назовём непрочитанным.
                try { withTimeoutOrNull(READ_MS) { Handwriting.open().use { reader -> for (n in unread) Reading.lines(context, reader, ink[n]) } } }
                catch (error: CancellationException) { throw error } catch (error: Exception) { Log.i("QubiteAgent", "листы не дочитаны", error) }
                read = Reading.known(context, ink)
            }
            // Слова листа и сколько строк на нём ещё не прочитано: второе — служебное, за сказанное не считается.
            val words = sheets.mapIndexed { n, items ->
                val rows = read[n].mapNotNull { (box, text) -> text?.takeIf { it.isNotBlank() }?.let { box.top to it } } +
                    items.mapNotNull { item -> InkSync.printed(item).takeIf { it.isNotBlank() }?.let { item.bounds.top to it.take(4_000) } }
                rows.sortedBy { it.first }.joinToString("\n") { it.second }
            }
            val pages = words.mapIndexed { n, text -> val missing = read[n].count { it.second == null }; text + if (missing > 0) "\n[ещё не прочитано строк: $missing]" else "" }
            val lessons = lessons(Lessons.all(store, notebook))
            val head = "Тетрадь «${book?.title.orEmpty()}»" + (book?.folder?.takeIf { it.isNotEmpty() }?.let { ", папка «$it»" } ?: "") + if (canvas) ", черновик без краёв." else ", листов: ${sheets.size}, открыт лист ${open + 1}."
            // Длинная тетрадь целиком не влезет: ближние к открытому листу важнее.
            val shown = arrayOfNulls<String>(pages.size); var left = MOST - lessons.length; var said = lessons.length
            for (n in pages.indices.sortedBy { abs(it - open) }) {
                val fits = pages[n].length < left; left -= pages[n].length; if (fits) said += words[n].length
                shown[n] = if (pages[n].isEmpty()) "(пусто или рисунок)" else if (fits) pages[n] else "(не поместился)"
            }
            Notes(head + "\n\n" + shown.withIndex().joinToString("\n\n") { (n, text) -> (if (canvas) "" else "— Лист ${n + 1} —\n") + text } + if (lessons.isEmpty()) "" else "\n\n$lessons", said)
        }

        private fun lessons(all: List<Lesson>): String {
            val day = DateFormat.getDateInstance(DateFormat.LONG, Locale("ru"))
            return all.filter { it.summary != null || it.said.isNotEmpty() }.joinToString("\n\n") { one ->
                val s = one.summary
                listOfNotNull(
                    "Урок «${one.title}», ${day.format(Date(one.start))}.", s?.main?.takeIf { it.isNotEmpty() }?.let { "Главное: " + it.joinToString("; ") },
                    s?.terms?.takeIf { it.isNotEmpty() }?.let { "Слова: " + it.joinToString("; ") { (word, about) -> "$word — $about" } }, s?.homework?.takeIf { it.isNotBlank() }?.let { "Задали: $it" },
                    one.text.trim().takeIf { it.isNotEmpty() }?.let { "Что говорили: $it" },
                ).joinToString("\n")
            }.take(LESSONS)
        }
    }
}
