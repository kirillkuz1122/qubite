package online.qubiteapp.app.ink.hand

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import online.qubiteapp.app.ink.engine.LETTER_DP
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.steadied
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Turn

/** Как писать: точь-в-точь как человек, старательнее или красиво. */
enum class Manner(val title: String) { Alive("Как в жизни"), Even("Поровнее"), Fine("Красиво") }

/**
 * Пишет текст почерком человека. Основа — его собственные пробы ([Hand]): программа подбирает их так, чтобы как можно больше
 * стояло подряд, как он когда-то и написал, а потом из каждой делает новую букву, подмешивая похожие ([Morph]), — поэтому одно и
 * то же слово два раза одинаково не выходит. «Красиво» — средние буквы без дрожи, ровной строкой.
 * Знаки, которых в прописях нет (тире, кавычки, стрелка, ≤), дорисовываются простыми штрихами.
 *
 * Ничего не знает про экран и листы: возвращает штрихи относительно начала строки, поэтому легко проверяется.
 */
class Scribe(private val hand: Hand, private val look: Look, seed: Int = 1) {
    /**
     * [height] — высота строчной буквы, [size] — толщина линии, в единицах листа. Буквы — это движение руки, а не картинки, поэтому
     * нажим и плавность тоже выбирают: [press] 0 — линия одной толщины, 1 — как в жизни, больше — выразительнее; [smooth] 0 —
     * движение как есть, 1 — спокойное, без единой дрожи.
     */
    data class Look(
        val height: Float = 15f, val manner: Manner = Manner.Alive, val color: Int = InkStroke.INK_COLOR, val pen: PenKind = PenKind.Pen, val size: Float = 2.6f,
        val press: Float = 1f, val smooth: Float = 0f,
    )
    /** Написанная строка: начало базовой линии — в нуле. */
    class Row(val strokes: List<InkStroke>, val width: Float)

    private val random = Random(seed)
    private val used = HashMap<Piece, Float>()
    private val fine = look.manner == Manner.Fine
    private val loose = when (look.manner) { Manner.Alive -> 1f; Manner.Even -> .4f; Manner.Fine -> .12f }
    /** Случайное отклонение около нуля, обычно не больше [by]. */
    private fun stray(by: Float) = (random.nextFloat() + random.nextFloat() + random.nextFloat() - 1.5f) / 1.5f * 2 * by * loose

    /** Рука уводит строку плавно: новое отклонение помнит прошлое. */
    private inner class Drift(private val by: Float, private val keep: Float) { private var now = stray(by); fun next(): Float { now = now * keep + stray(by) * sqrt(1 - keep * keep); return now } }

    /** Место знака в слове: [level] 1 — степень, −1 — индекс. */
    private class Slot(val sign: Char, val level: Int)

    /** Слово по знакам: `x²`, `x⁻²`, `x^2` и `x^(12)` — степени, `v₀`, `aₙ` и `a_c` — индексы. */
    private fun slots(word: String): List<Slot> {
        // Степень тянется до закрывающей скобки ([deep] — сколько их открыто), а без скобок — до конца числа или слова.
        val out = ArrayList<Slot>(); var level = 0; var deep = 0; var i = 0
        while (i < word.length) {
            val c = word[i++]; val next = word.getOrElse(i) { ' ' }; val up = UP.indexOf(c); val low = LOW.indexOf(c)
            if (deep > 0 && c == '(') deep++
            if (deep > 0 && c == ')' && --deep == 0) { level = 0; continue }
            when {
                c == '^' || c == '_' && out.isNotEmpty() && (next == '(' || next.isLetterOrDigit()) -> { level = if (c == '^') 1 else -1; if (next == '(') { i++; deep = 1 } }
                up >= 0 -> out += Slot(PLAIN[up], 1)
                low >= 0 -> out += Slot(PLAIN[low], -1)
                else -> { out += Slot(c, level); if (deep == 0 && (!next.isLetterOrDigit() || c.isDigit() && next.isLetter())) level = 0 }
            }
        }
        return out
    }

    /** Чего в прописях не хватает для этого текста: без этих букв останутся пропуски. */
    fun missing(text: String): List<String> = text.split(Regex("\\s+")).flatMap(::slots).map { it.sign }.distinct().filter { hand.find(it) == null && !drawn(it) }.map(Char::toString)

