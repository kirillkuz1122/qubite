package online.qubiteapp.app.ink.stage

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Стилус, которым рисует Нейт. Остриё всегда там, где идёт линия; между линиями он приподнимается — и тень отходит дальше. Рисуется
 * готовой картинкой: на кадр уходит две картинки, сколько бы ни было на листе.
 */
class Stylus(private val density: Float) {
    /** Остриё на экране, px. */
    var x = 0f; private set
    var y = 0f; private set
    /** 0 — касается листа, 1 — в воздухе. */
    private var lift = 1f
    /** 0 — его нет, 1 — виден. */
    private var seen = 0f
    private var tilt = 0f
    private var clock = 0f
    val gone get() = seen <= .01f

    private fun dp(v: Float) = v * density
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val long = dp(150f); private val wide = dp(13f); private val pad = dp(18f)
    private val body by lazy { Bitmap.createBitmap((long + pad * 2).toInt(), (wide + pad * 2).toInt(), Bitmap.Config.ARGB_8888).also { paintBody(Canvas(it)) } }
    private val shadow by lazy { Bitmap.createBitmap((long + pad * 2).toInt(), (wide + pad * 2).toInt(), Bitmap.Config.ARGB_8888).also { paintShadow(Canvas(it)) } }

    /** Поставить сразу: он появляется уже там. */
    fun put(x: Float, y: Float) { this.x = x; this.y = y }

    /**
     * Остриё идёт к точке ([toX], [toY]). [down] — ведёт линию: тогда оно ровно там; в воздухе догоняет мягко. [here] — нужен ли он вообще.
     * [loose] — рука спешит: дрожать за каждой чертой ни к чему.
     */
    fun move(toX: Float, toY: Float, down: Boolean, here: Boolean, dt: Float, loose: Boolean) {
        val wasX = x; clock += dt
        val catch = if (down && !loose) 1f else 1 - exp(-dt / if (down) 26f else 55f)
        x += (toX - x) * catch; y += (toY - y) * catch
        lift += ((if (down) 0f else 1f) - lift) * (1 - exp(-dt / if (down) 28f else 70f))
        seen += ((if (here) 1f else 0f) - seen) * (1 - exp(-dt / if (here) 90f else 130f))
        // Наклон чуть отстаёт от движения, как у настоящего пера в руке.
        val push = ((x - wasX) / dt.coerceAtLeast(1f) / density).coerceIn(-2f, 2f)
        tilt += (push * 5f - tilt) * (1 - exp(-dt / 120f))
    }

    fun draw(canvas: Canvas) {
        if (gone) return
        // В воздухе перо чуть покачивается: видно, что рука живая и думает.
        val sway = lift * dp(2.2f); val up = lift * dp(12f)
        val px = x + sin(clock / 610f) * sway + up * .35f; val py = y + cos(clock / 470f) * sway - up
        val angle = ANGLE + tilt + sin(clock / 830f) * 1.6f * lift
        fun place(shiftX: Float, shiftY: Float, turn: Float, scale: Float) { matrix.setTranslate(-pad, -(wide / 2 + pad)); matrix.postScale(scale, scale); matrix.postRotate(turn); matrix.postTranslate(px + shiftX, py + shiftY) }
        paint.alpha = (seen * (92 - 38 * lift)).toInt(); place(dp(5f) + up * 1.1f, dp(7f) + up * 1.7f, angle + 5f, 1f); canvas.drawBitmap(shadow, matrix, paint)
        paint.alpha = (seen * 255).toInt(); place(0f, 0f, angle, .94f + .06f * seen + .03f * lift); canvas.drawBitmap(body, matrix, paint)
    }

    // ------------------------------------------------------------ как он выглядит: остриё слева, тело вправо

    private fun outline(grow: Float = 0f) = Path().apply {
        val top = pad - grow; val low = pad + wide + grow; val middle = pad + wide / 2; val neck = pad + dp(24f)
        moveTo(pad, middle); lineTo(neck, top + dp(1.2f)); lineTo(pad + long - wide / 2, top)
        arcTo(RectF(pad + long - wide, top, pad + long, low), -90f, 180f); lineTo(neck, low - dp(1.2f)); close()
    }

    private fun paintShadow(canvas: Canvas) = canvas.drawPath(outline(-dp(1f)), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF120E0A.toInt(); maskFilter = BlurMaskFilter(dp(5f), BlurMaskFilter.Blur.NORMAL) })

    private fun paintBody(canvas: Canvas) {
        val brush = Paint(Paint.ANTI_ALIAS_FLAG); val middle = pad + wide / 2; val whole = outline()
        // Тело — тёплая белая керамика: свет сверху, тень снизу.
        brush.shader = LinearGradient(0f, pad, 0f, pad + wide, intArrayOf(0xFFFFFFFF.toInt(), 0xFFFBF7F0.toInt(), 0xFFE6DED1.toInt(), 0xFFC4B9A8.toInt()), floatArrayOf(0f, .38f, .78f, 1f), Shader.TileMode.CLAMP)
        canvas.drawPath(whole, brush); brush.shader = null
        canvas.save(); canvas.clipPath(whole)
        // Блик вдоль всего тела.
        brush.color = 0xB3FFFFFF.toInt(); canvas.drawRoundRect(pad + dp(28f), pad + dp(2.2f), pad + long - dp(9f), pad + dp(3.7f), dp(1f), dp(1f), brush)
        // Конус: дерево нам ни к чему — матовая грань и тёмное остриё.
        brush.shader = LinearGradient(0f, pad, 0f, pad + wide, 0xFFF3EDE3.toInt(), 0xFFB3A797.toInt(), Shader.TileMode.CLAMP); canvas.drawRect(pad, pad, pad + dp(23f), pad + wide, brush)
        brush.shader = null; brush.color = 0xFF2A2420.toInt(); canvas.drawRect(pad, pad, pad + dp(8.5f), pad + wide, brush)
        // Кольцо и пять точек — это перо Qubite.
        brush.shader = LinearGradient(0f, pad, 0f, pad + wide, 0xFFFFB27C.toInt(), 0xFFD9661F.toInt(), Shader.TileMode.CLAMP); canvas.drawRect(pad + dp(23f), pad, pad + dp(27f), pad + wide, brush); brush.shader = null
        for (i in 0 until 5) { brush.color = if (i == 0) 0xFF3EA9E8.toInt() else 0x66574C40; canvas.drawCircle(pad + long - dp(20f) - i * dp(6f), middle, dp(1.5f), brush) }
        canvas.restore()
        brush.style = Paint.Style.STROKE; brush.strokeWidth = dp(.6f); brush.color = 0x5A6B5E4F; canvas.drawPath(whole, brush)
    }

    companion object {
        /** Тело уходит от острия вправо и вверх, как у правши. */
        private const val ANGLE = -52f
        /** Точка на петле, по которой перо бродит, пока он думает: [t] мс, размах 1. */
        fun wander(t: Float): Pair<Float, Float> { val a = t / 1_500f * PI.toFloat(); return sin(a) * .9f to sin(a * 2 + .6f) * .45f }
        fun apart(ax: Float, ay: Float, bx: Float, by: Float) = hypot(ax - bx, ay - by)
    }
}
