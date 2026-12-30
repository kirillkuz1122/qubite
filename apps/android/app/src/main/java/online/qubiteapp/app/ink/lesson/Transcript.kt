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
 * 1) Если урок уже расшифрован в реальном времени на устройстве ([Lesson.transcribed]), звук повторно не гоняется — сразу пересказ.
 * 2) Если модель Telegram TinyASR скачана — весь файл разбирается локально на устройстве (~48× быстрее реального времени, без сети).
 * 3) Если модели нет — запасной разбор кусками через `/api/v1/ink/listen`.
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
            val localOk = TinyAsrEngine.available && TinyAsrModels.ready(context)
            lesson = if (localOk) {
                try {
                    runLocal(context, store, notebook, lesson, sound)
                } catch (error: Exception) {
                    Log.w("QubiteLesson", "локальный TinyASR не справился с файлом, откатываюсь на сервер", error)
                    runRemote(context, store, notebook, lesson, sound)
                }
            } else {
                runRemote(context, store, notebook, lesson, sound)
            }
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

    /** Полная офлайн-расшифровка сохранённого `.m4a` локальным Telegram TinyASR (второй проход beam=4). */
    private fun runLocal(context: Context, store: InkStore, notebook: String, lesson: Lesson, sound: File): Lesson {
        val lang = TinyAsrModels.language(context)
        val book = store[notebook]
        val title = listOfNotNull(book?.title?.takeIf { it.isNotBlank() }, book?.folder?.takeIf { it.isNotBlank() }).joinToString(" · ")
        val builder = AsrTranscriptBuilder()
        TinyAsrEngine.openFile(context, lang, title = title).use { decoder ->
            Sound.decodeTo16kFloat(sound) { pcm, p ->
                decoder.push(pcm, pcm.size)
                while (true) {
                    val next = decoder.next() ?: break
                    builder.applyFileWords(next)
                }
                progress.value = Progress(lesson.id, (p * 0.9f).coerceIn(0f, 0.9f))
            }
            decoder.finish()
            while (true) {
                val next = decoder.next() ?: break
                builder.applyFileWords(next)
            }
        }
        val saved = Lessons.save(store, notebook, lesson.copy(said = builder.segments(), transcribed = true))
        LessonService.changed.value++
        return saved
    }

    /** Запасной путь через сервер, когда офлайн-модель ещё не скачана. */
    private fun runRemote(context: Context, store: InkStore, notebook: String, from: Lesson, sound: File): Lesson {
        val api = Api(context)
        var lesson = from
        val piece = File(context.cacheDir, "piece-${lesson.id}.m4a")
        // Продолжаем с середины только если прошлый раз уже шёл серверный разбор (remoteOffsetMs > 0);
        // иначе (например, после неполной живой расшифровки с произвольными таймкодами фраз) разбираем файл целиком с нуля.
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
                if (said.size % 8 == 0) { lesson = Lessons.save(store, notebook, lesson.copy(said = said.toList(), remoteOffsetMs = at)); LessonService.changed.value++ }
            }
        } finally {
            piece.delete()
        }
        lesson = Lessons.save(store, notebook, lesson.copy(said = said.toList(), transcribed = true, remoteOffsetMs = at))
        LessonService.changed.value++
        return lesson
    }
}
