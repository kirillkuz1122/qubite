package online.qubiteapp.app.ink

import kotlin.math.PI
import online.qubiteapp.app.ink.math.Expr
import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Quantity
import online.qubiteapp.app.ink.math.Solve
import online.qubiteapp.app.ink.math.Units
import online.qubiteapp.app.ink.math.measure
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Формулы и единицы: считает программа, поэтому она обязана быть точной. */
class MathTest {
    private fun calc(text: String, vararg vars: Pair<String, Double>) = Expr.parse(text).value(vars.toMap())

    @Test fun formulasAreReadAsPeopleWriteThem() {
        assertEquals(14.0, calc("2+3*4"), 0.0); assertEquals(20.0, calc("(2+3)·4"), 0.0); assertEquals(512.0, calc("2^3^2"), 0.0); assertEquals(-9.0, calc("-3²"), 0.0)
        assertEquals(.125, calc("2^-3"), 0.0); assertEquals(2.5, calc("5/2"), 0.0); assertEquals(2.5, calc("2,5"), 0.0); assertEquals(6.02e23, calc("6.02e23"), 1e12)
        assertEquals(7.0, calc("2x+1", "x" to 3.0), 0.0); assertEquals(24.0, calc("ax²", "a" to 6.0, "x" to 2.0), 0.0); assertEquals(12.0, calc("3(x+1)", "x" to 3.0), 0.0)
        assertEquals(1.0, calc("sin(π/2)"), 1e-12); assertEquals(calc("sin(2*x)", "x" to .7), calc("sin 2x", "x" to .7), 1e-12)
        assertEquals(calc("sin(x)*cos(x)", "x" to .7), calc("sin x cos x", "x" to .7), 1e-12); assertEquals(3.0, calc("√9"), 0.0); assertEquals(5.0, calc("√(9+16)"), 0.0)
        assertEquals(4.0, calc("|x-7|", "x" to 3.0), 0.0); assertEquals(-2.0, calc("x^(1/3)", "x" to -8.0), 1e-9); assertEquals(1.0, calc("tg(x)", "x" to PI / 4), 1e-12)
        assertEquals("v₀ и t — разные буквы", 26.0, Expr.parse("v0t+a*t^2/2", setOf("v0")).value(mapOf("v0" to 5.0, "t" to 4.0, "a" to .75)), 1e-12)
        assertEquals(listOf("a", "x", "b"), Expr.parse("ax+b").names())
        for (bad in listOf("", "2+", "(2+3", "2)", "x $ 3", "sin")) assertThrows(bad, ExprError::class.java) { Expr.parse(bad) }
    }

    @Test fun formulasAreShownAsInANotebook() {
        fun show(text: String, vararg known: String) = Expr.parse(text, known.toSet()).show()
        assertEquals("m·v²/2", show("m*v^2/2")); assertEquals("v₀ + a·t", show("v0+a*t", "v0")); assertEquals("(a + b)·c", show("(a+b)*c")); assertEquals("a/(b·c)", show("a/(b*c)"))
        assertEquals("√(2·g·h)", show("sqrt(2*g*h)")); assertEquals("a − (b − c)", show("a-(b-c)")); assertEquals("(−a)²", show("(-a)^2")); assertEquals("−a²", show("-a^2"))
    }

    @Test fun unitsAreUnderstood() {
        fun si(text: String) = Units.parse(text).factor
        assertEquals(1000.0 / 3600, si("км/ч"), 1e-12); assertEquals(3.6e6, si("кВт·ч"), 1e-3); assertEquals(1000.0, si("г/см³"), 1e-6); assertEquals(1.0, si("Дж/(кг·°C)"), 0.0)
        assertEquals(Units.parse("Н").dims, Units.parse("кг*м/с^2").dims); assertEquals(Units.parse("Ом").dims, Units.parse("В/А").dims); assertEquals(Units.parse("Дж").dims, Units.parse("Н·м").dims)
        assertEquals(Units.parse("Ф").dims, Units.parse("Кл/В").dims); assertEquals(Units.parse("Гн").dims, Units.parse("В·с/А").dims); assertEquals(Units.parse("Тл").dims, Units.parse("Н/(А·м)").dims)
        assertEquals("Н", Units.parse("кг·м/с²").dims.toString()); assertEquals("м/с²", Units.parse("м/с^2").dims.toString()); assertEquals("кг/м³", Units.parse("г/л").dims.toString())
        assertThrows(ExprError::class.java) { Units.parse("попугай") }
    }

