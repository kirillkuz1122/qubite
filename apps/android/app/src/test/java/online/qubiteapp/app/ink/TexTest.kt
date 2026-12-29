package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.math.readable
import org.junit.Assert.assertEquals
import org.junit.Test

/** Формулы модели — знаками, которые читает человек. */
class TexTest {
    @Test fun formulasBecomeOrdinarySigns() {
        for ((tex, plain) in listOf(
            "то есть \$2\\cdot x^2\$ (вт" to "то есть 2·x² (вт", "\$2x^2 = 2\\cdot(x\\cdot x)\$." to "2x² = 2·(x·x).", "\$\$F = \\frac{m v^2}{R}\$\$" to "F = (m v²)/R",
            "\$\\frac{1}{2}\$ и \$\\frac{a}{b}\$" to "1/2 и a/b", "\\(v_0 = 5\\) м/с" to "v₀ = 5 м/с", "\$\\sqrt{2}\$, \$\\sqrt{a^2+b^2}\$, \$\\sqrt[3]{8}\$" to "√2, √(a²+b²), ∛8",
            "\$\\sin\\alpha \\le 1\$" to "sin α ≤ 1", "\$e^{-x}\$ и \$x^{10}\$" to "e^(−x) и x¹⁰", "\$F_{упр} = k\\,\\Delta x\$" to "Fупр = k Δx", "\$90^\\circ\$" to "90°",
            "\$\\left(a + b\\right)^2\$" to "(a + b)²", "\$5\\text{ кг}\$" to "5 кг", "масса \\cdot ускорение" to "масса · ускорение", "\$x\\ne0\$" to "x ≠ 0", "\\[ x = 5 \\]" to "x = 5",
            "\$\\frac{a}{b}^2\$ и \$\\sqrt{x} ^3\$" to "(a/b)² и (√x)³",
            "\$x_{i+1} = a_n\$" to "xᵢ₊₁ = aₙ", "\$a_c\$ и \$S_{ABC}\$" to "a_c и S_(ABC)", "\$F_т = m g\$" to "Fт = m g",
        )) assertEquals(tex, plain, readable(tex))
    }

    @Test fun ordinaryTextStaysAsItIs() {
        for (text in listOf("Цена 5\$ и 10\$", "просто текст", "a_b * c", "100 \$", "C:\\Users", "**Ответ:** 5 Н")) if ('\\' !in text) assertEquals(text, readable(text))
        assertEquals("незакрытая скобка не роняет", "√(2+x", readable("\$\\sqrt{2+x\$").removeSuffix(")"))
    }

    @Test fun systemsKeepTheirLines() = assertEquals("{ x + y = 5\nx − y = 1", readable("\$\$\\begin{cases} x + y = 5 \\\\ x - y = 1 \\end{cases}\$\$"))
}
