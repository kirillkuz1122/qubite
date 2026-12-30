package online.qubiteapp.app.ink.lesson

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.R
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.sync.InkSync
import org.json.JSONArray
import org.json.JSONObject

/**
 * Запись урока. Служба с уведомлением: иначе система отключит микрофон, как только откроют другое приложение или погасят экран.
 * Параллельно с записью `.aac` потоково расшифровывает речь локально на устройстве через Telegram TinyASR, чтобы текст
 * появлялся в реальном времени и Нейт сразу понимал, что говорят на уроке.
 */
class LessonService : Service() {
    /** Идёт запись: тетрадь, старт, закладки и живая расшифровка. */
    data class Recording(
        val notebook: String,
        val start: Long,
        val marks: List<Lesson.Mark> = emptyList(),
        val said: List<Lesson.Said> = emptyList(),
        val partial: String = "",
        val lang: String = "ru",
        /** Работает ли сейчас живая локальная расшифровка на TinyASR. */
        val liveAsr: Boolean = false,
    )

    private class PcmChunk(val samples: FloatArray, val startMs: Long)

    /** Все ресурсы одной активной части записи, изолированные от предыдущей/следующей при ротации через 90 минут. */
    private class ActivePart(
        val notebook: String,
        val startMs: Long,
        val file: File,
        val capturer: AudioCapturer,
        val channel: Channel<PcmChunk>,
        val builder: AsrTranscriptBuilder,
        val pcmDropped: AtomicBoolean,
        val asrComplete: AtomicBoolean,
        val reloadAsr: AtomicBoolean,
        var job: Job? = null,
    )