    /** Просвет, обычный для этого человека. */
    private val usual = hand.gaps[hand.gaps.size / 2]
    /** Пробел: в прописях слова ставят шире, чем в тетради, поэтому не больше обычного. */
    private val space = hand.spaces[hand.spaces.size / 2].coerceIn(1f, 1.6f)
    private fun space() = space * (1 + (hand.spaces[random.nextInt(hand.spaces.size)] / hand.spaces[hand.spaces.size / 2] - 1).coerceIn(-.35f, .5f) * loose)
    private fun part(slot: Slot) = if (slot.level == 0) 1f else .62f

    /** Ширина текста на глаз — чтобы решить, где перенести строку, не рисуя его. */
    fun measure(text: String): Float = text.split(' ').filter { it.isNotEmpty() }.sumOf { word ->
        slots(word).sumOf { slot ->
            val found = hand.find(slot.sign)
            val width = when { found != null -> found.first.map { it.width }.average().toFloat() * found.second; drawn(slot.sign) -> draw(slot.sign, 1f).second; else -> .8f }
            ((width + usual) * part(slot)).toDouble()
        }
    }.toFloat() * look.height + (text.count { it == ' ' }) * space * look.height

    /** Пробы букв слова: дешевле всего вместе. null — буквы нет. */
    private fun choose(slots: List<Slot>): List<Piece?> {
        class Way(val cost: Float, val from: Int)
        val all = slots.map { hand.find(it.sign)?.first ?: listOf(null) }
        val ways = ArrayList<List<Way>>()
        for ((n, some) in all.withIndex()) {
            val before = if (n > 0) slots[n - 1].sign else ' '; val after = slots.getOrNull(n + 1)?.sign ?: ' '
            ways += some.map { piece ->
                var own = random.nextFloat() * .25f
                if (piece != null) {
                    own += (if (piece.live) 0f else .8f) + piece.cost * .5f + (used[piece] ?: 0f) * .9f
                    if (piece.live && piece.before == before) own -= .3f
                    if (piece.live && piece.after == after) own -= .3f
                }
                if (n == 0) Way(own, -1) else {
                    val last = ways[n - 1]; val at = last.indices.minBy { last[it].cost + if (piece != null && all[n - 1][it]?.next === piece) 0f else JOIN }
                    Way(own + last[at].cost + if (piece != null && all[n - 1][at]?.next === piece) 0f else JOIN, at)
                }
            }
        }
        val out = ArrayList<Piece?>(); var at = ways.last().indices.minBy { ways.last()[it].cost }
        for (n in all.indices.reversed()) { out += all[n][at]; at = ways[n][at].from }
        for (piece in out) if (piece != null) used[piece] = (used[piece] ?: 0f) * .6f + 1
        return out.asReversed()
    }

    /** Знак, которым напишем [slot]: готовый красивый или новая смесь его проб; второе — во сколько раз увеличить. */
    private fun shape(slot: Slot, chosen: Piece?): Pair<Piece, Float>? {
        if (chosen == null) return null
        val k = if (chosen.sign == slot.sign) 1f else checkNotNull(hand.find(slot.sign)).second
        if (hand.drawn) return chosen to k
        if (!fine) return Piece.of(chosen.sign, fresh(chosen)) to k
        val ideal = hand.fine(chosen.sign) ?: return Piece.of(chosen.sign, fresh(chosen)) to k
        // Две одинаковые буквы рядом выдают программу и в красивом письме: чуть-чуть от настоящей пробы.
        val close = hand[chosen.sign].filter { Morph.kin(ideal, it) }
        return Piece.of(chosen.sign, if (close.isEmpty()) ideal.even else Morph.mix(ideal, listOf(close[random.nextInt(close.size)] to .1f + random.nextFloat() * .08f))) to k
    }

    /** Буква, которой ещё не было: проба [piece] с примесью похожих и лёгким дрожанием руки. */
    private fun fresh(piece: Piece): List<FloatArray> {
        val kin = hand.kin(piece); val much = if (look.manner == Manner.Even) .3f else .12f
        val others = ArrayList<Pair<Piece, Float>>()
        if (kin.isNotEmpty()) {
            val first = kin[(random.nextFloat() * kin.size).toInt()]; others += first to much + random.nextFloat() * .38f
            if (kin.size > 2 && random.nextFloat() < .65f) { val second = kin[(random.nextFloat() * kin.size).toInt()]; if (second !== first) others += second to .05f + random.nextFloat() * .22f }
        }
        val made = if (others.isEmpty()) piece.even else Morph.mix(piece, others)
        // Каждый штрих чуть уходит в сторону — плавно, целиком, а не дрожит точками.
        return made.map { s ->
            val ax = stray(.022f); val ay = stray(.022f); val bx = stray(.03f); val by = stray(.03f); val n = s.size / 4 - 1
            FloatArray(s.size) { i -> val t = (i / 4) / n.toFloat(); when (i % 4) { 0 -> s[i] + ax * (1 - t) + bx * sin(PI.toFloat() * t); 1 -> s[i] + ay * (1 - t) + by * sin(PI.toFloat() * t); else -> s[i] } }
        }
    }

