package online.qubiteapp.app.ink.model

import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.math.Span
import org.json.JSONArray
import org.json.JSONObject

/** Прямоугольник, который можно повернуть: середина, размеры, угол в радианах. */
data class Frame(val cx: Float, val cy: Float, val width: Float, val height: Float, val angle: Float = 0f) {
    /** Охватывающая рамка без наклона. */
    val box: Box get() {
        val c = abs(cos(angle)); val s = abs(sin(angle))
        val w = width * c + height * s; val h = width * s + height * c
        return Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }
    /** Углы по кругу: x, y, x, y… */
    val corners: FloatArray get() {
        val c = cos(angle); val s = sin(angle)
        return FloatArray(8) { i -> val dx = if (i / 2 == 1 || i / 2 == 2) width / 2 else -width / 2; val dy = if (i / 2 >= 2) height / 2 else -height / 2; if (i % 2 == 0) cx + dx * c - dy * s else cy + dx * s + dy * c }
    }
    fun turned(t: Turn) = Frame(t.x(cx, cy), t.y(cx, cy), width * t.scale, height * t.scale, angle + t.angle)
    /** Точка листа — в долях рамки: 0…1 по ширине и высоте. */
    fun inside(x: Float, y: Float): Pair<Float, Float> {
        val dx = x - cx; val dy = y - cy; val c = cos(-angle); val s = sin(-angle)
        return (dx * c - dy * s) / width + .5f to (dx * s + dy * c) / height + .5f
    }
    fun contains(x: Float, y: Float, by: Float = 0f): Boolean {
        val (u, v) = inside(x, y)
        return u * width in -by..width + by && v * height in -by..height + by
    }
    /** Рамка вместе с полями вокруг неё; поля повёрнуты вместе с ней. */
    fun around(left: Float, top: Float, right: Float, bottom: Float): Box {
        val c = cos(angle); val s = sin(angle); val dx = (right - left) / 2; val dy = (bottom - top) / 2
        return Frame(cx + dx * c - dy * s, cy + dx * s + dy * c, width + left + right, height + top + bottom, angle).box
    }
    /** Та же левая верхняя точка, другой размер: текст стал длиннее. */
    fun resized(width: Float, height: Float): Frame {
        val c = cos(angle); val s = sin(angle)
        val dx = (width - this.width) / 2; val dy = (height - this.height) / 2
        return Frame(cx + dx * c - dy * s, cy + dx * s + dy * c, width, height, angle)
    }
    fun toJson() = JSONArray(listOf(cx, cy, width, height, angle).map { it.toDouble() })

    companion object {
        fun of(box: Box) = Frame(box.cx, box.cy, box.width, box.height)
        fun of(a: JSONArray) = Frame(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getDouble(3).toFloat(), a.getDouble(4).toFloat())
    }
}

/**
 * Предмет в рамке: картинка, текст, таблица, карточка, лента, график, схема. В файле — JSON ([toJson]), поэтому новое поле старое
 * приложение просто не заметит.
 */
sealed class Framed : InkItem() {
    abstract val frame: Frame
    /** Вид в файле страницы: номера не менять. */
    abstract val kind: Int
    final override val bounds: Box by lazy(LazyThreadSafetyMode.PUBLICATION) { drawn }
    /** Всё, что закрашивает предмет: у графика подписи стоят и за рамкой. */
    protected open val drawn: Box get() = frame.box
    /** Та же вещь, но другая рамка, место или ID. Пустые аргументы — как было. */
    abstract fun copy(frame: Frame = this.frame, place: Place = this.place, id: UUID = UUID.randomUUID()): Framed
    abstract fun toJson(): JSONObject
    final override fun at(place: Place) = copy(place = place)
    override fun turned(turn: Turn): Framed = copy(frame = frame.turned(turn))
    /** Файлы тетради, без которых предмет не показать. */
    open val files: List<String> get() = emptyList()

