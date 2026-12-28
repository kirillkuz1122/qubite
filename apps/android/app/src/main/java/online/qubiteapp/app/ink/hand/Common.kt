package online.qubiteapp.app.ink.hand

/**
 * Как русские буквы и цифры пишут разные люди: по этим формам узнаются буквы человека, пока его собственных ещё нет. Писать ими
 * нельзя — самих штрихов здесь не осталось. Из набора «Russian Handwritings Tracked» (Dmitry Iatsenko, Konstantin Smirnov,
 * doi.org/10.17632/3h6h5d7xg2.2, CC BY 4.0): отобраны самые разные начертания, приведены к высоте строчной буквы.
 */
object Common {
    /** Подряд: знак (два байта) и форма ([Shape.pack]). */
    fun read(bytes: ByteArray): Map<Char, List<Shape>> {
        val out = HashMap<Char, ArrayList<Shape>>(); val step = Shape.SIZE + 2
        for (at in 0..bytes.size - step step step) out.getOrPut(((bytes[at].toInt() and 255) shl 8 or (bytes[at + 1].toInt() and 255)).toChar()) { ArrayList() } += Shape.unpack(bytes, at + 2)
        return out
    }
    fun write(all: Map<Char, List<Shape>>): ByteArray = all.flatMap { (sign, forms) -> forms.map { byteArrayOf((sign.code shr 8).toByte(), sign.code.toByte()) + it.pack() } }.fold(ByteArray(0)) { sum, one -> sum + one }
}
