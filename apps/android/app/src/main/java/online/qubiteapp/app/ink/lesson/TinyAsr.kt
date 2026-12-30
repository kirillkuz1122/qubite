package online.qubiteapp.app.ink.lesson

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import online.qubiteapp.app.QubiteApp
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Нативные привязки к Telegram TinyASR (`libtinyasr_jni.so`, Apache-2.0).
 * На JVM-тестах или сборке без нативной библиотеки [available] == false — приложение работает
 * без падений и просто откатывается на серверную расшифровку.
 */
object TinyAsrNative {
    val available: Boolean = try {
        System.loadLibrary("tinyasr_jni")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativeLoad(asrPath: String, vadPath: String, errOut: Array<String?>): Long
    @JvmStatic external fun nativeSetPara(models: Long, paraPath: String?, errOut: Array<String?>): Boolean
    @JvmStatic external fun nativeSetThreads(models: Long, threads: Int)
    @JvmStatic external fun nativeFree(models: Long)

    @JvmStatic external fun nativeSessionNew(models: Long, lang: String, beam: Int, lowCpu: Boolean, errOut: Array<String?>): Long
    @JvmStatic external fun nativeSessionSetContext(session: Long, title: String?, desc: String?, caption: String?, score: Float)
    @JvmStatic external fun nativeSessionPush(session: Long, pcm: FloatArray, len: Int): String?
    @JvmStatic external fun nativeSessionFinish(session: Long): String?
    @JvmStatic external fun nativeSessionFree(session: Long)

    @JvmStatic external fun nativeFileNew(models: Long, lang: String, beam: Int, errOut: Array<String?>): Long
    @JvmStatic external fun nativeFileSetContext(file: Long, title: String?, desc: String?, caption: String?, score: Float)
    @JvmStatic external fun nativeFilePush(file: Long, pcm: FloatArray, len: Int)
    @JvmStatic external fun nativeFileFinish(file: Long)
    @JvmStatic external fun nativeFileNext(file: Long): String?
    @JvmStatic external fun nativeFileProgress(file: Long): Float
    @JvmStatic external fun nativeFileFree(file: Long)
}

/** Одно слово от TinyASR с временем (мс от начала записи) и флагом склейки без пробела. */
data class AsrWord(val text: String, val startMs: Long, val endMs: Long, val join: Boolean = false)

/**
 * Сборщик живой расшифровки из JSON-событий TinyASR (`commit`, `replace`, `partial`, `eou`).
 * Чистая логика без Android/JNI — полностью покрыта unit-тестами.
 */
class AsrTranscriptBuilder {
    private val committed = ArrayList<AsrWord>()
    /** Начало текущей сессии в списке [committed]: `replace` заменяет только её, сохраняя прошлые (при смене языка). */
    private var sessionBase = 0
    /** Смещение времени текущей сессии от начала записи, мс. */
    private var offsetMs = 0L
    @Volatile var partial: String = ""; private set

    /** Начать новую сессию на отметке [atMs] (например, при переключении RU ↔ EN посреди урока). */
    @Synchronized fun beginSession(atMs: Long) {
        sessionBase = committed.size
        offsetMs = atMs.coerceAtLeast(0L)
        partial = ""
    }

