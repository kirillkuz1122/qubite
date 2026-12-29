package online.qubiteapp.app.shell

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.qubiteapp.app.R
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Напоминание, которое ещё впереди: [task] — о каком деле. */
data class Ahead(val task: String, val at: Long, val title: String, val text: String) {
    fun toJson(): JSONObject = JSONObject().put("task", task).put("at", at).put("title", title).put("text", text)
    companion object { fun of(o: JSONObject) = Ahead(o.getString("task"), o.getLong("at"), o.getString("title"), o.getString("text")) }
}

/** Сообщение колокольчика, как его отдаёт сервер. */
class BellItem(val id: String, val kind: String, val task: String?, val title: String, val text: String, val held: Boolean, val time: Long, val read: Boolean, val options: List<Pair<String, String>>) {
    companion object {
        private fun ms(text: String) = OffsetDateTime.parse(text).toInstant().toEpochMilli()
        private fun words(o: JSONObject) = listOf(o.optString("body"), o.optString("why")).filter { it.isNotEmpty() }.joinToString(" · ")
        fun of(o: JSONObject) = BellItem(o.getString("id"), o.getString("kind"), if (o.isNull("object_id")) null else o.getString("object_id"), o.getString("title"), words(o), o.optBoolean("held"), ms(o.getString("created_at")),
            !o.isNull("read_at"), if (o.isNull("answer")) o.optJSONArray("options")?.objects().orEmpty().map { it.getString("id") to it.getString("text") } else emptyList())
        fun ahead(o: JSONObject) = Ahead(o.getString("object_id"), ms(o.getString("at")), o.getString("title"), words(o))
    }
}

/** Что решено про колокольчик: [show] — показать, [take] — уже показано будильником (сервер прислал то же), [close] — прочитано в другом месте. */
class BellPlan(val show: List<BellItem>, val take: List<BellItem>, val close: List<BellItem>) {
    companion object {
        /** Напоминание с сервера и будильник планшета — об одном и том же, если они рядом по времени. */
        private const val NEAR_MS = 10 * 60_000L
        /** [seen] — уже показанные ID, [rung] — дело → когда звонил будильник, [since] — старше этого не показываем. */
        fun of(items: List<BellItem>, seen: Set<String>, rung: Map<String, Long>, since: Long): BellPlan {
            val fresh = items.filter { !it.read && !it.held && it.id !in seen && it.time >= since }
            val (take, show) = fresh.partition { item -> item.task?.let(rung::get)?.let { abs(it - item.time) < NEAR_MS } == true }
            return BellPlan(show, take, items.filter { it.read && it.id in seen })
        }
    }
}

/**
 * Уведомления Qubite. Службы Google не нужны: колокольчик приложение забирает само — при открытии и раз в 15 минут, а о
 * напоминаниях узнаёт на двое суток вперёд и ставит на них будильники. Поэтому они приходят минута в минуту и без сети.
 */
object Notices {
    private const val WORK = "notices"
    private const val NOW = "notices-now"
    private const val REMIND = "remind"
    private const val AGENT = "agent"
    private const val DAY = 24 * 3_600_000L
    private val lock = Mutex()
    /** Сайт на экране: там сообщение покажет сам колокольчик. */
    @Volatile var watching = false
    @Volatile private var pendingTestId: String? = null
    @Volatile private var pendingTestAt: Long = 0L
    private val updates = MutableStateFlow(0)
    /** Растёт, когда изменилось состояние уведомлений или пришёл замер пробного. */
    val changed: StateFlow<Int> = updates
    private fun bump() { updates.value++ }

