package online.qubiteapp.app.ink.stage

import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.model.Box

/**
 * Место, где сейчас появится рисунок: точки бумаги оживают и расходятся волнами от пера. Пока он думает, видно и что работа идёт, и где
 * она будет. Точки собраны по яркости и уходят на холст пачками, поэтому кадр стоит дёшево.
 */
class Ripple {
    private var seen = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private val packs = Array(LEVELS) { FloatArray(256) }
    private val sizes = IntArray(LEVELS)
    val gone get() = seen < .02f

    fun step(on: Boolean, dt: Float) { seen += ((if (on) 1f else 0f) - seen) * (1 - exp(-dt / if (on) 260f else 170f)) }

    /** Холст — в единицах листа. [cx], [cy] — откуда волны, [t] — мс, [reach] — как далеко видны, [dark] — тёмная бумага. */
    fun draw(canvas: Canvas, area: Box, cx: Float, cy: Float, t: Float, reach: Float, dark: Boolean) {
        if (gone) return
        sizes.fill(0)
        var y = area.top + STEP / 2
        while (y < area.bottom) {
            var x = area.left + STEP / 2
            while (x < area.right) {
                val d = hypot(x - cx, y - cy); val near = exp(-(d / reach) * (d / reach))
                val wave = .5f + .5f * sin(d * .042f - t * .0052f); val power = near * (.18f + .82f * wave * wave)
                val level = (power * LEVELS).toInt().coerceAtMost(LEVELS - 1)
                if (power > .05f) { val n = sizes[level]; if (n + 2 > packs[level].size) packs[level] = packs[level].copyOf(n * 2); packs[level][n] = x; packs[level][n + 1] = y; sizes[level] = n + 2 }
                x += STEP
            }
            y += STEP
        }
        for (level in 0 until LEVELS) {
            if (sizes[level] == 0) continue
            val k = (level + .5f) / LEVELS
            // Гребень волны — оранжевый, склоны — голубые: цвета Qubite.
            paint.color = if (k > .72f) (if (dark) 0xFFFF9852.toInt() else 0xFFF7883E.toInt()) else if (dark) 0xFF71CFFF.toInt() else 0xFF3EA9E8.toInt()
            paint.alpha = (seen * (28 + 190 * k)).toInt().coerceAtMost(255); paint.strokeWidth = 2f + 4.6f * k
            canvas.drawPoints(packs[level], 0, sizes[level], paint)
        }
    }

    private companion object { const val STEP = 19f; const val LEVELS = 7 }
}
