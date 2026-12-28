package online.qubiteapp.app.ink

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Morph
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Pages
import online.qubiteapp.app.ink.hand.Reader
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.tight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Моим почерком»: программа режет строки человека на буквы, читает по ним и пишет ими же. */
class ScribeTest {
    /**
     * Выдуманный почерк: у каждой буквы своё движение пера, оно одно и то же от раза к разу и лишь слегка дрожит. Строчная —
     * высотой [size], прописная и цифра — в полтора раза выше. Начало — левый край, низ строки — ноль.
     */
    private fun letter(sign: Char, size: Float, shake: Random): List<InkStroke> {
        val own = Random(sign.code * 7919); val high = if (sign.isLowerCase() || !sign.isLetterOrDigit()) 1f else 1.5f; val wide = .7f + own.nextFloat() * .5f
        return List(1 + own.nextInt(2)) { n ->
            val xy = ArrayList<Float>(); val knots = 4 + own.nextInt(3)
            for (i in 0 until knots) {
                // Крайние точки держат рамку: буква всегда одной высоты и стоит на строке.
                val x = when { n == 0 && i == 0 -> 0f; n == 0 && i == 1 -> wide; else -> own.nextFloat() * wide }; val y = when { n == 0 && i == 0 -> 0f; n == 0 && i == 1 -> -high; else -> -own.nextFloat() * high }
                xy += (x + (shake.nextFloat() - .5f) * .07f) * size; xy += (y + (shake.nextFloat() - .5f) * .07f) * size
            }
            InkStroke(PenKind.Pen, 0, 2f, FloatArray(knots * 4) { when (it % 4) { 0 -> xy[it / 4 * 2]; 1 -> xy[it / 4 * 2 + 1]; 2 -> .5f; else -> it / 4 * 20f } })
        }
    }
    private fun row(text: String, size: Float, seed: Int): List<InkStroke> {
        val shake = Random(seed); val out = ArrayList<InkStroke>(); var x = 40f
        for (c in text) {
            if (c == ' ') { x += size * 1.1f; continue }
            val made = letter(c, size, shake).map { it.turned(Turn.move(x, 300f + (shake.nextFloat() - .5f) * size * .1f)) }
            out += made; x = made.maxOf { it.tight.right } + size * .25f
        }
        return out
    }
    private val low = "абвгдежзийклмнопрстуфхцчшщъыьэюя"
    private val rows = listOf("дедушка данил подарил внуку дудку и медаль", "съешь еще этих мягких французских булок", "тело движется по прямой с ускорением", "производная функции равна нулю в точке")
    private val cells = (low + low + "АБВГДЗИКМНОПРСТУ0123456789").mapIndexed { i, c -> c to letter(c, 30f, Random(i)) }
    private val hand = Hand(cells, rows.mapIndexed { i, text -> text to row(text, 18f, 100 + i) })
    private fun scribe(manner: Manner = Manner.Even, seed: Int = 1) = Scribe(hand, Scribe.Look(15f, manner), seed)

    @Test fun rowIsCutIntoItsLetters() {
        val bank = Hand(cells, emptyList()).pieces.groupBy { it.sign }; var right = 0; var all = 0
        for ((i, text) in rows.withIndex()) {
            val strokes = row(text, 18f, 200 + i); val cuts = Hand.cut(text, strokes, bank); val signs = text.filter { it != ' ' }
            assertEquals(signs, cuts.joinToString("") { it.sign.toString() })
            var at = 0; for (cut in cuts) { val count = letter(cut.sign, 1f, Random(0)).size; if (cut.from == at && cut.to == at + count) right++; at += count; all++ }
        }
        assertTrue("верно $right из $all", right >= all * .97)
        assertTrue("живых букв много: ${hand.pieces.count { it.live }}", hand.pieces.count { it.live } > 100)
        assertEquals("просвет — как писал человек", .25f, hand.gaps[hand.gaps.size / 2], .06f)
        assertTrue("совсем не те штрихи", Hand.cut("а", row("производная", 18f, 1), bank).isEmpty())
    }

    @Test fun readerKnowsItsOwnHand() {
        val reader = Reader(hand); var wrong = 0; var all = 0
        for ((i, text) in listOf("медаль подарили дедушке", "он движется к точке", "масса тела 25").withIndex()) {
            val read = checkNotNull(reader.read(row(text, 21f, 300 + i))) { "не прочитал «$text»" }
            // Расстояние между строками: сколько знаков поправить.
            var d = IntArray(text.length + 1) { it }
            for (a in read) { val next = IntArray(d.size); next[0] = d[0] + 1; for (j in text.indices) next[j + 1] = minOf(d[j + 1] + 1, next[j] + 1, d[j] + if (a == text[j]) 0 else 1); d = next }
            wrong += d.last(); all += text.length
        }
        assertTrue("ошибок $wrong из $all", wrong <= all / 8)
        assertNull("прописи пустые", Reader(Hand(emptyList(), emptyList())).read(row("тело", 20f, 1)))
    }

