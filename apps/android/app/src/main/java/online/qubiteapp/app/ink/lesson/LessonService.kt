package online.qubiteapp.app.ink.lesson

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.R
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.sync.InkSync

/**
 * Запись урока. Служба с уведомлением: иначе система отключит микрофон, как только откроют другое приложение или погасят экран.
 */
class LessonService : Service() {
    /** Идёт запись: в какой тетради и с какого времени. */
    class Recording(val notebook: String, val start: Long, val marks: List<Lesson.Mark>)

    private var recorder: MediaRecorder? = null
    private var file: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> start(intent.getStringExtra(NOTEBOOK).orEmpty())
            MARK -> mark(this)
            STOP -> finish()
            else -> if (recorder == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(notebook: String) {
        if (recorder != null) return
        ServiceCompat.startForeground(this, NOTE, note(notebook), if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val out = File(InkStore.of(this).files(notebook).apply { mkdirs() }, "$TEMP${System.currentTimeMillis()}.aac")
        @Suppress("DEPRECATION") val made = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        try {
            made.apply {
                // Настройка «распознавание речи»: без шумодава для разговора вплотную — учитель далеко.
                setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS); setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1); setAudioSamplingRate(44_100); setAudioEncodingBitRate(56_000)
                // Два часа одним файлом сервер не возьмёт: дошли до предела — следующая часть начинается сама.
                setMaxDuration(PART_MS); setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) next() }
                setOutputFile(out.path); prepare(); start()
            }
            recorder = made; file = out
            current.value = Recording(notebook, System.currentTimeMillis(), emptyList()); problem.value = null
        } catch (error: Exception) {
            Log.e("QubiteLesson", "запись не началась", error)
            made.release(); out.delete(); problem.value = "Микрофон занят или недоступен: запись не началась"
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    private fun next() { val notebook = current.value?.notebook ?: return; close(); start(notebook) }
    private fun finish() { close(); ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }
    /** Закончить запись и сохранить её уроком. */
    private fun close() {
        val now = current.value; val source = file
        try { recorder?.stop() } catch (error: RuntimeException) { Log.w("QubiteLesson", "запись слишком короткая", error) }
        recorder?.release(); recorder = null; file = null; current.value = null
        if (now != null && source != null) {
            val app = application as QubiteApp
            app.scope.launch { keep(app, now.notebook, source, now.start, now.marks) }
        }
    }

    /** Приложение смахнули — урок всё равно сохраняется. */
    override fun onDestroy() { if (recorder != null) finish(); super.onDestroy() }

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
        private const val NOTEBOOK = "notebook"
        private const val CHANNEL = "lesson"
        private const val NOTE = 7
        /** Незаконченная запись: имя не похоже на файл тетради, поэтому на сервер она не уходит. */
        private const val TEMP = "rec-"
        /** Полтора часа — 38 МБ, а сервер берёт файл до 40. */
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
        fun mark(context: Context) {
            val now = current.value ?: return
            current.value = Recording(now.notebook, now.start, now.marks + Lesson.Mark(System.currentTimeMillis() - now.start, page))
        }

        private suspend fun keep(app: QubiteApp, notebook: String, source: File, start: Long, marks: List<Lesson.Mark>) = withContext(Dispatchers.IO) {
            val store = InkStore.of(app); val name = "${UUID.randomUUID()}.m4a"
            try {
                val target = File(store.files(notebook), name)
                val length = Sound.copy(source, target)
                source.delete()
                store.update(notebook) { it.copy(newFiles = it.newFiles + name) }
                val day = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru")))
                val lesson = Lessons.save(store, notebook, Lesson(UUID.randomUUID().toString(), 0, name, start, length, "Урок $day", marks))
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

        /** Запись, оборванная вместе с приложением: достать, что успело записаться. */
        fun rescue(app: QubiteApp, notebook: String) {
            if (current.value != null) return
            app.scope.launch(Dispatchers.IO) {
                for (file in InkStore.of(app).files(notebook).listFiles { f -> f.name.startsWith(TEMP) }.orEmpty())
                    keep(app, notebook, file, file.name.removePrefix(TEMP).removeSuffix(".aac").toLongOrNull() ?: file.lastModified(), emptyList())
            }
        }
    }
}
