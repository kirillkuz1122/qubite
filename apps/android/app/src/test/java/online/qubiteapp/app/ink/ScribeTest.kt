package online.qubiteapp.app.ink

import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random
import online.qubiteapp.app.ink.hand.Bank
import online.qubiteapp.app.ink.hand.Common
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Morph
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Pages
import online.qubiteapp.app.ink.hand.Piece
import online.qubiteapp.app.ink.hand.Reader
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.hand.Shape
import online.qubiteapp.app.ink.hand.Study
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
        val bank = Hand(cells, emptyList()).forms; var right = 0; var all = 0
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

    /** Конспект учит: верно прочитанные буквы становятся пробами, а прочитанное с ошибкой чужих букв не приносит. */
    @Test fun notesTeachTheHand() {
        val known = Hand(cells, emptyList()); val text = "сила равна массе на ускорение"; val strokes = row(text, 20f, 700)
        val learned = Study.learn(text, strokes, known, emptyMap())
        assertTrue("взял ${learned.size} из ${text.count { it != ' ' }}", learned.size > text.count { it != ' ' } * .7)
        val wiser = Hand(cells, emptyList(), learned)
        assertTrue("все живые, в высотах строчной", learned.all { p -> p.live && p.shape.height in .7f..2.2f }); assertTrue("пробы прибавились", wiser['с'].size > known['с'].size)
        assertEquals("просветы и пробелы — из конспекта", .25f, wiser.gaps[wiser.gaps.size / 2], .08f); assertEquals(1.35f, wiser.spaces[wiser.spaces.size / 2], .25f)
        // Модель ошиблась: «сипа ровна массе»; чужие буквы не берём.
        for (said in listOf("сипа равна массе на ускорение", "сила ровна мыссе на ускорение", "сила равна массе на ускорения")) for (p in Study.learn(said, strokes, known, emptyMap())) {
            val same = letter(p.sign, 1f, Random(0)).size
            assertTrue("«$said»: чужая «${p.sign}»", p.strokes.size == same && known[p.sign].minOf { it.shape.unlike(p.shape) } < .1f)
        }
        assertTrue("совсем другой текст", Study.learn("производная функции в точке ноль", strokes, known, emptyMap()).isEmpty())
    }

    /** Выученное переживает перезапуск, повторы не копятся, старое уступает новому. */
    @Test fun learnedLettersAreKept() {
        val file = File.createTempFile("bank", ".qhnd").apply { delete() }; val known = Hand(cells, emptyList()); val text = "сила равна массе на ускорение"
        try {
            val learned = Study.learn(text, row(text, 20f, 700), known, emptyMap()); val bank = Bank(file)
            assertEquals(learned.size, bank.add(learned)); assertEquals("та же строка второй раз — не урок", 0, bank.add(learned))
            val again = Bank(file).pieces; assertEquals(learned.map { it.sign }, again.map { it.sign })
            for ((a, b) in again.zip(learned)) assertTrue("${a.sign}", a.shape.unlike(b.shape) < .01f && abs(a.gap - b.gap) < .001f && a.before == b.before && a.after == b.after && a.next?.sign == b.next?.sign)
            for (i in 0 until 40) bank.add(Study.learn(text, row(text, 20f, 1_000 + i), known, emptyMap()))
            assertTrue("${bank.pieces.size}", bank.pieces.groupBy { it.sign }.values.let { all -> all.maxOf { it.size } == 24 }); assertEquals(bank.pieces.size, Bank(file).pieces.size)
            bank.forget(); assertTrue(!file.exists() && Bank(file).pieces.isEmpty())
            file.writeBytes(byteArrayOf(1, 2, 3)); assertTrue("битый файл не роняет", Bank(file).pieces.isEmpty())
        } finally { file.delete() }
    }

    /** Прописей нет: буквы узнаются по тому, как их пишут люди, и с каждой строкой программа знает почерк лучше. */
    @Test fun handIsLearnedWithoutTheCopybook() {
        val common = (low + "0123456789").associateWith { sign -> List(6) { Shape.of(letter(sign, 1f, Random(900 + it)), 1f, 0f) } }
        assertEquals("в файле — те же формы", common.mapValues { it.value.size }, Common.read(Common.write(common)).mapValues { it.value.size })
        var hand = Hand(emptyList<Piece>()); val seen = ArrayList<Piece>()
        for (i in 0 until 12) { val text = rows[i % rows.size]; seen += Study.learn(text, row(text, 18f, 800 + i), hand, common); hand = Hand(emptyList(), emptyList(), seen) }
        assertTrue("знаков ${hand.size}", hand.size > 22)
        for ((sign, all) in hand.pieces.groupBy { it.sign }) assertTrue("«$sign» своя", all.count { p -> common.getValue(sign).minOf { it.unlike(p.shape) } < .1f } >= all.size * .9)
        assertEquals("этим уже можно писать", "мама".sumOf { letter(it, 1f, Random(0)).size }, Scribe(hand, Scribe.Look(15f)).write("мама").strokes.size)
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
        // `$м^{-2}$` модели после [readable] — «м⁻²»: минус дорисован, и он тоже в степени.
        val minus = scribe().write("м⁻²").strokes.drop(m)
        assertEquals("минус и двойка", 1 + letter('2', 1f, Random(0)).size, minus.size); assertTrue("в степени: ${minus.map { it.tight }}", minus.all { it.tight.bottom < -4f })
        assertEquals("показатель пишется, а не пропадает", listOf("n"), scribe().missing("м⁺²⁼⁽¹⁾ м₋₁ мⁿ"))
        // Внутри степени бывают свои скобки, а после числа без скобок степень кончается.
        val own = letter('1', 1f, Random(0)).size; val nested = scribe().write("м^((1+1)/1)1").strokes
        assertTrue("последняя единица — на строке", nested.takeLast(own).box()!!.bottom > -4f && nested.dropLast(own).drop(m).all { it.tight.bottom < 0f })
        // Индекс из букв: подстрочной — как есть, а какой в шрифте нет — через «_».
        boxes("м_а", m).let { (_, down) -> assertTrue("ниже строки", down.bottom > 2f && down.height < 15f) }; assertEquals(listOf("i", "n"), scribe().missing("мᵢ₊₁ м_(n) 5_"))
        assertTrue("м^2м — вторая «м» на строке", scribe().write("м^2м").strokes.takeLast(m).box()!!.bottom > -4f)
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
        val (rough, some, smooth) = listOf(0f, .4f, 1f).map { Scribe(shaky, plain.copy(smooth = it), 5).write("мама").strokes }
        assertTrue("плавнее: ${turns(rough)}, ${turns(some)}, ${turns(smooth)}", turns(some) < turns(rough) * .6 && turns(smooth) < turns(some))
        assertTrue("буквы на месте", rough.zip(smooth).all { (a, b) -> abs(a.tight.cx - b.tight.cx) < 2f && abs(a.tight.cy - b.tight.cy) < 2f })
        assertTrue("движение руки осталось при штрихе", smooth.filter { it.count > 4 }.all { it.raw != null })
    }

    /** Заголовок не остаётся внизу листа без своего текста — и два заголовка подряд тоже. */
    @Test fun headingGoesWithItsText() {
        val place = { n: Int -> Pages.Place(50f, 900f, if (n == 0) 100f else 60f, 300f, 40f) }
        fun rows(text: String) = Pages(scribe(), scribe(), 15f).lay(Note.parse(text), place).map { page -> page.map { ((it.tight.bottom + 15f) / 40f).toInt() }.distinct().size }
        // На первом листе шесть строк: четыре заняты, заголовку с текстом места уже нет.
        val body = List(4) { "тело движется" }.joinToString("\n")
        assertEquals("заголовок ушёл к своему тексту", 2, rows("$body\n# Закон\nсила тока").size)
        val pages = Pages(scribe(), scribe(), 15f).lay(Note.parse("$body\n# Закон\n## Ома\nсила тока"), place)
        assertTrue("на первом листе только текст", pages[0].box()!!.bottom < 100f + 3 * 40f + 25f); assertEquals(2, pages.size)
        assertEquals("последнему заголовку хватает одной строки", 1, rows("тело\n# Закон").size)
        // Лист дописан до самого низа: первым идёт пустой список, писать начинаем на следующем.
        val full = Pages(scribe(), scribe(), 15f).lay(Note.parse("сила тока")) { n -> Pages.Place(50f, 900f, if (n == 0) 320f else 60f, 300f, 40f) }
        assertTrue(full.size == 2 && full[0].isEmpty() && full[1].isNotEmpty())
    }

    @Test fun textFlowsOverLinesAndSheets() {
        val notes = Note.parse("# Закон Ома\nСила тока на участке цепи прямо пропорциональна напряжению\n- первый пункт\n- второй пункт")
        assertEquals(listOf(Note.Kind.Head, Note.Kind.Text, Note.Kind.Item, Note.Kind.Item), notes.map { it.kind })
        val pages = Pages(scribe(), scribe(), 15f).lay(notes) { n -> Pages.Place(50f, 400f, if (n == 0) 100f else 60f, 200f, 40f) }
        assertTrue("листов ${pages.size}", pages.size in 2..5)
        for (strokes in pages) { val b = strokes.box()!!; assertTrue("$b", b.left > 40f && b.right < 430f && b.top > 20f && b.bottom < 225f) }
        // Первый лист дописан до конца — на нём не появляется ничего, конспект начинается со следующего.
        val late = Pages(scribe(), scribe(), 15f).lay(notes) { n -> Pages.Place(50f, 400f, if (n == 0) 260f else 60f, 200f, 40f) }
        assertTrue(late[0].isEmpty() && late[1].isNotEmpty())
    }
}
