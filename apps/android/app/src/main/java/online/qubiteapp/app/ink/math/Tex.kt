package online.qubiteapp.app.ink.math

/**
 * Формулы LaTeX — обычными знаками: `$2\cdot x^2$` → `2·x²`. Модель пишет формулы так, как принято в Markdown, а на листе и в
 * окне их читает человек. Остальной текст не меняется.
 */
fun readable(text: String): String {
    if ('$' !in text && '\\' !in text) return text
    val plain = FORMULA.replace(text) { m -> Tex(m.groupValues.drop(1).first { it.isNotEmpty() }).all().trim() }
    // Бывает и без ограды: `\cdot` посреди обычной строки.
    return if ('\\' in plain) Regex("""\\[a-zA-Z]+(\{[^{}]*\}|\[[^\]]*\])*""").replace(plain) { Tex(it.value).all() } else plain
}

/** Деньги — не формула: `5$ и 10$`. Между долларами формулы нет пробела у края и перевода строки. */
private val FORMULA = Regex("""\$\$(.+?)\$\$|\\\[(.+?)\\]|\\\((.+?)\\\)|\$(\S|\S[^$\n]*?\S)\$(?!\d)""", RegexOption.DOT_MATCHES_ALL)

private class Tex(private val s: String) {
    private var at = 0
    fun all(): String { val out = StringBuilder(); while (at < s.length) out.append(one(out)); return tidy(out.toString()) }

    /** Следующий кусок уже обычными знаками; [before] — что получилось до него. */
    private fun one(before: CharSequence): String = when (val c = s[at++]) {
        '\\' -> command(before)
        '^' -> raised(group())
        '_' -> lowered(group())
        '{' -> { at--; group() }
        '}', '&' -> ""
        '~' -> " "
        '-' -> "−"
        '*' -> "·"
        '\n' -> " "
        else -> c.toString()
    }

    /** То, что в скобках, а без них — один знак или команда. */
    private fun group(exact: Boolean = false): String {
        while (at < s.length && s[at] == ' ') at++
        if (at >= s.length) return ""
        if (s[at] != '{') return one("")
        val from = ++at; var deep = 1
        while (at < s.length && deep > 0) { if (s[at] == '{' && s[at - 1] != '\\') deep++ else if (s[at] == '}' && s[at - 1] != '\\') deep--; at++ }
        val inside = Tex(s.substring(from, if (deep == 0) at - 1 else at)).all()
        return if (exact) inside else inside.trim()
    }

    private fun command(before: CharSequence): String {
        if (at >= s.length) return ""
        if (!s[at].isLetter()) return when (val c = s[at++]) { '\\' -> "\n"; ',', ';', ':', ' ' -> " "; '!' -> ""; else -> c.toString() }
        val from = at; while (at < s.length && s[at].isLetter() && s[at] < '\u0080') at++
        val name = s.substring(from, at)
        SIGNS[name]?.let { sign ->
            // Пробел после команды в LaTeX ничего не значит. Знаки сравнения и стрелки читаются с пробелами, остальные — вплотную.
            while (at < s.length && s[at] == ' ') at++
            return if (sign in APART) " $sign " else sign
        }
        return when (name) {
            "frac", "dfrac", "tfrac" -> {
                val up = group(); val low = group(); val bare = "$up/$low"
                val part = if (DERIVATIVE.matches(bare)) bare else solid(up) + "/" + alone(low)
                // sin(x/2) — не (sin x)/2.
                val said = if (CALLED.containsMatchIn(before)) "($part)" else whole(part)
                if (said === part) gap(before) + part else said
            }
            "sqrt" -> { val root = if (s.getOrNull(at) == '[') { val end = s.indexOf(']', at).takeIf { it > 0 } ?: s.length - 1; s.substring(at + 1, end).also { at = end + 1 } } else ""; whole((if (root == "3") "∛" else if (root.isEmpty()) "√" else raised(root) + "√") + alone(group()), root = true) }
            "text", "mathrm", "mathbf", "mathit", "operatorname", "textbf", "vec", "overline", "bar", "hat", "boxed", "mathbb", "mathcal", "textit", "underline" -> group(exact = name == "text")
            "left", "right", "big", "Big", "bigl", "bigr", "displaystyle", "limits", "nolimits", "quad", "qquad" -> if (name.endsWith("quad")) "  " else ""
            "begin", "end" -> if (group() == "cases" && name == "begin") "{ " else ""
            // sin, cos, ln…: отделить от аргумента.
            else -> gap(before) + name + (if (s.getOrNull(at)?.let { it.isLetterOrDigit() || it == '\\' } == true) " " else "")
        }
    }

    private fun gap(before: CharSequence) = before.lastOrNull().let { if (it != null && (it.isLetterOrDigit() || it == ')' || it in UP.values || it in LOW.values)) " " else "" }

