package online.qubiteapp.app.ink

import kotlin.random.Random
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Reader
import online.qubiteapp.app.ink.hand.Sums
import online.qubiteapp.app.ink.hand.draft
import online.qubiteapp.app.ink.math.Count
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.tight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Калькулятор на листе: что написано, где это на листе и сколько выйдет. */
class SumsTest {
    /** Знаки простыми линиями: высота цифры — 1, низ — 0. Каждый штрих — в том направлении, в каком ведут перо. */
    private val shapes: Map<Char, List<List<Pair<Float, Float>>>> = mapOf(
        '0' to listOf(listOf(.3f to -1f, .05f to -.7f, .05f to -.3f, .3f to 0f, .55f to -.3f, .55f to -.7f, .32f to -1f)), '1' to listOf(listOf(0f to -.7f, .25f to -1f, .25f to 0f)),
        '2' to listOf(listOf(0f to -.8f, .25f to -1f, .5f to -.8f, .4f to -.5f, 0f to 0f, .55f to 0f)), '3' to listOf(listOf(0f to -1f, .5f to -1f, .2f to -.6f, .5f to -.3f, .3f to 0f, 0f to -.1f)),
        '4' to listOf(listOf(.3f to -1f, 0f to -.35f, .6f to -.35f), listOf(.45f to -.6f, .45f to 0f)), '5' to listOf(listOf(.1f to -1f, .05f to -.55f, .45f to -.5f, .5f to -.15f, 0f to 0f), listOf(.1f to -1f, .55f to -1f)),
        '6' to listOf(listOf(.45f to -1f, .1f to -.6f, .05f to -.15f, .35f to 0f, .5f to -.3f, .1f to -.4f)), '7' to listOf(listOf(0f to -1f, .55f to -1f, .15f to 0f)),
        '8' to listOf(listOf(.45f to -.85f, .2f to -1f, .1f to -.75f, .45f to -.3f, .25f to 0f, .05f to -.25f, .45f to -.8f)), '9' to listOf(listOf(.5f to -.8f, .2f to -1f, .05f to -.7f, .4f to -.55f, .5f to -.85f, .45f to 0f)),
        '+' to listOf(listOf(0f to -.5f, .6f to -.5f), listOf(.3f to -.8f, .3f to -.2f)), '×' to listOf(listOf(.05f to -.7f, .45f to -.25f), listOf(.45f to -.7f, .05f to -.25f)),
        '−' to listOf(listOf(0f to -.5f, .6f to -.5f)), '=' to listOf(listOf(0f to -.62f, .6f to -.62f), listOf(0f to -.36f, .6f to -.36f)), ',' to listOf(listOf(.1f to -.1f, .02f to .22f)), '·' to listOf(listOf(.05f to -.5f, .08f to -.47f)),
        ':' to listOf(listOf(.05f to -.7f, .08f to -.68f), listOf(.05f to -.25f, .08f to -.23f)),
    )
    private fun sign(c: Char, size: Float, shake: Random, tilt: Float = 0f): List<InkStroke> = shapes.getValue(c).map { line ->
        val dense = ArrayList<Pair<Float, Float>>(); for (i in 0 until line.lastIndex) for (k in 0 until 6) dense += line[i].first + (line[i + 1].first - line[i].first) * k / 6 to line[i].second + (line[i + 1].second - line[i].second) * k / 6; dense += line.last()
        InkStroke(PenKind.Pen, 0, 2f, FloatArray(dense.size * 4) { val (x, y) = dense[it / 4]; when (it % 4) { 0 -> (x + (shake.nextFloat() - .5f) * .03f) * size; 1 -> (y + (shake.nextFloat() - .5f) * .03f) * size; 2 -> .5f; else -> it / 4 * 8f } }).turned(Turn(1f, tilt, 0f, 0f))
    }
    /** Строка «12+34=» штрихами по порядку письма; [tilt] — насколько наклонены знаки действий. */
    private fun row(text: String, size: Float, seed: Int, x0: Float = 100f, y0: Float = 400f, tilt: Float = 0f): List<InkStroke> {
        val shake = Random(seed); var x = x0; val out = ArrayList<InkStroke>()
        for (c in text) { val made = sign(c, size, shake, if (c in "+×") tilt else 0f).map { it.turned(Turn.move(x, y0)) }; out += made.map { it.at(Place(born = 1_000L * (out.size + 1))) }; x = made.box()!!.right + size * .16f }
        return out
    }
    private val hand = Hand("01234567890123456789,=+×−".mapIndexed { i, c -> c to sign(c, 24f, Random(i)) }, emptyList())

