package online.qubiteapp.app.ink.hand

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.tight

/**
 * Одна буква, как её написал человек. Штрихи и размеры — в высотах строчной буквы, начало — левый край, низ строки — ноль.
 * [live] — из строки, написанной подряд, а не из клетки прописей; тогда известно и что стояло рядом: [before] и [after]
 * (пробел — край слова), какая буква шла следом ([next]) и через какой просвет ([gap]).
 */
class Piece(
    val sign: Char, val strokes: List<InkStroke>, val shape: Shape, val live: Boolean = false, val before: Char = ' ', val after: Char = ' ', val cost: Float = .3f,
) {
    val width get() = shape.width
    var next: Piece? = null; internal set
    var gap = 0f; internal set

    /** Штрихи точками через равное расстояние — для смешивания ([Morph]). */
    val even: List<FloatArray> by lazy(LazyThreadSafetyMode.PUBLICATION) { strokes.map(Morph::even) }

    /** Крайняя левая и крайняя правая точка на каждой полоске высоты; пустая полоска — бесконечность. */
    private val edges by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val out = FloatArray(BANDS * 2) { if (it < BANDS) Float.MAX_VALUE else -Float.MAX_VALUE }
        for (s in strokes) for (i in 0 until s.count) {
            // Быстрая линия — редкие точки: между ними тоже есть чернила.
            val j = maxOf(0, i - 1); val parts = (hypot(s.x(i) - s.x(j), s.y(i) - s.y(j)) / .08f).toInt() + 1
            for (n in 1..parts) { val x = s.x(j) + (s.x(i) - s.x(j)) * n / parts; val band = ((s.y(j) + (s.y(i) - s.y(j)) * n / parts - TOP) / BAND).toInt().coerceIn(0, BANDS - 1); out[band] = minOf(out[band], x); out[BANDS + band] = maxOf(out[BANDS + band], x) }
        }
        out
    }

    /** Насколько ближе своей рамки можно придвинуть [o], не задев: «у» уходит под перекладину «Г». */
    fun slack(o: Piece): Float {
        var free = MOST_SLACK
        for (a in 0 until BANDS) for (b in maxOf(0, a - 1)..minOf(BANDS - 1, a + 1)) if (edges[BANDS + a] > -Float.MAX_VALUE && o.edges[b] < Float.MAX_VALUE) free = minOf(free, width - edges[BANDS + a] + o.edges[b])
        return free.coerceAtLeast(0f)
    }

    companion object {
        private const val BANDS = 22
        private const val BAND = .16f
        private const val TOP = -2.5f
        private const val MOST_SLACK = .9f

        /** Буква из готовых точек ([Morph]): левый край ставится в ноль. */
        fun of(sign: Char, strokes: List<FloatArray>): Piece {
            val left = strokes.minOf { s -> s.indices.step(4).minOf { s[it] } }
            val made = strokes.map { s -> InkStroke(PenKind.Pen, 0, .1f, FloatArray(s.size) { if (it % 4 == 0) s[it] - left else s[it] }) }
            return Piece(sign, made, Shape.of(made, 1f, 0f))
        }
    }
}

/**
 * Почерк человека по его прописям. Клетки дают каждую букву отдельно, а строки, написанные подряд, программа сама режет на
 * буквы: так видно, как он пишет на самом деле — размер, просветы, соседние буквы.
 */
class Hand(cells: List<Pair<Char, List<InkStroke>>>, rows: List<Pair<String, List<InkStroke>>>) {
    /** Буква строки: какой знак и какие штрихи по счёту; [cost] — насколько не похоже на образцы. */
    class Cut(val sign: Char, val from: Int, val to: Int, val cost: Float)

    val pieces: List<Piece>
    private val signs: Map<Char, List<Piece>>
    /** Просветы между буквами одного слова, по возрастанию, без крайностей. */
    val gaps: List<Float>
    /** Пробелы между словами в его строках, по возрастанию. */
    val spaces: List<Float>
    /** Сколько места обычно остаётся у соседних букв из-за их формы ([Piece.slack]). */
    val slack: Float
    /** Сколько разных знаков знает. */
    val size get() = signs.size