    /** Дальше стоит степень или множитель: они относятся ко всей дроби или корню, а не к последнему знаку. ½x — это `(1/2)x`, а не `1/2x`. */
    private fun whole(part: String, root: Boolean = false): String {
        var next = at; while (s.getOrNull(next) == ' ') next++
        val power = s.getOrNull(next) == '^'
        // Дробь с пробелом после неё и корень со скобками читаются и так.
        if (!power && (!factor(next) || if (root) part.endsWith(')') else next > at)) return part
        at = next; return if (root && !power) "$part·" else "($part)"
    }
    /** Здесь сразу начинается множитель: буква, число, скобка или команда, которая их даёт. */
    private fun factor(from: Int): Boolean {
        val c = s.getOrNull(from) ?: return false
        if (c != '\\') return c.isLetterOrDigit() || c == '(' || c == '{'
        val name = s.drop(from + 1).takeWhile { it in 'a'..'z' || it in 'A'..'Z' }
        return SIGNS[name]?.first()?.isLetter() ?: (name.isNotEmpty() && name !in PLAIN)
    }
    /** Числитель без знаков действий обходится без скобок. */
    private fun solid(part: String) = if (outside(part).all { it.isLetterOrDigit() || it in ".,°√()" || it in UP.values || it in LOW.values }) part else "($part)"
    /** А под чертой и под корнем без скобок — только одно число или одна величина: 1/(2x) — это не 1/2x. */
    private fun alone(part: String) = if (ONE.matches(outside(part))) part else "($part)"
    /** Запись без того, что в скобках: «√(a+b)» → «√()». */
    private fun outside(part: String): String { var deep = 0; return part.filter { if (it == ')') deep--; val seen = deep <= 0; if (it == '(') deep++; seen } }
    private fun raised(part: String) = if (part == "°" || part == "′") part else if (part.isNotEmpty() && part.all { it in UP }) part.map { UP.getValue(it) }.joinToString("") else if (part.length > 1) "^($part)" else "^$part"
    /** Индекс: подстрочными знаками, а каких нет — через `_`, чтобы `a_c` не стало произведением. «Fупр» и так читают верно. */
    private fun lowered(part: String) = if (part.isEmpty()) "" else if (part.all { it in LOW }) part.map { LOW.getValue(it) }.joinToString("")
        else if (part.all { it.isLetter() } && part.any { it in 'а'..'я' || it in 'А'..'Я' }) part else if (part.length > 1) "_($part)" else "_$part"
    private fun tidy(text: String) = text.replace(Regex(" {2,}"), " ").replace(Regex(" ?\n ?"), "\n")

    private companion object {
        const val LOWER = "[₀-₎ₐ-ₜᵢ-ᵥⱼ]*"
        const val UPPER = "[°⁰¹²³⁴-ⁿ]*"
        /** Одно число, величина или корень: «2,5», «x²», «v₀», «Δt», «Fупр», «√3», «√()». */
        val ONE = Regex("""√\(\)|√?(\d+([.,]\d+)?|Δ?\p{L}[а-яА-ЯёЁ]*$LOWER)$UPPER""")
        /** «dx/dt», «d²x/dt²», «∂f/∂x» читают и без скобок. */
        val DERIVATIVE = Regex("""[dδ∂]$UPPER(Δ?\p{L}$LOWER)?/[dδ∂]\p{L}$LOWER$UPPER""")
        /** Перед этим местом стоит функция: дробь — её аргумент. */
        val CALLED = Regex("""(^|\P{L})(arc)?(sin|cos|tan|tg|ctg|cot|sinh|cosh|tanh|ln|lg|log|exp)$UPPER$LOWER\s*$""")
        /** Команды, после которых множителя нет: слова, пробелы, правые скобки. */
        val PLAIN = setOf("text", "mathrm", "textbf", "textit", "operatorname", "quad", "qquad", "right", "bigr", "displaystyle", "limits", "nolimits", "begin", "end")
        const val APART = "≤≥≠≈∼≡→←⇒⇔∈∉±∓⊂⊥∥"
        val UP = "0123456789+−=()n".zip("⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿ").toMap()
        val LOW = "0123456789+−=()aehijklmnoprstuvx,".zip("₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ,").toMap()
        val SIGNS = mapOf(
            "cdot" to "·", "times" to "×", "div" to "÷", "pm" to "±", "mp" to "∓", "le" to "≤", "leq" to "≤", "leqslant" to "≤", "ge" to "≥", "geq" to "≥", "geqslant" to "≥", "ne" to "≠", "neq" to "≠",
            "approx" to "≈", "sim" to "∼", "equiv" to "≡", "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "Rightarrow" to "⇒", "Leftrightarrow" to "⇔", "implies" to "⇒", "iff" to "⇔", "infty" to "∞", "in" to "∈", "notin" to "∉",
            "sum" to "Σ", "prod" to "Π", "int" to "∫", "partial" to "∂", "nabla" to "∇", "circ" to "°", "degree" to "°", "angle" to "∠", "perp" to "⊥", "parallel" to "∥", "triangle" to "△", "ldots" to "…", "dots" to "…", "cdots" to "…",
            "cup" to "∪", "cap" to "∩", "subset" to "⊂", "emptyset" to "∅", "varnothing" to "∅", "forall" to "∀", "exists" to "∃", "prime" to "′", "colon" to ":", "mid" to "|", "backslash" to "\\",
            "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π",
            "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω", "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        )
    }
}
