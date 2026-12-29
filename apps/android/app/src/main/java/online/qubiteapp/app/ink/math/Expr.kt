package online.qubiteapp.app.ink.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Формула не разобрана: [message] — что не так, словами для человека. */
class ExprError(message: String) : Exception(message)

/** Разобранная формула. Считает программа, а не модель: ошибиться в арифметике она не может. */
sealed class Expr {
    class Num(val value: Double) : Expr()
    class Name(val name: String) : Expr()
    class Minus(val a: Expr) : Expr()
    class Op(val sign: Char, val a: Expr, val b: Expr) : Expr()
    class Call(val name: String, val a: Expr) : Expr()

    /** Какие буквы встречаются, по порядку. */
    fun names(): List<String> = LinkedHashSet<String>().also(::collect).toList()
    private fun collect(into: MutableSet<String>) {
        when (this) {
            is Num -> {}
            is Name -> into += name
            is Minus -> a.collect(into)
            is Op -> { a.collect(into); b.collect(into) }
            is Call -> a.collect(into)
        }
    }

    /** Быстрая функция для графика: значения букв [names] приходят массивом. */
    fun compile(names: List<String>): (DoubleArray) -> Double = when (this) {
        is Num -> { _ -> value }
        is Name -> { val i = names.indexOf(name); if (i < 0) throw ExprError("Неизвестная буква «$name»"); { v -> v[i] } }
        is Minus -> { val f = a.compile(names); { v -> -f(v) } }
        is Op -> {
            val f = a.compile(names); val g = b.compile(names)
            when (sign) {
                '+' -> { v -> f(v) + g(v) }
                '-' -> { v -> f(v) - g(v) }
                '*' -> { v -> f(v) * g(v) }
                '/' -> { v -> f(v) / g(v) }
                else -> { v -> power(f(v), g(v)) }
            }
        }
        is Call -> { val f = a.compile(names); val h = FUNCTIONS.getValue(name); { v -> h(f(v)) } }
    }

    fun value(vars: Map<String, Double> = emptyMap()): Double = compile(vars.keys.toList())(vars.values.toDoubleArray())

    /** Как написали бы в тетради: `m·g`, `v₀ + a·t`. [say] — чем заменить букву (числом при подстановке). */
    fun show(say: (String) -> String = ::pretty): String = write(say).first
    /** Запись и её старшинство: 1 — сумма, 2 — произведение, 3 — степень, 4 — цельное. */
    private fun write(say: (String) -> String): Pair<String, Int> {
        fun Expr.at(least: Int): String { val (text, rank) = write(say); return if (rank < least) "($text)" else text }
        return when (this) {
            is Num -> when (value) { Math.PI -> "π" to 4; Math.E -> "e" to 4; else -> Units.show(value, 6).let { it to if (value < 0) 1 else if ('·' in it) 2 else 4 } }
            is Name -> say(name).let { it to if (it.startsWith('−')) 1 else if ('·' in it) 2 else 4 }
            is Minus -> "−${a.at(2)}" to 1
            is Op -> when (sign) {
                '+' -> "${a.at(1)} + ${b.at(2)}" to 1
                '-' -> "${a.at(1)} − ${b.at(2)}" to 1
                '*' -> "${a.at(2)}·${b.at(3)}" to 2
                '/' -> "${a.at(2)}/${b.at(3)}" to 2
                else -> {
                    val small = (b as? Num)?.value?.takeIf { it >= 0 && it == Math.rint(it) && it < 100 }?.toInt()
                    (if (small != null) a.at(4) + "$small".map { "⁰¹²³⁴⁵⁶⁷⁸⁹"[it - '0'] }.joinToString("") else "${a.at(4)}^${b.at(4)}") to 3
                }
            }
            is Call -> (if (name == "sqrt") (if (a is Name || a is Num) "√${a.at(4)}" else "√(${a.show(say)})") else if (name == "abs") "|${a.show(say)}|" else "$name(${a.show(say)})") to 4
        }
    }

    companion object {
        val FUNCTIONS: Map<String, (Double) -> Double> = mapOf(
            "sqrt" to ::sqrt, "cbrt" to ::cbrt, "sin" to ::sin, "cos" to ::cos, "tan" to ::tan, "tg" to ::tan, "ctg" to { x -> 1 / tan(x) },
            "asin" to ::asin, "acos" to ::acos, "atan" to ::atan, "arcsin" to ::asin, "arccos" to ::acos, "arctg" to ::atan, "ln" to ::ln, "log" to ::log10, "lg" to ::log10,
            "exp" to ::exp, "abs" to { x -> abs(x) }, "sign" to { x -> sign(x) }, "floor" to { x -> floor(x) }, "ceil" to { x -> ceil(x) },
        )
        val CONSTANTS = mapOf("pi" to Math.PI, "π" to Math.PI, "e" to Math.E)

        /** `v0` → `v₀`. */
        fun pretty(name: String) = name.first() + name.drop(1).map { if (it.isDigit()) "₀₁₂₃₄₅₆₇₈₉"[it - '0'] else it }.joinToString("").replace("_", "")

        /** Корень нечётной степени из отрицательного — тоже число: x^(1/3). */
        fun power(a: Double, b: Double): Double {
            if (a >= 0 || b == floor(b)) return a.pow(b)
            val root = 1 / b
            return if (abs(root - Math.rint(root)) < 1e-9 && Math.rint(root).toLong() % 2 != 0L) -(-a).pow(b) else Double.NaN
        }

        /**
         * Разобрать запись. [known] — имена, которые нельзя делить: `v0`, `Ft`. Остальное, чего нет среди функций, — произведение
         * букв: `ax` — это a·x, как пишут в тетради.
         */
        fun parse(text: String, known: Set<String> = emptySet()): Expr = Parser(text, known).whole()
    }
}

