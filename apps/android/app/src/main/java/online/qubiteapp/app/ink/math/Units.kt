package online.qubiteapp.app.ink.math

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Размерность: степени метра, килограмма, секунды, ампера, кельвина, моля и канделы. */
data class Dims(val of: List<Int>) {
    operator fun plus(o: Dims) = Dims(of.zip(o.of) { a, b -> a + b })
    operator fun minus(o: Dims) = Dims(of.zip(o.of) { a, b -> a - b })
    operator fun times(n: Int) = Dims(of.map { it * n })
    val none get() = of.all { it == 0 }

    /** Как это пишут: `кг·м/с²`. */
    override fun toString(): String {
        if (none) return "без единиц"
        NAMED.entries.firstOrNull { it.value == this }?.let { return it.key }
        fun side(sign: Int) = BASE.indices.filter { of[it] * sign > 0 }.joinToString("·") { BASE[it] + (abs(of[it]).let { n -> if (n == 1) "" else sup(n) }) }
        val top = side(1); val low = side(-1)
        return if (low.isEmpty()) top else "${top.ifEmpty { "1" }}/${if ('·' in low) "($low)" else low}"
    }

    companion object {
        private val BASE = listOf("м", "кг", "с", "А", "К", "моль", "кд")
        val NONE = Dims(List(7) { 0 })
        fun of(vararg n: Int) = Dims(List(7) { n.getOrElse(it) { 0 } })
        private val NAMED by lazy { listOf("Н", "Дж", "Вт", "Па", "Кл", "В", "Ом", "Ф", "Тл", "Гн").associateWith { Units.TABLE.getValue(it).dims } }
        private fun sup(n: Int) = "$n".map { "⁰¹²³⁴⁵⁶⁷⁸⁹"[it - '0'] }.joinToString("")
    }
}

/** Значение в СИ и его размерность. */
class Quantity(val value: Double, val dims: Dims = Dims.NONE) {
    fun pow(n: Double): Quantity {
        if (dims.none) return Quantity(Expr.power(value, n))
        val next = dims.of.map { it * n }
        if (next.any { abs(it - Math.rint(it)) > 1e-9 }) throw ExprError("Степень ${Units.show(n)} не подходит к единицам $dims")
        return Quantity(Expr.power(value, n), Dims(next.map { Math.rint(it).toInt() }))
    }
}

/** Единицы измерения: как их пишут в школьных задачах, по-русски и по-английски. */
object Units {
    /** [shift] — прибавить к значению в СИ: у градусов Цельсия ноль не там. */
    class Unit(val factor: Double, val dims: Dims, val shift: Double = 0.0)

    private val M = Dims.of(1); private val KG = Dims.of(0, 1); private val S = Dims.of(0, 0, 1); private val A = Dims.of(0, 0, 0, 1); private val K = Dims.of(0, 0, 0, 0, 1)
    private val N = Dims.of(1, 1, -2); private val J = Dims.of(2, 1, -2); private val W = Dims.of(2, 1, -3); private val PA = Dims.of(-1, 1, -2)
    private val V = Dims.of(2, 1, -3, -1); private val OHM = Dims.of(2, 1, -3, -2); private val F = Dims.of(-2, -1, 4, 2); private val T = Dims.of(0, 1, -2, -1)

