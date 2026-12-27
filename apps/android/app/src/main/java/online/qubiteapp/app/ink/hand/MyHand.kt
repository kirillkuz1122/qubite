package online.qubiteapp.app.ink.hand

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.File
import java.io.IOException
import java.util.UUID
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.view.PagePainter

/** Один написанный знак: штрихи относительно начала клетки и строки, на которой он стоит. */
class Glyph(val strokes: List<InkStroke>, val width: Float)

/**
 * Почерк человека: прописи ([Copybook]) и исправления, которые он сделал, когда его прочитали неверно. Отсюда берутся
 * образцы для чтения и буквы, которыми планшет пишет сам.
 */
object MyHand {
    /** Одна тетрадь прописей на аккаунт: на всех планшетах она одна и та же. */
    private fun id(context: Context) = UUID.nameUUIDFromBytes("qubite-hand:${InkStore.account(context) ?: "local"}".toByteArray()).toString()

    fun book(context: Context): Notebook? = InkStore.of(context)[id(context)]?.takeIf { !it.deleted }

    /** Прописи; если их ещё нет — завести. */
    fun openBook(context: Context): String {
        val store = InkStore.of(context); val id = id(context)
        book(context)?.let { return it.id }
        val pages = List(Copybook.count) { PageInfo.blank(it + 1.0, Paper.Blank) }
        store.adopt(Notebook(id, Copybook.TITLE, false, System.currentTimeMillis(), pages))
        pages.forEachIndexed { i, page -> store.save(id, page.id, Content(style = PageStyle(template = Copybook.PREFIX + i))) }
        return id
    }

    private class Cache(val stamp: String, val glyphs: Map<String, List<Glyph>>, val rows: List<Pair<String, List<InkStroke>>>)
    @Volatile private var cache: Cache? = null
    @Volatile private var picture: Pair<String, ByteArray?>? = null

    private fun read(context: Context): Cache {
        val book = book(context)
        val stamp = book?.let { b -> b.id + b.pages.joinToString { "${it.id}:${it.edits}" } }.orEmpty()
        cache?.let { if (it.stamp == stamp) return it }
        val glyphs = LinkedHashMap<String, MutableList<Glyph>>(); val rows = ArrayList<Pair<String, List<InkStroke>>>()
        val store = InkStore.of(context)
        for (page in book?.pages.orEmpty()) {
            val content = store.content(checkNotNull(book).id, page.id) ?: continue
            val sheet = Copybook.sheet(content.style.template)
            if (sheet < 0) continue
            for ((cell, strokes) in Copybook.written(sheet, content.items.filterIsInstance<InkStroke>().filter { !it.shape })) {
                val area = strokes.box() ?: continue
                if (cell.line) rows += cell.text to strokes
                else glyphs.getOrPut(cell.text) { ArrayList() } += Glyph(strokes.map { it.turned(Turn.move(-area.left, -cell.base)) }, area.width)
            }
        }
        return Cache(stamp, glyphs, rows).also { cache = it }
    }

    fun glyphs(context: Context): Map<String, List<Glyph>> = read(context).glyphs
    /** Сколько разных знаков уже знает. */
    fun known(context: Context) = glyphs(context).size

    /**
     * Лист образцов для чтения: каждая буква человека, под ней — печатная; ниже — строки и прошлые исправления.
     * null — человек ещё ничего не написал.
     */
    fun sheet(context: Context): ByteArray? {
        val hand = read(context); val fixes = fixes(context)
        val stamp = hand.stamp + fixes.joinToString { it.first.name }
        picture?.let { (old, bytes) -> if (old == stamp) return bytes }
        val bytes = if (hand.glyphs.isEmpty() && hand.rows.isEmpty() && fixes.isEmpty()) null else InkSync.png(draw(hand, fixes.map { it.second }))
        picture = stamp to bytes
        return bytes
    }

