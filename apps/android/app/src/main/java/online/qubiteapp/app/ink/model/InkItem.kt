package online.qubiteapp.app.ink.model

import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.PencilSide

/**
 * Предмет на листе: штрих, заливка… Неизменяемый: сдвинул, перекрасил или стёр кусок — это новый предмет с новым [id].
 * Благодаря этому правки с двух устройств сливаются по ID ([InkMerge]), а фоновые потоки рисуют лист без замков.
 */
sealed class InkItem {
    abstract val id: UUID
    abstract val place: Place
    /** Рамка с учётом толщины. */
    abstract val bounds: Box
    abstract fun at(place: Place): InkItem
    abstract fun turned(turn: Turn): InkItem
    fun moved(dx: Float, dy: Float) = turned(Turn.move(dx, dy))
}

/** Кто это написал: сам человек, программа его почерком или тот, кому он открыл тетрадь. */
enum class By { Hand, Machine, Guest }

/**
 * Общее у всех предметов: слой, группа (выделяются и двигаются вместе), закреплён ли, когда появился
 * ([born], мс с 1970 года — по нему идут повтор и звук урока) и чьей рукой ([by]): почерк учится только на руке хозяина.
 */
data class Place(val layer: Int = Layer.FIRST, val group: UUID? = null, val locked: Boolean = false, val born: Long = 0, val by: By = By.Hand)

/** Поворот, масштаб и сдвиг разом: x' = a·x − b·y + dx, y' = b·x + a·y + dy. */
data class Turn(val a: Float, val b: Float, val dx: Float, val dy: Float) {
    val scale get() = hypot(a, b)
    /** Угол в радианах. */
    val angle get() = atan2(b, a)
    fun x(x: Float, y: Float) = a * x - b * y + dx
    fun y(x: Float, y: Float) = b * x + a * y + dy
    /** Сначала [first], потом этот. */
    operator fun times(first: Turn) = Turn(a * first.a - b * first.b, b * first.a + a * first.b, x(first.dx, first.dy), y(first.dx, first.dy))
    val still get() = a == 1f && b == 0f && dx == 0f && dy == 0f

    companion object {
        val NONE = Turn(1f, 0f, 0f, 0f)
        fun move(dx: Float, dy: Float) = Turn(1f, 0f, dx, dy)
        /** Увеличить в [scale] раз и повернуть на [angle] вокруг точки. */
        fun around(cx: Float, cy: Float, scale: Float, angle: Float = 0f): Turn {
            val a = scale * cos(angle); val b = scale * sin(angle)
            return Turn(a, b, cx - a * cx + b * cy, cy - b * cx - a * cy)
        }
    }
}

data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2
    fun touches(o: Box) = left <= o.right && right >= o.left && top <= o.bottom && bottom >= o.top
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
    fun union(o: Box) = Box(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
    fun grown(by: Float) = Box(left - by, top - by, right + by, bottom + by)
    fun moved(dx: Float, dy: Float) = Box(left + dx, top + dy, right + dx, bottom + dy)

    companion object {
        /** Рамка точек x, y, x, y… */
        fun of(xy: FloatArray, step: Int = 2): Box? {
            if (xy.size < 2) return null
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (i in 0..xy.size - 2 step step) { l = min(l, xy[i]); t = min(t, xy[i + 1]); r = max(r, xy[i]); b = max(b, xy[i + 1]) }
            return Box(l, t, r, b)
        }
    }
}

fun Iterable<InkItem>.box(): Box? = filter { it !is Foreign }.fold(null as Box?) { all, item -> all?.union(item.bounds) ?: item.bounds }

/** Чем пишем. [code] хранится в файлах: номера не менять. [tip] — под каким углом стоит вытянутый кончик, радианы; null — он круглый. */
enum class PenKind(val code: Int, val title: String, val tip: Float? = null) {
    Pen(0, "Ручка"), Fountain(1, "Перо", -35f * PI.toFloat() / 180), Pencil(2, "Карандаш", -22f * PI.toFloat() / 180), Highlighter(3, "Маркер", 150f * PI.toFloat() / 180);

    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } ?: Pen }
}