    val TABLE: Map<String, Unit> = buildMap {
        fun put(dims: Dims, vararg names: Pair<String, Double>) { for ((name, factor) in names) put(name, Unit(factor, dims)) }
        put(M, "м" to 1.0, "дм" to .1, "см" to .01, "мм" to .001, "мкм" to 1e-6, "нм" to 1e-9, "км" to 1e3, "m" to 1.0, "cm" to .01, "mm" to .001, "km" to 1e3, "nm" to 1e-9)
        put(KG, "кг" to 1.0, "г" to .001, "мг" to 1e-6, "т" to 1e3, "ц" to 100.0, "kg" to 1.0, "g" to .001, "mg" to 1e-6, "аем" to 1.66053906660e-27)
        put(S, "с" to 1.0, "сек" to 1.0, "мс" to .001, "мкс" to 1e-6, "нс" to 1e-9, "мин" to 60.0, "ч" to 3600.0, "сут" to 86_400.0, "год" to 3.15576e7, "s" to 1.0, "ms" to .001, "min" to 60.0, "h" to 3600.0)
        put(A, "А" to 1.0, "мА" to .001, "мкА" to 1e-6, "кА" to 1e3, "A" to 1.0, "mA" to .001)
        put(K, "К" to 1.0, "K" to 1.0)
        put("°C", Unit(1.0, K, 273.15)); put("°С", Unit(1.0, K, 273.15))
        put(Dims.of(0, 0, 0, 0, 0, 1), "моль" to 1.0, "ммоль" to .001, "кмоль" to 1e3, "mol" to 1.0)
        put(Dims.of(0, 0, 0, 0, 0, 0, 1), "кд" to 1.0)
        put(N, "Н" to 1.0, "кН" to 1e3, "мН" to .001, "мкН" to 1e-6, "МН" to 1e6, "N" to 1.0, "kN" to 1e3)
        put(J, "Дж" to 1.0, "кДж" to 1e3, "МДж" to 1e6, "ГДж" to 1e9, "мДж" to .001, "эВ" to 1.602176634e-19, "кэВ" to 1.602176634e-16, "МэВ" to 1.602176634e-13, "кВтч" to 3.6e6, "кал" to 4.1868, "ккал" to 4186.8, "J" to 1.0, "kJ" to 1e3)
        put(W, "Вт" to 1.0, "кВт" to 1e3, "МВт" to 1e6, "ГВт" to 1e9, "мВт" to .001, "лс" to 735.49875, "W" to 1.0, "kW" to 1e3)
        put(PA, "Па" to 1.0, "гПа" to 100.0, "кПа" to 1e3, "МПа" to 1e6, "ГПа" to 1e9, "атм" to 101_325.0, "бар" to 1e5, "ммртст" to 133.322387415, "Pa" to 1.0, "kPa" to 1e3)
        put(S + A, "Кл" to 1.0, "мКл" to .001, "мкКл" to 1e-6, "нКл" to 1e-9, "пКл" to 1e-12, "Ач" to 3600.0, "C" to 1.0)
        put(V, "В" to 1.0, "кВ" to 1e3, "мВ" to .001, "МВ" to 1e6, "V" to 1.0, "kV" to 1e3)
        put(OHM, "Ом" to 1.0, "кОм" to 1e3, "МОм" to 1e6, "мОм" to .001, "Ω" to 1.0)
        put(F, "Ф" to 1.0, "мФ" to .001, "мкФ" to 1e-6, "нФ" to 1e-9, "пФ" to 1e-12, "F" to 1.0)
        put(T, "Тл" to 1.0, "мТл" to .001, "мкТл" to 1e-6)
        put(Dims.of(2, 1, -2, -1), "Вб" to 1.0, "мВб" to .001)
        put(Dims.of(2, 1, -2, -2), "Гн" to 1.0, "мГн" to .001, "мкГн" to 1e-6)
        put(Dims.of(0, 0, -1), "Гц" to 1.0, "кГц" to 1e3, "МГц" to 1e6, "ГГц" to 1e9, "Бк" to 1.0, "Hz" to 1.0)
        put(Dims.of(3), "л" to .001, "мл" to 1e-6, "l" to .001, "ml" to 1e-6)
        put(Dims.of(2), "га" to 1e4, "ар" to 100.0)
        put(Dims.of(-1), "дптр" to 1.0)
        put(Dims.NONE, "рад" to 1.0, "rad" to 1.0, "°" to Math.PI / 180, "град" to Math.PI / 180, "об" to 2 * Math.PI, "%" to .01, "раз" to 1.0, "шт" to 1.0)
    }