    /** Написать строку. */
    fun write(text: String): Row {
        val h = look.height; val out = ArrayList<InkStroke>(); var x = 0f
        val rise = Drift(.075f, .93f); val swell = Drift(.04f, .9f); val lean = Drift(.05f, .8f); val slope = stray(.007f)
        for ((n, word) in text.split(' ').filter { it.isNotEmpty() }.withIndex()) {
            if (n > 0) x += h * space()
            val slots = slots(word); if (slots.isEmpty()) continue
            val pieces = choose(slots); val shown = slots.mapIndexed { i, slot -> shape(slot, pieces[i]) }
            val grow = 1 + stray(.03f); val tilt = lean.next()
            for ((i, slot) in slots.withIndex()) {
                val part = part(slot); val made = shown[i]
                val up = h * ((if (slot.level > 0) -1.05f else if (slot.level < 0) .32f else 0f) + rise.next() + stray(.02f)) + x * slope
                val gap = shown.getOrNull(i + 1).let { next ->
                    val one = pieces[i]; val two = pieces.getOrNull(i + 1)
                    if (!fine && one != null && two != null && one.next === two) return@let one.gap
                    val own = usual + (hand.gaps[random.nextInt(hand.gaps.size)] - usual) * loose
                    // Буквы разной формы: рамки рядом, а чернила далеко — придвинуть, как придвинула бы рука.
                    if (made == null || next == null || !slot.sign.isLetter() || !slots[i + 1].sign.isLetter() || made.second != 1f || slot.level != 0 || slots[i + 1].level != 0) own else own - (made.first.slack(next.first) - hand.slack).coerceIn(-.1f, .6f)
                }
                if (made != null) {
                    val k = h * part * grow * (1 + swell.next()) * made.second; val skew = tilt + stray(.018f)
                    for (s in made.first.strokes) out += ink(FloatArray(s.points.size) { p -> val y = s.points[p / 4 * 4 + 1]; when (p % 4) { 0 -> x + (s.points[p] - y * skew) * k; 1 -> up + y * k; else -> s.points[p] } })
                    x += made.first.width * k
                } else if (drawn(slot.sign)) {
                    val (lines, width) = draw(slot.sign, h * part)
                    for (line in lines) out += line(line).turned(Turn.move(x, up)); x += width
                } else x += h * .8f // Буквы нет — оставляем место: видно, что пропущено.
                x += h * part * if (i < slots.lastIndex) gap else 0f
            }
        }
        return Row(out, x)
    }

    /** Готовый штрих выбранным пером. Само движение остаётся при нём: написанное программой потом тоже можно сгладить. */
    private fun ink(points: FloatArray): InkStroke {
        for (i in 2 until points.size step 4) points[i] = (hand.press + (points[i] - hand.press) * look.press).coerceIn(.02f, 1f)
        val made = InkStroke(look.pen, look.color, look.size, points, raw = FloatArray(points.size / 2) { points[it / 2 * 4 + it % 2] }, zoom = LETTER_DP / look.height)
        return if (look.smooth < .02f) made else made.steadied(calm)
    }
    private val calm = Steady.letters(look.smooth)

