package online.qubiteapp.app.ink.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.view.PagePainter
import org.json.JSONObject

/**
 * Чтение листа для поиска: планшет делит рукопись на строки, модель читает их по образцам почерка. Прочитанное помнится по
 * самим штрихам, поэтому после правки заново читается только новая строка.
 */
object Reading {
    /** [text] — чтение, [draft] — варианты планшета: в поиске пригодятся и они. [exact] — прочитала модель, а не сам планшет. */
    class Line(val text: String, val draft: String, val box: Box, val strokes: List<InkStroke> = emptyList(), val exact: Boolean = false)
    /** [whole] — модель прочитала всё, что могла; иначе связь или бюджет кончились, и стоит вернуться позже. */
    class Read(val lines: List<Line>, val whole: Boolean)

    private const val PER_PICTURE = 12
    private const val PICTURES = 3
    private const val WIDTH = 1_900
    private const val HIGH = 104

    suspend fun lines(context: Context, reader: Handwriting, strokes: List<InkStroke>): Read {
        val found = reader.lines(strokes, most = 2).mapNotNull { line -> line.strokes.box()?.let { line to it } }
        if (found.isEmpty()) return Read(emptyList(), true)
        val memory = memory(context); var whole = true
        // Сразу складываем быстрые прочтения планшета в оперативный кэш: «Печатным текстом» не будет ждать сеть.
        for ((line, _) in found) {
            val saved = memory[key(line.strokes)]
            if (saved != null) rememberLine(line.strokes, saved, exact = true)
            else line.variants.firstOrNull()?.takeIf { it.isNotBlank() }?.let { rememberLine(line.strokes, it, exact = false) }
        }
        val unread = found.filter { (line, _) -> key(line.strokes) !in memory }
        for (part in unread.chunked(PER_PICTURE * PICTURES)) {
            val own = withContext(MyHand.shade) { part.map { MyHand.draft(context, it.first.strokes) } }
            val answer = try { Think.ask(context, "lines", part.chunked(PER_PICTURE).mapIndexed { i, rows -> strips(rows.map { it.first.strokes }, i * PER_PICTURE) },
                "Черновики планшета, первый — по прописям этого человека, буквы в нём надёжнее, но слов он не знает:\n" + part.withIndex().joinToString("\n") { (i, row) -> "${i + 1}: ${(listOf(own[i]) + row.first.variants.take(2)).filter { it.isNotBlank() }.joinToString(" | ")}" }) }
            // Без сети и без доступа к модели остаётся чтение планшета.
            catch (error: IOException) {
                Log.i("QubiteSync", "модель не прочитала: ${error.message}")
                // Модель этому человеку не открыта — ждать нечего; остальное пройдёт.
                whole = (error as? ApiException)?.status in setOf(400, 401, 403); break
            }
            for (one in answer.data?.optJSONArray("lines")?.objects().orEmpty()) part.getOrNull(one.optInt("n") - 1)?.let {
                val clean = one.optString("t").trim()
                memory[key(it.first.strokes)] = clean
                rememberLine(it.first.strokes, clean, exact = true)
            }
        }
        memory.save()
        return Read(found.map { (line, box) -> val draft = line.variants.take(2); val exact = memory[key(line.strokes)]; Line(exact ?: draft.firstOrNull().orEmpty(), draft.joinToString("\n"), box, line.strokes, exact != null) }, whole)
    }

    /**
     * То же сразу и без сети: что уже прочитано. У непрочитанной строки вместо текста — null: дочитает [lines]. Листы — все
     * сразу, чтобы не открывать память на каждый.
     */
    fun known(context: Context, sheets: List<List<InkStroke>>): List<List<Pair<Box, String?>>> {
        val memory = memory(context)
        return sheets.map { strokes -> Handwriting.lines(strokes.filter(Handwriting::reads)).mapNotNull { line -> line.box()?.let { it to memory[key(line)] } } }
    }

    /**
     * Мгновенное чтение выделенной рукописи для «Печатным текстом»: берёт точный кэш, точный или суженный черновик
     * из оперативной памяти (если лассо пропустило 1–2 штриха, но не при дописанных новых штрихах), а пропущенные строки
     * тут же читает на устройстве без ожидания сети. Возвращает текст только если прочитаны все строки выделения.
     */
    suspend fun instant(context: Context, strokes: List<InkStroke>): String? {
        val rows = Handwriting.lines(strokes.filter(Handwriting::reads))
        if (rows.isEmpty()) return null
        val memory = memory(context)
        val out = arrayOfNulls<String>(rows.size)
        val missing = ArrayList<Int>()
        for (i in rows.indices) {
            val line = rows[i]
            val hit = memory[key(line)] ?: matchRecent(line)
            if (!hit.isNullOrBlank()) out[i] = hit else missing += i
        }
        if (missing.isNotEmpty()) {
            Handwriting.open(waitDownload = false).use { reader ->
                for (i in missing) {
                    val line = rows[i]
                    val quick = if (reader.able) reader.lines(line, most = 1).firstOrNull()?.variants?.firstOrNull() else null
                    val found = quick?.takeIf { it.isNotBlank() } ?: withContext(MyHand.shade) { MyHand.draft(context, line).takeIf { it.isNotBlank() } }
                    if (found != null) {
                        out[i] = found
                        rememberLine(line, found, exact = false)
                    }
                }
            }
        }
        // Не возвращаем неполное распознавание: кнопка «Заменить рукопись» заменяет все строки выделения.
        if (out.any { it.isNullOrBlank() }) return null
        return out.joinToString("\n")
    }