    @Test fun numbersLookRussian() {
        assertEquals("0,3333", Units.show(1.0 / 3)); assertEquals("23750", Units.show(23750.0)); assertEquals("−1,5", Units.show(-1.5)); assertEquals("6,02·10²³", Units.show(6.02e23)); assertEquals("1,6·10⁻¹⁹", Units.show(1.6e-19))
        assertEquals("0,3", Units.show(.1 + .2)); assertEquals("0", Units.show(0.0)); assertEquals("не определено", Units.show(Double.NaN))
    }

    @Test fun metersDoNotAddToSeconds() {
        val vars = mapOf("s" to Quantity(10.0, Units.parse("м").dims), "t" to Quantity(2.0, Units.parse("с").dims))
        assertEquals("м/с", Expr.parse("s/t").measure(vars).dims.toString())
        assertThrows(ExprError::class.java) { Expr.parse("s+t").measure(vars) }
        assertThrows(ExprError::class.java) { Expr.parse("sin(s)").measure(vars) }
        assertEquals(Units.parse("м").dims, Expr.parse("sqrt(s*s)").measure(vars).dims)
    }

    @Test fun planIsCalculatedExactly() {
        val plan = JSONObject("""{"given":[{"name":"m","value":"200","unit":"г","about":"масса"},{"name":"v0","value":"36","unit":"км/ч"},{"name":"t","value":"4","unit":"с"}],
            "steps":[{"name":"a","expr":"v0/t","unit":"м/с^2","why":"ускорение"},{"name":"F","expr":"m*a","unit":"Н","why":"второй закон Ньютона"}],"answer":"F"}""")
        val done = Solve.plan(plan)
        assertNull(done.problem)
        assertTrue(done.text, "m = 200 г = 0,2 кг — масса" in done.text && "v₀ = 36 км/ч = 10 м/с" in done.text)
        assertTrue(done.text, "a = v₀/t = 10/4 = 2,5 м/с^2 — ускорение" in done.text && done.text.endsWith("**Ответ:** F = 0,5 Н"))
        // Нагрев: градусы Цельсия, разность не меняется.
        val heat = Solve.plan(JSONObject("""{"given":[{"name":"c","value":"4200","unit":"Дж/(кг·°C)"},{"name":"m","value":"2","unit":"кг"},{"name":"t1","value":"20","unit":"°C"},{"name":"t2","value":"100","unit":"°C"}],
            "steps":[{"name":"Q","expr":"c*m*(t2-t1)","unit":"кДж"}],"answer":"Q"}"""))
        assertTrue(heat.text, heat.text.endsWith("Q = 672 кДж"))
        // Ошибка в формуле видна по единицам.
        val wrong = Solve.plan(JSONObject("""{"given":[{"name":"m","value":2,"unit":"кг"},{"name":"v","value":3,"unit":"м/с"}],"steps":[{"name":"E","expr":"m*v","unit":"Дж"}],"answer":"E"}"""))
        assertTrue(wrong.problem.orEmpty(), wrong.problem!!.startsWith("Единицы не сходятся"))
        assertTrue(Solve.plan(JSONObject("""{"given":[],"steps":[{"name":"x","expr":"1/0","unit":""}]}""")).problem!!.contains("деление на ноль"))
        assertTrue(Solve.plan(JSONObject("{}")).problem != null)
    }

    @Test fun plainLineIsCalculatedToo() {
        assertEquals("2+2·2 = 6", Solve.line("2+2·2 =")); assertEquals("2,5 кг * 9,8 м/с² = 24,5 Н", Solve.line("2,5 кг * 9,8 м/с²")); assertEquals("sqrt(2)^2 = 2", Solve.line("sqrt(2)^2"))
        assertEquals("90 км / 1,5 ч = 16,67 м/с", Solve.line("90 км / 1,5 ч"))
        for (words in listOf("Почему здесь 5?", "объясни шаг 2", "привет")) assertNull(words, Solve.line(words))
    }
}
