package online.qubiteapp.app.ink.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt

/**
 * Формат страницы `QINK` версии 1 (docs/engineering/INK_FORMAT.md): подпись и версия, дальше gzip.
 * Координаты — разницами в 1/32 единицы, поэтому точка занимает 4–5 байт до сжатия.
 */
object InkCodec {
    private val MAGIC = "QINK".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    private const val STEP = 32f
    private const val SHAPE = 1
    /** Страница больше этого — повреждённый файл, а не конспект. */
    private const val MAX_STROKES = 1_000_000
    private const val MAX_POINTS = 5_000_000

    fun encode(strokes: List<InkStroke>): ByteArray {
        val bytes = ByteArrayOutputStream()
        bytes.write(MAGIC); bytes.write(VERSION)
        DataOutputStream(GZIPOutputStream(bytes)).use { out ->
            out.varint(strokes.size)
            for (s in strokes) {
                out.writeLong(s.id.mostSignificantBits); out.writeLong(s.id.leastSignificantBits)
                out.writeByte(s.pen.code); out.writeByte(if (s.shape) SHAPE else 0)
                out.writeInt(s.color); out.writeFloat(s.size)
                out.varint(s.count)
                var px = 0; var py = 0; var pt = 0
                for (i in 0 until s.count) {
                    val x = (s.x(i) * STEP).roundToInt(); val y = (s.y(i) * STEP).roundToInt(); val t = s.time(i).roundToInt()
                    out.zigzag(x - px); out.zigzag(y - py)
                    out.writeByte((s.pressure(i).coerceIn(0f, 1f) * 255f).roundToInt())
                    out.varint((t - pt).coerceAtLeast(0))
                    px = x; py = y; pt = maxOf(pt, t)
                }
            }
        }
        return bytes.toByteArray()
    }

    @Throws(IOException::class)
    fun decode(bytes: ByteArray): List<InkStroke> {
        if (bytes.size < 5 || !bytes.copyOf(4).contentEquals(MAGIC)) throw IOException("не страница Qubite")
        if (bytes[4].toInt() != VERSION) throw IOException("страница из более новой версии приложения")
        DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes, 5, bytes.size - 5)).buffered()).use { input ->
            val count = input.varint()
            if (count !in 0..MAX_STROKES) throw IOException("неверное число штрихов")
            var total = 0
            return List(count) {
                val id = UUID(input.readLong(), input.readLong())
                val pen = PenKind.of(input.readUnsignedByte())
                val flags = input.readUnsignedByte()
                val color = input.readInt(); val size = input.readFloat()
                val n = input.varint()
                total += n
                if (n < 0 || total !in 0..MAX_POINTS) throw IOException("неверное число точек")
                val points = FloatArray(n * InkStroke.STRIDE)
                var x = 0; var y = 0; var t = 0
                for (i in 0 until n) {
                    x += input.zigzag(); y += input.zigzag()
                    val pressure = input.readUnsignedByte() / 255f
                    t += input.varint()
                    val at = i * InkStroke.STRIDE
                    points[at] = x / STEP; points[at + 1] = y / STEP; points[at + 2] = pressure; points[at + 3] = t.toFloat()
                }
                InkStroke(pen, color, size, points, flags and SHAPE != 0, id)
            }
        }
    }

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
}