/** Знаки, которыми пишут люди, — на знаки калькулятора. */
internal fun plainMath(text: String): String {
    val out = StringBuilder(); val up = StringBuilder()
    // Надстрочное подряд — один показатель: `10⁻³` → `10^-3`, `2ⁿ⁺¹` → `2^(n+1)`.
    fun raise() { if (up.isNotEmpty()) { out.append(if (Regex("[+-]?\\d+").matches(up)) "^$up" else "^($up)"); up.clear() } }
    for (c in text) {
        val power = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻ⁿ⁽⁾".indexOf(c)
        if (power >= 0) { up.append("0123456789+-n()"[power]); continue }
        // Число сразу за показателем — уже не показатель: 2²5 — это 2²·5.
        if (up.isNotEmpty() && c.isDigit()) { raise(); out.append('*') }
        raise()
        val low = "₀₁₂₃₄₅₆₇₈₉".indexOf(c)
        out.append(when {
            low >= 0 -> "$low"
            c in "·×∙⋅" -> "*"
            c in "÷:" -> "/"
            c in "−–—" -> "-"
            c == '√' -> "sqrt"
            c == '½' -> "(1/2)"
            else -> c.toString()
        })
    }
    raise()
    return out.toString()
}

private class Parser(source: String, private val known: Set<String>) {
    private val text = plainMath(source)
    private var at = 0

    private fun skip() { while (at < text.length && text[at].isWhitespace()) at++ }
    private fun peek(): Char { skip(); return if (at < text.length) text[at] else '\u0000' }
    private fun take(c: Char): Boolean = (peek() == c).also { if (it) at++ }

    fun whole(): Expr {
        if (peek() == '\u0000') throw ExprError("Формула пустая")
        val all = sum()
        if (peek() != '\u0000') throw ExprError("Лишний знак «${text[at]}»")
        return all
    }

    private fun sum(): Expr {
        var a = product()
        while (true) a = when { take('+') -> Expr.Op('+', a, product()); take('-') -> Expr.Op('-', a, product()); else -> return a }
    }

    private fun product(): Expr {
        var a = signed()
        while (true) {
            a = when {
                take('*') -> Expr.Op('*', a, signed())
                take('/') -> Expr.Op('/', a, signed())
                // 2x, 3(x + 1), x sin(x) — знак умножения не пишут.
                peek().let { it.isLetterOrDigit() || it == '(' } -> Expr.Op('*', a, power())
                else -> return a
            }
        }
    }

    private fun signed(): Expr = if (take('-')) Expr.Minus(signed()) else if (take('+')) signed() else power()

    private fun power(): Expr {
        val a = atom()
        // Степень — справа налево, и минус в показателе свой: 2^-3.
        return if (take('^')) Expr.Op('^', a, signed()) else a
    }

    private fun inside(close: Char): Expr { val a = sum(); if (!take(close)) throw ExprError("Не закрыта скобка"); return a }

    private fun atom(): Expr {
        val c = peek()
        return when {
            take('(') -> inside(')')
            take('|') -> Expr.Call("abs", inside('|'))
            c.isDigit() || c == '.' || c == ',' -> number()
            c.isLetter() -> name()
            c == '\u0000' -> throw ExprError("Формула оборвалась")
            else -> throw ExprError("Непонятный знак «$c»")
        }
    }

    private fun number(): Expr {
        val start = at
        while (at < text.length && (text[at].isDigit() || (text[at] in ".," && at + 1 < text.length && text[at + 1].isDigit()))) at++
        Regex("[eE][+-]?\\d+").matchAt(text, at)?.let { at += it.value.length }
        return Expr.Num(text.substring(start, at).replace(',', '.').toDoubleOrNull() ?: throw ExprError("Неверное число «${text.substring(start, at)}»"))
    }

    private fun name(): Expr {
        val start = at
        while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '_')) at++
        val word = text.substring(start, at)
        if (word in known) return Expr.Name(word)
        val low = word.lowercase()
        if (low in Expr.FUNCTIONS) return Expr.Call(low, argument())
        if (word in Expr.CONSTANTS) return Expr.Num(Expr.CONSTANTS.getValue(word))
        if (word.length == 1 || (word[0].isLetter() && word.drop(1).all { it.isDigit() || it == '_' })) return Expr.Name(word)
        // sinx, ax, abc: сначала известное имя или функция в начале, иначе — первая буква, остальное — множители.
        at = start
        val head = (known + Expr.FUNCTIONS.keys + Expr.CONSTANTS.keys).filter { it.length > 1 && word.startsWith(it) }.maxByOrNull { it.length }
        if (head != null) {
            at += head.length
            return when (head) { in known -> Expr.Name(head); in Expr.FUNCTIONS -> Expr.Call(head, argument()); else -> Expr.Num(Expr.CONSTANTS.getValue(head)) }
        }
        // «Δt» — одна величина, а не Δ·t.
        val end = Regex("Δ?\\p{L}\\d*").matchAt(word, 0)!!.value
        at += end.length
        return if (end in Expr.CONSTANTS) Expr.Num(Expr.CONSTANTS.getValue(end)) else Expr.Name(end)
    }

    /** sin(x), sin x, √2: без скобок аргумент — до первого плюса или минуса. */
    private fun argument(): Expr {
        if (take('(')) return inside(')')
        var a = power()
        while (peek().let { it.isLetterOrDigit() && !startsFunction() }) a = Expr.Op('*', a, power())
        return a
    }
    private fun startsFunction() = Expr.FUNCTIONS.keys.any { text.startsWith(it, at, ignoreCase = true) }
}