    /** Применить JSON-массив событий от `tinyasr_session_push` / `tinyasr_session_finish`. Возвращает true, если текст изменился. */
    @Synchronized fun applyEvents(json: String?): Boolean {
        if (json.isNullOrBlank()) return false
        val arr = try { JSONArray(json) } catch (_: JSONException) { return false }
        var changed = false
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            when (ev.optString("type")) {
                "commit" -> {
                    val words = parseWords(ev.optJSONArray("words"), offsetMs)
                    if (words.isNotEmpty()) {
                        committed.addAll(words)
                        partial = ""
                        changed = true
                    }
                }
                "replace" -> {
                    val words = parseWords(ev.optJSONArray("words"), offsetMs)
                    while (committed.size > sessionBase) committed.removeAt(committed.lastIndex)
                    committed.addAll(words)
                    partial = ""
                    changed = true
                }
                "partial" -> {
                    val open = parseWords(ev.optJSONArray("open"), offsetMs)
                    val tail = parseWords(ev.optJSONArray("tail"), offsetMs)
                    val next = joinWords(open + tail).trim()
                    if (next != partial) {
                        partial = next
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    /** Применить JSON-массив слов от `tinyasr_file_next`. */
    @Synchronized fun applyFileWords(json: String?): Boolean {
        if (json.isNullOrBlank()) return false
        val arr = try { JSONArray(json) } catch (_: JSONException) { return false }
        val words = parseWords(arr, offsetMs)
        if (words.isEmpty()) return false
        committed.addAll(words)
        return true
    }

    /** Текущие завершённые реплики, разбитые на удобные абзацы/фразы с таймкодами. */
    @Synchronized fun segments(): List<Lesson.Said> = toSegments(committed)

    @Synchronized fun isEmpty(): Boolean = committed.isEmpty() && partial.isBlank()

    companion object {
        private const val PAUSE_SPLIT_MS = 2_500L
        private const val SENTENCE_SPLIT_MS = 14_000L
        private const val MAX_SEGMENT_CHARS = 320

        fun parseWords(arr: JSONArray?, offsetMs: Long = 0L): List<AsrWord> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = ArrayList<AsrWord>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text")
                if (text.isEmpty()) continue
                val start = (o.optDouble("start", 0.0) * 1000.0).toLong().coerceAtLeast(0L) + offsetMs
                val end = (o.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(0L) + offsetMs
                out += AsrWord(text, start, maxOf(start, end), o.optBoolean("join", false))
            }
            return out
        }

        fun joinWords(words: List<AsrWord>): String {
            val sb = StringBuilder()
            for (w in words) {
                if (w.text == "\n" || w.text == "\n\n") {
                    if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append(w.text)
                    continue
                }
                if (sb.isNotEmpty() && !w.join && !sb.endsWith("\n") && !sb.endsWith(" ")) sb.append(' ')
                sb.append(w.text)
            }
            return sb.toString()
        }

        /** Разбить поток слов с таймкодами на сегменты [Lesson.Said] для списка текста и перемотки. */
        fun toSegments(words: List<AsrWord>): List<Lesson.Said> {
            if (words.isEmpty()) return emptyList()
            val out = ArrayList<Lesson.Said>()
            val buf = StringBuilder()
            var segStart = -1L
            var prevEnd = -1L

            fun flush() {
                val text = buf.toString().trim()
                if (text.isNotEmpty() && segStart >= 0L) out += Lesson.Said(segStart, text)
                buf.setLength(0)
                segStart = -1L
            }

            for (w in words) {
                if (w.text == "\n" || w.text == "\n\n") {
                    flush()
                    continue
                }
                val gap = if (prevEnd >= 0L) w.startMs - prevEnd else 0L
                val span = if (segStart >= 0L) w.startMs - segStart else 0L
                val endsSentence = buf.isNotEmpty() && buf.last() in ".!?…"
                if (buf.isNotEmpty() && (gap >= PAUSE_SPLIT_MS || (endsSentence && span >= SENTENCE_SPLIT_MS) || buf.length >= MAX_SEGMENT_CHARS)) {
                    flush()
                }
                if (segStart < 0L) segStart = w.startMs
                if (buf.isNotEmpty() && !w.join && !buf.endsWith(" ")) buf.append(' ')
                buf.append(w.text)
                prevEnd = w.endMs
            }
            flush()
            return out
        }
    }
}

/**
 * Скачивание, проверка SHA-256 и хранение весов Telegram TinyASR (`en-ru-uk`, ~34 МБ суммарно).
 * Работает по двум зеркалам (HuggingFace и GitHub), распаковывает атомарно.
 */
object TinyAsrModels {
    private const val TAG = "QubiteTinyAsr"
    private const val PREFS = "tinyasr_prefs"
    private const val PREF_LANG = "lang"
    private const val COMMIT = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84"

    /** Сколько примерно нужно скачать, МБ (для подписи в кнопке). */
    const val SIZE_MB = 34

    data class Pack(val file: String, val gzName: String, val bytes: Long, val sha256: String, val required: Boolean = true)

    val PACKS = listOf(
        Pack("en-ru-uk.tzf", "en-ru-uk.tzf.gz", 33_400_935L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
        Pack("silero_vad.onnx", "silero_vad.onnx.gz", 1_936_861L, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
        Pack("tinypar.tpar", "tinypar.tpar.gz", 714_826L, "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50", required = false),
    )

    sealed class Status {
        data object Missing : Status()
        data class Downloading(val percent: Int, val label: String) : Status()
        data object Ready : Status()
        data class Failed(val message: String) : Status()
    }

    private val _status = MutableStateFlow<Status>(Status.Missing)
    val status: StateFlow<Status> = _status
    private var job: Job? = null
    private val http by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followRedirects(true).build() }

    fun dir(context: Context): File = File(context.filesDir, "models/tinyasr")
    fun asrFile(context: Context): File = File(dir(context), "en-ru-uk.tzf")
    fun vadFile(context: Context): File = File(dir(context), "silero_vad.onnx")
    fun paraFile(context: Context): File = File(dir(context), "tinypar.tpar")

    fun ready(context: Context): Boolean = PACKS.filter { it.required }.all { File(dir(context), it.file).let { f -> f.isFile && f.length() > 1_024 } }

    fun refresh(context: Context) {
        if (job?.isActive == true) return
        _status.value = if (ready(context)) Status.Ready else Status.Missing
    }

    fun language(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_LANG, "ru").let { if (it == "en") "en" else "ru" }
    fun setLanguage(context: Context, lang: String) {
        val clean = if (lang == "en") "en" else "ru"
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_LANG, clean).apply()
    }

    fun download(app: QubiteApp, onReady: (() -> Unit)? = null) {
        if (job?.isActive == true) return
        if (ready(app)) { _status.value = Status.Ready; onReady?.invoke(); return }
        job = app.scope.launch {
            try {
                fetchAll(app)
                _status.value = Status.Ready
                onReady?.invoke()
            } catch (error: CancellationException) {
                refresh(app)
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "не удалось скачать TinyASR", error)
                _status.value = Status.Failed(error.message?.take(140) ?: "Не удалось скачать модель речи")
            }
        }
    }

    fun cancel() { job?.cancel() }

    fun remove(context: Context) {
        job?.cancel()
        TinyAsrEngine.unloadIfIdle()
        dir(context).listFiles()?.forEach { it.delete() }
        _status.value = Status.Missing
    }

    private suspend fun fetchAll(context: Context) = withContext(Dispatchers.IO) {
        val folder = dir(context).apply { mkdirs() }
        val total = PACKS.sumOf { it.bytes }.coerceAtLeast(1L)
        var doneBefore = 0L
        for (pack in PACKS) {
            val target = File(folder, pack.file)
            if (target.isFile && target.length() > 1_024) {
                doneBefore += pack.bytes
                continue
            }
            val gzTmp = File(folder, "${pack.gzName}.tmp")
            val rawTmp = File(folder, "${pack.file}.tmp")
            try {
                downloadWithMirrors(pack, gzTmp) { got ->
                    val pct = (((doneBefore + got) * 95L) / total).toInt().coerceIn(0, 95)
                    _status.value = Status.Downloading(pct, "Скачиваю офлайн-речь ($pct%)…")
                }
                _status.value = Status.Downloading(97, "Распаковываю модель…")
                GZIPInputStream(gzTmp.inputStream().buffered()).use { input ->
                    FileOutputStream(rawTmp).buffered().use { output -> input.copyTo(output, 64 * 1024) }
                }
                if (!rawTmp.renameTo(target)) throw IOException("Не удалось сохранить ${pack.file}")
                doneBefore += pack.bytes
            } catch (error: Exception) {
                rawTmp.delete()
                if (pack.required) throw error else Log.w(TAG, "пропустил необязательный ${pack.file}: ${error.message}")
            } finally {
                gzTmp.delete()
            }
        }
    }

    private suspend fun downloadWithMirrors(pack: Pack, dest: File, onBytes: (Long) -> Unit) {
        val urls = listOf(
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/${pack.gzName}",
            "https://github.com/dkaraush/tinyasr/raw/$COMMIT/models/${pack.gzName}",
        )
        var lastError: IOException? = null
        for (url in urls) {
            currentCoroutineContext().ensureActive()
            try {
                val req = Request.Builder().url(url).header("User-Agent", "QubiteAndroid").build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} при скачивании ${pack.gzName}")
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    resp.body.byteStream().use { input ->
                        FileOutputStream(dest).use { out ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                got += n
                                onBytes(got)
                            }
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actual != pack.sha256) {
                        dest.delete()
                        throw IOException("Контрольная сумма ${pack.gzName} не совпала")
                    }
                    return
                }
            } catch (error: IOException) {
                dest.delete()
                lastError = error
                Log.i(TAG, "зеркало не ответило ($url): ${error.message}")
            }
        }
        throw lastError ?: IOException("Не удалось скачать ${pack.gzName}")
    }
}

/**
 * Потокобезопасная обёртка над нативными указателями TinyASR.
 * Держит загруженные веса в памяти, пока есть активная сессия или разбор файла, и освобождает
 * их только когда счётчик ссылок доходит до нуля.
 */
object TinyAsrEngine {
    private const val TAG = "QubiteTinyAsr"
    private val lock = Any()
    private var modelsPtr = 0L
    private var activeUsers = 0
    private var pendingUnload = false

