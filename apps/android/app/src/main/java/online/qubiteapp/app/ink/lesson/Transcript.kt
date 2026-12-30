package online.qubiteapp.app.ink.lesson

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.model.strings
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Think
import org.json.JSONObject

/**
 * Расшифровка урока и краткий пересказ.
 * Во время урока живой текст идёт локально (Telegram TinyASR), а после остановки весь файл всегда
 * проходит через бесплатный `ds-free` (`/api/v1/ink/listen`, `ds_free:gigachat-asr`) и следом
 * собирается пересказ. При отсутствии сети локальный черновик остаётся на месте.
 */
object Transcript {
    /** Что делается сейчас: урок и доля 0…1; доля 1 — составляется пересказ. */
    class Progress(val lesson: String, val part: Float)
    val progress = MutableStateFlow<Progress?>(null)
    val problem = MutableStateFlow<String?>(null)
    private var job: Job? = null

    /** Кусок короче — точнее место, но больше оборванных слов (для серверного запасного пути). */
    private const val PIECE_MS = 40_000L

    fun start(app: QubiteApp, notebook: String, lesson: Lesson) {
        if (job?.isActive == true) return
        problem.value = null
        job = app.scope.launch {
            try { run(app, notebook, lesson) }
            catch (error: ApiException) { problem.value = if (error.status == 401) "Войдите в Qubite, чтобы составить пересказ урока" else error.message }
            catch (error: IOException) { problem.value = "Нет связи: расшифрую, когда нажмёте ещё раз"; Log.i("QubiteLesson", "расшифровка: ${error.message}") }
            finally { progress.value = null }
        }
    }

    private suspend fun run(context: Context, notebook: String, from: Lesson) = withContext(Dispatchers.IO) {
        val store = InkStore.of(context)
        var lesson = from

        if (!lesson.transcribed) {
            val sound = Lessons.sound(store, notebook, lesson) ?: throw IOException("звука ещё нет на этом устройстве")
            lesson = runRemote(context, store, notebook, lesson, sound)
        }

        progress.value = Progress(lesson.id, 1f)
        try {
            if (lesson.summary == null && lesson.text.length > 80) {
                Think.ask(context, "summary", text = lesson.text.take(58_000)).data?.let { data ->
                    Lessons.save(
                        store,
                        notebook,
                        lesson.copy(
                            title = data.optString("title").trim().ifEmpty { lesson.title },
                            summary = Lesson.Summary(
                                data.optJSONArray("main")?.strings().orEmpty(),
                                data.optJSONArray("terms")?.objects().orEmpty().map { it.optString("word") to it.optString("about") },
                                data.optString("homework"),
                                data.optJSONArray("questions")?.strings().orEmpty(),
                            ),
                        ),
                    )
                    LessonService.changed.value++
                }
            }
        } finally {
            InkSync.poke(context, (context.applicationContext as QubiteApp).scope)
        }
    }

    /** Точная расшифровка сохранённого `.m4a` через бесплатный `ds-free` (`/api/v1/ink/listen`). */
    private fun runRemote(context: Context, store: InkStore, notebook: String, from: Lesson, sound: File): Lesson {
        val api = Api(context)
        var lesson = from
        val piece = File(context.cacheDir, "piece-${lesson.id}.m4a")
        // Продолжаем с середины только если прошлый раз уже шёл серверный разбор (remoteOffsetMs > 0);
        // иначе (после живого черновика TinyASR) разбираем файл с нуля, не затирая черновик до успеха.
        val startAt = lesson.remoteOffsetMs.coerceAtLeast(0L)
        val said = if (startAt > 0L) lesson.said.toMutableList() else ArrayList()
        var at = startAt
        try {
            while (at < lesson.length) {
                progress.value = Progress(lesson.id, at / lesson.length.toFloat())
                val length = Sound.copy(sound, piece, at * 1_000, minOf(at + PIECE_MS, lesson.length) * 1_000)
                val body = JSONObject().put("request_id", UUID.randomUUID().toString()).put("audio", Base64.encodeToString(piece.readBytes(), Base64.NO_WRAP)).put("mime", "audio/mp4").put("duration_ms", length.coerceAtLeast(1))
                val text = api.send("POST", "/api/v1/ink/listen", body, slow = true).getString("text").trim()
                said += Lesson.Said(at, text)
                at += PIECE_MS
                // Короткий урок не трогаем до конца (черновик TinyASR цел при обрыве); длинный сохраняем точками.
                if (said.size % 8 == 0 && (startAt > 0L || lesson.length > 10 * 60_000L)) {
                    lesson = Lessons.save(store, notebook, lesson.copy(said = said.toList(), remoteOffsetMs = at))
                    LessonService.changed.value++
                }
            }
        } finally {
            piece.delete()
        }
        lesson = Lessons.save(store, notebook, lesson.copy(said = said.toList(), transcribed = true, remoteOffsetMs = at))
        LessonService.changed.value++
        return lesson
    }
}
