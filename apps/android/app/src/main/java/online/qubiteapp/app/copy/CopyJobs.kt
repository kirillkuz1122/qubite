package online.qubiteapp.app.copy

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.R

/**
 * Когда копировать. «Сейчас» — долгая работа с ходом в шторке: с Android 14 это перенос данных по просьбе человека, раньше —
 * служба. «Сама» — в фоне, по нескольку минут: раз в несколько часов и вскоре после новых снимков. Не успели за раз —
 * продолжит с того же места.
 */
object CopyJobs {
    private const val NOW = "copy-now"
    private const val DAILY = "copy-daily"
    private const val FRESH = "copy-fresh"
    private const val JOB = 1
    /** Откуда вернуть файлы в телефон; нет — копируем из него. */
    const val FROM = "from"

    /** Начать сейчас. [from] — папка копии на Диске, если файлы надо вернуть в телефон. */
    fun now(context: Context, from: String? = null) {
        val app = context.applicationContext; val settings = CopySettings(app)
        // Фоновая, если идёт прямо сейчас, уступает: у неё только несколько минут.
        watch(app)
        if (Build.VERSION.SDK_INT >= 34 && jobs(app).schedule(
                JobInfo.Builder(JOB, ComponentName(app, CopyJob::class.java)).setUserInitiated(true)
                    .setRequiredNetwork(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).apply { if (!settings.mobile) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }.build())
                    .setExtras(PersistableBundle().apply { putString(FROM, from) })
                    .setEstimatedNetworkBytes(JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), if (from != null) JobInfo.NETWORK_BYTES_UNKNOWN.toLong() else Copier.state.value.let { (it.allSize - it.size).coerceAtLeast(1) }).build(),
            ) == JobScheduler.RESULT_SUCCESS) return
        WorkManager.getInstance(app).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<CopyWorker>().setInputData(workDataOf("asked" to true, FROM to from))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network(settings)).build()).build())
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 34) jobs(app).cancel(JOB)
        WorkManager.getInstance(app).cancelUniqueWork(NOW)
        watch(app)
    }

    /** Включить или выключить автоматическую копию новых фото и видео. */
    fun setAuto(context: Context, on: Boolean) {
        val app = context.applicationContext
        CopySettings(app).auto = on
        watch(app)
    }

    /** Выключить автоматическую копию из сайта. Идущее по кнопке «Скопировать» не трогаем. */
    fun disableAuto(context: Context) = setAuto(context, false)

    /** Вернуть фоновую работу после запуска приложения, если человек её уже включал. Уже стоящие задания не сбрасываем. */
    fun resume(context: Context) {
        val app = context.applicationContext; val settings = CopySettings(app)
        if (!settings.auto) return
        val work = WorkManager.getInstance(app)
        work.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, periodic(settings))
        work.enqueueUniqueWork(FRESH, ExistingWorkPolicy.KEEP, fresh(settings))
    }

    // Своё пространство: номера заданий не столкнутся с теми, что раздаёт WorkManager.
    @RequiresApi(34) private fun jobs(context: Context) = context.getSystemService(JobScheduler::class.java).forNamespace("copy")
    private fun network(settings: CopySettings) = if (settings.mobile) NetworkType.CONNECTED else NetworkType.UNMETERED
    private fun constraints(settings: CopySettings) = Constraints.Builder().setRequiredNetworkType(network(settings)).setRequiresBatteryNotLow(true).setRequiresCharging(settings.charging)
    private fun periodic(settings: CopySettings) = PeriodicWorkRequestBuilder<CopyWorker>(6, TimeUnit.HOURS).setInitialDelay(6, TimeUnit.HOURS).setConstraints(constraints(settings).build()).build()
    private fun fresh(settings: CopySettings) = OneTimeWorkRequestBuilder<CopyWorker>().setInputData(workDataOf("fresh" to true))
        .setConstraints(constraints(settings).addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true).setTriggerContentUpdateDelay(1, TimeUnit.MINUTES).setTriggerContentMaxDelay(10, TimeUnit.MINUTES).build()).build()

    /** Завести заново или снять то, что копирует само; идущее прямо сейчас обрывается. [inside] — зовёт сама фоновая работа: следующую ставим после неё, а не вместо. */
    fun watch(context: Context, inside: Boolean = false) {
        val app = context.applicationContext; val settings = CopySettings(app); val work = WorkManager.getInstance(app)
        if (!settings.auto) { work.cancelUniqueWork(DAILY); work.cancelUniqueWork(FRESH); return }
        if (!inside) work.enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, periodic(settings))
        work.enqueueUniqueWork(FRESH, if (inside) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, fresh(settings))
    }
}

