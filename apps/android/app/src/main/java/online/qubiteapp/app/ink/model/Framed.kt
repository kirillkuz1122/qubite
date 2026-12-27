package online.qubiteapp.app.ink.model

import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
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
 * Предмет в рамке: картинка, текст, таблица, карточка, график. В файле — JSON ([toJson]), поэтому новое поле старое
 * приложение просто не заметит.
 */
sealed class Framed : InkItem() {
    abstract val frame: Frame
    final override val bounds: Box by lazy(LazyThreadSafetyMode.PUBLICATION) { frame.box }
    /** Та же вещь, но другая рамка, место или ID. Пустые аргументы — как было. */
    abstract fun copy(frame: Frame = this.frame, place: Place = this.place, id: UUID = UUID.randomUUID()): Framed
    abstract fun toJson(): JSONObject
    final override fun at(place: Place) = copy(place = place)
    override fun turned(turn: Turn): Framed = copy(frame = frame.turned(turn))
}

/** Картинка из файла тетради. [crop] — какая часть видна, в долях 0…1. */
class Picture(
    val file: String, override val frame: Frame, val crop: Box = WHOLE, override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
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

/** Печатный текст. [size] — кегль в единицах листа; [text] понимает `# заголовок`, `**жирный**`, `*курсив*` и списки. */
class TextBox(
    val text: String, val size: Float, val color: Int, override val frame: Frame, val center: Boolean = false,
    override val place: Place = Place(), override val id: UUID = UUID.randomUUID(),
) : Framed() {
    override fun copy(frame: Frame, place: Place, id: UUID) = TextBox(text, size, color, frame, center, place, id)
    fun with(text: String = this.text, size: Float = this.size, color: Int = this.color, center: Boolean = this.center, frame: Frame = this.frame) =
        TextBox(text, size, color, frame, center, place)
    // Буквы растут вместе с рамкой, строки переносятся там же.
    override fun turned(turn: Turn) = TextBox(text, size * turn.scale, color, frame.turned(turn), center, place)
    override fun toJson(): JSONObject = JSONObject().put("text", text).put("size", size.toDouble()).put("color", color).put("center", center)

    companion object {
        /** Обычный кегль: примерно 11 пунктов на бумаге. */
        const val SIZE = 18f
        fun of(o: JSONObject, frame: Frame, place: Place, id: UUID) =
            TextBox(o.getString("text"), o.getDouble("size").toFloat(), o.getInt("color"), frame, o.optBoolean("center"), place, id)
    }
}
