package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.InkShapes
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.box

/** Лист в один момент времени: можно рисовать из любого потока, пока на экране уже правят дальше. */
class PageShot(val info: PageInfo, val content: Content, val picture: Bitmap?, val dark: Boolean)

/**
 * Рисует лист: бумагу, страницу PDF, разлиновку и всё, что на нём, — одинаково для плиток экрана, картинки сайта и PDF.
 * Кисти свои у каждого экземпляра: один экземпляр — один поток. [files] — где лежит файл тетради: картинка или шаблон.
 */
class PagePainter(private val files: (String) -> File? = { null }) {
    private val fill = Paint()
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val neat = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val way = Path()

    /**
     * [ox], [oy] — где на холсте левый верхний угол листа, [scale] — пикселей в единице листа, [area] — видимая часть
     * в единицах листа. [edges] — у листа есть края (не черновик). [skip] — этого не рисовать: оно сейчас в руке.
     */
    fun page(canvas: Canvas, shot: PageShot, scale: Float, ox: Float, oy: Float, area: Box, edges: Boolean, skip: Set<UUID> = emptySet()) {
        val info = shot.info; val picture = shot.picture; val dark = shot.dark && picture == null
        canvas.save()
        canvas.translate(ox, oy); canvas.scale(scale, scale)
        val style = shot.content.style
        fill.color = paper(style, dark)
        if (edges) { canvas.clipRect(0f, 0f, info.width, info.height); canvas.drawRect(0f, 0f, info.width, info.height, fill) }
        else canvas.drawRect(area.left, area.top, area.right, area.bottom, fill)
        if (picture != null) canvas.drawBitmap(picture, null, RectF(0f, 0f, info.width, info.height), photo)
        else rules(canvas, info.paper, style, if (edges) Box(maxOf(0f, area.left), maxOf(0f, area.top), minOf(info.width, area.right), minOf(info.height, area.bottom)) else area, scale, dark, info.height, edges)
        if (style.template.isNotEmpty()) template(canvas, style.template, info, dark, scale)
        for ((layer, items) in shot.content.order) {
            val seen = items.any { it.bounds.touches(area) && it.id !in skip }
            if (!seen) continue
            val veil = if (layer.opacity < 1f) canvas.saveLayerAlpha(area.left, area.top, area.right, area.bottom, (layer.opacity * 255).toInt()) else -1
            for (item in items) if (item.bounds.touches(area) && item.id !in skip) draw(canvas, item, scale, dark)
            if (veil >= 0) canvas.restoreToCount(veil)
        }
        canvas.restore()
    }

    /** Один предмет; холст уже в единицах листа, [scale] — сколько в них пикселей. */
    fun draw(canvas: Canvas, item: InkItem, scale: Float, dark: Boolean) {
        when (item) {
            is InkStroke -> stroke(canvas, item, scale, dark)
            is Area -> { body.color = Brushes.faded(Brushes.visible(item.color, dark), item.opacity); for (coat in InkShapes[item].coats) canvas.drawPath(coat.path, body) }
            is TextBox -> text(canvas, item, dark)
            is Picture -> picture(canvas, item, scale)
            is Foreign -> {}
        }
    }