    @Test fun answersAreExact() {
        for ((text, answer) in listOf("12·8=" to "96", "0,1+0,2 =" to "0,3", "S = 5·3 =" to "15", "10:4=" to "2,5", "(3+4)·2=" to "14", "2^10=" to "1024", "√16=" to "4", "7−12=" to "−5", "5²=" to "25", "2 кг · 9,8 м/с² =" to "19,6 Н"))
            assertEquals(text, answer, Count.answer(text))
        assertEquals("значение — в той же строке", "12", Count.answer("x = 5; 2x + 2 =")); assertNull("не определение", Count.answer("5 = 5; 2x + 2 ="))
        assertEquals(mapOf("x" to 5.0, "y" to 2.0), Count.givens("x = 5; y=2")); assertNull(Count.givens("x = 5; 2 + 2"))
        assertEquals("прописную от строчной не отличить", mapOf("M" to 1.0, "m" to 2.0, "v" to 3.0, "V" to 3.0, "F" to 4.0), Count.twins(mapOf("m" to 2.0, "M" to 1.0, "v" to 3.0, "F" to 4.0)))
        for (text in listOf("5=", "F =", "x·3=", "7/0=", "2+=", "=", "масса =", "12,5 =")) assertNull(text, Count.answer(text))
        val known = mapOf("x" to 5.0, "a" to 2.0); assertEquals("15", Count.answer("x·3=", known)); assertEquals("7", Count.answer("x+a=", known)); assertEquals("5", Count.answer("x =", known)); assertNull(Count.answer("x+b=", known))
        assertEquals("x" to 5.0, Count.given("x = 5")); assertEquals("v0" to -2.5, Count.given("v₀ = −2,5")); assertNull(Count.given("x = 5 + 3")); assertNull(Count.given("масса = 5"))
        val named = listOf("v₀ = 5", "t2 = 3").mapNotNull(Count::given).toMap()
        assertEquals("буква с индексом", "10", Count.answer("v₀ · 2 =", named)); assertEquals("20", Count.answer("v₀ + v0·t₂ =", named))
    }

    @Test fun readsWhatIsWritten() {
        val sums = Sums(hand, emptyMap()); var right = 0; val all = listOf("2+2=", "12+34=", "7×8=", "105−97=", "3,5+1,2=", "64:8=", "9·9=", "250+750=", "48−19+5=", "6×7×2=")
        for ((i, text) in all.withIndex()) { val read = sums.read(row(text, 30f, 50 + i)) { Count.answer(it) }; if (read?.meaning == Count.answer(text)) right++ else println("$text → ${read?.text}") }
        assertTrue("верно $right из ${all.size}", right >= all.size - 1)
        // Плюс, наклонённый почти до умножения, всё равно плюс: перо вело сначала вбок, потом вниз.
        assertEquals("4+3=", sums.read(row("4+3=", 30f, 9, tilt = .38f)) { Count.answer(it) }?.text)
        assertNull("не пример", sums.read(row("125=", 30f, 3)) { Count.answer(it) })
    }

    /** Показатель из двух цифр — одно число: 2¹² — это 4096, а не (2¹)². */
    @Test fun powerMayHaveSeveralDigits() {
        fun power(base: String, up: String, seed: Int): List<InkStroke> {
            val low = row(base, 30f, seed); val small = row(up, 15f, seed + 1, x0 = low.box()!!.right + 2f, y0 = 383f); val end = row("=", 30f, seed + 2, x0 = small.box()!!.right + 6f)
            return (low + small + end).mapIndexed { i, s -> s.at(Place(born = 1_000L * (i + 1))) }
        }
        val sums = Sums(hand, emptyMap())
        assertEquals("4096", sums.read(power("2", "12", 70)) { Count.answer(it) }?.meaning); assertEquals("49", sums.read(power("7", "2", 80)) { Count.answer(it) }?.meaning)
        assertEquals("1024", Count.answer("2¹⁰=")); assertEquals("0,125", Count.answer("2⁻³="))
    }

