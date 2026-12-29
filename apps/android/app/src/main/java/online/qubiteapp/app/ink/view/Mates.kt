package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import androidx.compose.ui.graphics.toArgb
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ui.DarkColors
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.LightColors

/**
 * Карточка Qubite на листе: документ, дело с кольцом «готово», проект с полоской, событие, другой рисунок с обложкой. Разложена на
 * ширину [WIDTH]; растянули карточку — вместе с ней выросли буквы.
 */
object Mates {
    const val WIDTH = 400f
    /** Шрифт Qubite; ставит приложение при запуске. */
    @Volatile var face: Typeface = Typeface.MONOSPACE

    internal const val PAD = 16f
    /** Место слева: кольцо или значок. */
    internal const val SIDE = 58f
    /** Обложка рисунка. */
    internal const val COVER = 104f
    internal const val GAP = 8f
    internal const val BAR = 6f
    private const val LOW = 62f
    private const val TALL = 132f

    /** Разложенные надписи и высота карточки. */
    internal class Look(val title: StaticLayout, val line: StaticLayout, val left: Float, val height: Float) {
        val titleHeight get() = title.height / RichText.SCALE
        val lineHeight get() = line.height / RichText.SCALE
        /** Середина первой строки: на ней стоит кольцо или значок. */
        val middle get() = PAD + title.getLineBottom(0) / RichText.SCALE / 2
    }
    private data class Key(val title: String, val line: String, val kind: Mate.Kind, val struck: Boolean, val bar: Boolean)
    private val looks = LruCache<Key, Look>(300)

    internal fun look(title: String, note: String, mate: Mate): Look {
        val key = Key(title.ifBlank { "Без названия" }, mate.line(note), mate.kind, mate.done && mate.kind == Mate.Kind.Task, mate.kind == Mate.Kind.Project && mate.count > 0)
        return looks[key] ?: run {
            val left = if (key.kind == Mate.Kind.Ink) COVER + PAD else SIDE; val room = WIDTH - left - PAD
            val head = lay(key.title, 18f, room, 600, 3, key.struck); val line = lay(key.line, 14f, room, 400, if (key.kind == Mate.Kind.Doc) 4 else 2, false)
            val text = (head.height + line.height) / RichText.SCALE + 4f + if (key.bar) GAP + BAR else 0f
            Look(head, line, left, maxOf(text + 2 * PAD, if (key.kind == Mate.Kind.Ink) TALL else LOW)).also { looks.put(key, it) }
        }
    }

    private fun lay(text: String, size: Float, width: Float, weight: Int, most: Int, struck: Boolean): StaticLayout {
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG or TextPaint.LINEAR_TEXT_FLAG).apply {
            textSize = size * RichText.SCALE; typeface = face; setFontVariationSettings("'wght' $weight"); isStrikeThruText = struck
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, (width * RichText.SCALE).toInt()).setMaxLines(most).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.12f).setIncludePad(false).build()
    }

    /** Новая карточка: левый верхний угол и ширина в единицах листа. */
    fun card(title: String, note: String, mate: Mate, x: Float = 0f, y: Float = 0f, width: Float = WIDTH, place: Place = Place()): Card {
        val height = look(title, note, mate).height * width / WIDTH
        return Card(SITE + mate.path, title, note, "", false, Frame(x + width / 2, y + height / 2, width, height), place, mate = mate)
    }

    /** Та же карточка с новостями; null — всё и так верно. Левый верхний угол и ширина прежние, высота — по тексту. */
    fun fresh(old: Card, title: String, note: String, mate: Mate): Card? =
        if (old.title == title && old.note == note && old.mate == mate.copy(at = old.mate?.at ?: 0)) null else old.known(title, note, mate.copy(at = System.currentTimeMillis()), old.frame.resized(old.frame.width, look(title, note, mate).height * old.frame.width / WIDTH))

    /** Точка листа — в кольце дела: по нему отмечают «готово». */
    fun ring(card: Card, x: Float, y: Float): Boolean {
        if (card.mate?.kind != Mate.Kind.Task || card.mate.gone) return false
        val (u, v) = card.frame.inside(x, y); val k = WIDTH / card.frame.width
        return u * WIDTH in 0f..SIDE && v * card.frame.height * k in 0f..SIDE
    }
}

