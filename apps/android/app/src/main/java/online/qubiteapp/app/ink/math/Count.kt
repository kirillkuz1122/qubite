package online.qubiteapp.app.ink.math

import kotlin.math.abs

/** Что допишет калькулятор на листе после «=». */
object Count {
    /**
     * Ответ к записи «12·8 =»: «96»; null — считать нечего. [known] — чему равны буквы. Перед примером может стоять имя: «S = 5·3 =», —
     * а в той же строке и значение буквы или уравнение: «x = 5; 2x + 2 =», «5x + 2 = 0; x =».
     */
    fun answer(text: String, known: Map<String, Double> = emptyMap()): String? {
        if (';' in text) {
            val head = text.substringBeforeLast(';')
            val found = givens(head) ?: allFacts(head, known) ?: return null
            return answer(text.substringAfterLast(';'), twins(known + found))
        }
        val body = text.trim().trimEnd('=', '?', ' ').substringAfterLast('=').trim().trimEnd('.')
        if (body.isEmpty() || body.length > 120) return null
        // Одно число — не пример; одна известная буква — вопрос, чему она равна.
        if (NUMBER.matches(body)) return null
        val norm = normalizeVars(body)
        try {
            val expr = Expr.parse(norm, known.keys); val names = expr.names()
            if (names.all { it in known }) {
                if (names.isEmpty() && norm.none { it in SIGNS }) return null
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
        return normalizeVars(plainMath(m.groupValues[1])) to (m.groupValues[2].replace(',', '.').replace('−', '-').replace(" ", "").toDoubleOrNull() ?: return null)
    }

    /**
     * Линейное уравнение с одной неизвестной («5x + 2 = 0» → x = −0,4, «2x + 6 = 14» → x = 4).
     * Для кривых с двумя буквами («y = x²»), нелинейных уравнений («x² = 4») и тождеств возвращает null.
     */
    fun solveOne(text: String, known: Map<String, Double> = emptyMap()): Pair<String, Double>? {
        val clean = normalizeVars(text.trim().trimEnd('.', ',', ';'))
        if (clean.length > 120) return null
        val sides = clean.split('=')
        if (sides.size != 2 || sides[0].isBlank() || sides[1].isBlank()) return null
        return try {
            val lhs = Expr.parse(sides[0], known.keys)
            val rhs = Expr.parse(sides[1], known.keys)
            val unknown = (lhs.names() + rhs.names()).distinct().filter { it !in known }
            val v = unknown.singleOrNull() ?: return null
            val diff = Expr.Op('-', lhs, rhs)
            val names = diff.names()
            val fn = diff.compile(names)
            val iv = names.indexOf(v)
            val values = DoubleArray(names.size) { known[names[it]] ?: 0.0 }
            fun at(x: Double): Double { values[iv] = x; return fn(values) }
            val f0 = at(0.0); val f1 = at(1.0)
            if (!f0.isFinite() || !f1.isFinite()) return null
            val slope = f1 - f0
            if (!slope.isFinite() || abs(slope) < 1e-12) return null
            val scale = maxOf(1.0, abs(f0), abs(f1), abs(slope))
            for (probe in PROBES) {
                val y = at(probe)
                if (!y.isFinite() || abs(y - (f0 + slope * probe)) > 1e-7 * scale) return null
            }
            val root = round(-f0 / slope)
            val check = at(root)
            if (!root.isFinite() || !check.isFinite() || abs(check) > 1e-7 * maxOf(scale, abs(root) * abs(slope))) return null
            v to if (root == 0.0) 0.0 else root
        } catch (_: ExprError) { null }
    }

    /**
     * Все значения букв из одной или нескольких записей через «;»: и прямые («x = 5»), и линейные уравнения («5x + 2 = 0»).
     * Если выше на листе уже решали другое уравнение с той же буквой, новое уравнение с одной неизвестной заменяет её значение.
     */
    fun facts(text: String, known: Map<String, Double> = emptyMap()): Map<String, Double> {
        val acc = HashMap<String, Double>(twins(known))
        val added = LinkedHashMap<String, Double>()
        for (raw in text.split(';')) {
            val part = raw.trim()
            if (part.isEmpty()) continue
            val found = given(part) ?: solveOne(part, acc) ?: solveOne(part, emptyMap()) ?: continue
            added[found.first] = found.second
            acc.putAll(twins(mapOf(found)))
        }
        return added
    }

    /** Как [facts], но строго: null, если хотя бы одна запись через «;» ничего не задаёт. */
    private fun allFacts(text: String, known: Map<String, Double>): Map<String, Double>? {
        val acc = HashMap<String, Double>(twins(known))
        val added = LinkedHashMap<String, Double>()
        val parts = text.split(';')
        if (parts.isEmpty()) return null
        for (raw in parts) {
            val part = raw.trim()
            if (part.isEmpty()) return null
            val found = given(part) ?: solveOne(part, acc) ?: solveOne(part, emptyMap()) ?: return null
            added[found.first] = found.second
            acc.putAll(twins(mapOf(found)))
        }
        return added
    }

    /**
     * Формула графика, написанная прямо на листе («y = x²», «y = a·x² + b», «f(x) = sin(x)», «x² + y² = 25», «r = 2·cos(t)»).
     * Не срабатывает на обычные присваивания («y = 5»), линейные уравнения («5x + 2 = 0») и физические формулы без x/y.
     */
    fun plottable(text: String): String? {
        val clean = normalizeVars(text.trim().trimEnd('.', ',', ';')).replace('X', 'x').replace('Y', 'y')
        if (clean.length !in 3..80 || ';' in clean) return null
        val sides = clean.split('=')
        if (sides.size != 2 || sides[0].isBlank() || sides[1].isBlank()) return null
        if (given(clean) != null || solveOne(clean) != null) return null
        return try {
            val lhs = Expr.parse(sides[0])
            val rhs = Expr.parse(sides[1])
            val allNames = (lhs.names() + rhs.names()).toSet()
            val head = sides[0].trim().substringBefore('(').trim()
            val isExplicitY = (head == "y" || sides[0].trim().matches(FUNC_OF_X) && head.lowercase() !in Expr.FUNCTIONS) && "x" in rhs.names()
            val isExplicitX = head == "x" && "y" in rhs.names()
            val isImplicit = "x" in allNames && "y" in allNames
            val isPolar = head in POLAR && rhs.names().any { it in ANGLES }
            if (!isExplicitY && !isExplicitX && !isImplicit && !isPolar) return null
            val plot = Plot.of(clean)
            if (plot.params.size > 3) return null
            clean
        } catch (_: ExprError) { null }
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

    /** Кириллические «х» и «у» при распознавании почерка в формулах — это латинские x и y (единиц с ними нет). */
    private fun normalizeVars(text: String): String = text
        .replace('х', 'x').replace('Х', 'X')
        .replace('у', 'y').replace('У', 'Y')

    /** 0,1 + 0,2 — это 0,3, а не 0,30000000000000004. */
    private fun round(v: Double) = java.math.BigDecimal(v).round(java.math.MathContext(12)).toDouble()
    private const val SIGNS = "+-−–·×*:/÷^√⁰¹²³⁴⁵⁶⁷⁸⁹⁻ⁿ()"
    private const val ALIKE = "ckmopsuvwxyz"
    private val PROBES = doubleArrayOf(-1.0, 2.5, -0.37)
    private val POLAR = setOf("r", "ρ")
    private val ANGLES = setOf("t", "φ", "θ", "ϕ", "α")
    private val FUNC_OF_X = Regex("""\p{L}\w*\s*\(\s*x\s*\)""")
    private val NUMBER = Regex("""[-−]?\d+([.,]\d+)?""")
    private val GIVEN = Regex("""(\p{L}[₀-₉0-9]?)\s*=\s*([-−]?\s?\d+(?:[.,]\d+)?)""")
}