/**
 * Штрих. [points] — подряд x, y, нажим 0…1, миллисекунды от начала. Единицы листа: лист A4 шириной 1000, 1 мм ≈ 4,76.
 * [color] 0 — «чернила»: тёмные на светлой бумаге и светлые на тёмной.
 */
class InkStroke(
    val pen: PenKind, val color: Int, val size: Float, val points: FloatArray,
    /** Ровная фигура: рисуется ломаной, углы не скругляются. */
    val shape: Boolean = false,
    override val id: UUID = UUID.randomUUID(), override val place: Place = Place(), val opacity: Float = 1f,
    /** Где на самом деле шло перо: x, y, столько же точек, что в [points]. По ним написанное можно сгладить заново. */
    val raw: FloatArray? = null,
    /** Сколько dp экрана было в единице листа, когда писали: сглаживание считается в dp. */
    val zoom: Float = 1f,
    /** Наклон пера по времени ([online.qubiteapp.app.ink.engine.LeanLog]); есть только у карандаша. */
    val lean: FloatArray? = null,
    /** Как на самом деле давили, точка в точку с [points]: там нажим уже выровнен и сужен к концам. null — не менялся. */
    val press: FloatArray? = null,
    /** На сколько радиан повёрнут кончик пера: штрих повернули — поворачивается и он, иначе у «Пера» менялась бы толщина линии. */
    val nib: Float = 0f,
) : InkItem() {
    val count get() = points.size / STRIDE
    fun x(i: Int) = points[i * STRIDE]
    fun y(i: Int) = points[i * STRIDE + 1]
    fun pressure(i: Int) = points[i * STRIDE + 2]
    fun time(i: Int) = points[i * STRIDE + 3]

    /** Половина ширины следа там, где давили [pressure] в мгновение [ms]: карандаш, который держат боком, в несколько раз шире себя. */
    fun half(pressure: Float, ms: Float) = if (pen != PenKind.Pencil) size / 2 else size * (.18f + .72f * pressure) * (1 + (PencilSide.WIDER * PencilSide.LOOSE - 1) * PencilSide.at(lean, ms)) + .6f
    fun half(i: Int) = half(pressure(i), time(i))
    /** Рамка самой линии, без её толщины. */
    val core: Box by lazy(LazyThreadSafetyMode.PUBLICATION) { Box.of(points, STRIDE) ?: Box(0f, 0f, 0f, 0f) }
    override val bounds: Box by lazy(LazyThreadSafetyMode.PUBLICATION) { core.grown(if (lean == null) size else maxOf(size, (0 until count).maxOfOrNull { half(it) } ?: 0f)) }

    /** x, y, x, y… — для распознавания фигур и попаданий. */
    fun outline() = FloatArray(count * 2) { points[it / 2 * STRIDE + it % 2] }

    private fun with(color: Int = this.color, size: Float = this.size, points: FloatArray = this.points, place: Place = this.place, opacity: Float = this.opacity,
        raw: FloatArray? = this.raw, zoom: Float = this.zoom, press: FloatArray? = this.press, nib: Float = this.nib) = InkStroke(pen, color, size, points, shape, UUID.randomUUID(), place, opacity, raw, zoom, lean, press, nib)

    override fun at(place: Place) = with(place = place)
    fun painted(color: Int) = with(color = color)
    /** Прозрачнее: [by] — доля прежней плотности. */
    fun faded(by: Float) = with(opacity = opacity * by)
    fun drawn(points: FloatArray, raw: FloatArray?, press: FloatArray? = null) = with(points = points, raw = raw, press = press)
    /** Та же линия толще в [times] раз; остальное — если меняли и движение. */
    fun thicker(times: Float, points: FloatArray = this.points, raw: FloatArray? = this.raw, zoom: Float = this.zoom, press: FloatArray? = this.press) = with(size = size * times, points = points, raw = raw, zoom = zoom, press = press)
    override fun turned(turn: Turn): InkStroke {
        val copy = points.copyOf()
        for (i in copy.indices step STRIDE) { copy[i] = turn.x(points[i], points[i + 1]); copy[i + 1] = turn.y(points[i], points[i + 1]) }
        val hand = raw?.let { r -> FloatArray(r.size) { i -> if (i % 2 == 0) turn.x(r[i], r[i + 1]) else turn.y(r[i - 1], r[i]) } }
        return with(size = size * turn.scale, points = copy, raw = hand, zoom = zoom / turn.scale, nib = tipped(nib + turn.angle))
    }
    /** Кончик, повёрнутый на пол-оборота, — тот же самый: угол — от −90° до 90°. У круглого кончика угла нет. */
    private fun tipped(angle: Float) = if (pen.tip == null) 0f else (angle - PI.toFloat() * (angle / PI.toFloat()).roundToInt()).let { if (abs(it) < 1e-3f) 0f else it }

    /** Каждая точка — на новое место: отражение и другие преобразования, которых нет у [Turn]. */
    fun mapped(x: (Float, Float) -> Float, y: (Float, Float) -> Float): InkStroke {
        val copy = points.copyOf()
        for (i in copy.indices step STRIDE) { copy[i] = x(points[i], points[i + 1]); copy[i + 1] = y(points[i], points[i + 1]) }
        // Куда теперь смотрит кончик: в зеркале он наклонён в другую сторону.
        val tip = pen.tip; val at = bounds
        val turned = if (tip == null) 0f else { val a = tip + nib; val dx = cos(a); val dy = sin(a); atan2(y(at.cx + dx, at.cy + dy) - y(at.cx, at.cy), x(at.cx + dx, at.cy + dy) - x(at.cx, at.cy)) - tip }
        return with(points = copy, raw = raw?.let { r -> FloatArray(r.size) { i -> if (i % 2 == 0) x(r[i], r[i + 1]) else y(r[i - 1], r[i]) } }, nib = tipped(turned))
    }

    companion object {
        const val STRIDE = 4; const val INK_COLOR = 0
        /** Ровная фигура по вершинам [xy] (x, y, x, y…): нажим один на всю линию. */
        fun figure(pen: PenKind, color: Int, size: Float, xy: FloatArray, place: Place, opacity: Float = 1f) =
            InkStroke(pen, color, size, FloatArray(xy.size / 2 * STRIDE) { val i = it / STRIDE; when (it % STRIDE) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 4f } }, shape = true, place = place, opacity = opacity)
    }
}