    private fun line(xy: FloatArray): InkStroke = InkStroke(look.pen, look.color, look.size, FloatArray(xy.size * 2) { val i = it / 4; when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> hand.press; else -> i * 12f } })

    /** Подчёркнуть от руки: почти прямая линия шириной [width] чуть ниже строки. */
    fun underline(width: Float): InkStroke { val a = random.nextFloat() * 6f; return line(FloatArray(26) { val i = it / 2; if (it % 2 == 0) width * i / 12f else look.height * (.55f + .035f * sin(a + i * .8f)) }) }

    private fun drawn(c: Char) = c in "—–−-·•.…,:;=+<>≤≥≠≈→←↔«»\"'()/|*[]{}°√∞×÷%№#&~_"

    /** Простой знак штрихами: x, y от начала на базовой линии; [h] — высота строчной. Второе — ширина. */
    private fun draw(c: Char, h: Float): Pair<List<FloatArray>, Float> {
        fun dot(x: Float, y: Float) = floatArrayOf(x, y, x + h * .05f, y + h * .03f)
        fun arc(cx: Float, cy: Float, rx: Float, ry: Float, from: Float, to: Float, n: Int = 14) = FloatArray((n + 1) * 2) { val a = (from + (to - from) * (it / 2) / n) * PI.toFloat() / 180; if (it % 2 == 0) cx + rx * cos(a) else cy + ry * sin(a) }
        val m = -h * .5f
        return when (c) {
            '—', '–' -> listOf(floatArrayOf(0f, m, h * 1.3f, m)) to h * 1.3f
            '−', '-', '~', '_' -> listOf(floatArrayOf(0f, if (c == '_') h * .1f else m, h * .75f, if (c == '_') h * .1f else m)) to h * .75f
            '·' -> listOf(dot(h * .1f, m)) to h * .3f
            '•' -> listOf(arc(h * .15f, m, h * .1f, h * .1f, 0f, 700f)) to h * .35f
            '.' -> listOf(dot(h * .08f, -h * .04f)) to h * .2f
            '…' -> List(3) { dot(h * (.08f + .32f * it), -h * .04f) } to h * .85f
            ',' -> listOf(floatArrayOf(h * .14f, -h * .06f, h * .1f, h * .12f, 0f, h * .28f)) to h * .22f
            ':' -> listOf(dot(h * .08f, -h * .08f), dot(h * .08f, -h * .66f)) to h * .22f
            ';' -> listOf(dot(h * .12f, -h * .66f), floatArrayOf(h * .14f, -h * .06f, h * .1f, h * .12f, 0f, h * .28f)) to h * .24f
            '=' -> listOf(floatArrayOf(0f, m - h * .16f, h * .8f, m - h * .16f), floatArrayOf(0f, m + h * .16f, h * .8f, m + h * .16f)) to h * .8f
            '≈' -> listOf(arc(h * .2f, m - h * .12f, h * .2f, h * .1f, 180f, 360f, 6) + arc(h * .6f, m - h * .12f, h * .2f, h * .1f, 180f, 0f, 6), arc(h * .2f, m + h * .18f, h * .2f, h * .1f, 180f, 360f, 6) + arc(h * .6f, m + h * .18f, h * .2f, h * .1f, 180f, 0f, 6)) to h * .8f
            '≠' -> draw('=', h).first + listOf(floatArrayOf(h * .6f, m - h * .45f, h * .2f, m + h * .45f)) to h * .8f
            '+' -> listOf(floatArrayOf(0f, m, h * .8f, m), floatArrayOf(h * .4f, m - h * .4f, h * .4f, m + h * .4f)) to h * .8f
            '×' -> listOf(floatArrayOf(0f, m - h * .28f, h * .56f, m + h * .28f), floatArrayOf(h * .56f, m - h * .28f, 0f, m + h * .28f)) to h * .56f
            '÷' -> listOf(floatArrayOf(0f, m, h * .8f, m), dot(h * .4f, m - h * .3f), dot(h * .4f, m + h * .3f)) to h * .8f
            '<', '≤' -> listOfNotNull(floatArrayOf(h * .7f, m - h * .36f, 0f, m, h * .7f, m + h * .36f), if (c == '≤') floatArrayOf(0f, m + h * .56f, h * .7f, m + h * .56f) else null) to h * .7f
            '>', '≥' -> listOfNotNull(floatArrayOf(0f, m - h * .36f, h * .7f, m, 0f, m + h * .36f), if (c == '≥') floatArrayOf(0f, m + h * .56f, h * .7f, m + h * .56f) else null) to h * .7f
            '→' -> listOf(floatArrayOf(0f, m, h * 1.2f, m), floatArrayOf(h * .9f, m - h * .24f, h * 1.2f, m, h * .9f, m + h * .24f)) to h * 1.2f
            '←' -> listOf(floatArrayOf(h * 1.2f, m, 0f, m), floatArrayOf(h * .3f, m - h * .24f, 0f, m, h * .3f, m + h * .24f)) to h * 1.2f
            '↔' -> draw('→', h).first + listOf(floatArrayOf(h * .3f, m - h * .24f, 0f, m, h * .3f, m + h * .24f)) to h * 1.2f
            '«' -> listOf(floatArrayOf(h * .3f, m - h * .24f, 0f, m, h * .3f, m + h * .24f), floatArrayOf(h * .6f, m - h * .24f, h * .3f, m, h * .6f, m + h * .24f)) to h * .6f
            '»' -> listOf(floatArrayOf(0f, m - h * .24f, h * .3f, m, 0f, m + h * .24f), floatArrayOf(h * .3f, m - h * .24f, h * .6f, m, h * .3f, m + h * .24f)) to h * .6f
            '"' -> listOf(floatArrayOf(0f, -h * 1.7f, 0f, -h * 1.35f), floatArrayOf(h * .24f, -h * 1.7f, h * .24f, -h * 1.35f)) to h * .28f
            '\'' -> listOf(floatArrayOf(0f, -h * 1.7f, 0f, -h * 1.35f)) to h * .1f
            '(' -> listOf(arc(h * .55f, -h * .7f, h * .5f, h * 1.05f, 250f, 110f)) to h * .4f
            ')' -> listOf(arc(-h * .15f, -h * .7f, h * .5f, h * 1.05f, -70f, 70f)) to h * .4f
            '[' -> listOf(floatArrayOf(h * .3f, -h * 1.7f, 0f, -h * 1.7f, 0f, h * .3f, h * .3f, h * .3f)) to h * .3f
            ']' -> listOf(floatArrayOf(0f, -h * 1.7f, h * .3f, -h * 1.7f, h * .3f, h * .3f, 0f, h * .3f)) to h * .3f
            '{' -> listOf(floatArrayOf(h * .4f, -h * 1.7f, h * .2f, -h * 1.5f, h * .2f, -h * .9f, 0f, -h * .7f, h * .2f, -h * .5f, h * .2f, h * .1f, h * .4f, h * .3f)) to h * .4f
            '}' -> listOf(floatArrayOf(0f, -h * 1.7f, h * .2f, -h * 1.5f, h * .2f, -h * .9f, h * .4f, -h * .7f, h * .2f, -h * .5f, h * .2f, h * .1f, 0f, h * .3f)) to h * .4f
            '/' -> listOf(floatArrayOf(h * .55f, -h * 1.6f, 0f, h * .25f)) to h * .55f
            '|' -> listOf(floatArrayOf(0f, -h * 1.6f, 0f, h * .25f)) to h * .1f
            '*' -> List(3) { val a = it * PI.toFloat() / 3; val r = h * .26f; floatArrayOf(r - r * cos(a), -h * 1.2f - r * sin(a), r + r * cos(a), -h * 1.2f + r * sin(a)) } to h * .5f
            '°' -> listOf(arc(h * .17f, -h * 1.5f, h * .16f, h * .16f, 0f, 360f)) to h * .34f
            '√' -> listOf(floatArrayOf(0f, -h * .5f, h * .2f, -h * .6f, h * .42f, h * .1f, h * .8f, -h * 1.7f, h * 1.3f, -h * 1.7f)) to h * .9f
            '∞' -> listOf(FloatArray(50) { val a = (it / 2) * 2 * PI.toFloat() / 24; if (it % 2 == 0) h * .6f + h * .55f * cos(a) else m + h * .55f * sin(a) * cos(a) }) to h * 1.15f
            '%' -> listOf(arc(h * .2f, -h * 1.1f, h * .18f, h * .22f, 0f, 360f), floatArrayOf(h * .9f, -h * 1.4f, h * .1f, 0f), arc(h * .8f, -h * .25f, h * .18f, h * .22f, 0f, 360f)) to h
            '№' -> listOf(floatArrayOf(0f, 0f, 0f, -h * 1.5f, h * .6f, 0f, h * .6f, -h * 1.5f), arc(h * .95f, -h * .75f, h * .17f, h * .2f, 0f, 360f), floatArrayOf(h * .78f, -h * .3f, h * 1.14f, -h * .3f)) to h * 1.15f
            '#' -> listOf(floatArrayOf(h * .3f, -h * 1.4f, h * .15f, 0f), floatArrayOf(h * .7f, -h * 1.4f, h * .55f, 0f), floatArrayOf(0f, -h * .95f, h * .85f, -h * .95f), floatArrayOf(0f, -h * .45f, h * .85f, -h * .45f)) to h * .85f
            else -> listOf(floatArrayOf(h * .7f, 0f, h * .1f, -h * 1.1f, h * .3f, -h * 1.45f, h * .5f, -h * 1.1f, 0f, -h * .4f, h * .2f, 0f, h * .7f, -h * .5f)) to h * .75f
        }
    }

    private companion object {
        /** Степени и индексы — и те же знаки в строке. */
        const val UP = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿ"
        const val LOW = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₙₐₑₕᵢⱼₖₗₘₒₚᵣₛₜᵤᵥₓ"
        const val PLAIN = "0123456789+−=()naehijklmoprstuvx"
        /** Поставить рядом две буквы, которые рядом не писали. */
        const val JOIN = .55f
    }
}

