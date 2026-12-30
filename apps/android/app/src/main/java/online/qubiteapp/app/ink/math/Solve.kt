package online.qubiteapp.app.ink.math

import online.qubiteapp.app.ink.model.objects
import org.json.JSONObject

/**
 * Точный счёт. Модель читает условие и составляет план — что дано и по каким формулам считать, а числа и единицы ведёт
 * программа. Поэтому арифметика верна всегда, а несходящиеся единицы сразу видно.
 */
class Solve private constructor(private val given: List<String>, private val steps: List<String>, private val answer: String?, val problem: String?) {
    /** Для показа и для вставки на лист. */
    val text: String get() = listOfNotNull(
        if (given.isEmpty()) null else "**Дано:**\n" + given.joinToString("\n"),
        if (steps.isEmpty()) null else (if (given.isEmpty()) "" else "**Решение:**\n") + steps.joinToString("\n"),
        answer?.let { "**Ответ:** $it" }, problem,
    ).joinToString("\n\n")

    companion object {
        /** План модели — `InkTask::Calc` на сервере. */
        fun plan(plan: JSONObject): Solve {
            val vars = LinkedHashMap<String, Quantity>(); val given = ArrayList<String>(); val steps = ArrayList<String>(); val shown = HashMap<String, String>()
            fun clean(name: String) = plainMath(name.trim()).replace("^", "")
            fun fail(what: String) = Solve(given, steps, null, "Дальше не посчитать. $what.")
            for (one in plan.optJSONArray("given")?.objects().orEmpty()) {
                val name = clean(one.optString("name")); val unit = one.optString("unit")
                if (name.isEmpty()) continue
                try {
                    val u = Units.parse(unit); val value = Expr.parse(one.get("value").toString()).value()
                    // Разность температур в °C и в кельвинах одинакова: ноль не сдвигаем.
                    val shift = if (name.startsWith("Δ") || name.startsWith("d", ignoreCase = true)) 0.0 else u.shift
                    vars[name] = Quantity(value * u.factor + shift, u.dims)
                    val si = if (u.factor != 1.0 || shift != 0.0) (if (u.dims.none) "" else " = ${amount(vars.getValue(name))}") else ""
                    given += "${Expr.pretty(name)} = ${Units.show(value, 6)}${gap(unit)}$si${about(one.optString("about"))}"
                } catch (error: ExprError) { return fail("${Expr.pretty(name)}: ${error.message}") }
            }
            for (one in plan.optJSONArray("steps")?.objects().orEmpty()) {
                val name = clean(one.optString("name")).ifEmpty { "x" }; val unit = one.optString("unit")
                try {
                    val expr = Expr.parse(one.optString("expr"), vars.keys)
                    val got = expr.measure(vars)
                    if (got.value.isNaN() || got.value.isInfinite()) return fail("${Expr.pretty(name)} = ${expr.show()}: ${if (got.value.isNaN()) "такого числа нет" else "деление на ноль"}")
                    val u = Units.parse(unit)
                    val fits = u.dims == got.dims || (unit.isBlank() && got.dims.none)
                    val result = if (fits && unit.isNotBlank()) Units.show((got.value - u.shift) / u.factor) + gap(unit) else amount(got)
                    vars[name] = got; shown[name] = result
                    val put = expr.show { letter -> vars[letter]?.let { Units.show(it.value, 5) } ?: letter }
                    val formula = expr.show()
                    steps += "${Expr.pretty(name)} = $formula" + (if (put != formula && put.length < 60) " = $put" else "") + " = $result" + about(one.optString("why"))
                    if (!fits && unit.isNotBlank()) return Solve(given, steps, null, "Единицы не сходятся: вышло ${got.dims}, а ждали $unit. Проверьте формулу для ${Expr.pretty(name)}.")
                } catch (error: ExprError) { return fail("${Expr.pretty(name)}: ${error.message}") }
            }
            if (steps.isEmpty()) return Solve(given, steps, null, "Не вижу, что здесь посчитать. Обведите условие или само вычисление.")
            val last = clean(plan.optString("answer")).takeIf { it in shown } ?: shown.keys.last()
            return Solve(given, steps, "${Expr.pretty(last)} = ${shown[last]}", null)
        }

        /** Строка из поля: `2,5 кг * 9,8 м/с²`, `sqrt(2) + 1`. null — это не вычисление. */
        fun line(text: String): String? {
            val clean = text.trim().removeSuffix("=").removePrefix("=").trim()
            if (clean.none(Char::isDigit) || clean.length > 200) return null
            // Число с единицей — одна величина.
            val vars = HashMap<String, Quantity>()
            val marked = Regex("(\\d+(?:[.,]\\d+)?)\\s*([°%]?[\\p{L}Ω°%][\\p{L}Ω°%²³·/^()\\d-]*)?").replace(plainMath(clean)) { m ->
                val unit = m.groupValues[2].trimEnd('·', '/', '(')
                if (unit.isEmpty() || unit.substringBefore('(') in Expr.FUNCTIONS) return@replace m.value
                val fit = (unit.length downTo 1).firstNotNullOfOrNull { n -> try { Units.parse(unit.take(n)).let { n to it } } catch (_: ExprError) { null } } ?: return@replace m.value
                val name = "Q${vars.size}"
                vars[name] = Quantity(m.groupValues[1].replace(',', '.').toDouble() * fit.second.factor + fit.second.shift, fit.second.dims)
                name + m.groupValues[2].drop(fit.first)
            }
            return try {
                val got = Expr.parse(marked, vars.keys).measure(vars)
                if (!got.value.isFinite()) null else "$clean = ${amount(got)}"
            } catch (_: ExprError) { null }
        }

        private fun amount(q: Quantity) = Units.show(q.value) + if (q.dims.none) "" else " ${q.dims}"
        private fun gap(unit: String) = if (unit.isBlank()) "" else if (unit.startsWith("°") && unit.length == 1) unit else " $unit"
        private fun about(text: String) = if (text.isBlank()) "" else " — ${text.trim()}"
    }
}