    val available: Boolean get() = TinyAsrNative.available

    private fun acquire(context: Context, threads: Int): Long {
        if (!TinyAsrNative.available) throw IOException("Нативный движок речи недоступен в этой сборке")
        if (!TinyAsrModels.ready(context)) throw IOException("Модель речи ещё не скачана")
        synchronized(lock) {
            if (modelsPtr == 0L) {
                val err = arrayOfNulls<String>(1)
                val ptr = TinyAsrNative.nativeLoad(TinyAsrModels.asrFile(context).path, TinyAsrModels.vadFile(context).path, err)
                if (ptr == 0L) throw IOException(err[0] ?: "Не удалось загрузить модель TinyASR")
                val para = TinyAsrModels.paraFile(context)
                if (para.isFile && para.length() > 128) {
                    val pErr = arrayOfNulls<String>(1)
                    if (!TinyAsrNative.nativeSetPara(ptr, para.path, pErr)) Log.w(TAG, "tinypar не подключился: ${pErr[0]}")
                }
                TinyAsrNative.nativeSetThreads(ptr, threads.coerceIn(1, 4))
                modelsPtr = ptr
                pendingUnload = false
            }
            activeUsers++
            return modelsPtr
        }
    }

    private fun releaseModel() {
        val toFree: Long
        synchronized(lock) {
            activeUsers = (activeUsers - 1).coerceAtLeast(0)
            if (activeUsers == 0 && pendingUnload && modelsPtr != 0L) {
                toFree = modelsPtr
                modelsPtr = 0L
                pendingUnload = false
            } else {
                toFree = 0L
            }
        }
        if (toFree != 0L) TinyAsrNative.nativeFree(toFree)
    }