/** Строка конспекта. */
class Note(val kind: Kind, val text: String) {
    enum class Kind { Head, Text, Formula, Item }

    companion object {
        /** Обычный текст: `#` — заголовок, `-` — пункт, остальное — абзацы. */
        fun parse(text: String): List<Note> = readable(text).lines().map { it.trim() }.filter { it.isNotEmpty() }.map { raw ->
            val line = raw.replace("**", "").replace("`", "")
            when {
                line.startsWith("#") -> Note(Kind.Head, line.trimStart('#').trim())
                Regex("^[-•*] +").containsMatchIn(line) -> Note(Kind.Item, line.drop(1).trim())
                else -> Note(Kind.Text, line)
            }
        }.filter { it.text.isNotEmpty() }
    }
}

/** Раскладывает конспект по листам: строки — по разлиновке, слова переносятся целиком. */
class Pages(private val scribe: Scribe, private val head: Scribe, private val height: Float) {
    /** Куда писать на листе: от [left] до [right], первая строка — [top], последняя — не ниже [bottom], шаг строк [step]. */
    class Place(val left: Float, val right: Float, val top: Float, val bottom: Float, val step: Float)

    /** [place] — место на листе номер n: первый начинается под написанным, остальные — с начала. Ответ — штрихи по листам. */
    fun lay(notes: List<Note>, place: (Int) -> Place): List<List<InkStroke>> {
        val pages = ArrayList<ArrayList<InkStroke>>().apply { add(ArrayList()) }; var at = place(0); var y = at.top
        fun turn() { pages.add(ArrayList()); at = place(pages.size - 1); y = at.top }
        fun down() { y += at.step; if (y > at.bottom) turn() }
        fun fits(rows: Int) = y + at.step * (rows - 1) <= at.bottom
        // Лист дописан почти до конца, и строка на него уже не встанет: начинаем со следующего.
        if (!fits(1)) turn()
        fun put(row: Scribe.Row, x: Float) { pages.last() += row.strokes.map { it.turned(Turn.move(x, y)) } }
        for ((n, note) in notes.withIndex()) {
            val hand = if (note.kind == Note.Kind.Head) head else scribe; val indent = if (note.kind == Note.Kind.Item) height * 1.8f else if (note.kind == Note.Kind.Formula) height * 3 else 0f
            if (note.kind == Note.Kind.Head) {
                if (n > 0 && y > at.top) down()
                // Заголовок не остаётся внизу листа один: с ним уходят и заголовки под ним, и две строки текста.
                val heads = notes.drop(n).takeWhile { it.kind == Note.Kind.Head }.size
                if (pages.last().isNotEmpty() || n == 0) if (!fits(heads * 2 - 1 + if (n + heads < notes.size) 2 else 0)) turn()
            }
            if (note.kind == Note.Kind.Item) put(scribe.write("–"), at.left)
            var line = ""; val rows = ArrayList<String>(); val room = { at.right - at.left - indent }
            for (word in note.text.split(' ').filter { it.isNotEmpty() }) {
                val next = if (line.isEmpty()) word else "$line $word"
                if (line.isNotEmpty() && hand.measure(next) > room()) { rows += line; line = word } else line = next
            }
            if (line.isNotEmpty()) rows += line
            rows.forEachIndexed { i, text ->
                if (i > 0) down()
                val row = hand.write(text); val x = at.left + indent
                put(row, x)
                if (note.kind == Note.Kind.Head) pages.last() += hand.underline(row.width).turned(Turn.move(x, y))
            }
            down()
        }
        if (pages.last().isEmpty()) pages.removeAt(pages.lastIndex)
        return pages
    }
}
