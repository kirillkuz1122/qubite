package online.qubiteapp.app.ink.view

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.LruCache
import java.util.UUID
import kotlin.math.abs
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.math.Expr
import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Plot
import online.qubiteapp.app.ink.math.Units
import online.qubiteapp.app.ink.model.Graph

/** Рисует график: сетка, оси с числами, кривые и подпись формул. Холст — в рамке графика, единицы листа. */
object GraphPainter {
    private class Ready(val paths: List<Path?>, val across: String, val up: String)
    /** Кривые считаются один раз: предмет неизменяемый. */
    private val cache = LruCache<UUID, Ready>(60)

    private fun ready(item: Graph): Ready = cache[item.id] ?: run {
        var across = "x"; var up = "y"
        val w = item.frame.width; val h = item.frame.height; val s = item.span
        val paths = item.curves.map { curve ->
            try {
                val plot = Plot.of(curve.text, curve.x)
                if (curve === item.curves.first()) { across = plot.across; up = plot.up }
                Path().apply {
                    for (line in plot.trace(s, item.values)) for (i in line.indices step 2) {
                        val x = ((line[i] - s.x0) / s.wide * w).toFloat(); val y = (h - (line[i + 1] - s.y0) / s.high * h).toFloat()
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
            } catch (_: ExprError) { null }
        }
        Ready(paths, across, up)
    }.also { cache.put(item.id, it) }

    fun draw(canvas: Canvas, item: Graph, scale: Float, dark: Boolean) {
        val w = item.frame.width; val h = item.frame.height; val s = item.span; val ink = Brushes.visible(0, dark); val ready = ready(item)
        // Кегль — от размера графика, но на маленьком всё равно читается.
        val em = (minOf(w, h) * .042f).coerceIn(9f, 22f)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply { textSize = em; color = Brushes.faded(ink, .8f); typeface = Typeface.SANS_SERIF }
        fun px(x: Double) = ((x - s.x0) / s.wide * w).toFloat()
        fun py(y: Double) = (h - (y - s.y0) / s.high * h).toFloat()
        val saved = canvas.save(); canvas.clipRect(-em, -em, w + em, h + em)
        val stepX = Plot.tick(s.wide * em * 4.2 / w); val stepY = Plot.tick(s.high * em * 3 / h)
        line.color = Brushes.faded(ink, .16f); line.strokeWidth = maxOf(1f, .8f / scale)
        val xs = Plot.ticks(s.x0, s.x1, stepX); val ys = Plot.ticks(s.y0, s.y1, stepY)
        for (x in xs) canvas.drawLine(px(x), 0f, px(x), h, line); for (y in ys) canvas.drawLine(0f, py(y), w, py(y), line)
        // Оси — через ноль, а если его не видно — по краю.
        val ox = px(0.0).coerceIn(0f, w); val oy = py(0.0).coerceIn(0f, h); val tip = em * .7f
        line.color = Brushes.faded(ink, .85f); line.strokeWidth = maxOf(1.8f, 1f / scale)
        canvas.drawPath(Path().apply { moveTo(0f, oy); lineTo(w, oy); moveTo(w - tip, oy - tip * .45f); lineTo(w, oy); lineTo(w - tip, oy + tip * .45f); moveTo(ox, h); lineTo(ox, 0f); moveTo(ox - tip * .45f, tip); lineTo(ox, 0f); lineTo(ox + tip * .45f, tip) }, line)
        text.textAlign = Paint.Align.CENTER
        val under = if (oy + em * 1.35f <= h + em) oy + em * 1.15f else oy - em * .4f
        for (x in xs) if (abs(x) > stepX / 2 && px(x) < w - em * 1.6f && px(x) > em * .6f) canvas.drawText(number(x), px(x), under, text)
        val beside = ox > em * 2.4f; text.textAlign = if (beside) Paint.Align.RIGHT else Paint.Align.LEFT
        for (y in ys) if (abs(y) > stepY / 2 && py(y) > em * 1.4f && py(y) < h - em * .3f) canvas.drawText(number(y), if (beside) ox - em * .35f else ox + em * .35f, py(y) + em * .36f, text)
        if (s.x0 < 0 && s.x1 > 0 && s.y0 < 0 && s.y1 > 0) { text.textAlign = Paint.Align.RIGHT; canvas.drawText("0", ox - em * .3f, oy + em * 1.1f, text) }
        text.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC); text.color = ink; text.textSize = em * 1.15f
        text.textAlign = Paint.Align.RIGHT; canvas.drawText(Expr.pretty(ready.across), w - em * .2f, oy - em * .7f, text)
        text.textAlign = Paint.Align.LEFT; canvas.drawText(ready.up, ox + em * .7f, em, text)
        canvas.restoreToCount(saved)

        val inside = canvas.save(); canvas.clipRect(0f, 0f, w, h)
        item.curves.forEachIndexed { i, curve -> ready.paths[i]?.let { line.color = Brushes.visible(curve.color, dark); line.strokeWidth = maxOf(em * .2f, 1.4f / scale); canvas.drawPath(it, line) } }
        canvas.restoreToCount(inside)

        // Подпись: формулы цветом кривых и числа параметров.
        text.typeface = Typeface.SANS_SERIF; text.textSize = em * 1.1f; text.textAlign = Paint.Align.LEFT
        var y = h + em * 1.7f
        item.curves.forEachIndexed { i, curve -> text.color = Brushes.visible(curve.color, dark); canvas.drawText(caption(curve) + if (ready.paths[i] == null) " — не разобрать" else "", 0f, y, text); y += em * 1.45f }
        if (item.params.isNotEmpty()) { text.color = Brushes.faded(ink, .75f); canvas.drawText(item.params.joinToString(",  ") { "${Expr.pretty(it.name)} = ${Units.show(it.value)}" }, 0f, y, text) }
    }

    private fun number(value: Double) = Units.show(value, 3)
    /** Формула как в тетради; не разобралась — как написана. */
    fun caption(curve: Graph.Curve): String = curve.text.split('=').joinToString(" = ") { part -> try { Expr.parse(part, setOf(curve.x)).show() } catch (_: ExprError) { part.trim() } }
}
