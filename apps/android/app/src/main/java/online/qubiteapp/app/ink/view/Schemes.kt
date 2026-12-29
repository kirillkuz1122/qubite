package online.qubiteapp.app.ink.view

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Scheme.Shape
import online.qubiteapp.app.ink.model.objects
import org.json.JSONObject

/** Схема начисто: раскладка блоков и рисование. */
object Schemes {
    /** Блок до раскладки: середина в единицах листа. */
    class Block(val id: String, val text: String, val shape: Shape, val x: Float, val y: Float)

    private const val PAD = 12f
    private const val WIDEST = 260f

    /** Сколько места нужно блоку с таким текстом. */
    fun room(text: String, shape: Shape, size: Float): Pair<Float, Float> {
        val w = RichText.width(text.ifBlank { "  " }, size, WIDEST); val h = RichText.height(text.ifBlank { " " }, size, w + 1)
        return when (shape) {
            Shape.Diamond -> (w + PAD) * 1.6f to (h + PAD) * 1.9f
            Shape.Circle -> maxOf(w, h).let { d -> (d + PAD) * 1.35f to (d + PAD) * 1.35f }
            Shape.Text -> w + 6 to h + 4
            else -> maxOf(w + 2 * PAD, 84f) to maxOf(h + 1.4f * PAD, 44f)
        }
    }

    /**
     * Разложить: почти стоящие в ряд — встают в ряд, налезающие — раздвигаются. [neat] выключен, когда блоки двигает человек:
     * тогда всё остаётся там, где он поставил.
     */
    fun lay(blocks: List<Block>, links: List<Scheme.Link>, size: Float, color: Int, neat: Boolean = true): Scheme {
        val rooms = blocks.map { room(it.text, it.shape, size) }
        val xs = blocks.map { it.x }.toMutableList(); val ys = blocks.map { it.y }.toMutableList()
        if (neat) {
            align(xs, 46f); align(ys, 34f)
            repeat(60) {
                var moved = false
                for (i in blocks.indices) for (j in 0 until i) {
                    val dx = (rooms[i].first + rooms[j].first) / 2 + 22 - abs(xs[i] - xs[j]); val dy = (rooms[i].second + rooms[j].second) / 2 + 30 - abs(ys[i] - ys[j])
                    if (dx <= 0 || dy <= 0) continue
                    // Раздвигаем в ту сторону, где ближе.
                    if (dx < dy) { val s = if (xs[i] >= xs[j]) 1 else -1; xs[i] += s * dx / 2; xs[j] -= s * dx / 2 } else { val s = if (ys[i] >= ys[j]) 1 else -1; ys[i] += s * dy / 2; ys[j] -= s * dy / 2 }
                    moved = true
                }
                if (!moved) return@repeat
            }
            align(xs, 14f); align(ys, 14f)
        }
        val boxes = blocks.indices.map { val (w, h) = rooms[it]; Box(xs[it] - w / 2, ys[it] - h / 2, xs[it] + w / 2, ys[it] + h / 2) }
        val all = boxes.reduceOrNull(Box::union)?.grown(4f) ?: Box(0f, 0f, 100f, 60f)
        return Scheme(blocks.mapIndexed { i, b -> Scheme.Node(b.id, b.text, b.shape, boxes[i].let { Box((it.left - all.left) / all.width, (it.top - all.top) / all.height, (it.right - all.left) / all.width, (it.bottom - all.top) / all.height) }) },
            links.filter { l -> l.from != l.to && blocks.any { it.id == l.from } && blocks.any { it.id == l.to } }.distinct(), size, color, Frame.of(all))
    }

    /** Близкие числа — на одну линию. */
    private fun align(values: MutableList<Float>, within: Float) {
        val order = values.indices.sortedBy { values[it] }; var group = ArrayList<Int>()
        fun flush() { if (group.isNotEmpty()) { val m = group.map { values[it] }.average().toFloat(); for (i in group) values[i] = m }; group = ArrayList() }
        for (i in order) { if (group.isNotEmpty() && values[i] - values[group.first()] > within) flush(); group += i }
        flush()
    }