    @Test fun lettersStandOnTheLineInOrder() {
        val row = scribe().write("дом"); val count = "дом".map { letter(it, 1f, Random(0)).size }
        assertEquals(count.sum(), row.strokes.size)
        var at = 0; val boxes = count.map { n -> row.strokes.subList(at, at + n).also { at += n }.box()!!.grown(-2.6f) }
        assertTrue("на строке: $boxes", boxes.all { abs(it.bottom) < 2.5f })
        assertTrue("высота строчной — заказанная: $boxes", boxes.all { it.height in 12f..18.5f })
        assertTrue("слева направо", boxes[0].right < boxes[1].left + 2 && boxes[1].right < boxes[2].left + 2)
        assertEquals("ширина на глаз близка к настоящей", row.width, scribe().measure("дом"), 12f)
        // Одна и та же буква рядом — разные пробы.
        val same = scribe().write("оо").strokes; val first = same[0]; val second = same[same.size / 2]
        val apart = (0 until first.count).map { abs((first.x(it) - first.x(0)) - (second.x(it) - second.x(0))) }.average(); assertTrue("разнятся на $apart", apart > .1)
    }

    @Test fun wordsWrittenBeforeKeepTheirOwnLetters() {
        val words = Hand(cells, listOf(rows[2] to row(rows[2], 18f, 500))); val chain = words.pieces.filter { it.live && it.next != null }
        assertTrue("буквы одного слова помнят соседей", chain.size > 20 && chain.all { it.after == it.next!!.sign && it.next!!.before == it.sign })
        // «прямой» он уже писал целиком: просветы — его же.
        val again = Scribe(words, Scribe.Look(18f, Manner.Even)).write("прямой"); val own = row(rows[2], 18f, 500).box()!!
        assertTrue("${again.width}", again.width in 60f..own.width / 2)
    }

    @Test fun powersAndIndexesAreSmall() {
        fun boxes(text: String, first: Int) = scribe().write(text).strokes.let { all -> all.take(first).box()!! to all.drop(first).box()!! }
        val m = letter('м', 1f, Random(0)).size
        boxes("м²", m).let { (base, up) -> assertTrue("степень выше и мельче", up.bottom < base.cy + 6 && up.height < 24f) }
        boxes("м₀", m).let { (_, down) -> assertTrue("индекс ниже строки", down.bottom > 2f) }
        val digits = "12".sumOf { letter(it, 1f, Random(0)).size }
        assertEquals("x^(12) — две цифры в степени", m + digits, scribe().write("м^(12)").strokes.size)
    }

    @Test fun unknownLettersAreNamedAndSignsAreDrawn() {
        assertEquals(listOf("w", "ß"), scribe().missing("дом w — ß = «да»"))
        for (sign in "—–−-·•.…,:;=+<>≤≥≠≈→←↔«»\"'()/|*[]{}°√∞×÷%№#&~_") {
            val row = scribe().write(sign.toString())
            assertTrue("знак $sign", row.strokes.isNotEmpty() && row.width > 0 && row.strokes.all { s -> s.points.all(Float::isFinite) })
        }
        assertTrue("прописной Ж нет — строчная крупнее", scribe().missing("Ж").isEmpty() && scribe().write("Ж").strokes.box()!!.height > 20f)
    }

    @Test fun livingHandWandersMore() {
        fun spread(manner: Manner) = (1..40).map { scribe(manner, it).write("мама").strokes.box()!!.bottom }.let { all -> all.max() - all.min() }
        val (alive, even, fine) = Manner.entries.map(::spread)
        assertTrue("живой $alive, ровный $even, красивый $fine", alive > even * 1.4f && even > fine)
    }

    /** Одно и то же слово два раза одинаково не выходит — а узнаётся всё равно. */
    @Test fun sameWordIsNeverTheSame() {
        val count = "мама".sumOf { letter(it, 1f, Random(0)).size }
        for (manner in Manner.entries) {
            val row = scribe(manner).write("мама мама мама мама"); assertEquals(count * 4, row.strokes.size)
            val words = row.strokes.chunked(count).map { word -> val b = word.map { it.tight }.reduce(Box::union); word.flatMap { s -> (0 until s.count).flatMap { listOf(s.x(it) - b.left, s.y(it) - b.bottom) } } }
            for (i in words.indices) for (j in 0 until i) {
                val apart = words[i].zip(words[j]) { a, b -> abs(a - b) }.average()
                assertTrue("$manner: слова $i и $j разнятся на $apart", apart > if (manner == Manner.Fine) .02 else .25); assertTrue("$manner: одно и то же слово, разница $apart", apart < 6)
            }
        }
    }