    /** Освободить память весов, если прямо сейчас никто не распознаёт; иначе — сразу по завершении. */
    fun unloadIfIdle() {
        val toFree: Long
        synchronized(lock) {
            if (activeUsers == 0 && modelsPtr != 0L) {
                toFree = modelsPtr
                modelsPtr = 0L
                pendingUnload = false
            } else {
                pendingUnload = true
                toFree = 0L
            }
        }
        if (toFree != 0L) TinyAsrNative.nativeFree(toFree)
    }

    class Session internal constructor(private val ptr: Long) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        fun setContext(title: String?, description: String?, caption: String? = null) {
            if (!closed.get()) TinyAsrNative.nativeSessionSetContext(ptr, title, description, caption, 0f)
        }
        fun push(pcm: FloatArray, len: Int = pcm.size): String? = if (closed.get()) null else TinyAsrNative.nativeSessionPush(ptr, pcm, len)
        fun finish(): String? = if (closed.get()) null else TinyAsrNative.nativeSessionFinish(ptr)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                TinyAsrNative.nativeSessionFree(ptr)
                releaseModel()
            }
        }
    }

    class FileDecoder internal constructor(private val ptr: Long) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        fun setContext(title: String?, description: String?, caption: String? = null) {
            if (!closed.get()) TinyAsrNative.nativeFileSetContext(ptr, title, description, caption, 0f)
        }
        fun push(pcm: FloatArray, len: Int = pcm.size) { if (!closed.get()) TinyAsrNative.nativeFilePush(ptr, pcm, len) }
        fun finish() { if (!closed.get()) TinyAsrNative.nativeFileFinish(ptr) }
        fun next(): String? = if (closed.get()) null else TinyAsrNative.nativeFileNext(ptr)
        fun progress(): Float = if (closed.get()) 1f else TinyAsrNative.nativeFileProgress(ptr)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                TinyAsrNative.nativeFileFree(ptr)
                releaseModel()
            }
        }
    }

    fun openSession(context: Context, lang: String, title: String? = null, notes: String? = null, lowCpu: Boolean = true): Session {
        val threads = minOf(2, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val m = acquire(context, threads)
        val err = arrayOfNulls<String>(1)
        val ptr = TinyAsrNative.nativeSessionNew(m, lang, 0, lowCpu, err)
        if (ptr == 0L) {
            releaseModel()
            throw IOException(err[0] ?: "Не удалось открыть потоковую сессию TinyASR")
        }
        return Session(ptr).apply {
            if (!title.isNullOrBlank() || !notes.isNullOrBlank()) setContext(title?.take(200), notes?.take(1_500))
        }
    }

    fun openFile(context: Context, lang: String, title: String? = null, notes: String? = null): FileDecoder {
        val threads = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val m = acquire(context, threads)
        val err = arrayOfNulls<String>(1)
        val ptr = TinyAsrNative.nativeFileNew(m, lang, 0, err)
        if (ptr == 0L) {
            releaseModel()
            throw IOException(err[0] ?: "Не удалось открыть декодер файла TinyASR")
        }
        return FileDecoder(ptr).apply {
            if (!title.isNullOrBlank() || !notes.isNullOrBlank()) setContext(title?.take(200), notes?.take(1_500))
        }
    }
}