    private fun prefs(context: Context) = context.getSharedPreferences("notices", Context.MODE_PRIVATE)
    /** Человек включил, но Android может быть против — см. [allowed]. */
    fun wanted(context: Context) = prefs(context).getBoolean("on", false)
    fun allowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()
    /** Спросить про уведомления можно один раз; дальше — только из настроек. */
    fun ask(context: Context): Boolean = !prefs(context).contains("on")
    /** Живая связь в фоне (WebSocket); по умолчанию включена вместе с уведомлениями. */
    fun liveWanted(context: Context): Boolean = prefs(context).getBoolean("live", true)
    fun setLive(context: Context, on: Boolean) {
        val app = context.applicationContext
        prefs(app).edit { putBoolean("live", on) }
        LiveService.sync(app)
        bump()
    }
    /** Когда в последний раз приходило уведомление (ISO-8601 UTC). */
    fun lastIso(context: Context): String? = prefs(context).getLong("last_at", 0L).takeIf { it > 0L }?.let { Instant.ofEpochMilli(it).toString() }
    /** За сколько миллисекунд дошло последнее пробное уведомление (`null` — ещё не проверяли). */
    fun testMs(context: Context): Long? = prefs(context).getLong("test_ms", -1L).takeIf { it >= 0L }

    fun turn(context: Context, on: Boolean) {
        val app = context.applicationContext
        if (on == wanted(app) && !ask(app)) { if (on) { LiveService.sync(app); soon(app) }; return }
        prefs(app).edit { putBoolean("on", on); putLong("since", System.currentTimeMillis()) }
        if (on) { watch(app); LiveService.sync(app); soon(app) } else {
            WorkManager.getInstance(app).cancelUniqueWork(WORK)
            LiveService.sync(app)
            plan(app, emptyList()); NotificationManagerCompat.from(app).cancelAll()
        }
        bump()
    }

