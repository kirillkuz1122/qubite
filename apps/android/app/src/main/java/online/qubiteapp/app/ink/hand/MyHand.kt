package online.qubiteapp.app.ink.hand

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.view.PagePainter

/**
 * Почерк человека: прописи ([Copybook]) и исправления, которые он сделал, когда его прочитали неверно. По ним планшет и читает
 * его руку, и пишет ею сам ([Hand]).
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

    private class Cache(val stamp: String, val hand: Hand) { val reader by lazy { Reader(hand) } }
    @Volatile private var cache: Cache? = null

    /** Прописи режутся на буквы доли секунды, но не на главном потоке. */
    @Synchronized private fun read(context: Context): Cache {
        val book = book(context); val fixes = fixes(context)
        val stamp = book?.let { b -> b.id + b.pages.joinToString { "${it.id}:${it.edits}" } }.orEmpty() + fixes.joinToString { it.first.name }
        cache?.let { if (it.stamp == stamp) return it }
        val cells = ArrayList<Pair<Char, List<InkStroke>>>(); val rows = ArrayList<Pair<String, List<InkStroke>>>()
        val store = InkStore.of(context)
        for (page in book?.pages.orEmpty()) {
            val content = store.content(checkNotNull(book).id, page.id) ?: continue
            val sheet = Copybook.sheet(content.style.template)
            if (sheet < 0) continue
            // Порядок письма важен: по нему буквы и узнаются.
            for ((cell, strokes) in Copybook.written(sheet, content.items.filterIsInstance<InkStroke>().filter { !it.shape }.sortedBy { it.place.born }))
                if (cell.line) rows += cell.text to strokes else cells += cell.text.single() to strokes.map { it.turned(Turn.move(0f, -cell.base)) }
        }
        // Исправленное прочитано верно — это такая же строка его рукой.
        for ((_, fix) in fixes) if (Handwriting.lines(fix.second).size == 1) rows += fix
        return Cache(stamp, Hand(cells, rows)).also { cache = it }
    }

    fun hand(context: Context): Hand = read(context).hand
    /** Сколько разных знаков уже знает. */
    fun known(context: Context) = hand(context).size

    /** Черновое чтение по его же буквам, строка за строкой; пусто — прописей мало или написанное на них не похоже. */
    fun draft(context: Context, strokes: List<InkStroke>): String {
        val reader = read(context).reader
        return Handwriting.lines(strokes.filter { !it.shape && it.count > 1 }).mapNotNull(reader::read).joinToString("\n")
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
