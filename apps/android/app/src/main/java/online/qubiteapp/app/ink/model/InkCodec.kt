package online.qubiteapp.app.ink.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Формат страницы `QINK` версии 2 (docs/engineering/INK_FORMAT.md): подпись и версия, дальше gzip — заголовок со слоями и предметы.
 * Перед каждым предметом его вид и длина: незнакомый вид из новой версии сохраняется как есть. Версию 1 тоже читаем.
 * Координаты — разницами в 1/32 единицы, поэтому точка занимает 4–5 байт до сжатия.
 */
object InkCodec {
    private val MAGIC = "QINK".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 2
    private const val STEP = 32f
    /** Страница больше этого — повреждённый файл, а не конспект. */
    private const val MAX_ITEMS = 1_000_000
    private const val MAX_POINTS = 10_000_000
    private const val MAX_BYTES = 64 * 1024 * 1024

    // Виды от 3 — предметы в рамке, их номера у [Framed].
    private const val STROKE = 1
    private const val AREA = 2
    private const val TEXT = 3
    private const val PICTURE = 4

    /** Дальше — виды из более новых версий: внутри может быть что угодно. */
    private const val LAST_FRAMED = Framed.SCHEME

    // Флаги предмета и штриха.
    private const val LOCKED = 1
    private const val GROUPED = 2
    private const val MACHINE = 4
    private const val GUEST = 8
    private const val SHAPE = 1
    private const val RAW = 2
    private const val LEAN = 4
    private const val PRESS = 8
    private const val NIB = 16

    fun encode(content: Content): ByteArray {
        val bytes = ByteArrayOutputStream()
        bytes.write(MAGIC); bytes.write(VERSION)
        // Сжатие быстрое: лист пишется на диск после каждой паузы пера.
        DataOutputStream(object : GZIPOutputStream(bytes, 8_192) { init { def.setLevel(Deflater.BEST_SPEED) } }.buffered()).use { out ->
            val style = content.style
            val head = JSONObject().put("layers", JSONArray(content.layers.map {
                JSONObject().put("id", it.id).put("name", it.name).put("visible", it.visible).put("opacity", it.opacity.toDouble()).put("locked", it.locked)
            })).put("style", JSONObject().put("step", style.step.toDouble()).put("margin", style.margin.toDouble()).put("tint", style.tint).put("template", style.template))
                .toString().toByteArray()
            out.varint(head.size); out.write(head)
            out.varint(content.items.size)
            val box = ByteArrayOutputStream(); val one = DataOutputStream(box)
            for (item in content.items) {
                box.reset()
                val type = when (item) {
                    is InkStroke -> { one.place(item); one.stroke(item); STROKE }
                    is Area -> { one.place(item); one.area(item); AREA }
                    is Framed -> { one.place(item); one.write(item.toJson().put("frame", item.frame.toJson()).toString().toByteArray()); item.kind }
                    is Foreign -> { one.write(item.bytes); item.type }
                }
                out.writeByte(type); out.varint(box.size()); box.writeTo(out)
            }
        }
        return bytes.toByteArray()
    }

