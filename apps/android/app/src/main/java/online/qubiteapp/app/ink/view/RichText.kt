package online.qubiteapp.app.ink.view

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.LruCache
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.TextBox

/** Печатный текст на листе: строки разложены один раз и рисуются в любом масштабе. */
object RichText {
    /** Раскладываем крупнее, чем рисуем: на мелком кегле буквы вставали бы по целым точкам. */
    const val SCALE = 4f
    /** Толщина контура пустых букв в долях кегля. */
    const val HOLLOW = .045f
    /** Кусок текста предмета: у таблицы их столько, сколько клеток. */
    private data class Key(val item: UUID, val part: Int)
    private val layouts = LruCache<Key, StaticLayout>(800)

    fun layout(item: TextBox): StaticLayout = part(item.id, 0) { build(item.text, item.size, item.frame.width, item.center, Look(item.font, item.hollow)) }
    /** Шрифт и пустые ли буквы внутри. */
    data class Look(val font: String = "", val hollow: Boolean = false)
    /** Раскладка куска [n] предмета [id]; предметы не меняются, поэтому считать её второй раз не нужно. */
    fun part(id: UUID, n: Int, make: () -> StaticLayout): StaticLayout = Key(id, n).let { key -> layouts[key] ?: make().also { layouts.put(key, it) } }

    fun build(text: String, size: Float, width: Float, center: Boolean, look: Look = Look()): StaticLayout {
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG or TextPaint.LINEAR_TEXT_FLAG).apply {
            textSize = size * SCALE; typeface = Faces.type(Face.of(look.font))
            if (look.hollow) { style = Paint.Style.STROKE; strokeWidth = size * SCALE * HOLLOW; strokeJoin = Paint.Join.ROUND }
        }
        val rich = parse(text, size * SCALE)
        return StaticLayout.Builder.obtain(rich, 0, rich.length, paint, ceil(width * SCALE).toInt().coerceAtLeast(1))
            .setAlignment(if (center) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.18f).setIncludePad(false).build()
    }

    /** Готовую раскладку — левым верхним углом в точке; холст в единицах листа. */
    fun draw(canvas: Canvas, layout: StaticLayout, x: Float, y: Float, color: Int) {
        val saved = canvas.save()
        canvas.translate(x, y); canvas.scale(1 / SCALE, 1 / SCALE)
        // Одну раскладку рисуют несколько потоков, а кисть у неё общая: по очереди.
        synchronized(layout) { layout.paint.color = color; layout.draw(canvas) }
        canvas.restoreToCount(saved)
    }

    /** Где на листе стоят строки: рамка текста бывает много шире написанного в ней. */
    fun lines(item: TextBox): List<Box> = rows(item).map { it.second }
    /** Строки такими, какими их видно: что написано и где. */
    fun rows(item: TextBox): List<Pair<String, Box>> = layout(item).let { made ->
        val f = item.frame; val c = cos(f.angle); val s = sin(f.angle)
        (0 until made.lineCount).filter { made.getLineWidth(it) > 0 }.map { n ->
            val left = made.getLineLeft(n) / SCALE; val right = made.getLineRight(n) / SCALE; val top = made.getLineTop(n) / SCALE; val bottom = made.getLineBottom(n) / SCALE
            val x = (left + right - f.width) / 2; val y = (top + bottom - f.height) / 2
            made.text.substring(made.getLineStart(n), made.getLineEnd(n)) to Frame(f.cx + x * c - y * s, f.cy + x * s + y * c, right - left, bottom - top, f.angle).box
        }
    }

    /** Высота текста в единицах листа при такой ширине. */
    fun height(text: String, size: Float, width: Float, look: Look = Look()) = build(text, size, width, false, look).height / SCALE
    /** Ширина самой длинной строки без переноса, но не больше [max]. */
    fun width(text: String, size: Float, max: Float, look: Look = Look()): Float {
        val layout = build(text, size, max, false, look)
        return ((0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: 0f) / SCALE + 2f
    }

    /** Немного Markdown: заголовки, жирный, курсив, код и списки. Остальное — как написано. */
    fun parse(text: String, em: Float): CharSequence {
        val out = SpannableStringBuilder()
        text.lines().forEachIndexed { i, raw ->
            if (i > 0) out.append('\n')
            val start = out.length
            val head = Regex("^(#{1,3}) +").find(raw)
            val bullet = Regex("^\\s*[-*•] +").find(raw)
            val number = Regex("^\\s*\\d+[.)] +").find(raw)
            when {
                head != null -> { inline(raw.substring(head.value.length), out); span(out, StyleSpan(Typeface.BOLD), start); span(out, RelativeSizeSpan(1.7f - .22f * head.groupValues[1].length), start) }
                bullet != null -> { out.append("•  "); inline(raw.substring(bullet.value.length), out); span(out, LeadingMarginSpan.Standard(0, (em * 1.1f).toInt()), start) }
                number != null -> { inline(raw, out); span(out, LeadingMarginSpan.Standard(0, (em * 1.5f).toInt()), start) }
                else -> inline(raw, out)
            }
        }
        return out
    }

    private val MARKS = Regex("\\*\\*(.+?)\\*\\*|`(.+?)`|(?<![\\p{L}\\d*])\\*(?! )(.+?)(?<! )\\*(?![\\p{L}\\d*])")
    private fun inline(line: String, out: SpannableStringBuilder) {
        var at = 0
        for (m in MARKS.findAll(line)) {
            out.append(line, at, m.range.first)
            val start = out.length
            val (bold, code, italic) = m.destructured
            out.append(bold.ifEmpty { code.ifEmpty { italic } })
            span(out, if (bold.isNotEmpty()) StyleSpan(Typeface.BOLD) else if (code.isNotEmpty()) TypefaceSpan("monospace") else StyleSpan(Typeface.ITALIC), start)
            at = m.range.last + 1
        }
        out.append(line, at, line.length)
    }
    private fun span(out: SpannableStringBuilder, what: Any, start: Int) { if (out.length > start) out.setSpan(what, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}