    /** Блоки в единицах листа — чтобы их двигать и снова разложить. */
    fun blocks(item: Scheme): List<Block> { val f = item.frame; return item.nodes.map { Block(it.id, it.text, it.shape, f.cx - f.width / 2 + it.box.cx * f.width, f.cy - f.height / 2 + it.box.cy * f.height) } }

    /** Схему правили прямо, а на листе она повёрнута: вернуть ей угол [was] так, чтобы непроизвольно ничего не сдвинулось. */
    fun turnedAs(now: Scheme, was: Frame): Scheme {
        if (was.angle == 0f) return now
        val c = cos(was.angle); val s = sin(was.angle); val dx = now.frame.cx - was.cx; val dy = now.frame.cy - was.cy
        return now.copy(frame = now.frame.copy(cx = was.cx + dx * c - dy * s, cy = was.cy + dx * s + dy * c, angle = was.angle))
    }

    /** Ответ модели на «схема начисто» (`InkTask::Diagram`): [area] — где на листе была картинка. null — блоков не нашлось. */
    fun read(data: JSONObject, area: Box, size: Float, color: Int): Scheme? {
        val blocks = data.optJSONArray("nodes")?.objects().orEmpty().mapNotNull { n ->
            val b = n.optJSONArray("box")?.takeIf { it.length() == 4 } ?: return@mapNotNull null
            Block(n.optString("id"), n.optString("text").trim(), Shape.of(n.optString("shape")), area.left + (b.getDouble(0) + b.getDouble(2) / 2).toFloat() * area.width, area.top + (b.getDouble(1) + b.getDouble(3) / 2).toFloat() * area.height)
        }
        if (blocks.isEmpty()) return null
        return lay(blocks, data.optJSONArray("edges")?.objects().orEmpty().map { Scheme.Link(it.optString("from"), it.optString("to"), it.optString("text").trim(), it.optBoolean("arrow", true)) }, size, color)
    }

