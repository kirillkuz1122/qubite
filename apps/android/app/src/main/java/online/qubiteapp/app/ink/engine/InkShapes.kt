package online.qubiteapp.app.ink.engine

import android.graphics.Path
import android.util.LruCache
import androidx.ink.geometry.MutableVec
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind

/** Готовый контур предмета в единицах листа. Цвета здесь нет: смена темы контур не трогает. */
class InkShape(val coats: List<Coat>, val points: Int) {
    class Coat(val path: Path, val opacity: Float)
}

/**
 * Контуры штрихов: геометрию пера считает Jetpack Ink (~0,4 мс), мы оставляем от неё только контур, без лишних точек.
 * Из него плитки рисуются в нескольких потоках сразу. Давно не нужные контуры уходят сами.
 */
object InkShapes {
    private const val MAX_POINTS = 3_000_000

    private val shapes = object : LruCache<UUID, InkShape>(MAX_POINTS) { override fun sizeOf(key: UUID, value: InkShape) = value.points + 16 }

    operator fun get(item: InkItem): InkShape = shapes[item.id] ?: build(item).also { shapes.put(item.id, it) }

    private fun build(item: InkItem): InkShape = when (item) {
        is InkStroke -> stroke(item)
        is Area -> InkShape(listOf(InkShape.Coat(Path().apply {
            fillType = Path.FillType.EVEN_ODD
            for (ring in item.rings) polygon(ring, ring.size / 2)
        }, 1f)), item.rings.sumOf { it.size / 2 })
        else -> InkShape(emptyList(), 0)
    }

    private fun stroke(s: InkStroke): InkShape {
        val shape = Brushes.mesh(s).shape; val shade = if (s.pen == PenKind.Pencil) Brushes.shade(s) else 1f
        var total = 0
        val vec = MutableVec()
        val coats = List(shape.getRenderGroupCount()) { group ->
            val path = Path()
            for (outline in 0 until shape.getOutlineCount(group)) {
                val n = shape.getOutlineVertexCount(group, outline)
                if (n == 0) continue
                val xy = FloatArray(n * 2)
                for (i in 0 until n) { shape.populateOutlinePosition(group, outline, i, vec); xy[i * 2] = vec.x; xy[i * 2 + 1] = vec.y }
                total += path.polygon(xy, thin(xy))
            }
            InkShape.Coat(path, if (s.pen == PenKind.Pencil) (Brushes.PENCIL_COATS.getOrElse(group) { 1f } * shade).coerceAtMost(1f) else 1f)
        }
        return InkShape(coats, total)
    }

    private fun Path.polygon(xy: FloatArray, n: Int): Int {
        if (n == 0) return 0
        moveTo(xy[0], xy[1])
        for (i in 1 until n) lineTo(xy[i * 2], xy[i * 2 + 1])
        close()
        return n
    }
}

/** Убрать на месте точки, лежащие почти на прямой между оставленной и следующей. Возвращает, сколько осталось. */
internal fun thin(xy: FloatArray): Int {
    val n = xy.size / 2
    if (n < 4) return n
    var kept = 1; var from = 0
    for (i in 1 until n - 1) {
        val ax = xy[(kept - 1) * 2]; val ay = xy[(kept - 1) * 2 + 1]
        val bx = xy[i * 2 + 2]; val by = xy[i * 2 + 3]
        val length = hypot(bx - ax, by - ay)
        var flat = length < 40f && i - from < 24
        // Проверяем все пропущенные точки, а не только последнюю: иначе плавная дуга стала бы хордой.
        var j = from + 1
        while (flat && j <= i) {
            val px = xy[j * 2]; val py = xy[j * 2 + 1]
            val off = if (length < 1e-4f) hypot(px - ax, py - ay) else abs((bx - ax) * (ay - py) - (ax - px) * (by - ay)) / length
            if (off > FLAT || (px - ax) * (bx - ax) + (py - ay) * (by - ay) < 0) flat = false
            j++
        }
        if (!flat) { xy[kept * 2] = xy[i * 2]; xy[kept * 2 + 1] = xy[i * 2 + 1]; kept++; from = i }
    }
    xy[kept * 2] = xy[n * 2 - 2]; xy[kept * 2 + 1] = xy[n * 2 - 1]
    return kept + 1
}

/** Точка ближе этого к прямой между соседями не видна и при самом крупном масштабе. */
private const val FLAT = .03f
