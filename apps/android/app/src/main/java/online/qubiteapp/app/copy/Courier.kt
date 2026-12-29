package online.qubiteapp.app.copy

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import org.json.JSONObject

/**
 * Относит один файл на Диск (docs/engineering/DRIVE.md §4): начать, слать куски подряд, дождаться проверки. Обрыв сети и
 * закрытое приложение не страшны: сколько байт уже там, знает сервер.
 */
class Courier(private val api: Api, private val pace: Pace) {
    /** Чем кончилось: [Done] — лежит на Диске; [Failed] — не вышло и само не выйдет; [Later] — файл поменялся, пока несли. */
    sealed interface Ending { class Done(val item: String) : Ending; class Failed(val why: String) : Ending; data object Later : Ending }

    /** [root] — папка телефона на Диске, [began] — загрузка начата (её номер надо запомнить), [sent] — столько байт уже там. */
    suspend fun carry(from: File, row: Ledger.Row, root: String, began: (String) -> Unit, sent: (Long) -> Unit): Ending {
        val file = row.file
        fun same() = Phone.same(from, file)
        if (!same()) return Ending.Later
        var now = when {
            row.upload == null -> start(from, file, root, row.item)
            row.upload.startsWith("!") -> {
                val stale = row.upload.removePrefix("!")
                try { api.delete("$UPLOADS/$stale") } catch (error: ApiException) { if (error.status != 404) throw error }
                start(from, file, root, row.item)
            }
            else -> resume(row.upload) ?: start(from, file, root, row.item)
        }
        val path = UPLOADS + "/" + now.getString("id"); var tries = 0; var wait = 500L
        began(now.getString("id"))
        while (true) when (now.getString("state")) {
            "done" -> { sent(file.size); return Ending.Done(now.getJSONObject("item").getString("id")) }
            "failed" -> return if (same()) Ending.Failed(now.optString("message").ifEmpty { "Диск не принял файл" }) else Ending.Later
            "checking" -> { sent(file.size); delay(wait); wait = min(wait * 2, 5_000); now = api.get(path) }
            else -> {
                val offset = now.getLong("offset"); val part = min(pace.size.toLong(), file.size - offset).toInt(); val at = SystemClock.elapsedRealtime()
                sent(offset)
                if (!same()) { try { api.delete(path) } catch (_: IOException) {}; return Ending.Later }
                try {
                    now = api.put("$path?offset=$offset", Slice(from, offset, part)); tries = 0
                    pace.sent(part, SystemClock.elapsedRealtime() - at)
                } catch (error: ApiException) {
                    when (error.code) { "gap" -> now = api.get(path); "busy" -> delay(1_000); else -> throw error }
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    pace.slower(); if (tries == PAUSES.size) throw error
                    delay(PAUSES[tries++]); now = api.get(path)
                }
            }
        }
    }

    /** Продолжить начатое раньше; null — сервер его уже забыл или бросил. */
    private fun resume(id: String): JSONObject? = try { api.get("$UPLOADS/$id").takeIf { it.getString("state") != "failed" } } catch (error: ApiException) { if (error.status == 404) null else throw error }

    private suspend fun start(from: File, file: PhoneFile, root: String, old: String?): JSONObject {
        // Если имя или папка содержат крайние пробелы, отключаем same, чтобы после серверной обрезки пробелов не склеиться с чужим файлом.
        val cleanPath = file.name == file.name.trim() && (file.folder.isEmpty() || file.folder.split('/').all { it == it.trim() })
        return api.send("POST", UPLOADS, JSONObject()
            .put("parent_id", root).put("folder", file.folder).put("name", file.name).put("size", file.size).put("modified_at", Instant.ofEpochMilli(file.time).toString())
            .put("sha256", hash(from)).put("same", cleanPath).put("replaces", old ?: JSONObject.NULL))
    }

    private class Slice(private val file: File, private val offset: Long, private val length: Int) : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = length.toLong()
        override fun writeTo(sink: BufferedSink) = RandomAccessFile(file, "r").use { source ->
            source.seek(offset)
            val part = ByteArray(PART); var left = length
            while (left > 0) {
                val n = source.read(part, 0, min(left, PART)); if (n < 0) throw IOException("файл стал короче")
                sink.write(part, 0, n); left -= n
            }
        }
    }

    companion object {
        private const val UPLOADS = "/api/v1/drive/uploads"
        private const val PART = 64 * 1024
        private val PAUSES = longArrayOf(1_000, 2_000, 5_000, 10_000)

        /** Отпечаток содержимого: по нему сервер узнаёт, что такой файл уже есть, и сверяет, что всё дошло. */
        suspend fun hash(file: File): String {
            val sum = MessageDigest.getInstance("SHA-256"); val part = ByteArray(4 * PART); val job = currentCoroutineContext()
            file.inputStream().use { input -> while (true) { val n = input.read(part); if (n < 0) break; sum.update(part, 0, n); job.ensureActive() } }
            return sum.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
