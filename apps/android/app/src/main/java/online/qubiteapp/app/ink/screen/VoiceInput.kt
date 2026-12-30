package online.qubiteapp.app.ink.screen

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.lesson.AudioCapturer
import online.qubiteapp.app.ink.lesson.Sound
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import org.json.JSONObject

/**
 * Голосовой ввод для полей агента (Нейта): пишет короткий звук и сразу распознаёт его
 * через бесплатный `ds-free` (`ds_free:gigachat-asr`, `/api/v1/ink/listen`) без загрузки
 * офлайн-модели TinyASR. Ничего не отправляет само: текст вставляется в редактируемое поле.
 */
class VoiceInput(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onText: (String) -> Unit,
) : AutoCloseable {
    var recording by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private val stopped = AtomicBoolean(false)

    /** Начать запись. Права на микрофон проверяет экран до вызова. */
    fun start() {
        if (recording || busy) return
        problem = null
        stopped.set(false)
        recording = true
        val app = context.applicationContext as QubiteApp
        job = app.scope.launch(Dispatchers.IO) {
            var capturer: AudioCapturer? = null
            val raw = File(context.cacheDir, "voice-${System.nanoTime()}.aac")
            val clip = File(context.cacheDir, "voice-${System.nanoTime()}.m4a")
            val failure = AtomicReference<String?>(null)
            var heard = ""
            try {
                capturer = AudioCapturer(
                    outFile = raw,
                    maxDurationMs = MAX_MS,
                    onPcm = { _, _ -> },
                    onMaxDuration = { stopped.set(true) },
                    onError = { message -> failure.compareAndSet(null, message); stopped.set(true) },
                )
                capturer.start()
                while (!stopped.get()) {
                    delay(40)
                }
                capturer.stop()
                capturer = null
                if (!raw.exists() || raw.length() < 1_000L) return@launch
                withContext(Dispatchers.Main) {
                    recording = false
                    busy = true
                }
                val durationMs = Sound.copy(raw, clip).coerceAtLeast(1L)
                val body = JSONObject()
                    .put("request_id", UUID.randomUUID().toString())
                    .put("audio", Base64.encodeToString(clip.readBytes(), Base64.NO_WRAP))
                    .put("mime", "audio/mp4")
                    .put("duration_ms", durationMs)
                heard = Api(context).send("POST", "/api/v1/ink/listen", body, slow = true)
                    .optString("text")
                    .trim()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiException) {
                val msg = if (error.status == 401) "Войдите в Qubite, чтобы распознать голос" else error.message
                failure.compareAndSet(null, msg)
            } catch (error: IOException) {
                Log.w("QubiteVoice", "голосовой ввод не вышел", error)
                failure.compareAndSet(null, "Нет связи с DS Free для распознавания речи")
            } catch (error: Exception) {
                Log.w("QubiteVoice", "голосовой ввод не вышел", error)
                failure.compareAndSet(null, error.message ?: "Не удалось записать голос")
            } finally {
                try { capturer?.stop() } catch (_: Exception) {}
                raw.delete()
                clip.delete()
                scope.launch(Dispatchers.Main) {
                    recording = false
                    busy = false
                    failure.get()?.let { problem = it }
                    if (heard.isNotBlank()) onText(heard)
                }
            }
        }
    }

    /** Остановить запись и отправить звук в `ds-free`. Повторный вызов безопасен. */
    fun stop() { if (recording) stopped.set(true) }
    fun refuse(message: String) { problem = message }
    fun clearProblem() { problem = null }
    override fun close() = stop()

    companion object { const val MAX_MS = 60_000L }
}

/** Строка состояния голосового ввода: «Слушаю…», «Распознаю через DS Free…» или ошибка. */
@Composable
fun VoiceStatus(input: VoiceInput) {
    val c = LocalColors.current
    val shown = input.problem ?: when {
        input.busy -> "Распознаю через DS Free…"
        input.recording -> "Слушаю…"
        else -> return
    }
    FloatingPanel(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(
            Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (input.recording) Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(c.red))
            QText(shown, QText.small, if (input.problem != null) c.redInk else c.ink, Modifier.weight(1f), maxLines = 4)
            if (input.recording) QButton("Готово", input::stop, kind = ButtonKind.Fill)
            if (input.busy) Thinking()
        }
    }
}