    /** Отправить пробное уведомление через сервер и замерить, за сколько оно дошло до телефона. */
    suspend fun sendTest(context: Context) {
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            val api = Api(app)
            if (!api.signedIn) return@withContext
            prefs(app).edit { remove("test_ms") }
            val started = SystemClock.elapsedRealtime()
            pendingTestAt = started
            bump()
            try {
                val created = api.send("POST", "/api/v1/notifications/test", JSONObject())
                val id = created.optString("id").takeIf { it.isNotEmpty() } ?: return@withContext
                pendingTestId = id
                // Если живая связь держит WebSocket, даём ей доставить сигнал `changed` самой.
                if (LiveService.state.value == "on") {
                    repeat(15) {
                        if (pendingTestId != id) return@withContext
                        delay(200)
                    }
                }
                if (pendingTestId == id) refresh(app, force = true)
            } catch (error: Exception) {
                Log.w("QubiteNotices", "пробное не отправилось: ${error.message}")
                pendingTestId = null
                bump()
            }
        }
    }

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    fun watch(context: Context) {
        if (wanted(context)) WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<NoticeWorker>(15, TimeUnit.MINUTES).setConstraints(network).build())
    }
    fun soon(context: Context) {
        if (wanted(context)) WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<NoticeWorker>().setConstraints(network).build())
    }

    /** Забрать колокольчик и ближайшие напоминания. false — нет сети, повторить. */
    suspend fun refresh(context: Context, force: Boolean = false): Boolean = lock.withLock { withContext(Dispatchers.IO) {
        val api = Api(context)
        val enabled = wanted(context)
        if ((!enabled && !force) || !api.signedIn) return@withContext true
        try {
            if (enabled) plan(context, api.get("/api/v1/notifications/upcoming").getJSONArray("items").objects().map(BellItem::ahead))
            bell(context, api.get("/api/v1/notifications?limit=50").getJSONArray("items").objects().map(BellItem::of), onlyTest = !enabled)
            true
        } catch (error: ApiException) { Log.i("QubiteNotices", "сервер: ${error.status}"); error.status < 500 }
        catch (error: IOException) { false }
        catch (error: JSONException) { Log.w("QubiteNotices", "ответ не понят", error); true }
    } }

    // ------------------------------------------------------------ будильники

    private fun ahead(context: Context): List<Ahead> = try { JSONArray(prefs(context).getString("ahead", "[]")).objects().map(Ahead::of) } catch (_: JSONException) { emptyList() }
    private fun alarm(context: Context, one: Ahead) = PendingIntent.getBroadcast(context, "${one.task}@${one.at}".hashCode(),
        Intent(context, NoticeReceiver::class.java).setAction(NoticeReceiver.RING).putExtra("one", one.toJson().toString()), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Завести будильники на [next] и снять с того, чего больше нет. */
    private fun plan(context: Context, next: List<Ahead>) {
        val alarms = context.getSystemService(AlarmManager::class.java); val now = System.currentTimeMillis()
        for (old in ahead(context) - next.toSet()) alarms.cancel(alarm(context, old))
        for (one in next) if (one.at > now) set(context, alarms, one)
        prefs(context).edit { putString("ahead", JSONArray(next.map { it.toJson() }).toString()) }
    }
    private fun set(context: Context, alarms: AlarmManager, one: Ahead) {
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, one.at, alarm(context, one)) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, one.at, alarm(context, one))
    }
    /** После перезагрузки и обновления Android будильники забывает. */
    fun rewind(context: Context) { if (wanted(context)) { plan(context, ahead(context)); watch(context); LiveService.sync(context); soon(context) } }

    /** Прозвонил будильник: показать сразу, даже без сети; отметку «прочитано» сервер узнает, когда приедет колокольчик. */
    fun ring(context: Context, one: Ahead) {
        if (!wanted(context) || one !in ahead(context)) return
        prefs(context).edit { putString("rung", rung(context).put(one.task, one.at).toString()) }
        if (!watching) show(context, one.task, REMIND, one.title, one.text, null, emptyList())
        soon(context)
    }

    /** Приложение обновилось. Открыться само оно не может, поэтому зовёт уведомлением. */
    fun updated(context: Context, name: String) { show(context, "update", AGENT, "Qubite обновлён до $name", "Нажмите, чтобы открыть", null, emptyList()) }

    // ------------------------------------------------------------ колокольчик

    private fun seen(context: Context): JSONObject = JSONObject(prefs(context).getString("seen", "{}").orEmpty())
    private fun rung(context: Context): JSONObject = JSONObject(prefs(context).getString("rung", "{}").orEmpty())
    private fun JSONObject.recent(now: Long): Map<String, Long> = keys().asSequence().map { it to getLong(it) }.filter { now - it.second < 3 * DAY }.toMap()

    private fun bell(context: Context, items: List<BellItem>, onlyTest: Boolean = false) {
        val now = System.currentTimeMillis()
        val testId = pendingTestId
        if (onlyTest) {
            if (testId == null) return
            items.firstOrNull { it.id == testId }?.let { item ->
                val delivered = show(context, item.id, AGENT, item.title, item.text, item.id, item.options)
                pendingTestId = null
                if (delivered) {
                    val ms = (SystemClock.elapsedRealtime() - pendingTestAt).coerceAtLeast(1L)
                    prefs(context).edit { putLong("test_ms", ms); putLong("last_at", now) }
                    bump()
                }
            }
            return
        }
        val seen = seen(context).recent(now); val rung = rung(context).recent(now)
        val plan = BellPlan.of(items, seen.keys, rung, maxOf(prefs(context).getLong("since", now), now - DAY))
        var touched = false
        for (item in plan.show.sortedBy { it.time }) {
            val isTest = testId != null && item.id == testId
            if (!watching || isTest) {
                val delivered = show(context, item.task ?: item.id, if (item.kind == "reminder") REMIND else AGENT, item.title, item.text, item.id, item.options)
                if (delivered) {
                    prefs(context).edit { putLong("last_at", now) }
                    touched = true
                }
                if (isTest) {
                    pendingTestId = null
                    if (delivered) {
                        val ms = (SystemClock.elapsedRealtime() - pendingTestAt).coerceAtLeast(1L)
                        prefs(context).edit { putLong("test_ms", ms); putLong("last_at", now) }
                        touched = true
                    }
                }
            }
        }
        // Если пробное попало раньше окна `since`, всё равно замеряем и показываем его.
        if (testId != null && pendingTestId == testId) {
            items.firstOrNull { it.id == testId }?.let { item ->
                val delivered = show(context, item.id, AGENT, item.title, item.text, item.id, item.options)
                pendingTestId = null
                if (delivered) {
                    val ms = (SystemClock.elapsedRealtime() - pendingTestAt).coerceAtLeast(1L)
                    prefs(context).edit { putLong("test_ms", ms); putLong("last_at", now) }
                    touched = true
                }
            }
        }
        // То же напоминание, но теперь с номером: можно отметить прочитанным, а звука второй раз нет.
        for (item in plan.take) if (shown(context, item.task.orEmpty())) show(context, item.task.orEmpty(), REMIND, item.title, item.text, item.id, item.options, quiet = true)
        for (item in plan.close) hide(context, item.task ?: item.id)
        val next = seen + (plan.show + plan.take).associate { it.id to it.time } - plan.close.map { it.id }.toSet()
        prefs(context).edit { putString("seen", JSONObject(next).toString()); putString("rung", JSONObject(rung).toString()) }
        if (touched) bump()
    }

    private fun shown(context: Context, tag: String) = context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == tag }
    fun hide(context: Context, tag: String) = NotificationManagerCompat.from(context).cancel(tag, 1)

    private fun show(context: Context, tag: String, channel: String, title: String, text: String, id: String?, options: List<Pair<String, String>>, quiet: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(NotificationChannel(REMIND, "Напоминания", NotificationManager.IMPORTANCE_HIGH).apply { description = "О делах со временем" })
        manager.createNotificationChannel(NotificationChannel(AGENT, "Сообщения агента", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Агент пишет первым, и служебное" })
        fun act(action: String, answer: String?) = PendingIntent.getBroadcast(context, "$tag/$action/$answer".hashCode(),
            Intent(context, NoticeReceiver::class.java).setAction(action).putExtra("id", id).putExtra("tag", tag).putExtra("answer", answer), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(context, tag.hashCode(), MainActivity.intent(context, if (id == null) "/today" else "/today?notice=$id"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_bell).setColor(0xFFF7883E.toInt()).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(quiet)
            .setCategory(if (channel == REMIND) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_MESSAGE)
        for ((key, words) in options.take(3)) note.addAction(0, words, act(NoticeReceiver.ANSWER, key))
        if (id != null && options.isEmpty()) note.addAction(0, "Прочитано", act(NoticeReceiver.READ, null))
        manager.notify(tag, 1, note.build())
        return true
    }
}

/** Будильник, кнопки уведомления и перезагрузка планшета. */
class NoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            RING -> intent.getStringExtra("one")?.let { try { Notices.ring(app, Ahead.of(JSONObject(it))) } catch (_: JSONException) {} }
            READ, ANSWER -> {
                intent.getStringExtra("tag")?.let { Notices.hide(app, it) }
                val id = intent.getStringExtra("id") ?: return
                WorkManager.getInstance(app).enqueue(OneTimeWorkRequestBuilder<NoticeWorker>().setInputData(workDataOf("id" to id, "answer" to intent.getStringExtra("answer")))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                Notices.rewind(app); Outbox.later(app)
                if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Updates.replaced(app)
            }
        }
    }
    companion object { const val RING = "online.qubiteapp.app.RING"; const val READ = "online.qubiteapp.app.READ"; const val ANSWER = "online.qubiteapp.app.ANSWER" }
}

/** Обмен колокольчиком в фоне; с `id` — отнести серверу «прочитано» или ответ. */
class NoticeWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("id")
        if (id != null) try {
            withContext(Dispatchers.IO) {
                val api = Api(applicationContext); val answer = inputData.getString("answer")
                if (answer == null) api.send("POST", "/api/v1/notifications/$id/read", JSONObject()) else api.send("POST", "/api/v1/notifications/$id/answer", JSONObject().put("answer", answer))
            }
        } catch (error: ApiException) { if (error.status >= 500) return again() } catch (_: IOException) { return again() }
        val ok = Notices.refresh(applicationContext)
        SiteCache.refresh(applicationContext)
        return if (ok) Result.success() else again()
    }
    private fun again() = if (runAttemptCount > 5) Result.success() else Result.retry()
}