    init {
        val printed = ArrayList<Piece>()
        // Кириллицу и латиницу человек вписывает разного размера: у каждой своя высота строчной.
        fun height(low: String) = cells.filter { it.first in low }.mapNotNull { (_, s) -> box(s)?.height }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
        val own = height(LOW).takeIf { it > 0 } ?: 30f; val latin = height(LOW_LATIN).takeIf { it > 0 } ?: own
        fun size(sign: Char) = (if (sign in 'a'..'z' || sign in 'A'..'Z') latin else own).coerceAtLeast(4f)
        // В клетках пишут выше или ниже черты — у каждого свой обычай. В слове такая буква подпрыгнула бы: ставим их на строку.
        val lifts = cells.filter { stands(it.first) }.groupBy({ it.first.isLowerCase() }) { (sign, s) -> checkNotNull(box(s)).bottom / size(sign) }.mapValues { (_, all) -> all.sorted()[all.size / 2] }
        for ((sign, strokes) in cells) printed += piece(sign, strokes, size(sign), (lifts[sign.isLowerCase()] ?: 0f) * size(sign)) ?: continue
        val bank = printed.groupBy { it.sign }
        val apart = ArrayList<Float>(); val written = rows.flatMap { (text, strokes) -> live(text, strokes, bank, apart) }
        spaces = apart.filter { it in .4f..3.5f }.sorted().let { it.subList(it.size / 6, it.size - it.size / 6) }.ifEmpty { listOf(1.35f) }
        // Разрез иногда ошибается: буква, не похожая ни на одну другую такую же, — не образец.
        val all = (printed + written).groupBy { it.sign }
        val good = written.filter { one -> val others = all.getValue(one.sign).filter { it !== one }; others.size < 2 || others.minOf { it.shape.unlike(one.shape) } < SAME }.toHashSet()
        for (one in good) if (one.next !in good) one.next = null
        pieces = printed + written.filter { it in good }
        signs = pieces.groupBy { it.sign }
        gaps = written.filter { it.next != null }.map { it.gap }.sorted().let { it.subList(it.size / 6, it.size - it.size / 6) }.ifEmpty { listOf(.25f) }
        slack = pieces.mapNotNull { one -> one.next?.let(one::slack) }.sorted().let { it.getOrNull(it.size / 2) ?: .1f }
    }

    operator fun get(sign: Char): List<Piece> = signs[sign].orEmpty()
    private val kin = HashMap<Piece, List<Piece>>()
    /** С чем эту пробу можно смешать: тот же знак тем же движением, похожие — первыми. */
    fun kin(piece: Piece): List<Piece> = synchronized(kin) { kin.getOrPut(piece) { this[piece.sign].filter { Morph.kin(piece, it) }.sortedBy { piece.shape.unlike(it.shape) }.take(8) } }

    /** Обычный нажим его руки. */
    val press: Float by lazy(LazyThreadSafetyMode.PUBLICATION) { pieces.flatMap { it.even }.map { s -> var sum = 0f; for (i in 2 until s.size step 4) sum += s[i]; sum / (s.size / 4) }.sorted().let { it.getOrElse(it.size / 2) { .5f } } }
    /** Обычный наклон его письма. */
    val slant: Float by lazy(LazyThreadSafetyMode.PUBLICATION) { pieces.map { Morph.slant(it.even) }.let { all -> all.sumOf { (it.first * it.second).toDouble() } / all.sumOf { it.second.toDouble() }.coerceAtLeast(1e-6) }.toFloat() }
    private val fine = HashMap<Char, Piece?>()
    /** Знак, написанный красиво ([Morph.mean]) и выровненный: общий наклон, строчные одной высоты и на строке. null — такого в пробах нет. */
    fun fine(sign: Char): Piece? = synchronized(fine) { fine.getOrPut(sign) { Morph.mean(this[sign])?.let { level(sign, it) } } }

