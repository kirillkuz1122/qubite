package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import kotlin.math.ceil
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.model.strings
import org.json.JSONObject

/** Шпаргалка: тема и разделы с короткими строками. Записывается обычным текстом, чтобы её можно было поправить перед печатью. */
class Crib(val title: String, val blocks: List<Block>) {
    class Block(val head: String, val lines: List<String>)

    /** Во что печатать: лист A4 или лента чекового принтера. [width] — ширина бумаги в точках PDF, [side] — поле. */
    enum class Form(val title: String, val width: Float, val side: Float) { Sheet("Лист A4", 595f, 28f), Narrow("Лента 58 мм", 164.4f, 14f), Broad("Лента 80 мм", 226.8f, 11f) }

    val text get() = "# $title\n" + blocks.joinToString("\n") { b -> "\n## ${b.head}\n" + b.lines.joinToString("\n") }

    operator fun plus(more: Crib): Crib {
        val all = LinkedHashMap<String, LinkedHashSet<String>>()
        for (b in blocks + more.blocks) all.getOrPut(b.head) { LinkedHashSet() } += b.lines
        return Crib(title.ifBlank { more.title }, all.map { (head, lines) -> Block(head, lines.toList()) })
    }

    // ------------------------------------------------------------ печать

    private fun paint(size: Float, bold: Boolean, ink: Int = Color.BLACK) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply { textSize = size; color = ink; typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL) }
    private fun lay(text: String, paint: TextPaint, width: Float) = StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(width).toInt().coerceAtLeast(1)).setIncludePad(false).setLineSpacing(0f, 1.08f).build()
    private fun StaticLayout.at(canvas: Canvas, x: Float, y: Float) { canvas.save(); canvas.translate(x, y); draw(canvas); canvas.restore() }

    /** Раздел: заголовок полосой, под ним строки. [y] — откуда; null вместо холста — только измерить высоту. */
    private fun block(canvas: Canvas?, b: Block, x: Float, y: Float, width: Float, size: Float, ink: Boolean): Float {
        val pad = size * .55f; var at = y + pad * .7f
        val head = lay(b.head, paint(size * 1.08f, true), width - 2 * pad)
        val lines = b.lines.map { lay(it, paint(size, false), width - 2 * pad - size * .7f) }
        val high = pad * .7f + head.height + pad * .6f + lines.sumOf { it.height + (size * .22f).toDouble() }.toFloat() + pad * .6f
        if (canvas == null) return high
        val box = RectF(x, y, x + width, y + high); val r = size * .5f; val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        // На чековой ленте цвета нет: только чёрное по белому.
        if (ink) { fill.color = 0xFFFFF1E4.toInt(); canvas.drawRoundRect(RectF(x, y, x + width, at + head.height + pad * .3f), r, r, fill) }
        canvas.drawRoundRect(box, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = size * .07f; color = if (ink) 0xFFB9ADA0.toInt() else Color.BLACK })
        head.at(canvas, x + pad, at); at += head.height + pad * .6f
        fill.color = if (ink) 0xFFE0702A.toInt() else Color.BLACK
        for (line in lines) { canvas.drawCircle(x + pad + size * .2f, at + size * .55f, size * .13f, fill); line.at(canvas, x + pad + size * .7f, at); at += line.height + size * .22f }
        return high
    }

    /** Лента: одна колонка, высота — сколько нужно. Возвращает высоту. */
    private fun tape(canvas: Canvas?, form: Form): Float {
        val size = if (form == Form.Narrow) 7.6f else 8.4f; val w = form.width - 2 * form.side; var y = 10f
        val top = lay(title, paint(size * 1.5f, true), w); if (canvas != null) top.at(canvas, form.side, y); y += top.height + size * .7f
        for (b in blocks) y += block(canvas, b, form.side, y, w, size, ink = false) + size * .6f
        return y + 24f
    }

    /**
     * Сколько раздела войдёт в [room] и что останется на следующую колонку; первое null — здесь не помещается ничего. Одна строка
     * длиннее колонки делится по словам.
     */
    private fun split(b: Block, room: Float, width: Float, size: Float): Pair<Block?, Block?> {
        fun fits(lines: List<String>) = block(null, Block(b.head, lines), 0f, 0f, width, size, true) <= room
        val whole = (b.lines.size downTo 1).firstOrNull { fits(b.lines.take(it)) } ?: 0
        if (whole == b.lines.size) return b to null
        if (whole > 0) return Block(b.head, b.lines.take(whole)) to Block(b.head, b.lines.drop(whole))
        val words = b.lines[0].split(' '); var low = 0; var high = words.size
        while (low < high) { val middle = (low + high + 1) / 2; if (fits(listOf(words.take(middle).joinToString(" ")))) low = middle else high = middle - 1 }
        return if (low == 0) null to b else Block(b.head, listOf(words.take(low).joinToString(" "))) to Block(b.head, listOf(words.drop(low).joinToString(" ")) + b.lines.drop(1))
    }

    /** Листы A4 в две колонки; кегль — самый крупный, с которым всё помещается на один лист, но не мельче читаемого. */
    private fun columns(size: Float): List<List<Triple<Block, Int, Float>>> {
        val gap = 10f; val w = (Form.Sheet.width - 2 * Form.Sheet.side - gap) / 2; val high = 842f - 2 * Form.Sheet.side
        val top = lay(title, paint(size * 1.7f, true), Form.Sheet.width - 2 * Form.Sheet.side).height + size
        val pages = ArrayList<ArrayList<Triple<Block, Int, Float>>>().apply { add(ArrayList()) }; var column = 0; var y = top
        fun start() = if (pages.size == 1) top else 0f
        fun next() { if (column == 0) column = 1 else { column = 0; pages.add(ArrayList()) }; y = start() }
        for (b in blocks) {
            // Помещается в чистую колонку — целиком туда и уходит; не поместится ни в какую — делится.
            if (y > start() && block(null, b, 0f, 0f, w, size, true).let { y + it > high && it <= high }) next()
            var left: Block? = b
            while (left != null) {
                val (here, rest) = split(left, high - y, w, size)
                // В пустой колонке места больше не станет: кладём как есть, а не ходим по кругу.
                val put = here ?: if (y > start()) null else left
                if (put != null) { pages.last() += Triple(put, column, y); y += block(null, put, 0f, 0f, w, size, true) + size * .7f }
                left = if (here == null && put != null) null else rest
                if (left != null) next()
            }
        }
        return pages
    }

    private fun sheet(canvas: Canvas, page: List<Triple<Block, Int, Float>>, first: Boolean, size: Float) {
        val side = Form.Sheet.side; val w = (Form.Sheet.width - 2 * side - 10f) / 2
        if (first) lay(title, paint(size * 1.7f, true), Form.Sheet.width - 2 * side).at(canvas, side, side)
        for ((b, column, y) in page) block(canvas, b, side + column * (w + 10f), side + y, w, size, true)
    }
    private val size: Float by lazy { var s = 12f; while (s > 7.2f && columns(s).size > 1) s -= .3f; s }

    fun pdf(form: Form, to: File): File {
        val document = PdfDocument()
        try {
            if (form == Form.Sheet) columns(size).forEachIndexed { i, page -> document.startPage(PdfDocument.PageInfo.Builder(595, 842, i + 1).create()).let { sheet(it.canvas, page, i == 0, size); document.finishPage(it) } }
            else document.startPage(PdfDocument.PageInfo.Builder(form.width.toInt(), ceil(tape(null, form)).toInt(), 1).create()).let { tape(it.canvas, form); document.finishPage(it) }
            to.outputStream().use { document.writeTo(it) }
        } finally { document.close() }
        return to
    }

    /** Картинка: первый лист или вся лента. Чековому принтеру нужно ровно 384 точки в ширину (80 мм — 576). */
    fun picture(form: Form, pixels: Int = when (form) { Form.Sheet -> 1_240; Form.Narrow -> 384; Form.Broad -> 576 }): Bitmap {
        val high = if (form == Form.Sheet) 842f else tape(null, form)
        // Лента печатает не во всю ширину бумаги, поэтому поля в картинку не входят.
        val left = if (form == Form.Sheet) 0f else form.side - 1; val k = pixels / (form.width - 2 * left)
        val bitmap = Bitmap.createBitmap(pixels, ceil(high * k).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE); scale(k, k); translate(-left, 0f) }
        if (form == Form.Sheet) sheet(canvas, columns(size).first(), true, size) else tape(canvas, form)
        return bitmap
    }

    companion object {
        /** Ответ модели (`InkTask::Sheet`). */
        fun read(data: JSONObject) = Crib(data.optString("title").trim(), data.optJSONArray("blocks")?.objects().orEmpty().map { b -> Block(b.optString("head").trim().ifEmpty { "Главное" }, b.optJSONArray("lines")?.strings().orEmpty().map { it.trim() }.filter { it.isNotEmpty() }) }.filter { it.lines.isNotEmpty() })

        /** Из текста с заголовками `#` и `##`. */
        fun parse(text: String): Crib {
            var title = ""; val blocks = ArrayList<Pair<String, ArrayList<String>>>()
            for (raw in text.lines()) {
                val line = raw.trim()
                when {
                    line.isEmpty() -> {}
                    line.startsWith("## ") -> blocks += line.drop(3).trim() to ArrayList()
                    line.startsWith("# ") -> title = line.drop(2).trim()
                    else -> { if (blocks.isEmpty()) blocks += "Главное" to ArrayList(); blocks.last().second += line.removePrefix("- ").removePrefix("• ") }
                }
            }
            return Crib(title.ifEmpty { "Шпаргалка" }, blocks.filter { it.second.isNotEmpty() }.map { Block(it.first, it.second) })
        }
    }
}