/** Рамка без учёта толщины линии и подписей: по ней фигуры ровняются друг с другом. */
val InkItem.tight: Box get() = when (this) { is InkStroke -> core; is Framed -> frame.box; else -> bounds }

/** Заливка: область внутри контуров [rings] (x, y, x, y…); контур внутри контура — дырка. */
class Area(
    val color: Int, val opacity: Float, val rings: List<FloatArray>,
    override val id: UUID = UUID.randomUUID(), override val place: Place = Place(),
) : InkItem() {
    override val bounds: Box by lazy(LazyThreadSafetyMode.PUBLICATION) { rings.mapNotNull { Box.of(it) }.reduceOrNull(Box::union) ?: Box(0f, 0f, 0f, 0f) }
    override fun at(place: Place) = Area(color, opacity, rings, place = place)
    override fun turned(turn: Turn) =
        Area(color, opacity, rings.map { r -> FloatArray(r.size) { i -> if (i % 2 == 0) turn.x(r[i], r[i + 1]) else turn.y(r[i - 1], r[i]) } }, place = place)
    fun painted(color: Int) = Area(color, opacity, rings, place = place)
    fun faded(by: Float) = Area(color, opacity * by, rings, place = place)
}

/** Предмет из более новой версии приложения: показать не умеем, но и не теряем. */
class Foreign(val type: Int, val bytes: ByteArray, override val id: UUID, override val place: Place) : InkItem() {
    override val bounds get() = NOWHERE
    override fun at(place: Place) = this
    override fun turned(turn: Turn) = this
    private companion object { val NOWHERE = Box(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE) }
}
