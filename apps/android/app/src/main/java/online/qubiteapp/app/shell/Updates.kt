package online.qubiteapp.app.shell

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import online.qubiteapp.app.BY_WINDOW
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.RELEASES
import online.qubiteapp.app.ink.model.objects
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Обновление одной кнопкой, без захода на GitHub: приложение само узнаёт о новом выпуске, скачивает, сверяет и отдаёт Android на
 * установку. Подпись проверяет Android: чужой APK поверх Qubite не встанет.
 */
object Updates {
    /** [number] — номер сборки: последнее число метки `android-v0.2.N`. [full] — сборка, которая читает уведомления ([PhoneInbox]). */
    class Update(val name: String, val number: Int, val url: String, val size: Long, val sha256: String?, val full: Boolean = false)
    enum class Step { Quiet, Asking, Fresh, Found, Loading, Installing }
    /** [part] — доля скачанного, [problem] — почему не вышло. Всё скачано, а [step] снова Found — осталось поставить. */
    data class State(val step: Step = Step.Quiet, val update: Update? = null, val part: Float = 0f, val problem: String? = null) {
        val ready get() = step == Step.Found && part >= 1f
        val busy get() = step == Step.Asking || step == Step.Loading || step == Step.Installing
        /** `DeviceState['app']` из apps/web/src/app/android.ts. */
        fun toJson(): JSONObject = JSONObject().put("version", BuildConfig.VERSION_NAME).put("step", step.name.lowercase()).put("latest", update?.name ?: JSONObject.NULL)
            .put("part", part.toDouble()).put("ready", ready).put("problem", problem ?: JSONObject.NULL)
    }

    private const val TAG = "QubiteUpdate"
    private const val PREFIX = "android-v"
    private const val FULL = "-full"
    /** Само проверяется не чаще. */
    private const val OFTEN = 3 * 3_600_000L
    /** Дольше Android над установкой не думает: молчит — значит, не поставит. */
    private const val SILENCE = 40_000L
    /**
     * Xiaomi молча отменяет установку, о которой приложение просит само (29.12.2026, Redmi владельца), а с окном установки, как у
     * скачанного файла, ставит.
     */
    private val byWindow by lazy { BY_WINDOW || Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco") }
    private val now = MutableStateFlow(State())
    val state: StateFlow<State> = now
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }
    private fun prefs(context: Context) = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    /** Есть ли новее. [asked] — человек нажал «Проверить»: отвечаем всегда. Сама проверка молчит, если новостей или связи нет. */
    suspend fun check(context: Context, asked: Boolean = false) {
        if (RELEASES.isEmpty() || now.value.busy || !asked && System.currentTimeMillis() - prefs(context).getLong("asked", 0) < OFTEN) return
        val before = now.value
        if (asked) now.value = State(Step.Asking)
        now.value = withContext(Dispatchers.IO) {
            try {
                val list = releases()
                prefs(context).edit().putLong("asked", System.currentTimeMillis()).apply()
                newest(list, PhoneInbox.able(context))?.takeIf { it.number > BuildConfig.VERSION_CODE }?.let { State(Step.Found, it) } ?: if (asked) State(Step.Fresh) else before
            } catch (error: IOException) { Log.i(TAG, "не проверено: ${error.message}"); if (asked) State(problem = "Не получилось проверить: нет связи с GitHub") else before }
            catch (error: JSONException) { Log.w(TAG, "непонятный ответ", error); if (asked) State(problem = "Не получилось проверить: непонятный ответ") else before }
        }
    }

    private fun releases() = http.newCall(Request.Builder().url(RELEASES).build()).execute().use { if (it.isSuccessful) JSONArray(it.body.string()) else throw IOException("GitHub ответил ${it.code}") }

    /** Свежий выпуск приложения среди всех выпусков репозитория: обычная сборка или полная ([full]), а если такой нет — какая есть. */
    fun newest(list: JSONArray, full: Boolean = false): Update? = list.objects().filter { it.getString("tag_name").startsWith(PREFIX) && !it.optBoolean("draft") }.mapNotNull { release ->
        val name = release.getString("tag_name").removePrefix(PREFIX); val number = name.substringAfterLast('.').toIntOrNull() ?: return@mapNotNull null
        val all = release.getJSONArray("assets").objects().filter { it.getString("name").endsWith(".apk") }
        (all.firstOrNull { (FULL in it.getString("name")) == full } ?: all.firstOrNull())?.let {
            Update(name, number, it.getString("browser_download_url"), it.optLong("size"), it.optString("digest").removePrefix("sha256:").takeIf { sum -> sum.length == 64 }, FULL in it.getString("name"))
        }
    }.maxByOrNull { it.number }

    /** Поставить поверх полную сборку — ту, что читает уведомления: самую новую, а новее нет — такую же, как стоит. */
    suspend fun complete(app: QubiteApp) {
        if (RELEASES.isEmpty() || now.value.busy) return
        now.value = State(Step.Asking)
        now.value = withContext(Dispatchers.IO) {
            try { newest(releases(), full = true)?.takeIf { it.full && it.number >= BuildConfig.VERSION_CODE }?.let { State(Step.Found, it) } ?: State(problem = "Полной сборки этой версии пока нет") }
            catch (error: IOException) { Log.i(TAG, "полная сборка: ${error.message}"); State(problem = "Не получилось: нет связи с GitHub") }
            catch (error: JSONException) { Log.w(TAG, "непонятный ответ", error); State(problem = "Не получилось: непонятный ответ") }
        }
        if (now.value.update != null) install(app)
    }