    /** «Красиво» — те же буквы, но одной высоты и на одной строке. */
    @Test fun fineLettersStandLevel() {
        val row = scribe(Manner.Fine).write("ноша"); var at = 0
        val boxes = "ноша".map { c -> val n = letter(c, 1f, Random(0)).size; row.strokes.subList(at, at + n).also { at += n }.map { it.tight }.reduce(Box::union) }
        assertTrue("высоты: ${boxes.map { it.height }}", boxes.maxOf { it.height } - boxes.minOf { it.height } < 1.4f)
        assertTrue("низ: ${boxes.map { it.bottom }}", boxes.maxOf { it.bottom } - boxes.minOf { it.bottom } < 1.2f)
    }

    /** Буквы — это движение руки, поэтому перо, нажим и плавность выбирают заново. */
    @Test fun anyPenWritesTheSameHand() {
        fun write(look: Scribe.Look) = Scribe(hand, look, 5).write("мама = 5").strokes
        val plain = Scribe.Look(15f); val as0 = write(plain)
        val own = write(plain.copy(pen = PenKind.Fountain, color = 0xFF2E93D1.toInt(), size = 5f))
        assertTrue("и буквы, и дорисованные знаки", own.all { it.pen == PenKind.Fountain && it.color == 0xFF2E93D1.toInt() && it.size == 5f })
        assertEquals("движение то же", as0.map { it.x(it.count / 2) }, own.map { it.x(it.count / 2) })

        // Рука давит по-разному: ноль — линия одной толщины, два — разница вдвое больше.
        val heavy = Hand(cells.map { (c, s) -> c to s.map { one -> InkStroke(one.pen, one.color, one.size, FloatArray(one.points.size) { if (it % 4 == 2) .3f + .4f * (it / 4) / one.count else one.points[it] }) } }, emptyList())
        fun spread(press: Float) = Scribe(heavy, plain.copy(press = press), 5).write("мама").strokes.flatMap { s -> (0 until s.count).map(s::pressure) }.let { it.max() - it.min() }
        assertEquals(0f, spread(0f), 1e-4f); assertEquals(spread(1f) * 2, spread(2f), .05f)

        // Рука дрожит: много мелких точек, каждая чуть в стороне.
        val shaky = Hand(cells.map { (c, s) -> c to s.map { one -> val even = Morph.even(one); InkStroke(one.pen, one.color, one.size, FloatArray(even.size) { if (it % 4 < 2) even[it] + (if (it / 4 % 2 == 0) .35f else -.35f) else even[it] }) } }, emptyList())
        fun turns(strokes: List<InkStroke>) = strokes.sumOf { s -> (2 until s.count).sumOf { i ->
            val ax = s.x(i - 1) - s.x(i - 2); val ay = s.y(i - 1) - s.y(i - 2); val bx = s.x(i) - s.x(i - 1); val by = s.y(i) - s.y(i - 1)
            (1 - (ax * bx + ay * by) / (hypot(ax, ay) * hypot(bx, by) + 1e-6f)).toDouble()
        } }
        val (rough, smooth) = listOf(null, Steady.PRESETS.last().second).map { Scribe(shaky, plain.copy(steady = it), 5).write("мама").strokes }
        assertTrue("плавнее: ${turns(smooth)} против ${turns(rough)}", turns(smooth) < turns(rough) * .4)
        assertTrue("буквы на месте", rough.zip(smooth).all { (a, b) -> abs(a.tight.cx - b.tight.cx) < 2f && abs(a.tight.cy - b.tight.cy) < 2f })
        assertTrue("движение руки осталось при штрихе", smooth.filter { it.count > 4 }.all { it.raw != null })
    }

    @Test fun textFlowsOverLinesAndSheets() {
        val notes = Note.parse("# Закон Ома\nСила тока на участке цепи прямо пропорциональна напряжению\n- первый пункт\n- второй пункт")
        assertEquals(listOf(Note.Kind.Head, Note.Kind.Text, Note.Kind.Item, Note.Kind.Item), notes.map { it.kind })
        val pages = Pages(scribe(), scribe(), 15f).lay(notes) { n -> Pages.Place(50f, 400f, if (n == 0) 100f else 60f, 200f, 40f) }
        assertTrue("листов ${pages.size}", pages.size in 2..5)
        for (strokes in pages) { val b = strokes.box()!!; assertTrue("$b", b.left > 40f && b.right < 430f && b.top > 20f && b.bottom < 225f) }
    }
}
