package online.qubiteapp.app.ink.hand

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind

/**
 * Буквы, выученные на конспектах: лежат только на этом планшете, отдельно на каждый аккаунт. Каждого знака — не больше [MOST],
 * новые вытесняют старые: почерк меняется, и программа меняется вместе с ним.
 */
class Bank(private val file: File) {
    /** По порядку письма: за буквой — следующая буква того же слова. */
    var pieces: List<Piece> = load(); private set
    val stamp get() = "${file.length()}:${file.lastModified()}"

    /** Сколько из [learned] оказалось новыми. Та же строка, прочитанная ещё раз, и копии уже выученного не считаются. */
    fun add(learned: List<Piece>): Int {
        val known = pieces.groupBy { it.sign }.mapValues { (_, all) -> all.map { it.shape } }
        val fresh = learned.filter { one -> known[one.sign].orEmpty().none { it.unlike(one.shape) < SAME } }
        if (fresh.isEmpty()) return 0
        val all = pieces + fresh; val left = HashMap<Char, Int>(); val keep = HashSet<Piece>()
        for (one in all.asReversed()) if (left.merge(one.sign, 1, Int::plus)!! <= MOST) keep += one
        pieces = all.filter { it in keep }
        save()
        return fresh.size
    }

    fun forget() { pieces = emptyList(); file.delete() }

    private fun save() {
        file.parentFile?.mkdirs()
        // Сначала рядом, потом на место: оборванная запись не испортит выученное.
        val near = File(file.path + ".new"); near.writeBytes(pack(pieces))
        if (!near.renameTo(file)) { file.delete(); near.renameTo(file) }
    }

    private fun load(): List<Piece> = try { if (file.exists()) unpack(file.readBytes()) else emptyList() } catch (_: IOException) { emptyList() }

    companion object {
        private const val MAGIC = 0x51484E31
        private const val MOST = 24
        private const val XY = 4_000f
        private const val FORCE = 30_000f
        /** Ближе этого — та же самая буква, скопированная или прочитанная второй раз. */
        private const val SAME = .004f

        fun pack(pieces: List<Piece>): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(GZIPOutputStream(bytes)).use { out ->
                out.writeInt(MAGIC); out.writeInt(pieces.size)
                pieces.forEachIndexed { n, one ->
                    out.writeChar(one.sign.code); out.writeChar(one.before.code); out.writeChar(one.after.code); out.writeFloat(one.cost); out.writeFloat(one.gap)
                    out.writeBoolean(one.next != null && one.next === pieces.getOrNull(n + 1))
                    out.writeByte(one.strokes.size)
                    for (s in one.strokes) { out.writeShort(s.count); for (i in s.points.indices) out.writeShort((s.points[i] * (if (i % 4 < 2) XY else if (i % 4 == 2) FORCE else 1f)).toInt().coerceIn(-32_768, 32_767)) }
                }
            }
        }.toByteArray()

        @Throws(IOException::class)
        fun unpack(bytes: ByteArray): List<Piece> = DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes))).use { data ->
            if (data.readInt() != MAGIC) throw IOException("не тот файл")
            val chained = ArrayList<Boolean>()
            val all = List(data.readInt()) {
                val sign = data.readChar(); val before = data.readChar(); val after = data.readChar(); val cost = data.readFloat(); val gap = data.readFloat(); chained += data.readBoolean()
                val strokes = List(data.readByte().toInt()) { InkStroke(PenKind.Pen, 0, .1f, FloatArray(data.readUnsignedShort() * 4) { i -> data.readShort() / (if (i % 4 < 2) XY else if (i % 4 == 2) FORCE else 1f) }) }
                Piece(sign, strokes, Shape.of(strokes, 1f, 0f), true, before, after, cost).also { it.gap = gap }
            }
            for (n in all.indices) if (chained[n]) all[n].next = all.getOrNull(n + 1)
            all
        }
    }
}