    /** Скачать найденное и поставить. Android закроет приложение и вернёт уже новым; первый раз он спросит разрешение. */
    fun install(app: QubiteApp) {
        val update = now.value.update ?: return
        if (now.value.busy) return
        now.value = State(Step.Loading, update)
        app.scope.launch(Dispatchers.IO) {
            try {
                val file = load(app, update)
                prefs(app).edit().putString("setting", update.name).apply()
                if (byWindow) { if (!window(app)) failed("Android не открыл установку"); return@launch }
                now.value = State(Step.Installing, update, 1f)
                hand(app, file)
                delay(SILENCE); if (now.value.step == Step.Installing && !shown) window(app)
            } catch (error: IOException) { Log.w(TAG, "не скачалось", error); failed("Не скачалось: проверьте связь") }
            catch (error: SecurityException) { Log.w(TAG, "не разрешено", error); failed("Android не разрешил установку") }
        }
    }

    /** Установка не состоялась; найденное и скачанное остаются, можно нажать ещё раз. */
    fun failed(why: String?) { now.value = now.value.let { State(if (it.update == null) Step.Quiet else Step.Found, it.update, if (it.step == Step.Installing) 1f else 0f, why) } }

    /** Человек видел окно согласия: после него отказ — его решение, а без окна отказала сама система. */
    @Volatile private var shown = false
    /** Android хочет согласия человека: показать его окно. */
    fun consent(context: Context, ask: Intent) { shown = true; context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    /** Android отказал. Окна не было — ставим тем путём, которым ставят скачанный файл. */
    fun refused(context: Context, why: String?) { if (shown || !window(context)) failed(why) }

    /** Обычное окно установки поверх Qubite; что человек в нём решил, Android не сообщает. */
    private fun window(context: Context): Boolean {
        val file = now.value.update?.let { file(context, it) }?.takeIf(File::exists) ?: return false
        val show = Intent(Intent.ACTION_VIEW).setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.files", file), "application/vnd.android.package-archive")
        return try {
            context.startActivity(show.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            now.value = State(Step.Found, now.value.update, 1f); true
        } catch (error: ActivityNotFoundException) { Log.w(TAG, "нет окна установки", error); false }
    }

    private fun file(context: Context, update: Update) = File(File(context.cacheDir, "update"), "qubite-${update.number}${if (update.full) FULL else ""}.apk")

    /** Обрыв не страшен: следующая попытка продолжит с того же места, а скачанное целиком второй раз не качает. */
    private fun load(context: Context, update: Update): File {
        val file = file(context, update); val folder = checkNotNull(file.parentFile).apply { mkdirs() }
        folder.listFiles().orEmpty().filter { it != file }.forEach { it.delete() }
        if (update.sha256 != null && file.length() == update.size && sum(file) == update.sha256) return file
        val had = file.length().takeIf { it in 1 until update.size } ?: 0L
        http.newCall(Request.Builder().url(update.url).apply { if (had > 0) header("Range", "bytes=$had-") }.build()).execute().use { r ->
            if (!r.isSuccessful) { file.delete(); throw IOException("ответ ${r.code}") }
            val going = r.code == 206; var done = if (going) had else 0L; var told = done
            FileOutputStream(file, going).use { out ->
                val input = r.body.byteStream(); val part = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(part); if (n < 0) break
                    out.write(part, 0, n); done += n
                    if (update.size > 0 && done - told > update.size / 100) { told = done; now.value = now.value.copy(part = done.toFloat() / update.size) }
                }
            }
        }
        if (update.size > 0 && file.length() != update.size) throw IOException("пришло ${file.length()} из ${update.size}")
        if (update.sha256 != null && sum(file) != update.sha256) { file.delete(); throw IOException("файл повреждён") }
        return file
    }

    private fun sum(file: File): String {
        val sum = MessageDigest.getInstance("SHA-256"); val part = ByteArray(64 * 1024)
        file.inputStream().use { input -> while (true) { val n = input.read(part); if (n < 0) break; sum.update(part, 0, n) } }
        return sum.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hand(context: Context, file: File) {
        val installer = context.packageManager.packageInstaller; shown = false
        // Прошлые попытки, от которых отказались, занимают место.
        for (old in installer.mySessions) try { installer.abandonSession(old.sessionId) } catch (_: SecurityException) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName); setSize(file.length())
            // Обновить самого себя Android позволяет без вопроса, когда установка из Qubite уже разрешена.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("qubite.apk", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; session.fsync(out) }
            val answer = PendingIntent.getBroadcast(context, id, Intent(context, UpdateReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(answer.intentSender)
        }
    }

    /** Новая версия встала: сказать об этом, если ставили отсюда. Открыть себя сам Android приложению не даёт. */
    fun replaced(context: Context) {
        val name = prefs(context).getString("setting", null) ?: return
        prefs(context).edit().remove("setting").apply()
        File(context.cacheDir, "update").deleteRecursively()
        if (name == BuildConfig.VERSION_NAME) Notices.updated(context, name)
    }
}

/** Что Android ответил на установку. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { Updates.consent(context, it) }
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_FAILURE_ABORTED -> Updates.refused(context, null)
            PackageInstaller.STATUS_FAILURE_STORAGE -> Updates.failed("Не хватает места: освободите немного и нажмите ещё раз")
            else -> { Log.w("QubiteUpdate", intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()); Updates.refused(context, "Android не поставил обновление") }
        }
    }
}
