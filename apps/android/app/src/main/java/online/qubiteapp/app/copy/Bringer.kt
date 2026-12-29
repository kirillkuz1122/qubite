package online.qubiteapp.app.copy

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import org.json.JSONObject

/** Возвращает файлы копии в телефон: новый телефон, сброс, случайно удалённое. То, что в телефоне уже есть, не трогает. */
class Bringer(private val context: Context, private val api: Api, private val ledger: Ledger) {
    class Leaf(val id: String, val file: PhoneFile, val sha: String)

    /** Всё, что лежит в копии [folder], но не в телефоне. */
    fun missing(folder: String): List<Leaf> = buildList {
        val memories = Phone.memories(context); var skip = 0L
        while (true) {
            val page = api.get("/api/v1/drive/tree/$folder?skip=$skip")
            page.getJSONArray("items").objects().map(::leaf).filterTo(this) { ".." !in it.file.path.split('/') && !Phone.file(memories, it.file.path).exists() }
            if (page.isNull("next")) break
            skip = page.getLong("next")
        }
    }
    private fun leaf(o: JSONObject) = Leaf(o.getString("id"), PhoneFile(o.getString("path"), o.getLong("size"), OffsetDateTime.parse(o.getString("modified_at")).toInstant().toEpochMilli()), o.getString("sha256"))

    /** Скачать один файл на его место. [own] — копия этого же телефона (иначе не помечаем как уже загруженный). */
    suspend fun bring(leaf: Leaf, own: Boolean = true, got: (Long) -> Unit): Boolean {
        val to = Phone.file(Phone.memories(context), leaf.file.path)
        // Недокачанное лежит рядом под именем с точки и с id файла: два одинаковых файла в одной папке не пересекутся.
        val part = File(to.parentFile, ".${leaf.id.take(12)}.${leaf.sha.take(8)}.qubite"); var tries = 0
        while (part.length() < leaf.file.size || !part.exists()) {
            try {
                to.parentFile?.mkdirs()
                if (!part.exists() && !part.createNewFile()) return false
                if (leaf.file.size == 0L) break
                api.load("/api/v1/drive/items/${leaf.id}/content", part, got)
            } catch (error: ApiException) {
                if (error.status in setOf(400, 404, 416)) { part.delete(); return false }
                throw error
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (!part.exists()) return false // Телефон не даёт писать в эту папку.
                if (tries == PAUSES.size) throw error
                delay(PAUSES[min(tries++, PAUSES.lastIndex)])
            }
        }
        if (Courier.hash(part) != leaf.sha) { part.delete(); return false }
        part.setLastModified(leaf.file.time)
        if (to.exists() || !part.renameTo(to)) { part.delete(); return false }
        if (own) ledger.brought(Phone.of(to, leaf.file.path), leaf.id)
        // Чтобы снимок сразу появился в галерее.
        MediaScannerConnection.scanFile(context, arrayOf(to.path), null, null)
        return true
    }
    private companion object { val PAUSES = longArrayOf(1_000, 2_000, 5_000, 10_000) }
}