    /** Цвет бумаги; свой на тёмной теме притушен, чтобы не слепил. */
    private fun paper(style: PageStyle, dark: Boolean): Int = when {
        style.tint == 0 -> if (dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER
        dark -> Color.rgb(Color.red(style.tint) / 8 + 12, Color.green(style.tint) / 8 + 11, Color.blue(style.tint) / 8 + 10)
        else -> style.tint or (0xFF shl 24)
    }

    private fun template(canvas: Canvas, name: String, info: PageInfo, dark: Boolean, scale: Float) {
        val sheet = Copybook.sheet(name)
        if (sheet >= 0) { Copybook.draw(canvas, sheet, dark); return }
        val image = files(name)?.let { Pictures.get(it, (info.width * scale).toInt()) } ?: return
        // Шаблон — белый лист с линиями: умножение оставляет цвет бумаги, на тёмной — линии светлеют.
        photo.blendMode = if (dark) BlendMode.SCREEN else BlendMode.MULTIPLY
        photo.colorFilter = if (dark) INVERTED else null
        canvas.drawBitmap(image, null, RectF(0f, 0f, info.width, info.height), photo)
        photo.blendMode = null; photo.colorFilter = null
    }

    private fun text(canvas: Canvas, item: TextBox, dark: Boolean) = framed(canvas, item.frame) {
        val layout = RichText.layout(item)
        canvas.scale(1 / RichText.SCALE, 1 / RichText.SCALE)
        // Одну раскладку рисуют несколько потоков, а кисть у неё общая: по очереди.
        synchronized(layout) { layout.paint.color = Brushes.visible(item.color, dark); layout.draw(canvas) }
    }

    private fun picture(canvas: Canvas, item: Picture, scale: Float) = framed(canvas, item.frame) {
        val to = RectF(0f, 0f, item.frame.width, item.frame.height)
        val image = files(item.file)?.let { Pictures.get(it, (item.frame.width / item.crop.width.coerceAtLeast(.01f) * scale).toInt()) }
        if (image == null) { fill.color = 0x22968D82; canvas.drawRect(to, fill); return@framed }
        val from = Rect((item.crop.left * image.width).toInt(), (item.crop.top * image.height).toInt(), (item.crop.right * image.width).toInt(), (item.crop.bottom * image.height).toInt())
        canvas.drawBitmap(image, from, to, photo)
    }

    /** Нарисовать в рамке: начало — её левый верхний угол, оси повёрнуты вместе с ней. */
    private inline fun framed(canvas: Canvas, frame: Frame, draw: () -> Unit) {
        val saved = canvas.save()
        canvas.translate(frame.cx, frame.cy); canvas.rotate(Math.toDegrees(frame.angle.toDouble()).toFloat()); canvas.translate(-frame.width / 2, -frame.height / 2)
        draw()
        canvas.restoreToCount(saved)
    }

    private fun stroke(canvas: Canvas, s: InkStroke, scale: Float, dark: Boolean) {
        val color = Brushes.ink(s.pen, s.color, dark, s.opacity)
        when {
            // Ровная фигура: углы должны остаться углами, а перо их скруглило бы.
            s.shape -> { neat.color = color; neat.strokeWidth = s.size; canvas.drawPath(outline(s, 0f), neat) }
            // На мелком масштабе разницы в толщине не видно, а линия рисуется в десятки раз быстрее контура.
            s.size * scale < THIN -> {
                neat.color = color; neat.strokeWidth = maxOf(s.size, .9f / scale)
                canvas.drawPath(outline(s, .7f / scale), neat)
            }
            else -> for (coat in InkShapes[s].coats) { body.color = Brushes.faded(color, coat.opacity); canvas.drawPath(coat.path, body) }
        }
    }

    /** Линия штриха; точки чаще [step] пропускаются. */
    private fun outline(s: InkStroke, step: Float): Path = way.apply {
        rewind()
        if (s.count == 0) return@apply
        var x = s.x(0); var y = s.y(0)
        moveTo(x, y)
        if (s.count == 1) lineTo(x + .01f, y)
        for (i in 1 until s.count) if (i == s.count - 1 || step == 0f || hypot(s.x(i) - x, s.y(i) - y) >= step) { x = s.x(i); y = s.y(i); lineTo(x, y) }
    }

    private fun rules(canvas: Canvas, paper: Paper, style: PageStyle, area: Box, scale: Float, dark: Boolean, height: Float, edges: Boolean) {
        if (area.width <= 0 || area.height <= 0) return
        if (style.margin > 0 && edges) { rule.color = if (dark) 0x66F08B85 else 0x66C33F38; rule.strokeWidth = maxOf(1.4f, 1f / scale); canvas.drawLine(style.margin, area.top, style.margin, area.bottom, rule) }
        if (paper == Paper.Blank) return
        rule.color = if (dark) 0x24F3EDE3 else 0x2A3A6EA5
        rule.strokeWidth = maxOf(1f, 1f / scale)
        // Клетка 5 мм, строка 8 мм. На мелком масштабе черновика линии реже, иначе сплошная серость.
        var step = if (style.step > 0) style.step else if (paper == Paper.Lines) 38.1f else 23.8f
        while (step * scale < 7f) step *= if (paper == Paper.Lines) 2f else 5f
        val rows = floor(area.top / step).toInt()..ceil(area.bottom / step).toInt()
        val columns = floor(area.left / step).toInt()..ceil(area.right / step).toInt()
        when (paper) {
            Paper.Dots -> {
                rule.color = if (dark) 0x4DF3EDE3 else 0x553A6EA5
                val r = maxOf(1.3f, .8f / scale)
                for (row in rows) for (c in columns) canvas.drawCircle(c * step, row * step, r, rule)
            }
            else -> {
                for (r in rows) if (!edges || (r > (if (paper == Paper.Lines) 2 else 0) && r * step < height)) canvas.drawLine(area.left, r * step, area.right, r * step, rule)
                if (paper == Paper.Grid) for (c in columns) canvas.drawLine(c * step, area.top, c * step, area.bottom, rule)
            }
        }
    }

    /** Картинка листа шириной [pixels]; у черновика — всё нарисованное с полями. Всегда на светлой бумаге. */
    fun picture(info: PageInfo, content: Content, background: Bitmap?, canvasKind: Boolean, pixels: Int, only: Box? = null): Bitmap {
        val area = only ?: if (canvasKind) (content.items.box() ?: Box(0f, 0f, 600f, 400f)).grown(40f) else Box(0f, 0f, info.width, info.height)
        val scale = minOf(pixels / area.width, 3f, MAX_SIDE / area.height, MAX_SIDE / area.width)
        val bitmap = Bitmap.createBitmap((area.width * scale).toInt().coerceAtLeast(1), (area.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        page(Canvas(bitmap), PageShot(info, content, background, dark = false), scale, -area.left * scale, -area.top * scale, area, edges = !canvasKind)
        return bitmap
    }

    /** Одни предметы на прозрачном: так они летят за пером. */
    fun cutout(items: List<InkItem>, area: Box, scale: Float, dark: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(ceil(area.width * scale).toInt().coerceAtLeast(1), ceil(area.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale); canvas.translate(-area.left, -area.top)
        for (item in items) draw(canvas, item, scale, dark)
        return bitmap
    }

    class Walls(val width: Int, val height: Int, val mask: BooleanArray)

    /** Где на листе линии: стены для заливки. Маркер и сама заливка — не стены. */
    fun walls(content: Content, area: Box, scale: Float): Walls {
        val picture = cutout(content.order.flatMap { it.second }.filter { it.bounds.touches(area) && it is InkStroke && it.pen != PenKind.Highlighter }, area, scale, dark = false)
        val width = picture.width; val height = picture.height
        val pixels = IntArray(width * height)
        picture.getPixels(pixels, 0, width, 0, 0, width, height); picture.recycle()
        return Walls(width, height, BooleanArray(pixels.size) { pixels[it] ushr 24 > 90 })
    }

    companion object {
        const val MAX_SIDE = 4096f
        /** Штрих тоньше этого, px, рисуется простой линией. */
        private const val THIN = 1.7f
        private val INVERTED = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
    }
}
