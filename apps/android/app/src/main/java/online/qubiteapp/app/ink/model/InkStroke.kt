package online.qubiteapp.app.ink.model

import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/** Чем пишем. [code] хранится в файлах: номера не менять. */
enum class PenKind(val code: Int, val title: String) {
    Pen(0, "Ручка"), Fountain(1, "Перо"), Pencil(2, "Карандаш"), Highlighter(3, "Маркер");

    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } ?: Pen }
}

/**
 * Штрих. Неизменяемый: сдвинул, перекрасил или стёр кусок — это новый штрих с новым [id]. Благодаря этому правки
 * с двух устройств сливаются по ID ([InkMerge]).
 *
 * [points] — подряд x, y, нажим 0…1, миллисекунды от начала. Единицы листа: лист A4 шириной 1000, 1 мм ≈ 4,76.
 * [color] 0 — «чернила»: тёмные на светлой бумаге и светлые на тёмной.
 */
class InkStroke(
    val pen: PenKind, val color: Int, val size: Float, val points: FloatArray,
    val shape: Boolean = false, val id: UUID = UUID.randomUUID(),
) {
    val count get() = points.size / STRIDE
    fun x(i: Int) = points[i * STRIDE]
    fun y(i: Int) = points[i * STRIDE + 1]
    fun pressure(i: Int) = points[i * STRIDE + 2]
    fun time(i: Int) = points[i * STRIDE + 3]

    /** Рамка с учётом толщины. */
    val bounds: Box by lazy(LazyThreadSafetyMode.NONE) {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until count) { l = min(l, x(i)); t = min(t, y(i)); r = max(r, x(i)); b = max(b, y(i)) }
        Box(l - size, t - size, r + size, b + size)
    }

    /** x, y, x, y… — для распознавания фигур и попаданий. */
    fun outline() = FloatArray(count * 2) { points[it / 2 * STRIDE + it % 2] }

    fun map(size: Float = this.size, change: (FloatArray, Int) -> Unit): InkStroke {
        val copy = points.copyOf()
        for (i in 0 until count) change(copy, i * STRIDE)
        return InkStroke(pen, color, size, copy, shape)
    }
    fun moved(dx: Float, dy: Float) = map { p, i -> p[i] += dx; p[i + 1] += dy }
    fun scaled(k: Float, cx: Float, cy: Float) = map(size * k) { p, i -> p[i] = cx + (p[i] - cx) * k; p[i + 1] = cy + (p[i + 1] - cy) * k }
    fun painted(color: Int) = InkStroke(pen, color, size, points, shape)

    companion object { const val STRIDE = 4; const val INK_COLOR = 0 }
}

data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun touches(o: Box) = left <= o.right && right >= o.left && top <= o.bottom && bottom >= o.top
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
    fun union(o: Box) = Box(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
    fun grown(by: Float) = Box(left - by, top - by, right + by, bottom + by)
}

fun List<InkStroke>.box(): Box? = if (isEmpty()) null else map { it.bounds }.reduce(Box::union)
