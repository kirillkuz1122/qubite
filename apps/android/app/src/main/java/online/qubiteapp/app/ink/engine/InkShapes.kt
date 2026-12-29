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
import online.qubiteapp.app.ink.model.Turn

/** Готовый контур предмета в единицах листа. Цвета здесь нет: смена темы контур не трогает. */
class InkShape(val coats: List<Coat>, val points: Int) {
    /** [opacity] — плотность в среднем, [shade] — если она по ходу линии разная. */
    class Coat(val path: Path, val opacity: Float, val shade: Shade? = null)
    /**
     * Как карандаш темнеет от нажима и светлеет от наклона: лента вдоль линии чуть шире её — точка слева, точка справа, — и у
     * каждой такой пары своя плотность. [outside] — всё, что вне контура: этим лента обрезается по линии.
     */
    class Shade(val band: FloatArray, val opacity: FloatArray, val outside: Path)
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
        // Кончик у пера и карандаша не круглый. Повёрнутый штрих строим как написали, а поворачиваем уже готовый контур.
        val there = if (s.nib == 0f) null else Turn.around(s.bounds.cx, s.bounds.cy, 1f, s.nib)
        val shape = Brushes.mesh(if (there == null) s else s.turned(Turn.around(s.bounds.cx, s.bounds.cy, 1f, -s.nib))).shape
        var total = 0
        val vec = MutableVec()
        val coats = List(shape.getRenderGroupCount()) { group ->
            val path = Path()
            for (outline in 0 until shape.getOutlineCount(group)) {
                val n = shape.getOutlineVertexCount(group, outline)
                if (n == 0) continue
                val xy = FloatArray(n * 2)
                for (i in 0 until n) { shape.populateOutlinePosition(group, outline, i, vec); xy[i * 2] = there?.x(vec.x, vec.y) ?: vec.x; xy[i * 2 + 1] = there?.y(vec.x, vec.y) ?: vec.y }
                total += path.polygon(xy, thin(xy))
            }
            val coat = if (s.pen == PenKind.Pencil) Brushes.PENCIL.getOrNull(group) else null
            if (coat == null || s.count == 0) InkShape.Coat(path, 1f) else {
                val all = FloatArray(s.count) { Brushes.density(s, coat, it) }
                InkShape.Coat(path, all.average().toFloat(), if (all.max() - all.min() < EVEN) null else shade(s, all, path).also { total += it.band.size })
            }
        }
        return InkShape(coats, total)
    }

    /** Лента вдоль линии: в каждой её точке — плотность [all]. Точки, где почти ничего не поменялось, пропускаются. */
    private fun shade(s: InkStroke, all: FloatArray, path: Path): InkShape.Shade {
        val band = ArrayList<Float>(); val opacity = ArrayList<Float>(); var dx = 1f; var dy = 0f; var last = -1
        fun pair(x: Float, y: Float, half: Float, dense: Float) { band += x - dy * half; band += y + dx * half; band += x + dy * half; band += y - dx * half; opacity += dense }
        for (i in 0 until s.count) {
            val a = maxOf(i - 1, 0); val b = minOf(i + 1, s.count - 1); val x = s.x(b) - s.x(a); val y = s.y(b) - s.y(a); val length = hypot(x, y)
            val edge = i == 0 || i == s.count - 1
            if (!edge && hypot(s.x(i) - s.x(last), s.y(i) - s.y(last)) < 1f && abs(all[i] - all[last]) < EVEN / 2) continue
            if (length > 1e-3f) { dx = x / length; dy = y / length }
            val half = Brushes.reach(s, i)
            // След выходит за первую и последнюю точки на половину ширины.
            if (i == 0) pair(s.x(i) - dx * half, s.y(i) - dy * half, half, all[i])
            pair(s.x(i), s.y(i), half, all[i])
            if (i == s.count - 1) pair(s.x(i) + dx * half, s.y(i) + dy * half, half, all[i])
            last = i
        }
        return InkShape.Shade(band.toFloatArray(), opacity.toFloatArray(), Path(path).apply { toggleInverseFillType() })
    }
    /** Меньшую разницу в плотности глаз не видит. */
    private const val EVEN = .05f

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
