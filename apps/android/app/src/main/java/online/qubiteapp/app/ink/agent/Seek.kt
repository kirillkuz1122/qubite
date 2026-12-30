package online.qubiteapp.app.ink.agent

import online.qubiteapp.app.ink.model.Box

/** Строка на листе: что в ней написано и где она стоит. */
class Said(val text: String, val box: Box)

/**
 * Где на листе эти слова. Нейт повторяет написанное почти точно, но рукопись прочитана программой, а слова переходят со строки на
 * строку: ищем самое похожее место подряд идущих строк, а знаки и пробелы не в счёт.
 */
object Seek {
    /** Одна рамка на каждую задетую строку. Пусто — такого на листе нет. */
    fun find(phrase: String, lines: List<Said>): List<Box> {
        val key = phrase.mapNotNull(::plain); if (key.size < 2) return emptyList()
        // Весь лист подряд: знак, строка и место в ней.
        val signs = ArrayList<Char>(); val row = ArrayList<Int>(); val at = ArrayList<Int>()
        for ((n, line) in lines.withIndex()) for ((i, c) in line.text.withIndex()) plain(c)?.let { signs += it; row += n; at += i }
        if (signs.isEmpty()) return emptyList()
        // Сколько знаков поправить, чтобы начало фразы совпало с куском, который кончается здесь, и где этот кусок начался.
        var cost = IntArray(signs.size + 1); var from = IntArray(signs.size + 1) { it }
        for (k in key.indices) {
            val next = IntArray(cost.size); val start = IntArray(cost.size); next[0] = k + 1
            for (j in 1 until cost.size) {
                val same = cost[j - 1] + if (key[k] == signs[j - 1]) 0 else 1; val lost = cost[j] + 1; val extra = next[j - 1] + 1
                if (same <= lost && same <= extra) { next[j] = same; start[j] = from[j - 1] } else if (lost <= extra) { next[j] = lost; start[j] = from[j] } else { next[j] = extra; start[j] = start[j - 1] }
            }
            cost = next; from = start
        }
        val most = if (key.size < 5) 0 else key.size / 4
        val end = (1 until cost.size).filter { cost[it] <= most && from[it] < it }.minByOrNull { cost[it] * 4 + if (whole(lines, row[from[it]], at[from[it]], row[it - 1], at[it - 1])) 0 else 3 } ?: return emptyList()
        val first = from[end]; val last = end - 1
        // Одна-две буквы посреди чужого слова — не то, что искали.
        if (key.size < 5 && !whole(lines, row[first], at[first], row[last], at[last])) return emptyList()
        return (row[first]..row[last]).mapNotNull { n ->
            val text = lines[n].text; val b = lines[n].box; if (text.isBlank()) return@mapNotNull null
            var a = if (n == row[first]) at[first] else 0; var z = if (n == row[last]) at[last] else text.lastIndex
            // Слово — целиком: маркер не останавливается посреди него.
            while (a > 0 && text[a - 1].isLetterOrDigit()) a--
            while (z < text.lastIndex && text[z + 1].isLetterOrDigit()) z++
            val long = text.trimEnd().length.toFloat()
            Box(b.left + b.width * a / long, b.top, b.left + b.width * minOf(1f, (z + 1) / long), b.bottom)
        }
    }

    /** От [a] в строке [rowA] до [z] в строке [rowZ] — целые слова (без обрыва посреди слова). */
    private fun whole(lines: List<Said>, rowA: Int, a: Int, rowZ: Int, z: Int): Boolean {
        val first = lines[rowA].text; val last = lines[rowZ].text
        return (a == 0 || !first[a - 1].isLetterOrDigit()) && (z == last.lastIndex || !last[z + 1].isLetterOrDigit())
    }

    /** Знак, каким его сравниваем; null — не в счёт. */
    private fun plain(c: Char): Char? {
        val up = "⁰¹²³⁴⁵⁶⁷⁸⁹".indexOf(c); val low = "₀₁₂₃₄₅₆₇₈₉".indexOf(c)
        return if (up >= 0) '0' + up else if (low >= 0) '0' + low else if (c.isLetterOrDigit()) c.lowercaseChar().let { if (it == 'ё') 'е' else it } else if (c in "=+/<>√") c else null
    }
}
