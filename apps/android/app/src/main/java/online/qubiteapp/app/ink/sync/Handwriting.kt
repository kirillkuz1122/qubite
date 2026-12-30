/*
 * Чтение рукописного текста на устройстве (ML Kit Digital Ink). Разбивка на строки упрощена из HandwritingLayout.kt
 * проекта Folio (https://github.com/allient/folio), Copyright Allient, Apache License 2.0.
 */
package online.qubiteapp.app.ink.sync

import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.box

/**
 * Чтение рукописи на планшете: быстро и без сети, но чужой для программы почерк она часто читает неверно. Поэтому её
 * варианты — черновик, а точно читает модель по образцам ([online.qubiteapp.app.ink.sync.Think]).
 */
class Handwriting private constructor(private val readers: List<DigitalInkRecognizer>) : AutoCloseable {
    /** Планшет умеет читать сам; нет — модели ещё не скачались. */
    val able get() = readers.isNotEmpty()

    /** Строка рукописи: её штрихи и варианты чтения, лучший — первым. */
    class Line(val strokes: List<InkStroke>, val variants: List<String>)

    /** [before] — что уже написано раньше: по нему угадывается продолжение. */
    suspend fun lines(strokes: List<InkStroke>, before: String = "", most: Int = 5): List<Line> =
        Companion.lines(strokes.filter { reads(it) }).map { line -> Line(line, variants(line, before, most)) }

    private suspend fun variants(line: List<InkStroke>, before: String, most: Int): List<String> {
        val area = line.box() ?: return emptyList()
        val ink = Ink.builder().apply {
            var clock = 0L
            for (stroke in line) {
                val one = Ink.Stroke.builder()
                for (i in 0 until stroke.count) one.addPoint(Ink.Point.create(stroke.x(i) - area.left, stroke.y(i) - area.top, clock + stroke.time(i).toLong()))
                addStroke(one.build())
                clock += stroke.time(stroke.count - 1).toLong() + 200
            }
        }.build()
        val context = RecognitionContext.builder().setPreContext(before.takeLast(20)).setWritingArea(WritingArea(area.width, area.height)).build()
        // Русское чтение — первым: чередуем языки, чтобы и английский вариант был среди верхних.
        val each = readers.map { reader -> reader.recognize(ink, context).await().candidates.map { it.text.trim() }.filter { it.isNotEmpty() } }
        return (0 until most).flatMap { n -> each.mapNotNull { it.getOrNull(n) } }.distinct().take(most * 2)
    }

    /** Для поиска: каждая строка по-русски и по-английски. */
    suspend fun read(strokes: List<InkStroke>): String = lines(strokes, most = 1).joinToString("") { line -> line.variants.joinToString("") { it + "\n" } }

    override fun close() = readers.forEach { it.close() }

    companion object {
        private val LANGUAGES = listOf("ru", "en-US")

        /**
         * Модели (~20 МБ каждая) скачиваются один раз и сами. Ещё не скачались — при [waitDownload] ждём немного, а для
         * мгновенных подсказок ([waitDownload] = false) ставим загрузку в фон и сразу возвращаем уже скачанные модели.
         */
        suspend fun open(waitDownload: Boolean = true): Handwriting {
            val manager = RemoteModelManager.getInstance()
            val models = LANGUAGES.mapNotNull { DigitalInkRecognitionModelIdentifier.fromLanguageTag(it) }.map { DigitalInkRecognitionModel.builder(it).build() }
            val ready = try {
                val missing = models.filter { !manager.isModelDownloaded(it).await() }.map { manager.download(it, DownloadConditions.Builder().build()) }
                if (waitDownload && missing.isNotEmpty()) withTimeoutOrNull(DOWNLOAD_MS) { missing.forEach { it.await() } }
                models.filter { manager.isModelDownloaded(it).await() }
            } catch (error: CancellationException) { throw error } catch (error: Exception) { Log.i("QubiteHand", "планшет читать не умеет", error); emptyList() }
            return Handwriting(ready.map { DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(it).build()) })
        }
        private const val DOWNLOAD_MS = 4_000L

        /** Это могут быть буквы: не фигура и не маркер. */
        fun reads(stroke: InkStroke) = !stroke.shape && stroke.pen != PenKind.Highlighter && stroke.count > 0

        /** Штрихи по написанным строкам, сверху вниз; точки и чёрточки — к ближайшей строке. */
        fun lines(strokes: List<InkStroke>): List<List<InkStroke>> {
            if (strokes.isEmpty()) return emptyList()
            fun middle(s: InkStroke) = (s.bounds.top + s.bounds.bottom) / 2
            val letter = strokes.map { it.bounds.height }.sorted()[(strokes.size - 1) * 3 / 4].coerceAtLeast(1f)
            val (marks, letters) = strokes.partition { it.bounds.height < letter * .35f }
            val lines = mutableListOf<MutableList<InkStroke>>()
            fun level(line: List<InkStroke>) = line.map(::middle).average().toFloat()
            for (s in letters.ifEmpty { strokes }.sortedBy(::middle)) {
                val line = lines.lastOrNull()?.takeIf { abs(middle(s) - level(it)) < letter * .7f }
                if (line != null) line += s else lines += mutableListOf(s)
            }
            if (letters.isNotEmpty()) for (mark in marks) lines.minBy { abs(middle(mark) - level(it)) } += mark
            val order = strokes.withIndex().associate { it.value.id to it.index }
            return lines.sortedBy(::level).map { line -> line.sortedBy { order[it.id] } }
        }
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { next ->
    addOnSuccessListener { next.resume(it) }
    addOnFailureListener { next.resumeWithException(it) }
    addOnCanceledListener { next.cancel() }
}
