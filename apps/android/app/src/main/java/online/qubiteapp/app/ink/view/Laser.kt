package online.qubiteapp.app.ink.view

import android.graphics.Canvas
import android.graphics.Paint

/** След лазерной указки: светится и гаснет сам, на лист не попадает. */
class Laser(private val dp: Float) {
    private class Dot(val x: Float, val y: Float, val time: Long, val start: Boolean)
    private val trail = ArrayDeque<Dot>()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    fun add(x: Float, y: Float, start: Boolean) { trail.addLast(Dot(x, y, System.currentTimeMillis(), start)) }

    /** true — ещё светится, нужен следующий кадр. */
    fun draw(canvas: Canvas): Boolean {
        val now = System.currentTimeMillis()
        while (trail.isNotEmpty() && now - trail.first().time > LIFE_MS) trail.removeFirst()
        // Широкое сияние под ярким стержнем.
        for ((width, color, most) in listOf(Triple(14f, 0xFF3B30, .28f), Triple(4.5f, 0xFF3B30, .95f), Triple(1.6f, 0xFFFFFF, .9f)))
            for (i in trail.indices) {
                val b = trail[i]; val a = if (b.start || i == 0) b else trail[i - 1]
                val left = 1f - (now - b.time) / LIFE_MS.toFloat()
                glow.color = color or ((left.coerceIn(0f, 1f) * most * 255).toInt() shl 24); glow.strokeWidth = width * dp * (.4f + .6f * left)
                canvas.drawLine(a.x, a.y, b.x + .01f, b.y, glow)
            }
        return trail.isNotEmpty()
    }

    private companion object { const val LIFE_MS = 1_400L }
}