    private class Recent(val ids: Set<UUID>, val text: String, val exact: Boolean)
    private val recent = ArrayDeque<Recent>()

    private fun rememberLine(strokes: List<InkStroke>, text: String, exact: Boolean) {
        if (strokes.isEmpty() || text.isBlank()) return
        val ids = strokes.mapTo(HashSet()) { it.id }
        synchronized(recent) {
            recent.removeAll { it.ids == ids }
            recent.addLast(Recent(ids, text, exact))
            while (recent.size > 400) recent.removeFirst()
        }
    }

    /**
     * Сначала точное совпадение набора штрихов (приоритет у свежего точного прочтения или локального черновика всех штрихов).
     * Приблизительно — только если выделение является подмножеством (≥75%) уже прочитанной строки (лассо пропустило точку/штрих),
     * но никогда — если в строке появились новые дописанные штрихи.
     */
    private fun matchRecent(strokes: List<InkStroke>): String? {
        val ids = strokes.mapTo(HashSet()) { it.id }
        if (ids.isEmpty()) return null
        var exactHit: Recent? = null
        var subsetHit: Recent? = null
        var bestSubsetScore = 0f
        synchronized(recent) {
            for (entry in recent) {
                if (entry.ids == ids) {
                    if (exactHit == null || entry.exact && !exactHit.exact) exactHit = entry
                    continue
                }
                // Все штрихи выделения уже входили в entry (новых дописанных нет), и выделено не меньше 75% строки.
                if (ids.size < entry.ids.size && ids.size * 4 >= entry.ids.size * 3 && ids.all { it in entry.ids }) {
                    val score = ids.size.toFloat() / entry.ids.size + if (entry.exact) 0.5f else 0f
                    if (score > bestSubsetScore) { bestSubsetScore = score; subsetHit = entry }
                }
            }
        }
        return exactHit?.text ?: subsetHit?.text
    }

    private fun key(strokes: List<InkStroke>) = strokes.fold(17L) { hash, s -> hash * 31 + s.id.hashCode() }.toString(36)

    /** Строки одна под другой, слева от каждой — печатный номер: так модель не путает, где что. */
    private fun strips(rows: List<List<InkStroke>>, from: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, rows.size * HIGH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE) }
        val number = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1565C0.toInt(); textSize = 34f; typeface = Typeface.DEFAULT_BOLD }
        val painter = PagePainter()
        rows.forEachIndexed { i, strokes ->
            val area = strokes.box() ?: return@forEachIndexed
            val k = minOf((HIGH - 16f) / area.height.coerceAtLeast(20f), (WIDTH - 100f) / area.width.coerceAtLeast(1f), 2.5f)
            canvas.drawText("${from + i + 1}", 8f, i * HIGH + 64f, number)
            canvas.save(); canvas.translate(84f - area.left * k, i * HIGH + (HIGH - area.height * k) / 2 - area.top * k); canvas.scale(k, k)
            for (s in strokes) painter.draw(canvas, if (s.color == InkStroke.INK_COLOR) s else s.painted(InkStroke.INK_COLOR), k, false)
            canvas.restore()
        }
        return bitmap
    }

    @Volatile private var kept: Memory? = null
    /** Файл читается один раз: к прочитанному обращаются на каждый пример. */
    private fun memory(context: Context) = kept ?: synchronized(this) { kept ?: Memory(context.applicationContext).also { kept = it } }

    /** Что уже прочитано: последние несколько тысяч строк. Пишут и читают из разных потоков. */
    private class Memory(context: Context) {
        private val file = File(context.filesDir, "ink-read.json")
        private val known = LinkedHashMap<String, String>()
        private var changed = false
        init { try { if (file.exists()) JSONObject(file.readText()).let { o -> for (k in o.keys()) known[k] = o.getString(k) } } catch (_: Exception) { known.clear() } }
        @Synchronized operator fun contains(key: String) = key in known
        @Synchronized operator fun get(key: String) = known[key]
        @Synchronized operator fun set(key: String, text: String) { known[key] = text; changed = true }
        @Synchronized fun save() {
            if (!changed) return
            while (known.size > 6_000) known.remove(known.keys.first())
            try { val temp = File(file.path + ".tmp"); temp.writeText(JSONObject(known as Map<*, *>).toString()); temp.renameTo(file) } catch (_: IOException) {}
        }
    }
}