/** Рисует карточки; кисти свои, поэтому один экземпляр — один поток. */
internal class MatePainter {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /** Начало холста — левый верхний угол карточки. [cover] — обложка рисунка шириной не меньше стольких точек. */
    fun draw(canvas: Canvas, item: Card, mate: Mate, scale: Float, dark: Boolean, cover: (Int) -> Bitmap?) {
        val c = if (dark) DarkColors else LightColors; val k = item.frame.width / Mates.WIDTH; val look = Mates.look(item.title, item.note, mate)
        val whole = RectF(0f, 0f, Mates.WIDTH, item.frame.height / k)
        canvas.save(); canvas.scale(k, k)
        if (mate.gone) canvas.saveLayerAlpha(whole, 120)
        fill.color = c.panel.toArgb(); canvas.drawRoundRect(whole, ROUND, ROUND, fill)
        when (mate.kind) {
            Mate.Kind.Task -> ring(canvas, look.middle, mate.done, c.mute.toArgb(), c.green.toArgb())
            Mate.Kind.Ink -> cover(canvas, whole, cover((Mates.COVER * k * scale).toInt()))
            else -> icon(canvas, if (mate.kind == Mate.Kind.Doc) DotIcons.Docs else if (mate.kind == Mate.Kind.Event) DotIcons.Calendar else DotIcons.Planner, RING, look.middle, 24f, c.mute.toArgb())
        }
        val y = Mates.PAD; val quiet = mate.done || mate.gone
        RichText.draw(canvas, look.title, look.left, y, (if (quiet) c.mute else c.ink).toArgb())
        RichText.draw(canvas, look.line, look.left, y + look.titleHeight + 4f, (if (mate.late()) c.redInk else c.mute).toArgb())
        if (mate.kind == Mate.Kind.Project && mate.count > 0) {
            val top = y + look.titleHeight + 4f + look.lineHeight + Mates.GAP; val right = Mates.WIDTH - Mates.PAD
            fill.color = c.panel2.toArgb(); canvas.drawRoundRect(look.left, top, right, top + Mates.BAR, Mates.BAR / 2, Mates.BAR / 2, fill)
            if (mate.ready > 0) { fill.color = c.green.toArgb(); canvas.drawRoundRect(look.left, top, look.left + (right - look.left) * mate.ready / mate.count, top + Mates.BAR, Mates.BAR / 2, Mates.BAR / 2, fill) }
        }
        edge.color = c.line2.toArgb(); edge.strokeWidth = maxOf(1.2f, 1f / scale / k); canvas.drawRoundRect(whole, ROUND, ROUND, edge)
        if (mate.gone) canvas.restore()
        canvas.restore()
    }

    /** Как `RingCheck` на сайте: двенадцать точек кольцом, у сделанного — одна зелёная. */
    private fun ring(canvas: Canvas, y: Float, done: Boolean, mute: Int, green: Int) {
        if (done) { fill.color = green; canvas.drawCircle(RING, y, 7.6f, fill); return }
        fill.color = mute
        for (i in 0 until 12) { val a = i * PI.toFloat() / 6; canvas.drawCircle(RING + 11f * cos(a), y + 11f * sin(a), 2.1f, fill) }
    }

    private fun icon(canvas: Canvas, dots: FloatArray, x: Float, y: Float, size: Float, color: Int) {
        val k = size / 20; fill.color = color
        for (i in dots.indices step 3) canvas.drawCircle(x - size / 2 + dots[i] * k, y - size / 2 + dots[i + 1] * k, dots[i + 2] * k, fill)
    }

    /** Обложка слева во всю высоту; рисунка на этом планшете нет — значок. */
    private fun cover(canvas: Canvas, whole: RectF, picture: Bitmap?) {
        val place = RectF(0f, 0f, Mates.COVER, whole.height())
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(whole, ROUND, ROUND, Path.Direction.CW) }); canvas.clipRect(place)
        fill.color = PAPER; canvas.drawRect(place, fill)
        if (picture == null) icon(canvas, DotIcons.Ink, place.centerX(), place.centerY(), 32f, 0xFF968D82.toInt())
        else {
            // Лист виден сверху и во всю ширину места, как на полке.
            val k = maxOf(place.width() / picture.width, place.height() / picture.height); val w = picture.width * k
            canvas.drawBitmap(picture, null, RectF((place.width() - w) / 2, 0f, (place.width() + w) / 2, picture.height * k), photo)
        }
        canvas.restore()
    }

    private companion object {
        const val ROUND = 14f
        /** Середина кольца и значка от левого края. */
        const val RING = 31f
        const val PAPER = 0xFFFFFCF6.toInt()
    }
}
