/*
 * Чтение рукописного текста на устройстве (ML Kit Digital Ink). Разбивка на строки упрощена из HandwritingLayout.kt
 * проекта Folio (https://github.com/allient/folio), Copyright Allient, Apache License 2.0.
 */
package online.qubiteapp.app.ink.sync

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
import kotlinx.coroutines.suspendCancellableCoroutine
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.box

/** Текст нужен только поиску: читаем каждую строку по-русски и по-английски и храним оба чтения. */
class Handwriting private constructor(private val readers: List<DigitalInkRecognizer>) : AutoCloseable {

    suspend fun read(strokes: List<InkStroke>): String {
        val text = StringBuilder()
        for (line in lines(strokes.filter { !it.shape && it.pen != PenKind.Highlighter && it.count > 0 })) {
            val area = line.box() ?: continue
            val ink = Ink.builder().apply {
                var clock = 0L
                for (stroke in line) {
                    val one = Ink.Stroke.builder()
                    for (i in 0 until stroke.count) one.addPoint(Ink.Point.create(stroke.x(i) - area.left, stroke.y(i) - area.top, clock + stroke.time(i).toLong()))
                    addStroke(one.build())
                    clock += stroke.time(stroke.count - 1).toLong() + 200
                }
            }.build()
            val context = RecognitionContext.builder().setPreContext("").setWritingArea(WritingArea(area.width, area.height)).build()
            readers.mapNotNull { it.recognize(ink, context).await().candidates.firstOrNull()?.text?.trim() }.filter { it.isNotEmpty() }.distinct()
                .forEach { text.append(it).append('\n') }
        }
        return text.toString()
    }

    override fun close() = readers.forEach { it.close() }

    companion object {
        private val LANGUAGES = listOf("ru", "en-US")

        /** Модели (~20 МБ каждая) скачиваются один раз. */
        suspend fun open(): Handwriting {
            val manager = RemoteModelManager.getInstance()
            val models = LANGUAGES.mapNotNull { DigitalInkRecognitionModelIdentifier.fromLanguageTag(it) }.map { DigitalInkRecognitionModel.builder(it).build() }
            for (model in models) if (!manager.isModelDownloaded(model).await()) manager.download(model, DownloadConditions.Builder().build()).await()
            return Handwriting(models.map { DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(it).build()) })
        }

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
