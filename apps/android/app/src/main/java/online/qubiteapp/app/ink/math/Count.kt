package online.qubiteapp.app.ink.math

/** Что допишет калькулятор на листе после «=». */
object Count {
    /**
     * Ответ к записи «12·8 =»: «96»; null — считать нечего. [known] — чему равны буквы. Перед примером может стоять имя: «S = 5·3 =», —
     * а в той же строке и значение буквы: «x = 5; 2x + 2 =».
     */
    fun answer(text: String, known: Map<String, Double> = emptyMap()): String? {
        if (';' in text) return answer(text.substringAfterLast(';'), known + (givens(text.substringBeforeLast(';')) ?: return null))
        val body = text.trim().trimEnd('=', '?', ' ').substringAfterLast('=').trim().trimEnd('.')
        if (body.isEmpty() || body.length > 120) return null
        // Одно число — не пример; одна известная буква — вопрос, чему она равна.
        if (NUMBER.matches(body)) return null
        try {
            val expr = Expr.parse(body, known.keys); val names = expr.names()
            if (names.all { it in known }) {
                if (names.isEmpty() && body.none { it in SIGNS }) return null
                val value = expr.value(known)
                return if (value.isNaN() || value.isInfinite()) null else Units.show(round(value), 6)
            }
        } catch (_: ExprError) {}
        // С единицами: «2 кг · 9,8 м/с²».
        return if (body.any(Char::isDigit) && body.any { it in SIGNS }) Solve.line(body)?.substringAfterLast(" = ") else null
    }

    /** «x = 5», «v₀ = 2,5»: имя — таким, каким его видит разобранная формула ([Expr.names]), — и число; null — это не определение. */
    fun given(text: String): Pair<String, Double>? {
        val m = GIVEN.matchEntire(text.trim().trimEnd('.', ',', ';')) ?: return null
        return plainMath(m.groupValues[1]) to (m.groupValues[2].replace(',', '.').replace('−', '-').replace(" ", "").toDoubleOrNull() ?: return null)
    }

    /** Чему равна буква «m», тому же и «M», если о ней не сказано отдельно: от руки прописную не всегда отличить. */
    fun twins(known: Map<String, Double>): Map<String, Double> = known.entries.mapNotNull { (name, value) ->
        val c = name.singleOrNull()?.takeIf { it.lowercaseChar() in ALIKE } ?: return@mapNotNull null
        (if (c.isUpperCase()) c.lowercase() else c.uppercase()) to value
    }.toMap() + known

    /** Всё, что сказано через «;»; null — среди этого есть не только значения букв. */
    fun givens(text: String): Map<String, Double>? = text.split(';').map { given(it) ?: return null }.toMap()

    /** Запись — пример или уравнение: есть что считать, и каждая сторона «=» читается. null — нет. */
    fun sense(text: String): String? {
        if (text.none { it in SIGNS || it == '=' } || text.none(Char::isDigit)) return null
        val sides = text.trimEnd('=').split('=')
        if (sides.size > 3 || sides.any { it.isBlank() }) return null
        return try { for (one in sides) Expr.parse(one); text } catch (_: ExprError) { null }
    }

    /** 0,1 + 0,2 — это 0,3, а не 0,30000000000000004. */
    private fun round(v: Double) = java.math.BigDecimal(v).round(java.math.MathContext(12)).toDouble()
    private const val SIGNS = "+-−–·×*:/÷^√⁰¹²³⁴⁵⁶⁷⁸⁹⁻ⁿ()"
    private const val ALIKE = "ckmopsuvwxyz"
    private val NUMBER = Regex("""[-−]?\d+([.,]\d+)?""")
    private val GIVEN = Regex("""(\p{L}[₀-₉0-9]?)\s*=\s*([-−]?\s?\d+(?:[.,]\d+)?)""")
}
