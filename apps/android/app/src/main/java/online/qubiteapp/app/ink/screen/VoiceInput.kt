package online.qubiteapp.app.ink.screen

import android.content.Context
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.lesson.AsrTranscriptBuilder
import online.qubiteapp.app.ink.lesson.AudioCapturer
import online.qubiteapp.app.ink.lesson.TinyAsrEngine
import online.qubiteapp.app.ink.lesson.TinyAsrModels
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText

/**
 * Голосовой ввод в поле Нейта: пишет короткий звук 16 кГц и распознаёт его уже имеющейся офлайн-речью TinyASR.
 * Ничего не отправляет само: распознанный текст дописывается в редактируемое поле.
 */
class VoiceInput(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onText: (String) -> Unit,
) : AutoCloseable {
    private class Chunk(val samples: FloatArray)

    var recording by mutableStateOf(false); private set
    var partial by mutableStateOf(""); private set
    var committed by mutableStateOf(""); private set
    var problem by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private val queue = ConcurrentLinkedQueue<Chunk>()
    private val stopped = AtomicBoolean(false)
    private val builder = AsrTranscriptBuilder()

    /** Начать слушать. Права и модель проверяет экран до вызова. */
    fun start() {
        if (recording) return
        problem = null; partial = ""; committed = ""; builder.beginSession(0L)
        while (queue.poll() != null) {}
        stopped.set(false); recording = true
        val app = context.applicationContext as QubiteApp
        job = app.scope.launch(Dispatchers.Default) {
            var session: TinyAsrEngine.Session? = null
            var capturer: AudioCapturer? = null
            var temp: File? = null
            val failure = AtomicReference<String?>(null)
            try {
                if (!TinyAsrEngine.available) throw IOException("Распознавание речи недоступно в этой сборке")
                if (!TinyAsrModels.ready(context)) throw IOException("Модель речи ещё не скачана")
                temp = File(context.cacheDir, "voice-${System.nanoTime()}.aac")
                session = TinyAsrEngine.openSession(context, TinyAsrModels.language(context), lowCpu = true)
                capturer = AudioCapturer(
                    outFile = temp,
                    maxDurationMs = MAX_MS,
                    onPcm = { samples, _ -> queue.add(Chunk(samples.copyOf(samples.size))) },
                    onMaxDuration = { stopped.set(true) },
                    onError = { message -> failure.compareAndSet(null, message); stopped.set(true) },
                )
                capturer.start()
                while (!stopped.get()) {
                    val chunk = queue.poll()
                    if (chunk == null) { delay(25); continue }
                    val events = session.push(chunk.samples, chunk.samples.size)
                    if (builder.applyEvents(events)) publish()
                }
                // Сначала останавливаем микрофон, чтобы в очередь попали последние куски.
                capturer.stop(); capturer = null
                // Дожать то, что уже лежит в очереди, и попросить сессию закончить фразу.
                while (true) {
                    val chunk = queue.poll() ?: break
                    val events = session.push(chunk.samples, chunk.samples.size)
                    if (builder.applyEvents(events)) publish()
                }
                if (builder.applyEvents(session.finish())) publish()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("QubiteVoice", "голосовой ввод не вышел", error)
                failure.compareAndSet(null, error.message ?: "Не удалось записать голос")
            } finally {
                try { capturer?.stop() } catch (_: Exception) {}
                try { session?.close() } catch (_: Exception) {}
                try { temp?.delete() } catch (_: Exception) {}
                val heard = VoiceText.transcript(builder.segments().map { it.text }, builder.partial)
                scope.launch(Dispatchers.Main) {
                    recording = false; partial = ""; committed = ""
                    failure.get()?.let { problem = it }
                    if (heard.isNotBlank()) onText(heard)
                }
            }
        }
    }

    /** Закончить запись: дождаться последнего куска и дописать распознанное в поле. Повторный вызов безопасен. */
    fun stop() { if (recording) stopped.set(true) }
    fun refuse(message: String) { problem = message }
    fun clearProblem() { problem = null }
    private fun publish() {
        val done = builder.segments().joinToString("\n") { it.text }
        val tail = builder.partial
        scope.launch(Dispatchers.Main) { committed = done; partial = tail }
    }
    override fun close() = stop()

    companion object { const val MAX_MS = 60_000L }
}

/** Строка состояния голосового ввода: «Слушаю…», распознанное и «Готово»; в поле ничего не уходит до нажатия. */
@Composable
fun VoiceStatus(input: VoiceInput) {
    val c = LocalColors.current
    val preview = VoiceText.transcript(listOf(input.committed), input.partial)
    val shown = input.problem ?: when {
        preview.isNotBlank() -> preview
        input.recording -> "Слушаю…"
        else -> return
    }
    FloatingPanel(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (input.recording) Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(c.red))
            QText(shown, QText.small, if (input.problem != null) c.redInk else c.ink, Modifier.weight(1f), maxLines = 4)
            if (input.recording) QButton("Готово", input::stop, kind = ButtonKind.Fill)
        }
    }
}

/** Карточка офлайн-речи: модель ещё не скачана или качается. По готовности сразу начинает слушать. */
@Composable
fun VoiceSetupCard(ready: () -> Unit, close: () -> Unit) {
    val c = LocalColors.current
    val context = LocalContext.current
    val status by TinyAsrModels.status.collectAsState()
    LaunchedEffect(Unit) { TinyAsrModels.refresh(context) }
    LaunchedEffect(status) { if (status is TinyAsrModels.Status.Ready) ready() }
    FloatingPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QText("Голосовой ввод", QText.ui, c.ink, Modifier.weight(1f))
                QButton("Закрыть", close, kind = ButtonKind.Quiet)
            }
            when (val st = status) {
                is TinyAsrModels.Status.Missing -> {
                    QText("Распознаёт речь без сети. Нужна модель Telegram TinyASR (${TinyAsrModels.SIZE_MB} МБ).", QText.small, c.mute)
                    QButton("Скачать модель (${TinyAsrModels.SIZE_MB} МБ)", { TinyAsrModels.download(context.applicationContext as QubiteApp) }, Modifier.fillMaxWidth(), ButtonKind.Fill)
                }
                is TinyAsrModels.Status.Downloading -> { QText(st.label, QText.small, c.mute); Thinking() }
                is TinyAsrModels.Status.Ready -> QText("Модель готова.", QText.small, c.mute)
                is TinyAsrModels.Status.Failed -> {
                    QText(st.message, QText.small, c.redInk)
                    QButton("Повторить загрузку", { TinyAsrModels.download(context.applicationContext as QubiteApp) }, Modifier.fillMaxWidth(), ButtonKind.Fill)
                }
            }
        }
    }
}