    /** Разобрать запись единицы: `м/с²`, `Дж/(кг·К)`, `кВт*ч`. Пустая — без единиц. */
    fun parse(text: String): Unit {
        val clean = plainMath(text).replace("мм рт. ст.", "ммртст").replace("мм рт ст", "ммртст").replace("л. с.", "лс").replace(".", "").trim()
        if (clean.isEmpty() || clean == "1" || clean == "-") return Unit(1.0, Dims.NONE)
        TABLE[clean]?.let { return it }
        var at = 0
        fun skip() { while (at < clean.length && clean[at] == ' ') at++ }
        // Внутри составной единицы сдвиг нуля не нужен: Дж/(кг·°C) — это на один градус.
        fun product(): Unit {
            fun atom(): Unit {
                skip()
                if (at < clean.length && clean[at] == '(') { at++; val a = product(); skip(); if (at >= clean.length || clean[at] != ')') throw ExprError("Не закрыта скобка в единице «$text»"); at++; return a }
                val word = Regex("[°%\\p{L}Ω]+|1").matchAt(clean, at)?.value ?: throw ExprError("Непонятная единица «$text»")
                at += word.length
                return if (word == "1") Unit(1.0, Dims.NONE) else TABLE[word] ?: throw ExprError("Не знаю единицу «$word»")
            }
            fun power(): Unit {
                val a = atom(); skip()
                val n = Regex("\\^\\(?([+-]?\\d+)\\)?|(\\d+)").matchAt(clean, at) ?: return a
                at += n.value.length
                val times = n.groupValues[1].ifEmpty { n.groupValues[2] }.toInt()
                return Unit(a.factor.pow(times), a.dims * times)
            }
            var a = power()
            while (true) {
                skip()
                val sign = clean.getOrNull(at) ?: return a
                if (sign == ')') return a
                if (sign == '*' || sign == '/') at++ else if (!sign.isLetter() && sign != '°' && sign != '(') throw ExprError("Непонятная единица «$text»")
                val b = power()
                a = if (sign == '/') Unit(a.factor / b.factor, a.dims - b.dims) else Unit(a.factor * b.factor, a.dims + b.dims)
            }
        }
        val all = product(); skip()
        if (at < clean.length) throw ExprError("Непонятная единица «$text»")
        return all
    }

    /** Число по-русски: четыре значащих цифры, запятая, большие и малые — со степенью десяти. */
    fun show(value: Double, digits: Int = 4): String {
        if (value.isNaN()) return "не определено"
        if (value.isInfinite()) return if (value > 0) "∞" else "−∞"
        if (value == 0.0) return "0"
        val order = floor(log10(abs(value))).toInt()
        // Целое пишется целиком: 23750, а не 2,375·10⁴.
        if (value == Math.rint(value) && abs(value) < 1e7) return "${value.toLong()}".replace('-', '−')
        if (order !in -4..6) {
            val head = BigDecimal(value / 10.0.pow(order)).round(MathContext(digits)).stripTrailingZeros().toPlainString()
            val power = "$order".map { if (it == '-') '⁻' else "⁰¹²³⁴⁵⁶⁷⁸⁹"[it - '0'] }.joinToString("")
            return "$head·10$power".replace('.', ',').replace('-', '−')
        }
        return BigDecimal(value).round(MathContext(maxOf(digits, minOf(order + 1, 7)))).stripTrailingZeros().toPlainString().replace('.', ',').replace('-', '−')
    }
}

/** Посчитать с единицами: складывать метры с секундами программа не даст. */
fun Expr.measure(vars: Map<String, Quantity>): Quantity = when (this) {
    is Expr.Num -> Quantity(value)
    is Expr.Name -> vars[name] ?: throw ExprError("Не задано «$name»")
    is Expr.Minus -> a.measure(vars).let { Quantity(-it.value, it.dims) }
    is Expr.Op -> {
        val x = a.measure(vars); val y = b.measure(vars)
        when (sign) {
            '*' -> Quantity(x.value * y.value, x.dims + y.dims)
            '/' -> Quantity(x.value / y.value, x.dims - y.dims)
            '^' -> { if (!y.dims.none) throw ExprError("В показателе степени не может быть единиц"); x.pow(y.value) }
            else -> {
                // Ноль складывается с чем угодно.
                if (x.dims != y.dims && x.value != 0.0 && y.value != 0.0) throw ExprError("Нельзя ${if (sign == '+') "сложить" else "вычесть"}: ${x.dims} и ${y.dims}")
                Quantity(if (sign == '+') x.value + y.value else x.value - y.value, if (x.value == 0.0) y.dims else x.dims)
            }
        }
    }
    is Expr.Call -> {
        val x = a.measure(vars)
        when (name) {
            "sqrt" -> x.pow(.5)
            "cbrt" -> x.pow(1.0 / 3)
            "abs" -> Quantity(abs(x.value), x.dims)
            else -> { if (!x.dims.none) throw ExprError("$name берут от числа, а здесь ${x.dims}"); Quantity(Expr.FUNCTIONS.getValue(name)(x.value)) }
        }
    }
}
