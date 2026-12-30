package online.qubiteapp.app.ink.screen

import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Plot
import online.qubiteapp.app.ink.math.readable

/**
 * Чистые преобразования выделенного текста: строки — в клетки таблицы, формулы — в кривые графика.
 * Ничего не знает о листе и Compose, поэтому проверяется обычными тестами.
 */
object Transforms {
    private val GAP = Regex("\\s{2,}")
    private val BULLET = Regex("^\\s*(?:#{1,6}\\s+|[-*•]\\s+|\\d+[.)]\\s+)")
    private val SEPARATOR = Regex("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?$")
    private val WORD = Regex("[\\p{L}]{3,}")
    private val FUNCTIONS = setOf(
        "sqrt", "cbrt", "sin", "cos", "tan", "tg", "ctg", "asin", "acos", "atan",
        "arcsin", "arccos", "arctg", "ln", "log", "lg", "exp", "abs", "sign", "floor", "ceil",
    )

    /** Строки текста, разложенные по клеткам таблицы; null — строк меньше двух или текста нет. */
    fun tableRows(text: String): List<List<String>>? {
        val rows = text.replace("\r\n", "\n").replace('\r', '\n').lines().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty() || SEPARATOR.matches(line)) return@mapNotNull null
            BULLET.replace(line, "").trim().takeIf { it.isNotEmpty() }
        }
        if (rows.size < 2) return null
        val cells = when {
            rows.any { '|' in it } -> rows.map(::splitPipes)
            rows.any { '\t' in it } -> rows.map { it.split('\t').map(String::trim) }
            rows.any { ';' in it } -> rows.map { it.split(';').map(String::trim) }
            rows.any { ',' in it } -> rows.map { it.split(',').map(String::trim) }
            rows.any { GAP.containsMatchIn(it) } -> rows.map { it.split(GAP).map(String::trim) }
            else -> rows.map { it.split(Regex("\\s+")).map(String::trim) }
        }.map { row -> row.map { it.replace("**", "").trim() } }
        val width = cells.maxOfOrNull { it.size } ?: 0
        if (width == 0) return null
        return cells.map { row -> List(width) { row.getOrElse(it) { "" } } }
    }

    private fun splitPipes(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.drop(1)
        if (s.endsWith("|")) s = s.dropLast(1)
        return s.split('|').map(String::trim)
    }

    /** Формулы для графика среди строк или через «;», в порядке написания, без повторов. */
    fun formulas(text: String): List<String> = text.replace("\r\n", "\n").split('\n', ';')
        .map(::cleanFormula)
        .filter { it.isNotEmpty() && looksLikeFormula(it) }
        .distinct()
        .take(5)

    /** Похоже ли на формулу для графика, а не на обычную фразу. */
    fun looksLikeFormula(raw: String): Boolean {
        val line = cleanFormula(raw)
        if (line.isEmpty() || line.length > 160) return false
        if (line.count { it == '=' } > 1) return false
        if (WORD.findAll(line).any { it.value.lowercase() !in FUNCTIONS }) return false
        if (line.none { it.isLetter() }) return false
        val signal = '=' in line || line.any { it.isDigit() } || line.any { it in "^²³√·×÷*/" } || Regex("\\p{L}\\w*\\s*\\(").containsMatchIn(line)
        if (!signal) return false
        return try { Plot.of(line); true } catch (_: ExprError) { false } catch (_: RuntimeException) { false }
    }

    private fun cleanFormula(raw: String): String = readable(raw.trim().trim('`').trim('$').replace("**", "").trim()).trim()
}
