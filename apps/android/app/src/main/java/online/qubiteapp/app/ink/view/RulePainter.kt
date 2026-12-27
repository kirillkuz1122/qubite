package online.qubiteapp.app.ink.view

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.RuleOnScreen

/** Рисует линейку, угольник и транспортир поверх листа: полупрозрачное тело, деления, числа и угол. */
class RulePainter(private val dp: Float, font: Typeface) {
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp * 1.2f; strokeJoin = Paint.Join.ROUND }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * dp; textAlign = Paint.Align.CENTER; typeface = font }
    private val big = Paint(text).apply { textSize = 14 * dp }

    /** [scale] — пикселей в единице листа: по нему идут сантиметры. */
    fun draw(canvas: Canvas, r: RuleOnScreen, scale: Float, dark: Boolean, width: Int, height: Int) {
        body.color = if (dark) 0xD924211D.toInt() else 0xD9FFFCF6.toInt()
        val ink = if (dark) 0xFFF3EDE3.toInt() else 0xFF1F1A17.toInt()
        edge.color = SKY; tick.color = ink; text.color = ink; big.color = ink
        canvas.save()
        canvas.translate(r.ox, r.oy); canvas.rotate(Math.toDegrees(r.rule.angle.toDouble()).toFloat())
        val mm = RuleOnScreen.MM * scale
        when (r.rule.kind) {
            RuleKind.Ruler -> ruler(canvas, r, mm, width, height)
            RuleKind.Protractor -> protractor(canvas)
            else -> square(canvas, r, mm)
        }
        canvas.restore()
        angle(canvas, r)
    }

    private fun ruler(canvas: Canvas, r: RuleOnScreen, mm: Float, width: Int, height: Int) {
        // Видимый кусок бесконечной линейки: проекции углов экрана на её ось.
        val at = listOf(r.u(0f, 0f), r.u(width.toFloat(), 0f), r.u(0f, height.toFloat()), r.u(width.toFloat(), height.toFloat()))
        val from = at.min() - 20 * dp; val to = at.max() + 20 * dp; val high = RuleOnScreen.WIDE * dp
        canvas.drawRect(from, 0f, to, high, body)
        canvas.drawLine(from, 0f, to, 0f, edge); canvas.drawLine(from, high, to, high, edge)
        ticks(canvas, from, to, mm, 1f)
    }

    /** Деления вдоль оси u от нуля. [side] 1 — внутрь тела вниз, −1 — вверх. */
    private fun ticks(canvas: Canvas, from: Float, to: Float, mm: Float, side: Float) {
        // Мелкие деления — пока их видно; числа — не чаще, чем помещаются.
        val step = when { mm >= 4 * dp -> 1; mm * 5 >= 4 * dp -> 5; else -> 10 }
        val number = listOf(10, 20, 50, 100, 200, 500, 1000).first { it * mm >= 24 * dp || it == 1000 }
        for (i in ceil(from / (mm * step)).toInt()..floor(to / (mm * step)).toInt()) {
            val n = i * step; val x = n * mm
            val long = if (n % 10 == 0) 14f else if (n % 5 == 0) 10f else 6f
            canvas.drawLine(x, 0f, x, side * long * dp, tick)
            if (n % number == 0) canvas.drawText("${abs(n) / 10}", x, if (side > 0) 27 * dp else -18 * dp, text)
        }
    }

    private fun square(canvas: Canvas, r: RuleOnScreen, mm: Float) {
        val c = r.corners; val a = c[2]; val b = -c[5]
        val path = Path().apply { fillType = Path.FillType.EVEN_ODD; moveTo(0f, 0f); lineTo(a, 0f); lineTo(0f, -b); close() }
        // Вырез, как у настоящего угольника: сквозь него видно лист.
        val inset = 44 * dp; val k = (a + b - hypot(a, b)) / 2; val part = 1 - inset / k
        if (part > .2f) path.apply { moveTo(inset, -inset); lineTo(inset + a * part, -inset); lineTo(inset, -inset - b * part); close() }
        canvas.drawPath(path, body); canvas.drawPath(path, edge)
        ticks(canvas, 0f, a - 8 * dp, mm, -1f)
        canvas.save(); canvas.rotate(-90f); ticks(canvas, 0f, b - 8 * dp, mm, 1f); canvas.restore()
    }

    private fun protractor(canvas: Canvas) {
        val r = RuleOnScreen.RADIUS * dp; val foot = 14 * dp
        val path = Path().apply { arcTo(RectF(-r, -r, r, r), 180f, 180f, true); lineTo(r, foot); lineTo(-r, foot); close() }
        canvas.drawPath(path, body); canvas.drawPath(path, edge)
        canvas.drawLine(-r, 0f, r, 0f, edge)
        for (d in 0..180) {
            val a = d * PI.toFloat() / 180; val long = if (d % 10 == 0) 16f else if (d % 5 == 0) 11f else 6f
            canvas.drawLine(r * cos(a), -r * sin(a), (r - long * dp) * cos(a), -(r - long * dp) * sin(a), tick)
            if (d % 10 == 0 && d in 10..170) {
                canvas.save(); canvas.rotate(90f - d)
                canvas.drawText("$d", 0f, -(r - 29 * dp), text)
                if (d % 30 == 0) canvas.drawText("${180 - d}", 0f, -(r - 45 * dp), text)
                canvas.restore()
            }
        }
        canvas.drawCircle(0f, 0f, RuleOnScreen.CENTER * dp, edge)
        canvas.drawLine(0f, -6 * dp, 0f, 6 * dp, tick)
    }

    /** Наклон инструмента — всегда прямо, не вверх ногами. */
    private fun angle(canvas: Canvas, r: RuleOnScreen) {
        val (u, v) = when (r.rule.kind) { RuleKind.Ruler -> 0f to 48 * dp; RuleKind.Protractor -> 0f to -72 * dp; RuleKind.Even -> 30 * dp to -22 * dp; RuleKind.Sharp -> 30 * dp to -22 * dp }
        val x = r.x(u, v); val y = r.y(u, v)
        canvas.drawText("${r.rule.degrees}°", x, y + 5 * dp, big)
    }

    /** Подпись у пера: длина или угол. */
    fun label(canvas: Canvas, what: String, x: Float, y: Float) {
        val w = big.measureText(what) + 20 * dp; val top = y - 64 * dp
        val box = RectF(x - w / 2, top, x + w / 2, top + 28 * dp)
        body.color = 0xF01F1A17.toInt(); canvas.drawRoundRect(box, 8 * dp, 8 * dp, body)
        val was = big.color; big.color = 0xFFF3EDE3.toInt(); canvas.drawText(what, x, top + 19 * dp, big); big.color = was
    }

    private companion object { const val SKY = 0xFF3EA9E8.toInt() }
}