    companion object {
        const val TEXT = 3
        const val PICTURE = 4
        const val TABLE = 5
        const val CARD = 6
        const val TAPE = 7
        const val GRAPH = 8
        const val SCHEME = 9

        /** null — вид из более новой версии приложения. */
        fun of(kind: Int, o: JSONObject, place: Place, id: UUID): Framed? {
            val frame = Frame.of(o.getJSONArray("frame"))
            return when (kind) {
                TEXT -> TextBox.of(o, frame, place, id)
                PICTURE -> Picture.of(o, frame, place, id)
                TABLE -> Table.of(o, frame, place, id)
                CARD -> Card.of(o, frame, place, id)
                TAPE -> Tape(o.getInt("color"), o.optBoolean("open"), frame, place, id)
                GRAPH -> Graph.of(o, frame, place, id)
                SCHEME -> Scheme.of(o, frame, place, id)
                else -> null
            }
        }
    }
}

/** Картинка из файла тетради. [crop] — какая часть видна, в долях 0…1. */
class Picture(
    val file: String, override val frame: Frame, val crop: Box = WHOLE, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    override val kind get() = PICTURE
    override val files get() = listOf(file)
    override fun copy(frame: Frame, place: Place, id: UUID) = Picture(file, frame, crop, place, id)
    fun cropped(frame: Frame, crop: Box) = Picture(file, frame, crop, place)
    override fun toJson(): JSONObject = JSONObject().put("file", file).put("crop", JSONArray(listOf(crop.left, crop.top, crop.right, crop.bottom).map { it.toDouble() }))

    companion object {
        val WHOLE = Box(0f, 0f, 1f, 1f)
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID): Picture {
            val c = o.getJSONArray("crop")
            return Picture(o.getString("file"), frame, Box(c.getDouble(0).toFloat(), c.getDouble(1).toFloat(), c.getDouble(2).toFloat(), c.getDouble(3).toFloat()), place, id)
        }
    }
}

/**
 * Печатный текст. [size] — кегль в единицах листа; [text] понимает `# заголовок`, `**жирный**`, `*курсив*` и списки. [font] — ключ
 * шрифта (пусто — обычный), [hollow] — одни контуры букв.
 */
class TextBox(
    val text: String, val size: Float, val color: Int, override val frame: Frame, val center: Boolean = false,
    override val place: Place = Place(), override val id: UUID = UUID.randomUUID(), val font: String = "", val hollow: Boolean = false,
) : Framed() {
    override val kind get() = TEXT
    override fun copy(frame: Frame, place: Place, id: UUID) = TextBox(text, size, color, frame, center, place, id, font, hollow)
    fun with(text: String = this.text, size: Float = this.size, color: Int = this.color, center: Boolean = this.center, frame: Frame = this.frame, font: String = this.font, hollow: Boolean = this.hollow) =
        TextBox(text, size, color, frame, center, place, font = font, hollow = hollow)
    // Буквы растут вместе с рамкой, строки переносятся там же.
    override fun turned(turn: Turn) = TextBox(text, size * turn.scale, color, frame.turned(turn), center, place, font = font, hollow = hollow)
    override fun toJson(): JSONObject = JSONObject().put("text", text).put("size", size.toDouble()).put("color", color).put("center", center).apply { if (font.isNotEmpty()) put("font", font); if (hollow) put("hollow", true) }

    companion object {
        /** Обычный кегль: примерно 11 пунктов на бумаге. */
        const val SIZE = 18f
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID) =
            TextBox(o.getString("text"), o.getDouble("size").toFloat(), o.getInt("color"), frame, o.optBoolean("center"), place, id, o.optString("font"), o.optBoolean("hollow"))
    }
}

/**
 * Таблица. [widths] и [heights] — доли рамки, [size] — кегль, [head] — первая строка — заголовок. Пустые клетки — место для
 * письма от руки.
 */