    @Throws(IOException::class)
    fun decode(bytes: ByteArray): Content {
        if (bytes.size < 5 || !bytes.copyOf(4).contentEquals(MAGIC)) throw IOException("не страница Qubite")
        val version = bytes[4].toInt()
        if (version !in 1..VERSION) throw IOException("страница из более новой версии приложения")
        DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes, 5, bytes.size - 5)).buffered()).use { input ->
            val limit = Limit()
            if (version == 1) return Content(List(input.count(MAX_ITEMS)) { input.first(limit) })
            val head = json(input.block(input.count(MAX_BYTES)))
            val layers = try {
                head.getJSONArray("layers").objects().map { Layer(it.getInt("id"), it.getString("name"), it.getBoolean("visible"), it.getDouble("opacity").toFloat(), it.getBoolean("locked")) }
            } catch (error: JSONException) { throw IOException("заголовок страницы повреждён", error) }
            val style = head.optJSONObject("style")?.let { PageStyle(it.optDouble("step", .0).toFloat(), it.optDouble("margin", .0).toFloat(), it.optInt("tint"), it.optString("template")) } ?: PageStyle.PLAIN
            val items = List(input.count(MAX_ITEMS)) {
                val type = input.readUnsignedByte()
                val body = input.block(input.count(MAX_BYTES))
                val one = DataInputStream(ByteArrayInputStream(body))
                val id = UUID(one.readLong(), one.readLong()); val place = one.place()
                when (type) {
                    STROKE -> one.stroke(id, place, limit)
                    AREA -> one.area(id, place, limit)
                    else -> framed(type, one.readBytes(), id, place) ?: Foreign(type, body, id, place)
                }
            }
            return Content(items, layers.ifEmpty { Layer.START }, style)
        }
    }

    // ------------------------------------------------------------ предметы

    private fun DataOutputStream.place(item: InkItem) {
        writeLong(item.id.mostSignificantBits); writeLong(item.id.leastSignificantBits)
        val group = item.place.group
        writeByte((if (item.place.locked) LOCKED else 0) or (if (group != null) GROUPED else 0) or when (item.place.by) { By.Hand -> 0; By.Machine -> MACHINE; By.Guest -> GUEST })
        writeInt(item.place.layer); writeLong(item.place.born)
        if (group != null) { writeLong(group.mostSignificantBits); writeLong(group.leastSignificantBits) }
    }
    private fun DataInputStream.place(): Place {
        val flags = readUnsignedByte(); val layer = readInt(); val born = readLong()
        return Place(layer, if (flags and GROUPED != 0) UUID(readLong(), readLong()) else null, flags and LOCKED != 0, born, if (flags and MACHINE != 0) By.Machine else if (flags and GUEST != 0) By.Guest else By.Hand)
    }

    private fun DataOutputStream.stroke(s: InkStroke) {
        val raw = s.raw
        writeByte(s.pen.code); writeByte((if (s.shape) SHAPE else 0) or (if (raw != null) RAW else 0) or (if (s.lean != null) LEAN else 0) or (if (s.press != null) PRESS else 0) or (if (s.nib != 0f) NIB else 0))
        writeInt(s.color); writeFloat(s.size); writeByte(share(s.opacity)); writeFloat(s.zoom)
        varint(s.count)
        var px = 0; var py = 0; var pt = 0
        for (i in 0 until s.count) {
            val x = step(s.x(i)); val y = step(s.y(i)); val t = s.time(i).roundToInt()
            zigzag(x - px); zigzag(y - py)
            writeByte(share(s.pressure(i)))
            varint((t - pt).coerceAtLeast(0))
            // Рука — разницей от сглаженной линии: она рядом, и числа малы.
            if (raw != null) { zigzag(step(raw[i * 2]) - x); zigzag(step(raw[i * 2 + 1]) - y) }
            px = x; py = y; pt = maxOf(pt, t)
        }
        // Наклон, нажим руки и поворот кончика — после всех точек: приложение постарше их просто не дочитает.
        s.lean?.let { lean ->
            varint(lean.size / 2); var last = 0
            for (i in lean.indices step 2) { val t = lean[i].roundToInt().coerceAtLeast(last); varint(t - last); writeByte(share(lean[i + 1])); last = t }
        }
        s.press?.let { press -> for (i in 0 until s.count) writeByte(share(press[i])) }
        if (s.nib != 0f) writeFloat(s.nib)
    }
    private fun DataInputStream.stroke(id: UUID, place: Place, limit: Limit): InkStroke {
        val pen = PenKind.of(readUnsignedByte()); val flags = readUnsignedByte()
        val color = readInt(); val size = readFloat(); val opacity = readUnsignedByte() / 255f; val zoom = readFloat()
        val n = limit.take(varint())
        val points = FloatArray(n * InkStroke.STRIDE)
        val raw = if (flags and RAW != 0) FloatArray(n * 2) else null
        var x = 0; var y = 0; var t = 0
        for (i in 0 until n) {
            x += zigzag(); y += zigzag()
            val pressure = readUnsignedByte() / 255f
            t += varint()
            points.put(i, x, y, pressure, t)
            if (raw != null) { raw[i * 2] = (x + zigzag()) / STEP; raw[i * 2 + 1] = (y + zigzag()) / STEP }
        }
        val lean = if (flags and LEAN != 0) FloatArray(limit.take(varint()) * 2) else null
        if (lean != null) { var at = 0; for (i in lean.indices step 2) { at += varint(); lean[i] = at.toFloat(); lean[i + 1] = readUnsignedByte() / 255f } }
        val press = if (flags and PRESS != 0) FloatArray(n) { readUnsignedByte() / 255f } else null
        return InkStroke(pen, color, size, points, flags and SHAPE != 0, id, place, opacity, raw, zoom, lean, press, if (flags and NIB != 0) readFloat() else 0f)
    }

    /** Штрих версии 1: без слоя, времени и исходной линии. */
    private fun DataInputStream.first(limit: Limit): InkStroke {
        val id = UUID(readLong(), readLong())
        val pen = PenKind.of(readUnsignedByte()); val flags = readUnsignedByte()
        val color = readInt(); val size = readFloat()
        val n = limit.take(varint())
        val points = FloatArray(n * InkStroke.STRIDE)
        var x = 0; var y = 0; var t = 0
        for (i in 0 until n) {
            x += zigzag(); y += zigzag()
            val pressure = readUnsignedByte() / 255f
            t += varint()
            points.put(i, x, y, pressure, t)
        }
        return InkStroke(pen, color, size, points, flags and SHAPE != 0, id)
    }

    private fun DataOutputStream.area(a: Area) {
        writeInt(a.color); writeByte(share(a.opacity)); varint(a.rings.size)
        for (ring in a.rings) {
            varint(ring.size / 2)
            var px = 0; var py = 0
            for (i in 0 until ring.size / 2) { val x = step(ring[i * 2]); val y = step(ring[i * 2 + 1]); zigzag(x - px); zigzag(y - py); px = x; py = y }
        }
    }
    private fun DataInputStream.area(id: UUID, place: Place, limit: Limit): Area {
        val color = readInt(); val opacity = readUnsignedByte() / 255f
        val rings = List(count(MAX_ITEMS)) {
            val ring = FloatArray(limit.take(varint()) * 2)
            var x = 0; var y = 0
            for (i in ring.indices step 2) { x += zigzag(); y += zigzag(); ring[i] = x / STEP; ring[i + 1] = y / STEP }
            ring
        }
        return Area(color, opacity, rings, id, place)
    }

    private fun framed(type: Int, bytes: ByteArray, id: UUID, place: Place): Framed? =
        if (type !in Framed.TEXT..LAST_FRAMED) null else try { Framed.of(type, json(bytes), place, id) } catch (error: JSONException) { throw IOException("предмет повреждён", error) }

    private fun json(bytes: ByteArray) = try { JSONObject(String(bytes)) } catch (error: JSONException) { throw IOException("страница повреждена", error) }

    // ------------------------------------------------------------ числа

    /** Сколько точек ещё можно прочитать: повреждённый файл не должен съесть память. */
    private class Limit(private var left: Int = MAX_POINTS) {
        fun take(n: Int): Int { if (n !in 0..left) throw IOException("неверное число точек"); left -= n; return n }
    }

    private fun FloatArray.put(i: Int, x: Int, y: Int, pressure: Float, time: Int) {
        val at = i * InkStroke.STRIDE
        this[at] = x / STEP; this[at + 1] = y / STEP; this[at + 2] = pressure; this[at + 3] = time.toFloat()
    }
    private fun step(value: Float) = (value * STEP).roundToInt()
    private fun share(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()

    private fun DataOutputStream.varint(value: Int) {
        var rest = value
        while (rest and 0x7f.inv() != 0) { writeByte(rest and 0x7f or 0x80); rest = rest ushr 7 }
        writeByte(rest)
    }
    private fun DataOutputStream.zigzag(value: Int) = varint(value shl 1 xor (value shr 31))
    private fun DataInputStream.varint(): Int {
        var result = 0; var shift = 0
        while (true) {
            val byte = readUnsignedByte()
            result = result or (byte and 0x7f shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift > 28) throw IOException("неверное число")
        }
    }
    private fun DataInputStream.zigzag(): Int = varint().let { it ushr 1 xor -(it and 1) }
    private fun DataInputStream.count(max: Int) = varint().also { if (it !in 0..max) throw IOException("неверное число предметов") }
    private fun DataInputStream.block(size: Int) = ByteArray(size).also { readFully(it) }
}