    private const val W = 1_500
    private fun draw(hand: Cache, fixes: List<Pair<String, List<InkStroke>>>): Bitmap {
        val columns = 15; val cw = W / columns; val ch = 128
        // Две лучшие пробы каждой буквы — картинка остаётся разборчивой.
        val cells = hand.glyphs.flatMap { (sign, all) -> all.take(2).map { sign to it } }
        val rows = (hand.rows + fixes).takeLast(14)
        val top = (cells.size + columns - 1) / columns * ch
        val bitmap = Bitmap.createBitmap(W, top + rows.size * 104 + 10, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE) }
        val painter = PagePainter(); val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1565C0.toInt(); textSize = 26f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
        cells.forEachIndexed { i, (sign, glyph) ->
            val x = i % columns * cw; val y = i / columns * ch
            val area = glyph.strokes.box() ?: return@forEachIndexed
            canvas.save(); canvas.translate(x + cw / 2f - area.cx, y + 66f); for (s in glyph.strokes) painter.draw(canvas, s, 1f, false); canvas.restore()
            canvas.drawText(sign, x + cw / 2f, y + ch - 8f, label)
        }
        label.textAlign = Paint.Align.LEFT; label.textSize = 22f
        rows.forEachIndexed { i, (text, strokes) ->
            val area = strokes.box() ?: return@forEachIndexed
            val y = top + i * 104f; val k = minOf(1f, 70f / area.height.coerceAtLeast(1f), (W - 20f) / area.width.coerceAtLeast(1f))
            canvas.save(); canvas.translate(10 - area.left * k, y + 4 - area.top * k); canvas.scale(k, k); for (s in strokes) painter.draw(canvas, s, k, false); canvas.restore()
            canvas.drawText(text, 10f, y + 96f, label)
        }
        return bitmap
    }

    // ------------------------------------------------------------ исправления

    private const val FIXES = 12
    private fun folder(context: Context) = File(File(context.filesDir, "hand"), InkStore.account(context) ?: "local")

    /** Прочитали неверно, человек поправил: запомнить, как он это пишет. */
    fun learn(context: Context, strokes: List<InkStroke>, text: String) {
        if (strokes.isEmpty() || text.isBlank() || text.length > 80) return
        try {
            val dir = folder(context).apply { mkdirs() }
            val name = System.currentTimeMillis().toString()
            File(dir, "$name.qink").writeBytes(InkCodec.encode(Content(strokes)))
            File(dir, "$name.txt").writeText(text.trim())
            dir.listFiles { f -> f.extension == "txt" }.orEmpty().sortedBy { it.name }.dropLast(FIXES).forEach { it.delete(); File(dir, it.nameWithoutExtension + ".qink").delete() }
        } catch (_: IOException) {}
    }

    private fun fixes(context: Context): List<Pair<File, Pair<String, List<InkStroke>>>> = folder(context).listFiles { f -> f.extension == "txt" }.orEmpty().sortedBy { it.name }.mapNotNull { file ->
        try { file to (file.readText() to InkCodec.decode(File(file.parentFile, file.nameWithoutExtension + ".qink").readBytes()).items.filterIsInstance<InkStroke>()) } catch (_: IOException) { null }
    }

    /** Написанное — картинкой для чтения: чёрным по белому, с полями, не мельче разборчивого. */
    fun picture(strokes: List<InkStroke>, height: Int = 420): Bitmap? {
        val area = strokes.box()?.grown(18f) ?: return null
        val k = minOf(3f, height / area.height, 2_000f / area.width)
        val bitmap = Bitmap.createBitmap((area.width * k).toInt().coerceAtLeast(1), (area.height * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE); scale(k, k); translate(-area.left, -area.top) }
        val painter = PagePainter()
        for (s in strokes) painter.draw(canvas, if (s.color == InkStroke.INK_COLOR) s else s.painted(InkStroke.INK_COLOR), k, false)
        return bitmap
    }

    /** Рамка строки с запасом: по ней поиск показывает место. */
    fun around(strokes: List<InkStroke>): Box? = strokes.box()
}