    private fun level(sign: Char, strokes: List<FloatArray>): Piece {
        val (own, weight) = Morph.slant(strokes); val by = if (weight < .3f) 0f else (slant - own).coerceIn(-.25f, .25f)
        val top = strokes.minOf { s -> s.indices.step(4).minOf { s[it + 1] } }; val low = strokes.maxOf { s -> s.indices.step(4).maxOf { s[it + 1] } }
        val plain = sign in LOW || sign in LOW_LATIN
        val k = if (plain && low - top > .3f) 1 / (low - top) else 1f; val base = if (plain || stands(sign) && low in -1.3f..0.7f) low else 0f
        val out = strokes.map { s -> FloatArray(s.size) { n -> val y = (s[n / 4 * 4 + 1] - base) * k; when (n % 4) { 0 -> s[n] * k - y * by; 1 -> y; else -> s[n] } } }
        return Piece.of(sign, out)
    }
    /** Буква или, если её нет, она же другого размера: прописная из строчной и наоборот. Второе — во сколько раз увеличить. */
    fun find(sign: Char): Pair<List<Piece>, Float>? {
        signs[sign]?.let { return it to 1f }
        val other = if (sign.isLowerCase()) sign.uppercaseChar() else sign.lowercaseChar()
        return signs[other]?.takeIf { other != sign }?.let { it to if (other.isLowerCase()) 1.5f else .68f }
    }

    private fun piece(sign: Char, strokes: List<InkStroke>, x: Float, base: Float, live: Boolean = false, before: Char = ' ', after: Char = ' ', cost: Float = .3f): Piece? {
        val area = box(strokes) ?: return null
        // Буква без хвоста стоит на строке: в слове чуть гуляет, из клетки — почти точно.
        val low = (area.bottom - base) / x; val by = if (!stands(sign)) 0f else if (live) low - low.coerceIn(-SWAY, SWAY) else low * .6f
        val line = base + by * x
        return Piece(sign, strokes.map { it.turned(Turn(1 / x, 0f, -area.left / x, -line / x)) }, Shape.of(strokes, x, line), live, before, after, cost)
    }

    /** Буквы строки, которую человек написал подряд. */
    private fun live(text: String, strokes: List<InkStroke>, bank: Map<Char, List<Piece>>, apart: MutableList<Float>): List<Piece> {
        val cuts = cut(text, strokes, bank)
        if (cuts.isEmpty()) return emptyList()
        fun area(c: Cut) = checkNotNull(box(strokes.subList(c.from, c.to)))
        val low = cuts.filter { it.to > it.from && it.sign in LOW }.map(::area)
        if (low.size < 3) return emptyList()
        val x = low.map { it.height }.sorted()[low.size / 2].coerceAtLeast(1f)
        // Строка гуляет вверх-вниз: у каждого места свой низ — по соседним буквам.
        fun level(at: Float): Float { var sum = 0f; var weight = 0f; for (b in low) { val d = (at - b.cx) / (x * 9); val w = exp(-d * d) + 1e-6f; sum += w * b.bottom; weight += w }; return sum / weight }
        val out = ArrayList<Piece>(); var last: Piece? = null; var right = 0f
        val spaced = HashSet<Int>().apply { var n = -1; for (c in text) if (c == ' ') add(n) else n++ }
        cuts.forEachIndexed { n, one ->
            if (one.to == one.from || one.cost > POOR) { last = null; return@forEachIndexed }
            val b = area(one); val start = n - 1 in spaced
            val made = piece(one.sign, strokes.subList(one.from, one.to), x, level(b.cx), true, if (n == 0 || start) ' ' else cuts[n - 1].sign, if (n in spaced) ' ' else cuts.getOrNull(n + 1)?.sign ?: ' ', one.cost) ?: return@forEachIndexed
            last?.let { if (start) apart += (b.left - right) / x else { it.next = made; it.gap = (b.left - right) / x } }
            out += made; last = made; right = b.right
        }
        return out
    }

