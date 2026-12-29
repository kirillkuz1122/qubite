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
            "frac", "dfrac", "tfrac" -> { val up = group(); val low = group(); (if (before.lastOrNull()?.isLetterOrDigit() == true) " " else "") + whole(solid(up) + "/" + solid(low)) }
            "sqrt" -> { val root = if (s.getOrNull(at) == '[') { val end = s.indexOf(']', at).takeIf { it > 0 } ?: s.length - 1; s.substring(at + 1, end).also { at = end + 1 } } else ""; whole((if (root == "3") "∛" else if (root.isEmpty()) "√" else raised(root) + "√") + solid(group())) }
            "text", "mathrm", "mathbf", "mathit", "operatorname", "textbf", "vec", "overline", "bar", "hat", "boxed", "mathbb", "mathcal", "textit", "underline" -> group(exact = name == "text")
            "left", "right", "big", "Big", "bigl", "bigr", "displaystyle", "limits", "nolimits", "quad", "qquad" -> if (name.endsWith("quad")) "  " else ""
            "begin", "end" -> if (group() == "cases" && name == "begin") "{ " else ""
            // sin, cos, ln…: отделить от аргумента.
            else -> (if (before.lastOrNull()?.isLetterOrDigit() == true) " " else "") + name + (if (s.getOrNull(at)?.let { it.isLetterOrDigit() || it == '\\' } == true) " " else "")
        }
    }

    /** Дальше стоит степень: она относится ко всей дроби или корню, а не к последнему знаку. */
    private fun whole(part: String): String {
        var next = at; while (s.getOrNull(next) == ' ') next++
        if (s.getOrNull(next) != '^') return part
        at = next; return "($part)"
    }
    /** Дробь и корень из одного слова обходятся без скобок. */
    private fun solid(part: String) = if (part.all { it.isLetterOrDigit() || it in ".,°²³⁴⁵⁶⁷⁸⁹⁰¹₀₁₂₃₄₅₆₇₈₉" }) part else "($part)"
    private fun raised(part: String) = if (part == "°" || part == "′") part else if (part.isNotEmpty() && part.all { it in UP }) part.map { UP.getValue(it) }.joinToString("") else if (part.length > 1) "^($part)" else "^$part"
    /** Индекс: подстрочными знаками, а каких нет — через `_`, чтобы `a_c` не стало произведением. «Fупр» и так читают верно. */
    private fun lowered(part: String) = if (part.isEmpty()) "" else if (part.all { it in LOW }) part.map { LOW.getValue(it) }.joinToString("")
        else if (part.all { it.isLetter() } && part.any { it in 'а'..'я' || it in 'А'..'Я' }) part else if (part.length > 1) "_($part)" else "_$part"
    private fun tidy(text: String) = text.replace(Regex(" {2,}"), " ").replace(Regex(" ?\n ?"), "\n")

    private companion object {
        const val APART = "≤≥≠≈∼≡→←⇒⇔∈∉±∓⊂⊥∥"
        val UP = "0123456789+−=()n".zip("⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿ").toMap()
        val LOW = "0123456789+−=()aehijklmnoprstuvx".zip("₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ").toMap()
        val SIGNS = mapOf(
            "cdot" to "·", "times" to "×", "div" to "÷", "pm" to "±", "mp" to "∓", "le" to "≤", "leq" to "≤", "leqslant" to "≤", "ge" to "≥", "geq" to "≥", "geqslant" to "≥", "ne" to "≠", "neq" to "≠",
            "approx" to "≈", "sim" to "∼", "equiv" to "≡", "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "Rightarrow" to "⇒", "Leftrightarrow" to "⇔", "implies" to "⇒", "infty" to "∞", "in" to "∈", "notin" to "∉",
            "sum" to "Σ", "prod" to "Π", "int" to "∫", "partial" to "∂", "nabla" to "∇", "circ" to "°", "degree" to "°", "angle" to "∠", "perp" to "⊥", "parallel" to "∥", "triangle" to "△", "ldots" to "…", "dots" to "…", "cdots" to "…",
            "cup" to "∪", "cap" to "∩", "subset" to "⊂", "emptyset" to "∅", "varnothing" to "∅", "forall" to "∀", "exists" to "∃", "prime" to "′", "colon" to ":", "mid" to "|", "backslash" to "\\",
            "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π",
            "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω", "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        )
    }
}