    private var active: ActivePart? = null
    @Volatile private var wantedLang: String = "ru"
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> start(intent.getStringExtra(NOTEBOOK).orEmpty())
            MARK -> mark(this)
            LANG -> switchLanguage(intent.getStringExtra(EXTRA_LANG).orEmpty())
            RELOAD_ASR -> active?.reloadAsr?.set(true)
            STOP -> finish()
            else -> if (active == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(notebook: String) {
        if (active != null) return
        ServiceCompat.startForeground(this, NOTE, note(notebook), if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val ts = System.currentTimeMillis()
        val out = File(InkStore.of(this).files(notebook).apply { mkdirs() }, "$TEMP$ts.aac")
        val lang = TinyAsrModels.language(this)
        wantedLang = lang
        val channel = Channel<PcmChunk>(capacity = 64)
        val builder = AsrTranscriptBuilder()
        val dropped = AtomicBoolean(false)
        val complete = AtomicBoolean(false)
        val reload = AtomicBoolean(false)

        lateinit var part: ActivePart
        val made = AudioCapturer(
            outFile = out,
            maxDurationMs = PART_MS.toLong(),
            onPcm = { samples, chunkStartMs ->
                if (!channel.trySend(PcmChunk(samples, chunkStartMs)).isSuccess) dropped.set(true)
            },
            onMaxDuration = { main.post { if (active === part) next() } },
            onError = { msg ->
                main.post {
                    problem.value = msg
                    if (active === part) finish()
                }
            },
        )
        part = ActivePart(notebook, ts, out, made, channel, builder, dropped, complete, reload)
        try {
            made.start()
            active = part
            current.value = Recording(notebook, ts, lang = lang, liveAsr = TinyAsrEngine.available && TinyAsrModels.ready(this))
            problem.value = null
            part.job = startLiveAsr(part)
        } catch (error: Exception) {
            Log.e("QubiteLesson", "запись не началась", error)
            channel.close()
            out.delete()
            problem.value = error.message ?: "Микрофон занят или недоступен: запись не началась"
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun switchLanguage(lang: String) {
        val clean = if (lang == "en") "en" else "ru"
        TinyAsrModels.setLanguage(this, clean)
        wantedLang = clean
        active?.reloadAsr?.set(true)
        current.update { it?.copy(lang = clean) }
    }

    private fun startLiveAsr(part: ActivePart): Job {
        val app = application as QubiteApp
        val checkpoint = checkpointFile(part.file)
        val book = InkStore.of(this)[part.notebook]
        val contextTitle = listOfNotNull(book?.title?.takeIf { it.isNotBlank() }, book?.folder?.takeIf { it.isNotBlank() }).joinToString(" · ")
        return app.scope.launch(Dispatchers.Default) {
            var session: TinyAsrEngine.Session? = null
            var sessionLang = wantedLang
            var startedFromBeginning = false
            var pushedBeforeSession = false
            var failed = false
            var commitsSinceSave = 0
            var lastUiMs = 0L

            fun publish(force: Boolean = false) {
                val nowMs = System.currentTimeMillis()
                if (!force && nowMs - lastUiMs < 200L) return
                lastUiMs = nowMs
                val segs = part.builder.segments()
                val partial = part.builder.partial
                val isLive = session != null
                // Атомарно обновляем только свою часть записи: новая часть после ротации через 90 мин никогда не затрётся.
                current.update { cur ->
                    if (cur != null && cur.notebook == part.notebook && cur.start == part.startMs) {
                        cur.copy(said = segs, partial = partial, lang = wantedLang, liveAsr = isLive)
                    } else {
                        cur
                    }
                }
            }

            fun saveCheckpoint(segs: List<Lesson.Said>) {
                try {
                    val tmp = File(checkpoint.path + ".tmp")
                    tmp.writeText(JSONArray(segs.map { JSONObject().put("at", it.at).put("text", it.text) }).toString())
                    tmp.renameTo(checkpoint)
                } catch (_: IOException) {}
            }

            fun openSessionNow(offsetMs: Long): TinyAsrEngine.Session? {
                if (!TinyAsrEngine.available || !TinyAsrModels.ready(app)) return null
                return try {
                    val lang = wantedLang
                    part.builder.beginSession(offsetMs)
                    TinyAsrEngine.openSession(app, lang, title = contextTitle, lowCpu = true).also {
                        sessionLang = lang
                    }
                } catch (error: Exception) {
                    Log.w("QubiteLesson", "живая расшифровка TinyASR не поднялась: ${error.message}")
                    failed = true
                    null
                }
            }

            try {
                session = openSessionNow(0L)
                startedFromBeginning = session != null
                publish(force = true)
                var expectedEndMs = -1L

                for (chunk in part.channel) {
                    // Модель докачалась, сменился язык или при переполнении очереди пропали PCM-буферы:
                    // начинаем новую сессию строго с фактического chunk.startMs, чтобы таймкоды не сдвигались.
                    val gap = session != null && expectedEndMs >= 0L && kotlin.math.abs(chunk.startMs - expectedEndMs) > 250L
                    if (gap || part.reloadAsr.getAndSet(false) || (session != null && sessionLang != wantedLang) || (session == null && !failed && TinyAsrEngine.available && TinyAsrModels.ready(app))) {
                        session?.let { old ->
                            try { part.builder.applyEvents(old.finish()) } catch (_: Exception) {}
                            old.close()
                        }
                        session = openSessionNow(chunk.startMs)
                        if (session != null && pushedBeforeSession) startedFromBeginning = false
                        publish(force = true)
                    }
                    val activeSession = session
                    if (activeSession == null) {
                        pushedBeforeSession = true
                        expectedEndMs = -1L
                        continue
                    }
                    val events = activeSession.push(chunk.samples, chunk.samples.size)
                    expectedEndMs = chunk.startMs + chunk.samples.size * 1_000L / AudioCapturer.SAMPLE_RATE
                    if (part.builder.applyEvents(events)) {
                        val hasCommit = events != null && events.contains("\"commit\"")
                        publish(force = hasCommit)
                        if (hasCommit && ++commitsSinceSave >= 4) {
                            commitsSinceSave = 0
                            saveCheckpoint(part.builder.segments())
                        }
                    }
                }
                // Канал закрыт (запись остановлена): финализируем вторым проходом с абзацами.
                session?.let { activeSession ->
                    val tail = activeSession.finish()
                    part.builder.applyEvents(tail)
                    val segs = part.builder.segments()
                    if (segs.isNotEmpty()) saveCheckpoint(segs)
                    part.asrComplete.set(startedFromBeginning && !part.pcmDropped.get() && !failed)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("QubiteLesson", "живая расшифровка оборвалась", error)
                failed = true
            } finally {
                session?.close()
            }
        }
    }

    private fun next() { val notebook = active?.notebook ?: return; close(); start(notebook) }
    private fun finish() { close(); ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }

    /** Закончить запись и сохранить её уроком вместе с уже готовой живой расшифровкой. */
    private fun close() {
        val part = active ?: return
        val marks = current.value?.takeIf { it.notebook == part.notebook && it.start == part.startMs }?.marks.orEmpty()
        active = null
        current.update { cur -> if (cur != null && cur.notebook == part.notebook && cur.start == part.startMs) null else cur }

        val app = application as QubiteApp
        app.scope.launch {
            withContext(Dispatchers.IO) { part.capturer.stop() }
            part.channel.close()
            val job = part.job
            if (job != null) {
                val finished = withTimeoutOrNull(8_000L) { job.join(); true } == true
                if (!finished) {
                    part.asrComplete.set(false)
                    job.cancelAndJoin()
                }
            }
            val liveSaid = part.builder.segments()
            checkpointFile(part.file).delete()
            // Живой текст TinyASR сохраняем как черновик, а чистую расшифровку и пересказ всегда делает бесплатный ds-free.
            keep(app, part.notebook, part.file, part.startMs, marks, liveSaid, liveDone = false)
        }
    }

    /** Приложение смахнули — урок всё равно сохраняется. */
    override fun onDestroy() { if (active != null) finish(); super.onDestroy() }

    private fun note(notebook: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Запись урока", NotificationManager.IMPORTANCE_LOW))
        fun act(action: String) = PendingIntent.getService(this, action.hashCode(), Intent(this, LessonService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_note).setContentTitle("Идёт запись урока").setContentText(InkStore.of(this)[notebook]?.title.orEmpty()).setOngoing(true)
            .setUsesChronometer(true).setWhen(System.currentTimeMillis()).setContentIntent(PendingIntent.getActivity(this, 1, EditorActivity.intent(this, notebook).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, "Важно", act(MARK)).addAction(0, "Закончить", act(STOP)).build()
    }

    companion object {
        private const val START = "start"
        private const val STOP = "stop"
        private const val MARK = "mark"
        private const val LANG = "lang"
        private const val RELOAD_ASR = "reload_asr"
        private const val NOTEBOOK = "notebook"
        private const val EXTRA_LANG = "lang"
        private const val CHANNEL = "lesson"
        private const val NOTE = 7
        /** Незаконченная запись: имя не похоже на файл тетради, поэтому на сервер она не уходит. */
        private const val TEMP = "rec-"
        /** Полтора часа — ~32 МБ при 48 кбит/с, а сервер берёт файл до 40. */
        private const val PART_MS = 90 * 60_000

        private val current = MutableStateFlow<Recording?>(null)
        val recording: StateFlow<Recording?> = current
        val problem = MutableStateFlow<String?>(null)
        /** Растёт, когда урок сохранён или дополнен. */
        val changed = MutableStateFlow(0)
        /** Лист, на котором сейчас пишут: закладка запомнит его. */
        var page = ""

        fun start(context: Context, notebook: String) = ContextCompat.startForegroundService(context, Intent(context, LessonService::class.java).setAction(START).putExtra(NOTEBOOK, notebook))
        fun stop(context: Context) { context.startService(Intent(context, LessonService::class.java).setAction(STOP)) }
        fun language(context: Context, lang: String) {
            TinyAsrModels.setLanguage(context, lang)
            if (current.value != null) context.startService(Intent(context, LessonService::class.java).setAction(LANG).putExtra(EXTRA_LANG, lang))
        }
        /** Сообщить активной записи, что офлайн-модель TinyASR только что скачалась. */
        fun notifyModelReady(context: Context) {
            if (current.value != null) context.startService(Intent(context, LessonService::class.java).setAction(RELOAD_ASR))
        }
        fun mark(context: Context) {
            current.update { now -> now?.copy(marks = now.marks + Lesson.Mark(System.currentTimeMillis() - now.start, page)) }
        }
        /** Идущая прямо сейчас запись в этой тетради — чтобы Нейт понимал живой урок. */
        fun liveFor(notebook: String): Recording? = current.value?.takeIf { it.notebook == notebook }

        private fun checkpointFile(audioFile: File): File = File(audioFile.parentFile, audioFile.nameWithoutExtension + ".said.json")

        private fun readCheckpoint(audioFile: File): List<Lesson.Said> {
            val f = checkpointFile(audioFile)
            if (!f.isFile) return emptyList()
            return try {
                JSONArray(f.readText()).objects().map { Lesson.Said(it.getLong("at"), it.optString("text")) }
            } catch (_: Exception) {
                emptyList()
            } finally {
                f.delete()
            }
        }

        private suspend fun keep(
            app: QubiteApp,
            notebook: String,
            source: File,
            start: Long,
            marks: List<Lesson.Mark>,
            liveSaid: List<Lesson.Said> = emptyList(),
            liveDone: Boolean = false,
        ) = withContext(Dispatchers.IO) {
            val store = InkStore.of(app); val name = "${UUID.randomUUID()}.m4a"
            try {
                val target = File(store.files(notebook), name)
                val length = Sound.copy(source, target)
                source.delete()
                store.update(notebook) { it.copy(newFiles = it.newFiles + name) }
                val day = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru")))
                val lesson = Lessons.save(store, notebook, Lesson(UUID.randomUUID().toString(), 0, name, start, length, "Урок $day", marks, said = liveSaid, transcribed = liveDone))
                changed.value++
                InkSync.poke(app, app.scope)
                Transcript.start(app, notebook, lesson)
            } catch (error: IOException) {
                Log.e("QubiteLesson", "урок не сохранился", error)
                // Совсем короткая запись — не урок; длинную не трогаем: её можно спасти при следующем открытии.
                if (source.length() < 20_000) source.delete()
                problem.value = "Запись не сохранилась: ${error.message}"
            }
        }

        /** Запись, оборванная вместе с приложением: достать, что успело записаться, вместе с живым текстом. */
        fun rescue(app: QubiteApp, notebook: String) {
            if (current.value != null) return
            app.scope.launch(Dispatchers.IO) {
                for (file in InkStore.of(app).files(notebook).listFiles { f -> f.name.startsWith(TEMP) && f.extension == "aac" }.orEmpty()) {
                    val savedSaid = readCheckpoint(file)
                    keep(app, notebook, file, file.name.removePrefix(TEMP).removeSuffix(".aac").toLongOrNull() ?: file.lastModified(), emptyList(), savedSaid, liveDone = false)
                }
            }
        }
    }
}