    companion object {
        /** Строчные без хвостов вверх и вниз: по ним мерят высоту. */
        const val LOW = "авгеиклмнопстхчшъыьэюяжз"
        const val LOW_LATIN = "aceimnorsuvwxz"
        /** Уходят хвостом под строку: ровнять по низу нельзя. */
        const val TAILED = "уУрРдДзЗфФцЦщЩgjpqyfQJ"
        /** Настолько строчные отходят от строки у живой руки. */
        private const val SWAY = .2f
        private fun stands(sign: Char) = sign.isLetterOrDigit() && sign !in TAILED
        private const val POOR = .62f
        private const val SAME = .24f
        /** Штрихов в одной букве не больше. */
        const val MOST = 4

        fun box(strokes: List<InkStroke>): Box? = strokes.map { it.tight }.reduceOrNull(Box::union)

        /** Высота строчной буквы и низ строки на глаз, пока буквы неизвестны. */
        fun scale(strokes: List<InkStroke>): Pair<Float, Float> {
            val boxes = strokes.map { it.tight }; val heights = boxes.map { it.height }.sorted()
            val x = heights[(heights.size * 6 / 10).coerceAtMost(heights.lastIndex)].coerceAtLeast(1f)
            val lows = boxes.filter { it.height > x * .4f }.map { it.bottom }.sorted()
            return x to (lows.getOrNull(lows.size / 2) ?: boxes.maxOf { it.bottom })
        }

        /**
         * Разрезать строку [strokes] на буквы известного текста [text]: каждой — от нуля до [MOST] штрихов подряд, чтобы вместе вышло
         * дешевле всего. Штрихи — в том порядке, в каком писали.
         */
        fun cut(text: String, strokes: List<InkStroke>, bank: Map<Char, List<Piece>>): List<Cut> {
            val signs = text.filter { it != ' ' }; val n = signs.length; val m = strokes.size
            if (n == 0 || m == 0 || m > n * MOST) return emptyList()
            val spaced = BooleanArray(n); var k = -1; for (c in text) if (c == ' ') { if (k >= 0) spaced[k] = true } else k++
            val (x, base) = scale(strokes); val boxes = strokes.map { it.tight }
            val shapes = HashMap<Int, Shape>(); val known = HashMap<Long, Float>()
            fun shape(from: Int, count: Int) = shapes.getOrPut(from * 8 + count) { Shape.of(strokes.subList(from, from + count), x, base) }
            fun like(sign: Char, from: Int, count: Int) = known.getOrPut((sign.code.toLong() shl 32) or (from * 8L + count)) {
                val exact = bank[sign]; val samples = exact ?: bank[if (sign.isLowerCase()) sign.uppercaseChar() else sign.lowercaseChar()]
                if (samples == null) .6f + .1f * (count - 1) else samples.minOf { shape(from, count).cost(it.shape) } + if (exact == null) .1f else 0f
            }
            val best = Array(n + 1) { FloatArray(m + 1) { Float.MAX_VALUE } }; val took = Array(n + 1) { IntArray(m + 1) }; best[0][0] = 0f
            for (i in 0 until n) for (from in 0..m) {
                if (best[i][from] == Float.MAX_VALUE) continue
                for (count in 0..minOf(MOST, m - from)) {
                    var cost = if (count == 0) SKIP else like(signs[i], from, count)
                    if (count > 0) {
                        if (from > 0) {
                            val gap = ((from until from + count).minOf { boxes[it].left } - (maxOf(0, from - 3) until from).maxOf { boxes[it].right }) / x
                            cost += if (i > 0 && spaced[i - 1]) { if (gap > .35f) 0f else .7f + minOf(1f, .35f - gap) } else if (gap < 1f) 0f else .6f + minOf(1f, gap - 1f)
                            if (gap < -.45f) cost += minOf(1.5f, (-gap - .45f) * 1.2f)
                        }
                        if (hollow(boxes, from, count, x)) cost += .8f
                    }
                    if (best[i][from] + cost < best[i + 1][from + count]) { best[i + 1][from + count] = best[i][from] + cost; took[i + 1][from + count] = count }
                }
            }
            // Лишняя точка или хвостик в конце строки — не беда.
            var at = (maxOf(0, m - 2)..m).minBy { best[n][it].let { cost -> if (cost == Float.MAX_VALUE) cost else cost + (m - it) } }
            if (best[n][at] == Float.MAX_VALUE) return emptyList()
            val out = ArrayList<Cut>(n)
            for (i in n downTo 1) { val count = took[i][at]; out += Cut(signs[i - 1], at - count, at, if (count == 0) SKIP else like(signs[i - 1], at - count, count)); at -= count }
            return out.asReversed()
        }
        private const val SKIP = 1.1f

        /** Внутри группы штрихов большая дыра: это уже две буквы. */
        fun hollow(boxes: List<Box>, from: Int, count: Int, x: Float): Boolean {
            var right = boxes[from].right
            for (i in from + 1 until from + count) { if (boxes[i].left - right > x * .55f) return true; right = maxOf(right, boxes[i].right) }
            return false
        }
    }
}