    /** Тире, подчёркивание, черта: высоты у строки нет, и мерить её нечем. */
    @Test fun flatLineIsNotAnExample() {
        val dash = listOf(InkStroke(PenKind.Pen, 0, 2f, FloatArray(40) { if (it % 4 == 0) it * 3f else if (it % 4 == 1) 50f else .5f }))
        val sums = Sums(hand, emptyMap()); assertNull(sums.read(dash) { it }); assertTrue(sums.guesses.isEmpty())
    }

    /** Черновик для модели: пример остаётся примером, даже когда плюс похож на умножение, а строка слов — словами. */
    @Test fun draftKeepsTheSigns() {
        val sums = Sums(hand, emptyMap()); val letters = Reader(hand)
        assertEquals("4+3=", draft(row("4+3=", 30f, 9, tilt = .38f), letters, sums)); assertEquals("12+34=46", draft(row("12+34=46", 30f, 12), letters, sums))
        assertNull("одно число — не пример, а букв этого человека ещё не знаем", draft(row("125", 30f, 3), letters, sums))
        for (text in listOf("2+2=", "2x+6=14", "x=5·3", "√16=4", "3/4")) assertEquals(text, Count.sense(text))
        for (text in listOf("125", "=5", "2+=", "2==3", "x=y", "1=2=3=4")) assertNull(text, Count.sense(text))
    }

    /** Снимок владельца 29.12.2026: «x = 5   2x + 2 =» в одной строке. Сначала значение, потом пример — а не «52x + 2». */
    @Test fun lineMayHoldSeveralStatements() {
        // «x» — двумя штрихами наискось, как умножение; буквой он становится, только если ему дали значение.
        val own = Hand("01234567890123456789,=+×x−".mapIndexed { i, c -> c to sign(if (c == 'x') '×' else c, 24f, Random(i)) }, emptyList()); val sums = Sums(own, emptyMap())
        fun put(text: String, seed: Int, x0: Float) = row(text.replace('x', '×'), 30f, seed, x0)
        for (gap in listOf(30f, 45f)) {
            val first = put("x=5", 11, 100f); val second = put("2x+2", 12, first.box()!!.right + gap); val all = (first + second).mapIndexed { i, s -> s.at(Place(born = 1_000L * (i + 1))) }
            val read = sums.read(all, setOf('x'), whole = true) { Count.answer("$it=") }
            assertEquals("x=5;2x+2", read?.text); assertEquals("12", read?.meaning)
        }
        val row = put("x=5", 13, 100f) + put("2x+2=", 14, 400f); assertEquals("далеко — это разные записи", listOf(6, 8), Sums.phrases(row).map { it.size })
        assertTrue(Sums.equal(row)); assertFalse(Sums.equal(put("2x+2", 15, 0f)))
    }

    @Test fun findsTheExampleOnTheSheet() {
        val above = row("999+1", 30f, 1, y0 = 320f); val line = row("12+34=", 30f, 2); val aside = row("77", 30f, 3, x0 = 700f); val below = row("5", 30f, 4, y0 = 480f)
        val sheet = above + line + aside + below; val mark = line.takeLast(2)
        assertTrue("это «=»", Sums.equals(mark[0], mark[1])); assertFalse("цифра с минусом — нет", Sums.equals(line[0], mark[1]))
        assertFalse("плюс — нет", row("+", 30f, 5).let { Sums.equals(it[0], it[1]) })
        assertEquals("только эта строка и только до «=»", line.dropLast(2).map { it.id }, Sums.before(mark, sheet).map { it.id })
        // Дальше по строке через большой пробел — другой пример.
        val far = row("8+1", 30f, 6, x0 = -300f); assertEquals(line.dropLast(2).map { it.id }, Sums.before(mark, far + sheet).map { it.id })
        assertNotNull(line.map { it.tight }); assertEquals("ничего слева", 0, Sums.before(row("=", 30f, 7), emptyList()).size)
    }

