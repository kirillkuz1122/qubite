package online.qubiteapp.app.shell

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import org.json.JSONException
import org.json.JSONObject

/**
 * Мысли, которые ждут отправки во «Входящие»: из виджета и из уведомлений планшета. Каждая — файл со своим ID, поэтому без сети
 * ничего не теряется, а повтор не создаёт вторую.
 */
object Outbox {
    private const val WORK = "outbox"
    /** Столько неотправленного держим: дальше уходят самые старые уведомления. */
    private const val MOST = 500
    private val lock = Mutex()
    private fun folder(context: Context) = File(context.filesDir, "outbox").apply { mkdirs() }

    /** UUIDv7: время вначале, поэтому мысли в базе лежат по порядку. */
    fun id(now: Long = System.currentTimeMillis(), random: SecureRandom = SecureRandom()): UUID =
        UUID((now shl 16) or 0x7000L or (random.nextLong() and 0xFFFL), (random.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL) or Long.MIN_VALUE)

    fun add(context: Context, text: String, url: String? = null) {
        val id = id(); val note = JSONObject().put("id", id.toString()).put("text", text.take(20_000)).put("source", "android").put(OWNER, InkStore.account(context)).apply { if (url != null) put("url", url) }
        val temp = File(folder(context), "$id.tmp")
        temp.writeText(note.toString()); temp.renameTo(File(folder(context), "$id.json"))
        waiting(context).dropLast(MOST).forEach { it.delete() }
        later(context)
    }
    private fun waiting(context: Context) = folder(context).listFiles { file -> file.extension == "json" }.orEmpty().sortedBy { it.name }
    /** Чья мысль: на планшете бывает не один человек, и в чужие «Входящие» она не попадёт. Поле только для себя, серверу не нужно. */
    private const val OWNER = "owner"

    fun later(context: Context) {
        if (waiting(context).isEmpty()) return
        val request = OneTimeWorkRequestBuilder<Sender>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** false — не вышло: нет сети или входа. */
    suspend fun send(context: Context): Boolean = lock.withLock { withContext(Dispatchers.IO) {
        val api = Api(context)
        if (!api.signedIn) return@withContext waiting(context).isEmpty()
        for (file in waiting(context)) try {
            val note = JSONObject(file.readText()); val owner = note.remove(OWNER)
            // Другого человека мысль подождёт его самого; записанную до входа забирает тот, кто вошёл.
            if (owner != null && owner != api.account) continue
            api.send("POST", "/api/v1/inbox", note); file.delete()
        }
            catch (error: ApiException) {
                Log.w("QubiteOutbox", "${error.status} ${error.code}")
                // Такую сервер не примет никогда — не держать из-за неё остальные.
                if (error.status == 400 || error.status == 409) file.delete() else return@withContext false
            } catch (_: JSONException) { file.delete() } catch (_: IOException) { return@withContext false }
        true
    } }

    class Sender(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
        override suspend fun doWork(): Result = if (send(applicationContext) || runAttemptCount > 10) Result.success() else Result.retry()
    }
}