class Table(
    val cells: List<List<String>>, val widths: List<Float>, val heights: List<Float>, val size: Float, val color: Int, val head: Boolean,
    override val frame: Frame, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    override val kind get() = TABLE
    val rows get() = cells.size
    val columns get() = widths.size
    override fun copy(frame: Frame, place: Place, id: UUID) = Table(cells, widths, heights, size, color, head, frame, place, id)
    override fun turned(turn: Turn) = Table(cells, widths, heights, size * turn.scale, color, head, frame.turned(turn), place)
    fun painted(color: Int) = Table(cells, widths, heights, size, color, head, frame, place)
    override fun toJson(): JSONObject = JSONObject().put("cells", JSONArray(cells.map { JSONArray(it) })).put("widths", JSONArray(widths.map { it.toDouble() }))
        .put("heights", JSONArray(heights.map { it.toDouble() })).put("size", size.toDouble()).put("color", color).put("head", head)

    companion object {
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID): Table {
            fun JSONArray.floats() = List(length()) { getDouble(it).toFloat() }
            val widths = o.getJSONArray("widths").floats(); val heights = o.getJSONArray("heights").floats()
            val cells = o.getJSONArray("cells").let { all -> List(all.length()) { r -> all.getJSONArray(r).let { row -> List(widths.size) { c -> row.optString(c) } } } }
            if (cells.isEmpty() || widths.isEmpty() || heights.size != cells.size) throw org.json.JSONException("таблица не сходится")
            return Table(cells, widths, heights, o.getDouble("size").toFloat(), o.getInt("color"), o.optBoolean("head"), frame, place, id)
        }
    }
}

/** Ссылка или видео карточкой. [picture] — картинка из файлов тетради, [film] — видео по этой ссылке, [mate] — это документ, дело или рисунок из Qubite. */
class Card(
    val url: String, val title: String, val note: String, val picture: String, val film: Boolean,
    override val frame: Frame, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(), val mate: Mate? = null,
) : Framed() {
    override val kind get() = CARD
    override val files get() = if (picture.isEmpty()) emptyList() else listOf(picture)
    override fun copy(frame: Frame, place: Place, id: UUID) = Card(url, title, note, picture, film, frame, place, id, mate)
    /** Карточка узнала новое. ID прежний: для отмены и слияния это тот же предмет. */
    fun known(title: String, note: String, mate: Mate, frame: Frame) = Card(url, title, note, picture, film, frame, place, id, mate)
    override fun toJson(): JSONObject = JSONObject().put("url", url).put("title", title).put("note", note).put("picture", picture).put("film", film).apply { if (mate != null) put("mate", mate.toJson()) }

    companion object {
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID) =
            Card(o.getString("url"), o.optString("title"), o.optString("note"), o.optString("picture"), o.optBoolean("film"), frame, place, id, o.optJSONObject("mate")?.let(Mate::of))
    }
}

/** Лента поверх написанного: закрывает ответ. Коснулся — открылась ([open]), ещё раз — закрылась. */
class Tape(
    val color: Int, val open: Boolean, override val frame: Frame, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    override val kind get() = TAPE
    override fun copy(frame: Frame, place: Place, id: UUID) = Tape(color, open, frame, place, id)
    fun opened(open: Boolean) = Tape(color, open, frame, place)
    fun painted(color: Int) = Tape(color, open, frame, place)
    override fun toJson(): JSONObject = JSONObject().put("color", color).put("open", open)
}

