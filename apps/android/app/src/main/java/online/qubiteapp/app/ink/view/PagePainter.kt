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
import android.text.StaticLayout
import java.io.File
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.InkShape
import online.qubiteapp.app.ink.engine.InkShapes
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.box

/**
 * Лист в один момент времени: можно рисовать из любого потока, пока на экране уже правят дальше. [picture] — страница PDF
 * картинкой, [pdf] — сам PDF: из него берётся резкий кусок, когда картинки мало.
 */
class PageShot(val info: PageInfo, val content: Content, val picture: Bitmap?, val dark: Boolean, val pdf: PdfPages? = null)

/**
 * Рисует лист: бумагу, страницу PDF, разлиновку и всё, что на нём, — одинаково для плиток экрана, картинки сайта и PDF.
 * Кисти свои у каждого экземпляра: один экземпляр — один поток. [files] — где лежит файл тетради: картинка или шаблон.
 */
class PagePainter(private val files: (String) -> File? = { null }) {
    /** Рисуем в файл PDF: плавной плотности он не умеет, поэтому карандашная линия там вся одной, средней. */
    var vector = false
    private val fill = Paint()
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val neat = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val way = Path()
    // Цвета точек ленты берутся как есть: белая кисть их не меняет, а новое ложится вместо прежнего, а не поверх.
    private val band = Paint().apply { color = Color.WHITE; blendMode = BlendMode.SRC }
    private val wipe = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = BlendMode.CLEAR }
    private val rect = RectF()
    /** Все линии непрозрачны: ищем стены для заливки. */
    private var solid = false
    private val mates = MatePainter()

    /**
     * [ox], [oy] — где на холсте левый верхний угол листа, [scale] — пикселей в единице листа, [area] — видимая часть
     * в единицах листа. [edges] — у листа есть края (не черновик). [skip] — этого не рисовать: оно сейчас в руке. [ghost] — рисовать бледно.
     */
    fun page(canvas: Canvas, shot: PageShot, scale: Float, ox: Float, oy: Float, area: Box, edges: Boolean, skip: Set<UUID> = emptySet(), ghost: Set<UUID> = emptySet()) {
        val info = shot.info; val picture = shot.picture; val dark = shot.dark && picture == null
        canvas.save()
        canvas.translate(ox, oy); canvas.scale(scale, scale)
        val style = shot.content.style
        fill.color = paper(style, dark)
        if (edges) { canvas.clipRect(0f, 0f, info.width, info.height); canvas.drawRect(0f, 0f, info.width, info.height, fill) }
        else canvas.drawRect(area.left, area.top, area.right, area.bottom, fill)
        if (picture != null) print(canvas, shot, picture, scale, area)
        else if (!style.template.startsWith(PHOTO)) rules(canvas, info.paper, style, if (edges) Box(maxOf(0f, area.left), maxOf(0f, area.top), minOf(info.width, area.right), minOf(info.height, area.bottom)) else area, scale, dark, info.height, edges)
        if (style.template.isNotEmpty()) {
            val lum = if (style.tint == 0) 255 else (Color.red(style.tint) * 299 + Color.green(style.tint) * 587 + Color.blue(style.tint) * 114) / 1000
            template(canvas, style.template, info, dark || (style.tint != 0 && lum < 75), scale)
        }
        for ((layer, items) in shot.content.order) {
            val seen = items.any { it.bounds.touches(area) && it.id !in skip }
            if (!seen) continue
            val veil = if (layer.opacity < 1f) canvas.saveLayerAlpha(area.left, area.top, area.right, area.bottom, (layer.opacity * 255).toInt()) else -1
            if (ghost.isNotEmpty()) {
                val pale = canvas.saveLayerAlpha(area.left, area.top, area.right, area.bottom, 42)
                for (item in items) if (item.id in ghost && item.bounds.touches(area) && item.id !in skip) draw(canvas, item, scale, dark)
                canvas.restoreToCount(pale)
            }
            for (item in items) if (item.bounds.touches(area) && item.id !in skip && item.id !in ghost) draw(canvas, item, scale, dark)
            if (veil >= 0) canvas.restoreToCount(veil)
        }
        canvas.restore()
    }

    /** Страница PDF: издалека — готовой картинкой, вблизи — заново и только видимый кусок. */
    private fun print(canvas: Canvas, shot: PageShot, picture: Bitmap, scale: Float, area: Box) {
        val info = shot.info; val seen = Box(maxOf(0f, area.left), maxOf(0f, area.top), minOf(info.width, area.right), minOf(info.height, area.bottom))
        val sharp = if (info.width * scale > picture.width * 1.15f) info.pdfPage?.let { shot.pdf?.region(it, seen, info.width, scale) } else null
        if (sharp == null) { canvas.drawBitmap(picture, null, RectF(0f, 0f, info.width, info.height), photo); return }
        canvas.drawBitmap(sharp, null, RectF(seen.left, seen.top, seen.left + sharp.width / scale, seen.top + sharp.height / scale), photo)
        sharp.recycle()
    }

    /** Один предмет; холст уже в единицах листа, [scale] — сколько в них пикселей. */
    fun draw(canvas: Canvas, item: InkItem, scale: Float, dark: Boolean) {
        when (item) {
            is InkStroke -> stroke(canvas, item, scale, dark)
            is Area -> { body.color = Brushes.faded(Brushes.visible(item.color, dark), item.opacity); for (coat in InkShapes[item].coats) canvas.drawPath(coat.path, body) }
            is TextBox -> framed(canvas, item.frame) { text(canvas, RichText.layout(item), 0f, 0f, Brushes.visible(item.color, dark)) }
            is Picture -> picture(canvas, item, scale)
            is Table -> table(canvas, item, scale, dark)
            is Card -> if (item.mate == null) card(canvas, item, scale, dark)
                else framed(canvas, item.frame) { mates.draw(canvas, item, item.mate, scale, dark) { pixels -> files(InkStore.COVER + item.mate.id)?.let { Pictures.get(it, pixels, it.lastModified()) } } }
            is Tape -> tape(canvas, item)
            is Graph -> framed(canvas, item.frame) { GraphPainter.draw(canvas, item, scale, dark) }
            is Scheme -> framed(canvas, item.frame) { Schemes.draw(canvas, item, scale, dark) }
            is Foreign -> {}
        }
    }

    /** Цвет бумаги: тёмные оттенки остаются тёмными в любой теме, светлые на тёмной притушены. */
    private fun paper(style: PageStyle, dark: Boolean): Int {
        if (style.tint == 0) return if (dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER
        val lum = (Color.red(style.tint) * 299 + Color.green(style.tint) * 587 + Color.blue(style.tint) * 114) / 1000
        return when {
            lum < 75 -> style.tint or (0xFF shl 24)
            dark -> Color.rgb(Color.red(style.tint) / 8 + 12, Color.green(style.tint) / 8 + 11, Color.blue(style.tint) / 8 + 10)
            else -> style.tint or (0xFF shl 24)
        }
    }

    private fun template(canvas: Canvas, name: String, info: PageInfo, dark: Boolean, scale: Float) {
        if (name.startsWith(PHOTO)) {
            val image = files(name.removePrefix(PHOTO))?.let { Pictures.get(it, (info.width * scale).toInt()) } ?: return
            photo.blendMode = null; photo.colorFilter = null
            canvas.drawBitmap(image, null, RectF(0f, 0f, info.width, info.height), photo)
            return
        }
        if (name.startsWith("preset:")) { preset(canvas, name.removePrefix("preset:"), info, dark, scale); return }
        val sheet = Copybook.sheet(name)
        if (sheet >= 0) { Copybook.draw(canvas, sheet, dark); return }
        val image = files(name)?.let { Pictures.get(it, (info.width * scale).toInt()) } ?: return
        // Шаблон — белый лист с линиями: умножение оставляет цвет бумаги, на тёмной — линии светлеют.
        photo.blendMode = if (dark) BlendMode.SCREEN else BlendMode.MULTIPLY
        photo.colorFilter = if (dark) INVERTED else null
        canvas.drawBitmap(image, null, RectF(0f, 0f, info.width, info.height), photo)
        photo.blendMode = null; photo.colorFilter = null
    }

    /** Процедурные шаблоны листа: Корнелл, планер дня, встречи, нотный стан. */
    private fun preset(canvas: Canvas, kind: String, info: PageInfo, dark: Boolean, scale: Float) {
        val w = info.width; val h = info.height
        val main = if (dark) 0x44F3EDE3 else 0x443A6EA5
        val soft = if (dark) 0x26F3EDE3 else 0x263A6EA5
        rule.strokeWidth = maxOf(1.6f, 1.1f / scale)
        when (kind) {
            "cornell" -> {
                val top = h * .11f; val cue = w * .28f; val sum = h * .82f
                rule.color = main
                canvas.drawLine(0f, top, w, top, rule)
                canvas.drawLine(cue, top, cue, sum, rule)
                canvas.drawLine(0f, sum, w, sum, rule)
                rule.color = soft; rule.strokeWidth = maxOf(1f, .9f / scale)
                var y = top + 38f; while (y < sum - 16f) { canvas.drawLine(cue + 12f, y, w - 24f, y, rule); y += 38f }
            }
            "planner" -> {
                val col = w * .52f; val top = h * .09f
                rule.color = main
                canvas.drawLine(0f, top, w, top, rule)
                canvas.drawLine(col, top, col, h, rule)
                rule.color = soft; rule.strokeWidth = maxOf(1f, .9f / scale)
                var y = top + 56f; while (y < h - 32f) {
                    canvas.drawLine(28f, y, col - 24f, y, rule)
                    canvas.drawLine(col + 24f, y, w - 28f, y, rule)
                    canvas.drawRect(col + 24f, y - 22f, col + 42f, y - 4f, rule.apply { style = Paint.Style.STROKE })
                    rule.style = Paint.Style.FILL
                    y += 56f
                }
            }
            "meeting" -> {
                val top = h * .10f; val actions = h * .72f
                rule.color = main
                canvas.drawLine(0f, top, w, top, rule)
                canvas.drawLine(0f, actions, w, actions, rule)
                rule.color = soft; rule.strokeWidth = maxOf(1f, .9f / scale)
                var y = top + 40f; while (y < actions - 16f) { canvas.drawLine(28f, y, w - 28f, y, rule); y += 40f }
                var ay = actions + 46f; while (ay < h - 28f) {
                    canvas.drawLine(64f, ay, w - 28f, ay, rule)
                    rule.style = Paint.Style.STROKE
                    canvas.drawRect(28f, ay - 20f, 48f, ay, rule)
                    rule.style = Paint.Style.FILL
                    ay += 46f
                }
            }
            "staff" -> {
                rule.color = main; rule.strokeWidth = maxOf(1.1f, .8f / scale)
                var block = 90f
                while (block + 64f < h - 50f) {
                    for (line in 0 until 5) { val y = block + line * 14f; canvas.drawLine(48f, y, w - 48f, y, rule) }
                    block += 130f
                }
            }
        }
    }

    /** Текст левым верхним углом в точке. */
    private fun text(canvas: Canvas, layout: StaticLayout, x: Float, y: Float, color: Int) = RichText.draw(canvas, layout, x, y, color)

    private fun picture(canvas: Canvas, item: Picture, scale: Float) = framed(canvas, item.frame) { image(canvas, item.file, item.crop, RectF(0f, 0f, item.frame.width, item.frame.height), scale) }

    /** Часть [crop] картинки из файла тетради на место [to]; null — середина, сколько поместится. Файл ещё не приехал — серое место. */
    private fun image(canvas: Canvas, file: String, crop: Box?, to: RectF, scale: Float) {
        val image = files(file)?.let { Pictures.get(it, (to.width() / (crop?.width ?: 1f).coerceAtLeast(.01f) * scale).toInt()) }
        if (image == null) { fill.color = 0x22968D82; canvas.drawRect(to, fill); return }
        val part = crop ?: run {
            val k = maxOf(to.width() / image.width, to.height() / image.height); val w = to.width() / k / image.width; val h = to.height() / k / image.height
            Box((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
        }
        val from = Rect((part.left * image.width).toInt(), (part.top * image.height).toInt(), (part.right * image.width).toInt(), (part.bottom * image.height).toInt())
        canvas.drawBitmap(image, from, to, photo)
    }

    private fun table(canvas: Canvas, item: Table, scale: Float, dark: Boolean) = framed(canvas, item.frame) {
        val w = item.frame.width; val h = item.frame.height; val ink = Brushes.visible(item.color, dark)
        if (item.head) { fill.color = Brushes.faded(ink, .08f); canvas.drawRect(0f, 0f, w, h * item.heights[0], fill) }
        rule.color = Brushes.faded(ink, .75f); rule.strokeWidth = maxOf(1.6f, 1f / scale)
        var y = 0f
        canvas.drawLine(0f, 0f, w, 0f, rule)
        item.cells.forEachIndexed { r, row ->
            var x = 0f
            row.forEachIndexed { c, cell ->
                val wide = item.widths[c] * w
                if (cell.isNotBlank()) text(canvas, RichText.part(item.id, r * item.columns + c) { RichText.build(if (item.head && r == 0) "**$cell**" else cell, item.size, wide - 2 * Tables.PAD, false) }, x + Tables.PAD, y + Tables.PAD, ink)
                x += wide
            }
            y += item.heights[r] * h
            canvas.drawLine(0f, y, w, y, rule)
        }
        var x = 0f
        canvas.drawLine(0f, 0f, 0f, h, rule)
        for (part in item.widths) { x += part * w; canvas.drawLine(x, 0f, x, h, rule) }
    }

    /** Карточка ссылки: картинка слева, рядом название и сайт; у видео — знак воспроизведения. */
    private fun card(canvas: Canvas, item: Card, scale: Float, dark: Boolean) = framed(canvas, item.frame) {
        val w = item.frame.width; val h = item.frame.height; val r = h * .09f; val all = RectF(0f, 0f, w, h)
        val ink = Brushes.visible(0, dark)
        body.color = if (dark) 0xFF24211D.toInt() else 0xFFF6F0E5.toInt(); canvas.drawRoundRect(all, r, r, body)
        val side = if (item.picture.isEmpty() && !item.film) 0f else h * 1.5f
        if (side > 0) {
            val saved = canvas.save()
            canvas.clipPath(Path().apply { addRoundRect(all, r, r, Path.Direction.CW) }); canvas.clipRect(0f, 0f, side, h)
            if (item.picture.isEmpty()) { fill.color = 0x33968D82; canvas.drawRect(0f, 0f, side, h, fill) } else image(canvas, item.picture, null, RectF(0f, 0f, side, h), scale)
            canvas.restoreToCount(saved)
            if (item.film) {
                body.color = 0xB3100F0D.toInt(); canvas.drawCircle(side / 2, h / 2, h * .2f, body)
                body.color = 0xFFFFFFFF.toInt(); val t = h * .09f
                canvas.drawPath(Path().apply { moveTo(side / 2 - t * .75f, h / 2 - t); lineTo(side / 2 + t * 1.05f, h / 2); lineTo(side / 2 - t * .75f, h / 2 + t); close() }, body)
            }
        }
        val pad = h * .12f; val size = h * .155f; val room = w - side - 2 * pad
        val saved = canvas.save(); canvas.clipRect(0f, pad * .6f, w, h - pad * .5f)
        val title = RichText.part(item.id, 0) { RichText.build("**${item.title.ifBlank { item.url }.replace("*", "")}**", size, room, false) }
        val lines = minOf(title.lineCount, 3); val high = title.getLineBottom(lines - 1) / RichText.SCALE
        val clip = canvas.save(); canvas.clipRect(0f, 0f, w, pad + high); text(canvas, title, side + pad, pad, ink); canvas.restoreToCount(clip)
        if (item.note.isNotBlank()) text(canvas, RichText.part(item.id, 1) { RichText.build(item.note, size * .82f, room, false) }, side + pad, pad + high + size * .3f, Brushes.faded(ink, .62f))
        canvas.restoreToCount(saved)
        neat.color = Brushes.faded(ink, .28f); neat.strokeWidth = maxOf(1.4f, 1f / scale); canvas.drawRoundRect(all, r, r, neat)
    }

    /** Лента: плотная, с косыми полосками; открытая — едва видна, под ней читается ответ. */
    private fun tape(canvas: Canvas, item: Tape) = framed(canvas, item.frame) {
        val w = item.frame.width; val h = item.frame.height; val share = if (item.open) .16f else 1f
        val all = RectF(0f, 0f, w, h); val color = if (item.color == InkStroke.INK_COLOR) 0xFF968D82.toInt() else item.color
        body.color = Brushes.faded(color, share); canvas.drawRoundRect(all, h * .1f, h * .1f, body)
        val saved = canvas.save(); canvas.clipRect(all)
        neat.color = Brushes.faded(0x40FFFFFF, share); neat.strokeWidth = h * .14f; neat.strokeCap = Paint.Cap.BUTT
        var x = -h; while (x < w) { canvas.drawLine(x, h, x + h, 0f, neat); x += h * .5f }
        neat.strokeCap = Paint.Cap.ROUND
        canvas.restoreToCount(saved)
    }

    /** Нарисовать в рамке: начало — её левый верхний угол, оси повёрнуты вместе с ней. */
    private inline fun framed(canvas: Canvas, frame: Frame, draw: () -> Unit) {
        val saved = canvas.save()
        canvas.translate(frame.cx, frame.cy); canvas.rotate(Math.toDegrees(frame.angle.toDouble()).toFloat()); canvas.translate(-frame.width / 2, -frame.height / 2)
        draw()
        canvas.restoreToCount(saved)
    }

    private fun stroke(canvas: Canvas, s: InkStroke, scale: Float, dark: Boolean) {
        val color = if (solid) Brushes.visible(s.color, dark) else Brushes.ink(s.pen, s.color, dark, s.opacity)
        when {
            // Ровная фигура: углы должны остаться углами, а перо их скруглило бы.
            s.shape -> { neat.color = color; neat.strokeWidth = if (solid) maxOf(s.size, 1.3f / scale) else s.size; canvas.drawPath(outline(s, 0f), neat) }
            // На мелком масштабе разницы в толщине не видно, а линия рисуется в десятки раз быстрее контура.
            s.size * scale < THIN -> {
                neat.color = if (s.pen == PenKind.Pencil && !solid) Brushes.faded(color, Brushes.pale(s)) else color; neat.strokeWidth = maxOf(s.size, (if (solid) 1.3f else .9f) / scale)
                canvas.drawPath(outline(s, .7f / scale), neat)
            }
            else -> for (coat in InkShapes[s].coats) {
                val shade = coat.shade
                if (shade != null && !vector && !solid) shaded(canvas, coat, shade, color) else { body.color = if (solid) color else Brushes.faded(color, coat.opacity); canvas.drawPath(coat.path, body) }
            }
        }
    }

    /** Линия, плотность которой по ходу меняется: сначала лента с переливом, потом всё вне контура стирается. */
    private fun shaded(canvas: Canvas, coat: InkShape.Coat, shade: InkShape.Shade, color: Int) {
        coat.path.computeBounds(rect, true); rect.inset(-1f, -1f)
        val saved = canvas.saveLayer(rect, null)
        // На крутом повороте между кусками ленты снаружи бывает щель: под ней — средняя плотность.
        canvas.drawColor(Brushes.faded(color, coat.opacity), BlendMode.SRC)
        val tints = IntArray(shade.band.size / 2) { Brushes.faded(color, shade.opacity[it / 2]) }
        canvas.drawVertices(Canvas.VertexMode.TRIANGLE_STRIP, shade.band.size, shade.band, 0, null, 0, tints, 0, null, 0, 0, band)
        canvas.drawPath(shade.outside, wipe)
        canvas.restoreToCount(saved)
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
        // На мелком масштабе черновика линии реже, иначе сплошная серость.
        var step = step(paper, style)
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

    /** Картинка листа шириной [pixels]; у черновика — всё нарисованное с полями. [dark] — тёмная бумага (для пипетки). */
    fun picture(info: PageInfo, content: Content, background: Bitmap?, canvasKind: Boolean, pixels: Int, only: Box? = null, dark: Boolean = false): Bitmap {
        val area = only ?: if (canvasKind) (content.items.box() ?: Box(0f, 0f, 600f, 400f)).grown(40f) else Box(0f, 0f, info.width, info.height)
        val scale = minOf(pixels / area.width, 3f, MAX_SIDE / area.height, MAX_SIDE / area.width)
        val bitmap = Bitmap.createBitmap((area.width * scale).toInt().coerceAtLeast(1), (area.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        page(Canvas(bitmap), PageShot(info, content, background, dark = dark), scale, -area.left * scale, -area.top * scale, area, edges = !canvasKind)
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

    /** Где на листе линии: стены для заливки. Маркер и сама заливка — не стены, а линии таблицы — стены: клетки красят. */
    fun walls(content: Content, area: Box, scale: Float): Walls {
        solid = true // Бледная линия — тоже стена.
        val picture = try { cutout(content.stack.filter { it.bounds.touches(area) && (it is InkStroke && it.pen != PenKind.Highlighter || it is Table) }, area, scale, dark = false) } finally { solid = false }
        val width = picture.width; val height = picture.height
        val pixels = IntArray(width * height)
        picture.getPixels(pixels, 0, width, 0, 0, width, height); picture.recycle()
        return Walls(width, height, BooleanArray(pixels.size) { pixels[it] ushr 24 > 90 })
    }

    companion object {
        const val PHOTO = "photo:"
        const val MAX_SIDE = 4096f
        /** Шаг разлиновки в единицах листа: клетка 5 мм, строка 8 мм, если не выбрали другой. */
        fun step(paper: Paper, style: PageStyle) = if (style.step > 0) style.step else if (paper == Paper.Lines) 38.1f else 23.8f
        /** Штрих тоньше этого, px, рисуется простой линией. */
        private const val THIN = 1.7f
        private val INVERTED = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
    }
}