    /** Холст — в рамке схемы, единицы листа. [chosen] — выделить блок (в окне правки); [grown] — насколько вырос блок: меньше нуля — его ещё нет, с единицы — готов. */
    fun draw(canvas: Canvas, item: Scheme, scale: Float, dark: Boolean, chosen: String? = null, grown: ((Int) -> Float)? = null) {
        val w = item.frame.width; val h = item.frame.height; val ink = Brushes.visible(item.color, dark)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND; color = ink; strokeWidth = maxOf(item.size * .11f, 1f / scale) }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val boxes = item.nodes.associate { n -> n.id to RectF(n.box.left * w, n.box.top * h, n.box.right * w, n.box.bottom * h) }; val nodes = item.nodes.associateBy { it.id }
        val order = if (grown == null) emptyMap() else item.nodes.withIndex().associate { (i, n) -> n.id to i }
        for ((i, link) in item.links.withIndex()) {
            val a = boxes[link.from] ?: continue; val b = boxes[link.to] ?: continue
            // Стрелка тянется к блоку, пока он появляется.
            val part = if (grown == null) 1f else grown(maxOf(order.getValue(link.from), order.getValue(link.to))).coerceIn(0f, 1f)
            if (part == 0f) continue
            val (ax, ay) = edge(a, nodes.getValue(link.from).shape, b.centerX(), b.centerY()); val (bx, by) = edge(b, nodes.getValue(link.to).shape, a.centerX(), a.centerY())
            canvas.drawLine(ax, ay, ax + (bx - ax) * part, ay + (by - ay) * part, line)
            if (part < 1) continue
            val length = hypot(bx - ax, by - ay)
            if (link.arrow && length > 4) {
                val ux = (bx - ax) / length; val uy = (by - ay) / length; val head = minOf(item.size * .62f, length * .5f)
                canvas.drawPath(Path().apply { moveTo(bx - ux * head - uy * head * .45f, by - uy * head + ux * head * .45f); lineTo(bx, by); lineTo(bx - ux * head + uy * head * .45f, by - uy * head - ux * head * .45f) }, line)
            }
            if (link.text.isNotBlank()) {
                val small = item.size * .82f; val layout = RichText.part(item.id, 10_000 + i) { RichText.build(link.text, small, RichText.width(link.text, small, 180f) + 1, false) }
                val tw = layout.width / RichText.SCALE; val th = layout.height / RichText.SCALE
                // Подпись — сбоку от середины линии, чтобы линия её не перечёркивала.
                val steep = abs(by - ay) > abs(bx - ax)
                RichText.draw(canvas, layout, (ax + bx) / 2 + (if (steep) 6f else -tw / 2), (ay + by) / 2 - (if (steep) th / 2 else th + 3f), Brushes.faded(ink, .85f))
            }
        }
        item.nodes.forEachIndexed { i, node ->
            val part = if (grown == null) 1f else grown(i).coerceIn(0f, 1f)
            if (part == 0f) return@forEachIndexed
            val b = boxes.getValue(node.id); val saved = canvas.saveCount
            // Блок вырастает из своей середины и проявляется.
            if (part < 1) { canvas.saveLayerAlpha(b.left - item.size, b.top - item.size, b.right + item.size, b.bottom + item.size, (255 * part).toInt()); val k = .82f + .18f * part * (2 - part); canvas.scale(k, k, b.centerX(), b.centerY()) }
            if (node.shape != Shape.Text) { fill.color = Brushes.faded(ink, .06f); outline(canvas, b, node.shape, item.size, fill) }
            if (node.shape != Shape.Text || node.id == chosen) { val was = line.color; if (node.id == chosen) line.color = 0xFFF7883E.toInt(); outline(canvas, b, node.shape, item.size, line); line.color = was }
            if (node.text.isBlank()) { canvas.restoreToCount(saved); return@forEachIndexed }
            val room = when (node.shape) { Shape.Diamond -> b.width() / 1.6f; Shape.Circle -> b.width() / 1.35f; Shape.Text -> b.width(); else -> b.width() - PAD }
            val layout = RichText.part(item.id, i) { RichText.build(node.text, item.size, room, true) }
            RichText.draw(canvas, layout, b.centerX() - layout.width / RichText.SCALE / 2, b.centerY() - layout.height / RichText.SCALE / 2, ink)
            canvas.restoreToCount(saved)
        }
    }

    private fun outline(canvas: Canvas, b: RectF, shape: Shape, size: Float, paint: Paint) = when (shape) {
        Shape.Diamond -> canvas.drawPath(Path().apply { moveTo(b.centerX(), b.top); lineTo(b.right, b.centerY()); lineTo(b.centerX(), b.bottom); lineTo(b.left, b.centerY()); close() }, paint)
        Shape.Circle -> canvas.drawOval(b, paint)
        Shape.Round -> canvas.drawRoundRect(b, b.height() / 2, b.height() / 2, paint)
        else -> canvas.drawRoundRect(b, size * .2f, size * .2f, paint)
    }

    /** Где линия из середины блока к точке (x, y) выходит за его край. */
    private fun edge(b: RectF, shape: Shape, x: Float, y: Float): Pair<Float, Float> {
        val dx = x - b.centerX(); val dy = y - b.centerY(); val rx = b.width() / 2 + 3; val ry = b.height() / 2 + 3
        if (abs(dx) < .01f && abs(dy) < .01f) return b.centerX() to b.centerY()
        val k = when (shape) {
            Shape.Circle -> 1 / hypot(dx / rx, dy / ry)
            Shape.Diamond -> 1 / (abs(dx) / rx + abs(dy) / ry)
            else -> minOf(if (dx == 0f) Float.MAX_VALUE else rx / abs(dx), if (dy == 0f) Float.MAX_VALUE else ry / abs(dy))
        }.coerceAtMost(1f)
        return b.centerX() + dx * k to b.centerY() + dy * k
    }
}