/** Скопировать сейчас, Android 14 и новее: идёт, сколько нужно, пока есть сеть. */
@RequiresApi(34)
class CopyJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        fun tell() = setNotification(params, CopyNotice.ID, CopyNotice.going(this), JOB_END_NOTIFICATION_POLICY_REMOVE)
        tell()
        work = scope.launch {
            val told = launch { while (true) { delay(CopyNotice.OFTEN_MS); tell() } }
            val clean = params.extras.getString(CopyJobs.FROM)?.let { Copier.bring(applicationContext, it) } ?: Copier.run(applicationContext, asked = true)
            told.cancel()
            CopyNotice.done(applicationContext)
            jobFinished(params, !clean)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        val asked = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP || params.stopReason == JobParameters.STOP_REASON_USER
        if (!asked) Copier.paused()
        return !asked
    }
}

/** Копия в фоне; а «сейчас» до Android 14 — она же, но службой с ходом в шторке. */
class CopyWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = coroutineScope {
        val app = applicationContext; val asked = inputData.getBoolean("asked", false)
        if (asked) setForeground(foregroundInfo())
        val told = if (asked) launch { while (true) { delay(CopyNotice.OFTEN_MS); CopyNotice.tell(app) } } else null
        val clean = inputData.getString(CopyJobs.FROM)?.let { Copier.bring(app, it) } ?: Copier.run(app, asked)
        told?.cancel()
        if (asked) CopyNotice.done(app) else { CopyNotice.stuck(app); if (clean && inputData.getBoolean("fresh", false)) CopyJobs.watch(app, inside = true) }
        if (clean) Result.success() else Result.retry()
    }
    override suspend fun getForegroundInfo() = foregroundInfo()
    private fun foregroundInfo() = ForegroundInfo(CopyNotice.ID, CopyNotice.going(applicationContext), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
}

/** Копия в шторке: ход с кнопкой «Остановить», итог и «давно не копировалось». */
object CopyNotice {
    const val ID = 7
    const val OFTEN_MS = 1_000L
    private const val CHANNEL = "copy"
    private const val WEEK_MS = 7 * 24 * 3_600_000L

    private fun build(context: Context): NotificationCompat.Builder {
        NotificationManagerCompat.from(context).createNotificationChannel(NotificationChannel(CHANNEL, "Копия телефона", NotificationManager.IMPORTANCE_LOW).apply { description = "Ход копирования на Диск" })
        return NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_bell).setColor(0xFFF7883E.toInt()).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(context, ID, Intent(context, CopyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
    fun going(context: Context): Notification = Copier.state.value.let { now ->
        val left = Words.left(now.allSize - now.size, now.speed)
        build(context).setOngoing(true).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(when (now.step) { Copier.Step.Copying -> "Копирую телефон: ${of(now)}"; Copier.Step.Returning -> "Возвращаю файлы в телефон: ${of(now)}"; else -> "Копия телефона: смотрю, что нового" })
            .setContentText(listOfNotNull("${Words.size(now.size)} из ${Words.size(now.allSize)}".takeIf { now.allSize > 0 }, left).joinToString(" · "))
            .setProgress(1000, (now.part * 1000).toInt(), now.all == 0 || now.step == Copier.Step.Looking)
            .addAction(0, "Остановить", PendingIntent.getBroadcast(context, ID, Intent(context, CopyReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
    }
    private fun of(now: Copier.State) = "${Words.number(now.count)} из ${Words.number(now.all)}"
    /** Человек просил и, может быть, ушёл: сказать, чем кончилось. Экран копии открыт — там и так видно. */
    fun done(context: Context) {
        val now = Copier.state.value
        if (CopyActivity.shown || now.stop?.wait == true) return
        val title = when {
            now.stop != null -> "Копия телефона остановилась"
            now.note != null -> "Файлы вернулись"
            now.failed > 0 -> "Копия телефона неполная"
            else -> "Телефон скопирован"
        }
        val text = now.stop?.say ?: now.note ?: when {
            now.failed > 0 -> "Не загрузились: ${Words.files(now.failed)}"
            now.fresh > 0 -> "Новых: ${Words.files(now.fresh)}"
            else -> "Нового не было"
        }
        show(context, title, text)
    }
    /** Сама не копируется уже неделю: значит, без человека не обойтись. Напоминаем раз в неделю. */
    fun stuck(context: Context) {
        val settings = CopySettings(context); val now = System.currentTimeMillis()
        if (Copier.state.value.stop == null || settings.last == 0L || now - maxOf(settings.last, settings.told) < WEEK_MS) return
        settings.told = now
        show(context, "Телефон не копировался неделю", Copier.state.value.stop?.say.orEmpty())
    }
    fun tell(context: Context) = post(context, null, going(context))
    private fun show(context: Context, title: String, text: String) = post(context, "copy-end", build(context).setContentTitle(title).setContentText(text).setAutoCancel(true).build())
    private fun post(context: Context, tag: String?, note: Notification) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(context).notify(tag, ID, note)
    }
}

/** «Остановить» в шторке. */
class CopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = CopyJobs.stop(context)
}
