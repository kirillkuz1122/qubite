package online.qubiteapp.app.ink.stage

import java.util.UUID
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import org.json.JSONObject

/** Фигура с мольберта ([Easel]): координаты рисунка, ширина его холста — [Sketch.WIDE]. */
sealed class Shape {
    class Line(val points: FloatArray, val closed: Boolean, val color: Int, val width: Float, val fill: Int?, val dash: Boolean) : Shape()
    /** [anchor] — `start`, `middle` или `end`: чем подпись стоит у точки; [side] — с какой стороны от неё. */
    class Words(val x: Float, val y: Float, val text: String, val size: Float, val anchor: String, val side: String, val color: Int) : Shape()
    /** Высота холста: приходит первой. */
    class Size(val high: Float) : Shape()

    companion object {
        private val COLORS = mapOf("ink" to InkStroke.INK_COLOR, "blue" to 0xFF2E93D1.toInt(), "orange" to 0xFFE07020.toInt(), "green" to 0xFF3FAE69.toInt(), "red" to 0xFFC33F38.toInt(), "yellow" to 0xFFEDB500.toInt(), "gray" to 0xFF968D82.toInt())
        /** Незнакомый цвет — чернила: линия важнее цвета. */
        fun color(name: String): Int = COLORS[name] ?: Regex("#([0-9a-fA-F]{6})").matchEntire(name.trim())?.let { it.groupValues[1].toInt(16) or (0xFF shl 24) } ?: InkStroke.INK_COLOR

        /** null — фигура из новой версии мольберта. */
        fun of(o: JSONObject): Shape? = when (o.optString("k")) {
            "size" -> Size(o.getDouble("h").toFloat())
            "path" -> o.getJSONArray("p").let { p -> Line(FloatArray(p.length() / 2 * 2) { p.getDouble(it).toFloat() }, o.optBoolean("z"), color(o.optString("c")), o.optDouble("w", 4.0).toFloat().coerceIn(1f, 40f), o.optString("f").takeIf { it.isNotEmpty() }?.let(::color), o.optBoolean("d")) }
            "text" -> Words(o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), o.getString("s"), o.optDouble("z", 34.0).toFloat(), o.optString("a", "middle"), o.optString("v"), color(o.optString("c")))
            else -> null
        }
    }
}

/**
 * Фигуры — настоящими штрихами и заливками листа: их можно стереть, подвинуть и перекрасить. Левый верхний угол холста — в точке
 * ([left], [top]) листа, [scale] — единиц листа в единице рисунка. Время точек — как ведёт рука: разгон, ход, торможение.
 *
 * Подписи пишутся почерком человека ([scribe] — почерк нужной высоты и цвета), а пока его нет — печатными буквами ([printed] —
 * ширина и высота строки такого кегля).
 */
class Sketch(
    private val left: Float, private val top: Float, private val scale: Float, private val place: Place,
    private val scribe: ((height: Float, color: Int) -> Scribe)?, private val printed: (text: String, size: Float) -> Pair<Float, Float>,
) {
    private var clock = place.born
    private fun next(long: Float = 0f): Place { clock += long.toLong() + 30; return place.copy(born = clock) }

    /** Что появится на листе, по порядку: сначала линия, потом её заливка. */
    fun items(shape: Shape): List<InkItem> = when (shape) {
        is Shape.Size -> emptyList()
        is Shape.Line -> lines(shape)
        is Shape.Words -> words(shape)
    }

    private fun lines(s: Shape.Line): List<InkItem> {
        val xy = FloatArray(s.points.size) { if (it % 2 == 0) left + s.points[it] * scale else top + s.points[it] * scale }
        val ways = if (s.dash) dashes(xy, 13f * scale, 11f * scale) else listOf(xy)
        val out = ArrayList<InkItem>()
        for (way in ways) if (way.size >= 4) out += stroke(way, s.color, s.width * scale * THICK)
        if (s.fill != null && s.closed && xy.size >= 6) out += Area(s.fill, PALE, listOf(xy), place = next())
        return out
    }

    private fun stroke(xy: FloatArray, color: Int, size: Float): InkStroke {
        val n = xy.size / 2; val far = FloatArray(n); for (i in 1 until n) far[i] = far[i - 1] + hypot(xy[i * 2] - xy[i * 2 - 2], xy[i * 2 + 1] - xy[i * 2 - 1])
        val whole = far[n - 1].coerceAtLeast(1e-3f); val long = (whole / SPEED).coerceIn(LEAST_MS, MOST_MS)
        return InkStroke(PenKind.Pen, color, size, FloatArray(n * InkStroke.STRIDE) { at ->
            val i = at / InkStroke.STRIDE; val part = far[i] / whole
            when (at % InkStroke.STRIDE) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .44f + .14f * sin(PI.toFloat() * part); else -> long * acos((1 - 2 * part).coerceIn(-1f, 1f)) / PI.toFloat() }
        }, place = next(long))
    }

    /** Пунктир: отрезки по [on] через [off]. */
    private fun dashes(xy: FloatArray, on: Float, off: Float): List<FloatArray> {
        val out = ArrayList<FloatArray>(); var part = arrayListOf(xy[0], xy[1]); var left = on; var draws = true
        for (i in 2 until xy.size step 2) {
            var ax = xy[i - 2]; var ay = xy[i - 1]; val bx = xy[i]; val by = xy[i + 1]; var rest = hypot(bx - ax, by - ay)
            while (rest > left) {
                val t = left / rest; ax += (bx - ax) * t; ay += (by - ay) * t; rest -= left
                if (draws) { part.add(ax); part.add(ay); out += part.toFloatArray() }
                part = arrayListOf(ax, ay); draws = !draws; left = if (draws) on else off
            }
            left -= rest; if (draws) { part.add(bx); part.add(by) }
        }
        if (draws && part.size >= 4) out += part.toFloatArray()
        return out
    }

    private fun words(s: Shape.Words): List<InkItem> {
        val size = s.size * scale; val low = size * .5f; val hand = scribe?.invoke(low, s.color)?.takeIf { it.missing(s.text).isEmpty() }
        val row = hand?.write(s.text); val (wide, high) = if (row != null) row.width to low else printed(s.text, size)
        var x = left + s.x * scale; var y = top + s.y * scale
        when (s.side) { "right" -> x += size * .4f; "left" -> x -= size * .4f; "up" -> y -= size * .7f; "down" -> y += size * .8f }
        x -= when (s.anchor) { "start" -> 0f; "end" -> wide; else -> wide / 2 }
        // За край холста подпись не уходит: сдвигаем, сколько нужно.
        x = x.coerceAtMost(left + (WIDE - EDGE) * scale - wide).coerceAtLeast(left + EDGE * scale)
        if (row != null) return row.strokes.map { one -> one.turned(Turn.move(x, y + low / 2)).at(next(one.time(one.count - 1))) }
        return listOf(TextBox(s.text, size, s.color, Frame(x + wide / 2, y, wide, high), place = next()))
    }

    companion object {
        /** Ширина холста, который видит модель. */
        const val WIDE = 1000f
        private const val EDGE = 8f
        /** Перо при среднем нажиме тоньше своей толщины. */
        private const val THICK = 1.1f
        const val PALE = .22f
        /** Единиц листа в миллисекунду. */
        private const val SPEED = 1.15f
        private const val LEAST_MS = 60f
        private const val MOST_MS = 760f
        /** Общая группа рисунка: он двигается целиком. */
        fun place(layer: Int, group: UUID = UUID.randomUUID(), born: Long = System.currentTimeMillis()) = Place(layer, group, born = born, by = By.Machine)
    }
}