/** График: сами формулы, а не картинка, поэтому числа в них можно двигать. */
class Graph(
    val curves: List<Curve>, val params: List<Param>, val span: Span,
    override val frame: Frame, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    /** [text] — запись формулы, [x] — от какой буквы график. */
    data class Curve(val text: String, val color: Int, val x: String = "x")
    data class Param(val name: String, val value: Double, val from: Double, val to: Double)

    val values: Map<String, Double> get() = params.associate { it.name to it.value }
    override val kind get() = GRAPH
    /** Кегль подписей — от размера графика, но на маленьком всё равно читается. */
    val em get() = (minOf(frame.width, frame.height) * .042f).coerceIn(9f, 22f)
    // Числа осей выходят за край на кегль, под рамкой — формулы и параметры, по строке.
    override val drawn: Box get() {
        val rows = curves.size + if (params.isEmpty()) 0 else 1
        val longest = maxOf(curves.maxOfOrNull { it.text.length } ?: 0, params.sumOf { it.name.length + 12 }) * em * .7f
        return frame.around(em, em, maxOf(em, longest - frame.width), em * (.8f + 1.45f * rows))
    }
    override fun copy(frame: Frame, place: Place, id: UUID) = Graph(curves, params, span, frame, place, id)
    fun with(curves: List<Curve> = this.curves, params: List<Param> = this.params, span: Span = this.span) = Graph(curves, params, span, frame, place)
    override fun toJson(): JSONObject = JSONObject()
        .put("curves", JSONArray(curves.map { JSONObject().put("text", it.text).put("color", it.color).put("x", it.x) }))
        .put("params", JSONArray(params.map { JSONObject().put("name", it.name).put("value", it.value).put("from", it.from).put("to", it.to) }))
        .put("span", JSONArray(listOf(span.x0, span.x1, span.y0, span.y1)))

    companion object {
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID): Graph {
            val s = o.getJSONArray("span")
            return Graph(o.getJSONArray("curves").objects().map { Curve(it.getString("text"), it.getInt("color"), it.optString("x").ifEmpty { "x" }) },
                o.getJSONArray("params").objects().map { Param(it.getString("name"), it.getDouble("value"), it.getDouble("from"), it.getDouble("to")) },
                Span(s.getDouble(0), s.getDouble(1), s.getDouble(2), s.getDouble(3)), frame, place, id)
        }
    }
}

/** Схема: блоки и связи между ними. Блок подвинули — стрелки тянутся следом, потому что связь помнит блоки, а не точки. */
class Scheme(
    val nodes: List<Node>, val links: List<Link>, val size: Float, val color: Int,
    override val frame: Frame, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    enum class Shape(val key: String, val title: String) { Rect("rect", "Прямоугольник"), Round("round", "Скруглённый"), Diamond("diamond", "Ромб"), Circle("circle", "Круг"), Text("text", "Подпись"); companion object { fun of(key: String) = entries.firstOrNull { it.key == key } ?: Rect } }
    /** [box] — в долях рамки схемы. */
    data class Node(val id: String, val text: String, val shape: Shape, val box: Box)
    data class Link(val from: String, val to: String, val text: String = "", val arrow: Boolean = true)

    override val kind get() = SCHEME
    override fun copy(frame: Frame, place: Place, id: UUID) = Scheme(nodes, links, size, color, frame, place, id)
    override fun turned(turn: Turn) = Scheme(nodes, links, size * turn.scale, color, frame.turned(turn), place)
    fun painted(color: Int) = Scheme(nodes, links, size, color, frame, place)
    override fun toJson(): JSONObject = JSONObject().put("size", size.toDouble()).put("color", color)
        .put("nodes", JSONArray(nodes.map { JSONObject().put("id", it.id).put("text", it.text).put("shape", it.shape.key).put("box", JSONArray(listOf(it.box.left, it.box.top, it.box.right, it.box.bottom).map { v -> v.toDouble() })) }))
        .put("links", JSONArray(links.map { JSONObject().put("from", it.from).put("to", it.to).put("text", it.text).put("arrow", it.arrow) }))

    companion object {
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID) = Scheme(
            o.getJSONArray("nodes").objects().map { n -> val b = n.getJSONArray("box"); Node(n.getString("id"), n.optString("text"), Shape.of(n.optString("shape")), Box(b.getDouble(0).toFloat(), b.getDouble(1).toFloat(), b.getDouble(2).toFloat(), b.getDouble(3).toFloat())) },
            o.getJSONArray("links").objects().map { Link(it.getString("from"), it.getString("to"), it.optString("text"), it.optBoolean("arrow", true)) },
            o.getDouble("size").toFloat(), o.getInt("color"), frame, place, id)
    }
}