    /** Уравнения выше на листе («5x + 2 = 0») дают корень для строк ниже («5x =» → −2, «x =» → −0,4). */
    @Test fun linearEquationsSolveForLinesBelow() {
        val solved = Count.solveOne("5x + 2 = 0")
        assertNotNull(solved)
        assertEquals("x", solved!!.first)
        assertEquals(-0.4, solved.second, 1e-9)
        val known = Count.twins(Count.facts("5x + 2 = 0"))
        assertEquals("−2", Count.answer("5x =", known))
        assertEquals("−0,4", Count.answer("x =", known))
        // Кириллическая «х» из распознавания почерка — та же переменная x.
        assertEquals("−0,4", Count.answer("х =", Count.twins(Count.facts("5х + 2 = 0"))))
        // Однострочный вариант через «;» и цепочка из двух уравнений.
        assertEquals("−0,4", Count.answer("5x + 2 = 0; x ="))
        val chain = Count.facts("a = 2; 5x + a = 0")
        assertEquals(2.0, chain["a"]!!, 1e-9)
        assertEquals(-0.4, chain["x"]!!, 1e-9)
        // Новое уравнение ниже на листе заменяет старое значение той же буквы, сохраняя параметры выше.
        val fresh = Count.facts("3x − 9 = 0", known)
        assertEquals(3.0, fresh["x"]!!, 1e-9)
        val reSolved = Count.facts("a = 2; x = 1; 5x + a = 0")
        assertEquals(2.0, reSolved["a"]!!, 1e-9)
        assertEquals(-0.4, reSolved["x"]!!, 1e-9)
        assertEquals("−0,4", Count.answer("a = 2; x = 1; 5x + a = 0; x ="))
        // Явная левая часть (y = 3x) переопределяет y, не трогая параметр x справа.
        val explicit = Count.facts("x = 2; y = 1; y = 3x")
        assertEquals(2.0, explicit["x"]!!, 1e-9)
        assertEquals(6.0, explicit["y"]!!, 1e-9)
        // Нелинейные уравнения (включая модуль и деление на неизвестную), формулы с двумя неизвестными и тождества не решаются как одно значение.
        assertNull(Count.solveOne("x² = 4"))
        assertNull(Count.solveOne("abs(x + 2) = 3"))
        assertNull(Count.solveOne("|x + 2| = 3"))
        assertNull(Count.solveOne("1/x = 2"))
        assertNull(Count.solveOne("y = x²"))
        assertNull(Count.solveOne("2x + 3 = 2x + 3"))
        assertNull(Count.solveOne("5 = 5"))
        // Зависимые уравнения распознаются для последующей подстановки из строк выше.
        assertTrue(Count.hasEquationVars("5x + a = 0"))
        assertFalse(Count.hasEquationVars("2 + 2 = 4"))
    }

    /** Формула кривой на листе («y = x²») предлагает график, а уравнения и присваивания — нет. */
    @Test fun plottableFormulasAreDetectedCleanly() {
        assertEquals("y = x²", Count.plottable("y = x²"))
        assertEquals("y = x²", Count.plottable("у = х²"))
        assertEquals("y = a·x² + b", Count.plottable("y = a·x² + b"))
        assertEquals("f(x) = sin(x)", Count.plottable("f(x) = sin(x)"))
        assertEquals("x² + y² = 25", Count.plottable("x² + y² = 25"))
        assertEquals("r = 2·cos(t)", Count.plottable("r = 2·cos(t)"))
        for (nonGraph in listOf("y = 5", "5x + 2 = 0", "2 + 2 = 4", "F = m·a", "S = 5·3", "x = 5")) {
            assertNull(nonGraph, Count.plottable(nonGraph))
        }
    }
}
