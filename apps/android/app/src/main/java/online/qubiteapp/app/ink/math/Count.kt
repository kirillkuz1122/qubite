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
     * Линейное уравнение с одной неизвестной («5x + 2 = 0» → x = −0,4, «2x + 6 = 14» → x = 4),
     * в том числе с неизвестной под дробной чертой в числителе-одночлене («5/x = 2,5» → x = 2,
     * «1/x = 2» → x = 0,5). Линейность проверяется структурно по дереву [Expr], поэтому нелинейные
     * выражения вроде `abs(x + 2) = 3`, `x² = 4` или с неизвестной в более сложном знаменателе
     * не возвращают один корень как однозначное значение.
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
            val linearL = linearForm(lhs, v, known)
            val linearR = linearForm(rhs, v, known)
            val root: Double = if (linearL != null && linearR != null) {
                val (a1, b1) = linearL
                val (a2, b2) = linearR
                val a = a1 - a2
                val b = b1 - b2
                if (!a.isFinite() || !b.isFinite() || abs(a) < 1e-12) return null
                round(-b / a)
            } else {
                // Знаменатель — сама неизвестная: (a·v + b)/v = a + b/v. Такое уравнение сводится
                // к линейному только без квадратичного члена; x² = 4 и 1/x = 2x так не выдать.
                val left = linearL?.let { (a, b) -> Triple(b, a, 0.0) }
                    ?: reciprocalSide(lhs, v, known)?.let { (a, b) -> Triple(a, 0.0, b) } ?: return null
                val right = linearR?.let { (a, b) -> Triple(b, a, 0.0) }
                    ?: reciprocalSide(rhs, v, known)?.let { (a, b) -> Triple(a, 0.0, b) } ?: return null
                val (cl, ll, rl) = left
                val (cr, lr, rr) = right
                val quad = ll - lr
                val constant = cl - cr
                val reciprocal = rl - rr
                if (!quad.isFinite() || !constant.isFinite() || !reciprocal.isFinite()) return null
                if (abs(quad) > 1e-12 || abs(constant) < 1e-12) return null
                val reciprocalRoot = round(-reciprocal / constant)
                // Ноль не подходит: на нём делили в исходном уравнении.
                if (!reciprocalRoot.isFinite() || reciprocalRoot == 0.0) return null
                reciprocalRoot
            }
            if (!root.isFinite()) return null
            v to if (root == 0.0) 0.0 else root
        } catch (_: ExprError) { null }
    }

    /** Выражение вида `(a·v + b)/v` при неизвестной ровно в знаменателе: возвращает `a` и `b`. */
    private fun reciprocalSide(expr: Expr, v: String, known: Map<String, Double>): Pair<Double, Double>? {
        if (expr !is Expr.Op || expr.sign != '/' || expr.b !is Expr.Name || (expr.b as Expr.Name).name != v) return null
        return linearForm(expr.a, v, known)
    }

    /** Точное разложение [expr] в вид `a·v + b`; null — выражение нелинейно по [v] или не определено. */
    private fun linearForm(expr: Expr, v: String, known: Map<String, Double>): Pair<Double, Double>? = when (expr) {
        is Expr.Num -> 0.0 to expr.value
        is Expr.Name -> if (expr.name == v) 1.0 to 0.0 else known[expr.name]?.let { 0.0 to it }
        is Expr.Minus -> linearForm(expr.a, v, known)?.let { (a, b) -> -a to -b }
        is Expr.Call -> {
            if (v in expr.names()) null
            else try { expr.value(known).takeIf { it.isFinite() }?.let { 0.0 to it } } catch (_: ExprError) { null }
        }
        is Expr.Op -> {
            val left = linearForm(expr.a, v, known) ?: return null
            val right = linearForm(expr.b, v, known) ?: return null
            val (a1, b1) = left; val (a2, b2) = right
            when (expr.sign) {
                '+' -> (a1 + a2) to (b1 + b2)
                '-' -> (a1 - a2) to (b1 - b2)
                '*' -> when {
                    a1 == 0.0 -> (b1 * a2) to (b1 * b2)
                    a2 == 0.0 -> (a1 * b2) to (b1 * b2)
                    else -> null
                }
                '/' -> if (a2 == 0.0 && abs(b2) > 1e-15) (a1 / b2) to (b1 / b2) else null
                '^' -> when {
                    a1 == 0.0 && a2 == 0.0 -> Expr.power(b1, b2).takeIf { it.isFinite() }?.let { 0.0 to it }
                    a2 == 0.0 && b2 == 1.0 -> left
                    else -> null
                }
                else -> null
            }
        }
    }

    /** Есть ли в записи уравнение с буквами (в т.ч. зависящее от букв выше на листе, как «5x + a = 0»). */
    fun hasEquationVars(text: String): Boolean {
        val clean = normalizeVars(text.trim().trimEnd('.', ',', ';'))
        if (clean.length > 120) return false
        return clean.split(';').any { raw ->
            val sides = raw.trim().split('=')
            if (sides.size != 2 || sides[0].isBlank() || sides[1].isBlank()) return@any false
            try {
                val lhs = Expr.parse(sides[0])
                val rhs = Expr.parse(sides[1])
                val vars = (lhs.names() + rhs.names()).distinct()
                vars.size in 1..3 && (lhs.names().isNotEmpty() || rhs.names().isNotEmpty())
            } catch (_: ExprError) { false }
        }
    }

    /**
     * Все значения букв из одной или нескольких записей через «;»: и прямые («x = 5»), и линейные уравнения («5x + 2 = 0»).
     * Если выше на листе уже решали другое уравнение с той же буквой, новое уравнение заменяет её значение, сохраняя параметры.
     */
    fun facts(text: String, known: Map<String, Double> = emptyMap()): Map<String, Double> {
        val acc = HashMap<String, Double>(twins(known))
        val added = LinkedHashMap<String, Double>()
        for (raw in text.split(';')) {
            val part = raw.trim()
            if (part.isEmpty()) continue
            val found = resolvePart(part, acc) ?: continue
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
            val found = resolvePart(part, acc) ?: return null
            added[found.first] = found.second
            acc.putAll(twins(mapOf(found)))
        }
        return added
    }

    /**
     * Решить одну запись с учётом накопленных [acc]: сначала прямое присваивание, затем уравнение с одной новой
     * неизвестной, а если все буквы уже встречались выше — повторно решить относительно искомой, сохранив параметры
     * (например, `a = 2; x = 1; 5x + a = 0` → `x = −0,4`).
     */
    private fun resolvePart(part: String, acc: Map<String, Double>): Pair<String, Double>? {
        given(part)?.let { return it }
        solveOne(part, acc)?.let { return it }
        val clean = normalizeVars(part.trim().trimEnd('.', ',', ';'))
        val sides = clean.split('=')
        if (sides.size != 2 || sides[0].isBlank() || sides[1].isBlank()) return null
        val (lhs, rhs) = try { Expr.parse(sides[0], acc.keys) to Expr.parse(sides[1], acc.keys) } catch (_: ExprError) { return null }
        val vars = (lhs.names() + rhs.names()).distinct()
        if (vars.isEmpty() || !vars.all { it in acc }) return null
        // Если равенство уже выполняется при текущих значениях (например «5x = −2» после «5x + 2 = 0»), значения не меняем.
        val lv = try { lhs.value(acc) } catch (_: ExprError) { Double.NaN }
        val rv = try { rhs.value(acc) } catch (_: ExprError) { Double.NaN }
        val scale = maxOf(1.0, abs(lv), abs(rv))
        if (lv.isFinite() && rv.isFinite() && abs(lv - rv) <= 1e-7 * scale) {
            val sole = vars.singleOrNull() ?: return null
            return sole to acc.getValue(sole)
        }
        // Выбираем, какую букву переопределяем: единственную, иначе явную левую часть (y = 3x),
        // иначе стандартную неизвестную (x, y, z, t), иначе первую слева.
        val explicitLhs = (lhs as? Expr.Name)?.name?.takeIf { it !in rhs.names() }
        val target = vars.singleOrNull()
            ?: explicitLhs
            ?: UNKNOWN_ORDER.firstOrNull { u -> vars.any { it.equals(u, ignoreCase = true) } }?.let { u -> vars.first { it.equals(u, ignoreCase = true) } }
            ?: lhs.names().firstOrNull()
            ?: vars.first()
        val reduced = acc.filterKeys { k -> k != target && !(target.length == 1 && k.length == 1 && target[0].lowercaseChar() in ALIKE && k.equals(target, ignoreCase = true)) }
        return solveOne(part, reduced)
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
    private val UNKNOWN_ORDER = listOf("x", "y", "z", "t")
    private val POLAR = setOf("r", "ρ")
    private val ANGLES = setOf("t", "φ", "θ", "ϕ", "α")
    private val FUNC_OF_X = Regex("""\p{L}\w*\s*\(\s*x\s*\)""")
    private val NUMBER = Regex("""[-−]?\d+([.,]\d+)?""")
    private val GIVEN = Regex("""(\p{L}[₀-₉0-9]?)\s*=\s*([-−]?\s?\d+(?:[.,]\d+)?)""")
}
