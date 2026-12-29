package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.math.Expr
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
            "\$\\frac{1}{2x}\$, \$\\frac{m}{ab}\$, \$\\frac{mv^2}{2}\$" to "1/(2x), m/(ab), mv²/2", "\$\\frac{\\Delta x}{\\Delta t}\$ и \$\\frac{1}{v_0^2}\$" to "Δx/Δt и 1/v₀²", "\$\\frac{A}{F_{упр}}\$" to "A/Fупр",
            "\$\\frac{1}{2}mv^2\$ и \$\\frac{1}{2}\\pi r\$" to "(1/2)mv² и (1/2)πr", "\$\\frac{1}{2} \\cdot x\$" to "1/2 ·x", "\$\\frac{3}{4}\\text{ кг}\$" to "3/4 кг",
            "\$\\sqrt{2x}\$, \$\\sqrt{2}x\$, \$\\sqrt{2} x\$, \$\\sqrt{a+b}c\$" to "√(2x), √2·x, √2·x, √(a+b)c",
            "\$\\frac{\\sqrt{3}}{2}\\cos x\$ и \$\\frac{1}{\\sqrt{\\varepsilon_0\\mu_0}}\$" to "(√3/2) cos x и 1/√(ε₀μ₀)", "\$2\\sin\\frac{x+y}{2}\\cos\\frac{x-y}{2}\$" to "2 sin ((x+y)/2) cos ((x−y)/2)",
            "\$\\frac{d}{dx}f\$, \$\\frac{dL}{dt}\$, \$\\frac{d^2x}{dt^2}\$, \$\\frac{\\partial f}{\\partial x}\$" to "(d/dx)f, dL/dt, d²x/dt², ∂f/∂x", "\$\\tan x = \\sqrt{3} \\iff x = 1\$" to "tan x = √3 ⇔ x = 1",
            "\$x_{i+1} = a_n\$" to "xᵢ₊₁ = aₙ", "\$x_{1,2}\$" to "x₁,₂", "\$a_c\$ и \$S_{ABC}\$" to "a_c и S_(ABC)", "\$F_т = m g\$" to "Fт = m g",
        )) assertEquals(tex, plain, readable(tex))
    }

    /** Скобки — чтобы калькулятор и человек поняли запись так же, как LaTeX. */
    @Test fun groupsKeepTheirValue() {
        val at = mapOf("x" to 3.0, "a" to 2.0, "b" to 5.0)
        for ((tex, value) in listOf("\\frac{1}{2x}" to 1 / 6.0, "\\frac{1}{2}x" to 1.5, "\\frac{a}{bx}" to 2 / 15.0, "\\sqrt{2x}" to Math.sqrt(6.0), "\\sqrt{2}x" to 3 * Math.sqrt(2.0), "\\frac{a}{b}^2" to .16, "\\frac{ab}{2}" to 5.0, "\\sin\\frac{x}{2}" to Math.sin(1.5), "\\ln\\frac{b}{a}x" to 3 * Math.log(2.5), "\\frac{1}{\\sqrt{ab}}" to 1 / Math.sqrt(10.0), "2\\sqrt{a}b" to 10 * Math.sqrt(2.0)))
            assertEquals("$tex → ${readable("\$$tex\$")}", value, Expr.parse(readable("\$$tex\$")).value(at), 1e-9)
        assertEquals(listOf("Δx", "Δt"), Expr.parse(readable("\$\\frac{\\Delta x}{\\Delta t}\$")).names())
    }

    @Test fun ordinaryTextStaysAsItIs() {
        for (text in listOf("Цена 5\$ и 10\$", "просто текст", "a_b * c", "100 \$", "C:\\Users", "**Ответ:** 5 Н")) if ('\\' !in text) assertEquals(text, readable(text))
        assertEquals("незакрытая скобка не роняет", "√(2+x", readable("\$\\sqrt{2+x\$").removeSuffix(")"))
    }

    @Test fun systemsKeepTheirLines() = assertEquals("{ x + y = 5\nx − y = 1", readable("\$\$\\begin{cases} x + y = 5 \\\\ x - y = 1 \\end{cases}\$\$"))
}
