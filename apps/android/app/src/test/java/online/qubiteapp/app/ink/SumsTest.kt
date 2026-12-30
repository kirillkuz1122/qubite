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
        '(' to listOf(listOf(.35f to -1f, .1f to -.7f, .1f to -.3f, .35f to 0f)),
        ')' to listOf(listOf(.1f to -1f, .35f to -.7f, .35f to -.3f, .1f to 0f)),
        '/' to listOf(listOf(.55f to -1f, .05f to 0f)),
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
        // Нелинейные уравнения (включая модуль, неизвестную в дробном знаменателе, x²), формулы с двумя неизвестными и тождества не решаются как одно значение.
        assertNull(Count.solveOne("x² = 4"))
        assertNull(Count.solveOne("abs(x + 2) = 3"))
        assertNull(Count.solveOne("|x + 2| = 3"))
        assertNull(Count.solveOne("1/(x + 1) = 2"))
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

    /** Снимок владельца 30.12.2026: вертикальные дроби «4/2 =» и «(4+1)/2 =» одна под другой. */
    @Test fun verticalFractionsAreFoundAndCalculated() {
        fun bar(left: Float, right: Float, y: Float, born: Long): InkStroke {
            val pts = FloatArray(12 * 4) { i ->
                val k = i / 4
                when (i % 4) {
                    0 -> left + (right - left) * k / 11f
                    1 -> y
                    2 -> .5f
                    else -> k * 8f
                }
            }
            return InkStroke(PenKind.Pen, 0, 2f, pts).at(Place(born = born))
        }

        fun fraction(num: String, den: String, x0: Float, barY: Float, seed: Int, baseBorn: Long): Pair<List<InkStroke>, List<InkStroke>> {
            val numRow = row(num, 30f, seed, x0 = x0, y0 = barY - 10f)
            val denRow = row(den, 30f, seed + 1, x0 = x0, y0 = barY + 42f)
            val numBox = numRow.box()!!
            val denBox = denRow.box()!!
            val wide = maxOf(numBox.width, denBox.width)
            val shiftNum = (wide - numBox.width) / 2f
            val shiftDen = (wide - denBox.width) / 2f
            val shiftedNum = numRow.mapIndexed { i, s -> s.turned(Turn.move(shiftNum, 0f)).at(Place(born = baseBorn + i * 100L)) }
            val shiftedDen = denRow.mapIndexed { i, s -> s.turned(Turn.move(shiftDen, 0f)).at(Place(born = baseBorn + 2_000L + i * 100L)) }
            val lineBar = bar(x0 - 6f, x0 + wide + 6f, barY, baseBorn + 1_000L)
            val eq = row("=", 30f, seed + 2, x0 = x0 + wide + 18f, y0 = barY + 15f).mapIndexed { i, s -> s.at(Place(born = baseBorn + 4_000L + i * 100L)) }
            return (shiftedNum + lineBar + shiftedDen) to eq
        }

        val sums = Sums(hand, emptyMap())
        val (topBody, topEq) = fraction("4", "2", x0 = 150f, barY = 200f, seed = 21, baseBorn = 10_000L)
        val (botBody, botEq) = fraction("4+1", "2", x0 = 150f, barY = 390f, seed = 31, baseBorn = 20_000L)
        val sheet = topBody + topEq + botBody + botEq

        val gotTop = Sums.before(topEq, sheet)
        assertEquals("верхняя дробь собрана целиком", topBody.map { it.id }.toSet(), gotTop.map { it.id }.toSet())
        val readTop = sums.read(gotTop) { Count.answer(it) }
        assertEquals("4/2 = 2", "2", readTop?.meaning)

        val gotBot = Sums.before(botEq, sheet)
        assertEquals("нижняя дробь собрана целиком и не цепляет верхнюю", botBody.map { it.id }.toSet(), gotBot.map { it.id }.toSet())
        val readBot = sums.read(gotBot) { Count.answer(it) }
        assertEquals("(4+1)/2 = 2,5", "2,5", readBot?.meaning)

        // Составной пример: число + дробь («1 + (4+1)/2 = 3,5») и дробь + число («(4+1)/2 + 3 = 5,5»).
        val prefix = row("1+", 30f, 41, x0 = 80f, y0 = 405f).mapIndexed { i, s -> s.at(Place(born = 1_000L + i * 100L)) }
        val compoundLeft = prefix + botBody + botEq
        val gotLeft = Sums.before(botEq, compoundLeft)
        assertEquals("1 + (4+1)/2 = 3,5", "3,5", sums.read(gotLeft) { Count.answer(it) }?.meaning)

        val suffix = row("+3", 30f, 42, x0 = botBody.box()!!.right + 16f, y0 = 405f).mapIndexed { i, s -> s.at(Place(born = 26_000L + i * 100L)) }
        val endEq = row("=", 30f, 43, x0 = suffix.box()!!.right + 14f, y0 = 405f).mapIndexed { i, s -> s.at(Place(born = 28_000L + i * 100L)) }
        val gotRight = Sums.before(endEq, botBody + suffix + endEq)
        assertEquals("(4+1)/2 + 3 = 5,5", "5,5", sums.read(gotRight) { Count.answer(it) }?.meaning)

        // Деление на вертикальную дробь: «8 : (4/2) = 4», а не «(8:4)/2 = 1».
        val divLeft = row("8:", 30f, 44, x0 = 104f, y0 = 215f).mapIndexed { i, s -> s.at(Place(born = 1_000L + i * 100L)) }
        val gotDiv = Sums.before(topEq, divLeft + topBody + topEq)
        assertEquals("8 : (4/2) = 4", "4", sums.read(gotDiv) { Count.answer(it) }?.meaning)

        // Обычное вычитание между плотными строками не цепляет соседние цифры как числитель/знаменатель.
        val denseAbove = row("99999", 30f, 45, x0 = 100f, y0 = 350f)
        val denseMid = row("12−5=", 30f, 46, x0 = 100f, y0 = 400f)
        val denseBelow = row("88888", 30f, 47, x0 = 100f, y0 = 450f)
        val denseMark = denseMid.takeLast(2)
        val gotDense = Sums.before(denseMark, denseAbove + denseMid + denseBelow)
        assertEquals("вычитание между плотными строками остаётся собой", denseMid.dropLast(2).map { it.id }.toSet(), gotDense.map { it.id }.toSet())
        assertEquals("12 − 5 = 7", "7", sums.read(gotDense) { Count.answer(it) }?.meaning)

        // Близкая посторонняя строка прямо над числителем настоящей дроби не цепляется к числителю.
        val foreignOver = row("77", 30f, 48, x0 = 158f, y0 = 140f).mapIndexed { i, s -> s.at(Place(born = 500L + i * 50L)) }
        val gotNear = Sums.before(topEq, foreignOver + topBody + topEq)
        assertEquals("соседняя строка над числителем не попадает в дробь", topBody.map { it.id }.toSet(), gotNear.map { it.id }.toSet())
        assertEquals("4/2 = 2 с соседней строкой выше", "2", sums.read(gotNear) { Count.answer(it) }?.meaning)

        // Отрицательный знаменатель: дробная черта шириной ~48 px перед «−2» не принимается за «=».
        val negNum = row("4", 30f, 49, x0 = 169f, y0 = 560f).mapIndexed { i, s -> s.at(Place(born = 31_000L + i * 100L)) }
        val negBar = bar(154f, 202f, 576f, born = 32_000L)
        val negDen = row("−2", 30f, 50, x0 = 158f, y0 = 618f).mapIndexed { i, s -> s.at(Place(born = 32_500L + i * 100L)) }
        val negEq = row("=", 30f, 51, x0 = 218f, y0 = 590f).mapIndexed { i, s -> s.at(Place(born = 34_000L + i * 100L)) }
        val negBody = negNum + negBar + negDen
        val gotNeg = Sums.before(negEq, negBody + negEq)
        assertEquals("4/(−2) = −2", "−2", sums.read(gotNeg) { Count.answer(it) }?.meaning)

        // Деление на ноль в числителе вертикальной дроби «(5:0)/2 =» не подменяется на «(5:4)/2 = 0,625».
        val zNum = row("5:0", 30f, 52, x0 = 148f, y0 = 700f).mapIndexed { i, s -> s.at(Place(born = 41_000L + i * 100L)) }
        val zBar = bar(142f, 204f, 714f, born = 42_000L)
        val zDen = row("2", 30f, 53, x0 = 165f, y0 = 758f).mapIndexed { i, s -> s.at(Place(born = 43_000L + i * 100L)) }
        val zEq = row("=", 30f, 54, x0 = 218f, y0 = 728f).mapIndexed { i, s -> s.at(Place(born = 44_000L + i * 100L)) }
        val gotZero = Sums.before(zEq, zNum + zBar + zDen + zEq)
        assertNull("(5:0)/2 не даёт ответа", sums.read(gotZero) { Count.answer(it) })

        // Компактная дробь: знаменатель всего в 5 px под чертой не принимается за «шапочку» цифры.
        val cNum = row("4", 30f, 55, x0 = 107f, y0 = 890f).mapIndexed { i, s -> s.at(Place(born = 51_000L + i * 100L)) }
        val cBar = bar(100f, 130f, 900f, born = 52_000L)
        val cDen = row("2", 30f, 56, x0 = 107f, y0 = 935f).mapIndexed { i, s -> s.at(Place(born = 53_000L + i * 100L)) }
        val cEq = row("=", 30f, 57, x0 = 148f, y0 = 915f).mapIndexed { i, s -> s.at(Place(born = 54_000L + i * 100L)) }
        val gotCompact = Sums.before(cEq, cNum + cBar + cDen + cEq)
        assertEquals("компактная 4/2 = 2", "2", sums.read(gotCompact) { Count.answer(it) }?.meaning)

        // Вложенная вертикальная дробь в числителе: «(8/2)/2 = 2».
        val inNum = row("8", 30f, 58, x0 = 160f, y0 = 1038f).mapIndexed { i, s -> s.at(Place(born = 61_000L + i * 100L)) }
        val inBar = bar(150f, 194f, 1050f, born = 62_000L)
        val inDen = row("2", 30f, 59, x0 = 160f, y0 = 1092f).mapIndexed { i, s -> s.at(Place(born = 63_000L + i * 100L)) }
        val outBar = bar(140f, 204f, 1100f, born = 64_000L)
        val outDen = row("2", 30f, 60, x0 = 160f, y0 = 1142f).mapIndexed { i, s -> s.at(Place(born = 65_000L + i * 100L)) }
        val nestEq = row("=", 30f, 64, x0 = 220f, y0 = 1115f).mapIndexed { i, s -> s.at(Place(born = 66_000L + i * 100L)) }
        val nestBody = inNum + inBar + inDen + outBar + outDen
        val gotNest = Sums.before(nestEq, nestBody + nestEq)
        assertEquals("вложенная дробь собрана целиком", nestBody.map { it.id }.toSet(), gotNest.map { it.id }.toSet())
        assertEquals("(8/2)/2 = 2", "2", sums.read(gotNest) { Count.answer(it) }?.meaning)

        // Близкий «+» сразу справа от дробной черты («4/2 + 3 = 5») не попадает в знаменатель.
        val closeBarRight = topBody.box()!!.right
        val closePlus3 = row("+3", 30f, 65, x0 = closeBarRight + 2f, y0 = 216f).mapIndexed { i, s -> s.at(Place(born = 71_000L + i * 100L)) }
        val closeEq = row("=", 30f, 66, x0 = closePlus3.box()!!.right + 14f, y0 = 215f).mapIndexed { i, s -> s.at(Place(born = 73_000L + i * 100L)) }
        val gotClosePlus = Sums.before(closeEq, topBody + closePlus3 + closeEq)
        assertEquals("4/2 + 3 = 5", "5", sums.read(gotClosePlus) { Count.answer(it) }?.meaning)
    }

    /** Снимок владельца 30.12.2026: «5/0 =» и «5:0 =» не превращаются в «5/4 = 1,25», а «√((-1)²) = 1». */
    @Test fun divisionByZeroAndRoofedRadical() {
        val slashHand = Hand("01234567890123456789,=+×−()/".mapIndexed { i, c -> c to sign(c, 24f, Random(i)) }, emptyList())
        val sums = Sums(slashHand, emptyMap())
        assertEquals("1", Count.answer("√((−1)²)="))
        assertNull("5/0 не подменяется на 5/4", sums.read(row("5/0=", 30f, 61)) { Count.answer(it) })
        assertNull("5:0 не подменяется на 5:4", sums.read(row("5:0=", 30f, 62)) { Count.answer(it) })
        assertEquals("5/4 всё ещё считается", "1,25", sums.read(row("5/4=", 30f, 63)) { Count.answer(it) }?.meaning)

        // Корень с длинной крышей: «√(16) = 4» и «√((-1)²) = 1».
        fun radical(left: Float, right: Float, top: Float, bottom: Float, born: Long): InkStroke {
            val mid = (top + bottom) * .55f
            val valleyX = left + (bottom - top) * .28f
            val peakX = left + (bottom - top) * .55f
            val pts = listOf(
                left to mid,
                valleyX to bottom,
                peakX to top,
                right to top,
            )
            val dense = ArrayList<Pair<Float, Float>>()
            for (i in 0 until pts.lastIndex) {
                for (k in 0 until 6) {
                    dense += pts[i].first + (pts[i + 1].first - pts[i].first) * k / 6f to
                        pts[i].second + (pts[i + 1].second - pts[i].second) * k / 6f
                }
            }
            dense += pts.last()
            return InkStroke(
                PenKind.Pen,
                0,
                2f,
                FloatArray(dense.size * 4) { idx ->
                    val (x, y) = dense[idx / 4]
                    when (idx % 4) {
                        0 -> x; 1 -> y; 2 -> .5f; else -> idx / 4 * 8f
                    }
                },
            ).at(Place(born = born))
        }

        val inner16 = row("16", 30f, 71, x0 = 160f, y0 = 300f).mapIndexed { i, s -> s.at(Place(born = 2_000L + i * 100L)) }
        val rad16 = radical(left = 128f, right = inner16.box()!!.right + 10f, top = 262f, bottom = 304f, born = 1_000L)
        val eq16 = row("=", 30f, 72, x0 = inner16.box()!!.right + 20f, y0 = 300f).mapIndexed { i, s -> s.at(Place(born = 4_000L + i * 100L)) }
        val got16 = Sums.before(eq16, listOf(rad16) + inner16 + eq16)
        assertEquals("√(16) = 4", "4", sums.read(got16) { Count.answer(it) }?.meaning)

        val base = row("(−1)", 30f, 81, x0 = 160f, y0 = 420f)
        val exp2 = row("2", 16f, 82, x0 = base.box()!!.right + 2f, y0 = 398f)
        val innerSq = (base + exp2).mapIndexed { i, s -> s.at(Place(born = 12_000L + i * 100L)) }
        val radSq = radical(left = 124f, right = innerSq.box()!!.right + 8f, top = 378f, bottom = 424f, born = 11_000L)
        val eqSq = row("=", 30f, 83, x0 = innerSq.box()!!.right + 20f, y0 = 420f).mapIndexed { i, s -> s.at(Place(born = 15_000L + i * 100L)) }
        val gotSq = Sums.before(eqSq, listOf(radSq) + innerSq + eqSq)
        assertEquals("√((-1)²) = 1", "1", sums.read(gotSq) { Count.answer(it) }?.meaning)

        // Оператор «+» вплотную справа от крыши корня остаётся снаружи: «√(16) + 4 = 8».
        val roofEnd = inner16.box()!!.right + 4f
        val radClose = radical(left = 128f, right = roofEnd, top = 262f, bottom = 304f, born = 21_000L)
        val plus4 = row("+4", 30f, 84, x0 = roofEnd + 2f, y0 = 300f).mapIndexed { i, s -> s.at(Place(born = 23_000L + i * 100L)) }
        val eqPlus = row("=", 30f, 85, x0 = plus4.box()!!.right + 16f, y0 = 300f).mapIndexed { i, s -> s.at(Place(born = 25_000L + i * 100L)) }
        val gotPlus = Sums.before(eqPlus, listOf(radClose) + inner16 + plus4 + eqPlus)
        assertEquals("√(16) + 4 = 8", "8", sums.read(gotPlus) { Count.answer(it) }?.meaning)

        // Запись с переменной и делением на ноль в одной строке («x = 5   5:0 =») не подменяется на «5·0 = 0».
        val xHand = Hand(
            ("01234567890123456789,=+×−()/".mapIndexed { i, c -> c to sign(c, 24f, Random(i)) }) +
                ('x' to sign('×', 24f, Random(99))),
            emptyList(),
        )
        val xSums = Sums(xHand, emptyMap())
        val assign = row("×=5", 30f, 86, x0 = 100f, y0 = 520f)
        val divZero = row("5:0=", 30f, 87, x0 = assign.box()!!.right + 42f, y0 = 520f)
        val multiLine = (assign + divZero).mapIndexed { i, s -> s.at(Place(born = 31_000L + i * 100L)) }
        assertNull(
            "x = 5; 5:0 не даёт ложного ответа 0",
            xSums.read(multiLine.dropLast(2), setOf('x'), whole = true) { Count.answer("$it=") },
        )

        // Длинная наклонная строка (~8,5°) не обрезается: Sums.before собирает все штрихи до начала выражения.
        val flat = row("123456789+123456789=", 30f, 88, x0 = 100f, y0 = 640f)
        val rad = Math.toRadians(8.5).toFloat()
        val slanted = flat.map { it.turned(Turn(1f, rad, 0f, 0f)) }
        val slantedBody = slanted.dropLast(2)
        val slantedMark = slanted.takeLast(2)
        val gotSlanted = Sums.before(slantedMark, slanted)
        assertEquals(
            "длинная наклонная строка сохраняет все операнды",
            slantedBody.map { it.id }.toSet(),
            gotSlanted.map { it.id }.toSet(),
        )
    }

    /** Снимок владельца 30.12.2026: «5/(2−2)» не даёт 0, «3:0» не определено, «0:3 = 0», вертикальная «9/3 = 3», «5/x = 2,5» → «x = 2». */
    @Test fun realExamplesFromOwner() {
        val slashHand = Hand("01234567890123456789,=+×−()/:".mapIndexed { i, c -> c to sign(c, 24f, Random(i)) }, emptyList())
        val sums = Sums(slashHand, emptyMap())

        assertNull("5/(2−2)= не даёт ложного ответа", sums.read(row("5/(2−2)=", 30f, 201)) { Count.answer(it) })
        assertEquals("0:3 = 0", "0", sums.read(row("0:3=", 30f, 202)) { Count.answer(it) }?.meaning)
        assertNull("3:0 не определено", sums.read(row("3:0=", 30f, 203)) { Count.answer(it) })
        assertNull("5/0 не определено", sums.read(row("5/0=", 30f, 204)) { Count.answer(it) })
        assertEquals("0:3=", "0", Count.answer("0:3="))
        assertNull("3:0=", Count.answer("3:0="))
        assertNull("5/(2−2)=", Count.answer("5/(2−2)="))

        // Вертикальная дробь «9/3 = 3».
        fun bar(left: Float, right: Float, y: Float, born: Long): InkStroke {
            val pts = FloatArray(12 * 4) { i ->
                val k = i / 4
                when (i % 4) {
                    0 -> left + (right - left) * k / 11f
                    1 -> y
                    2 -> .5f
                    else -> k * 8f
                }
            }
            return InkStroke(PenKind.Pen, 0, 2f, pts).at(Place(born = born))
        }
        val numRow = row("9", 30f, 301, x0 = 150f, y0 = 190f).mapIndexed { i, s -> s.at(Place(born = 10_000L + i * 100L)) }
        val denRow = row("3", 30f, 302, x0 = 150f, y0 = 242f).mapIndexed { i, s -> s.at(Place(born = 12_000L + i * 100L)) }
        val barStroke = bar(144f, 186f, 200f, born = 11_000L)
        val eq = row("=", 30f, 303, x0 = 198f, y0 = 215f).mapIndexed { i, s -> s.at(Place(born = 13_000L + i * 100L)) }
        val body = numRow + barStroke + denRow
        val got = Sums.before(eq, body + eq)
        assertEquals("9/3 собрана целиком", body.map { it.id }.toSet(), got.map { it.id }.toSet())
        assertEquals("вертикальная 9/3 = 3", "3", sums.read(got) { Count.answer(it) }?.meaning)

        // Деление на неизвестную: «5/x = 2,5», а «x =» ниже даёт 2.
        val chain = Count.facts("5/x = 2,5")
        assertEquals(2.0, chain["x"]!!, 1e-9)
        assertEquals("2", Count.answer("x =", chain))
        assertEquals("0,5", Count.answer("x =", Count.facts("1/x = 2")))
    }
}
