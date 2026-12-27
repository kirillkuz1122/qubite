package online.qubiteapp.app.ink.hand

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.tight

/**
 * Пишет текст почерком человека: буквы берутся из его прописей ([MyHand]), каждая — чуть иначе, чем в прошлый раз. Знаки,
 * которых в прописях нет (тире, кавычки, стрелка, ≤), дорисовываются простыми штрихами.
 *
 * Ничего не знает про экран и листы: возвращает штрихи относительно начала строки, поэтому легко проверяется.
 */
class Scribe(private val glyphs: Map<String, List<Glyph>>, private val look: Look, seed: Int = 1) {
    /** [height] — высота строчной буквы в единицах листа, [neat] — красивый почерк, иначе быстрый: с наклоном, связками и качкой. */
    data class Look(val height: Float = 15f, val neat: Boolean = true, val color: Int = InkStroke.INK_COLOR, val pen: PenKind = PenKind.Pen, val size: Float = 2.6f)
    /** Написанная строка: начало базовой линии — в нуле. */
    class Row(val strokes: List<InkStroke>, val width: Float)

    private val random = Random(seed)
    private val last = HashMap<String, Int>()
    /** Какой высоты человек пишет строчные в прописях: по ней буквы приводятся к нужному размеру. */
    private val natural: Float = LOW.mapNotNull { glyphs[it.toString()] }.flatten().mapNotNull { glyph -> glyph.strokes.map { it.tight }.reduceOrNull(Box::union)?.height }.sorted().let { if (it.isEmpty()) 30f else it[it.size / 2] }.coerceAtLeast(4f)
    private val k = look.height / natural

    /** Чего в прописях не хватает для этого текста: без этих букв останутся пропуски. */
    fun missing(text: String): List<String> = text.filter { !it.isWhitespace() }.map { letter(it).first.toString() }.distinct().filter { find(it) == null && !drawn(it[0]) }

    private fun jitter(by: Float) = if (look.neat) (random.nextFloat() - .5f) * by * .5f else (random.nextFloat() - .5f) * by * 1.6f

    /** Буква и её место: 1 — степень, −1 — индекс. */
    private fun letter(c: Char): Pair<Char, Int> { val up = "⁰¹²³⁴⁵⁶⁷⁸⁹".indexOf(c); val low = "₀₁₂₃₄₅₆₇₈₉".indexOf(c); return if (up >= 0) '0' + up to 1 else if (low >= 0) '0' + low to -1 else c to 0 }

    private fun find(sign: String): Pair<List<Glyph>, Float>? {
        glyphs[sign]?.takeIf { it.isNotEmpty() }?.let { return it to 1f }
        // Прописной буквы нет — берём строчную покрупнее, и наоборот.
        val other = if (sign == sign.lowercase()) sign.uppercase() else sign.lowercase()
        return glyphs[other]?.takeIf { it.isNotEmpty() && other != sign }?.let { it to if (other == other.lowercase()) 1.5f else .68f }
    }

    /** Другая проба той же буквы, чем в прошлый раз. */
    private fun pick(sign: String, all: List<Glyph>): Glyph { val n = if (all.size == 1) 0 else ((last[sign] ?: random.nextInt(all.size)) + 1) % all.size; last[sign] = n; return all[n] }

    /** Ширина слова на глаз — чтобы решить, где перенести строку, не рисуя его. */
    fun measure(word: String): Float = write(word, dry = true).width

    /** Написать строку. [dry] — только измерить: выбор проб букв не сдвигается. */
    fun write(text: String, dry: Boolean = false): Row {
        val h = look.height; val out = ArrayList<InkStroke>(); var x = 0f; var level = 0; var end: FloatArray? = null
        val drift = random.nextFloat() * 6.28f; var i = 0
        fun put(strokes: List<InkStroke>, at: Float, up: Float, scale: Float, link: Boolean) {
            val tilt = jitter(.05f); val grow = scale * (1 + jitter(.06f)); val lift = up + (if (look.neat) 0f else sin(x / (h * 9) + drift) * h * .09f) + jitter(h * .06f)
            val turn = Turn.move(at, lift) * Turn.around(0f, 0f, grow, tilt)
            // Быстрый почерк наклонён вправо: верх буквы уходит вперёд.
            val lean = if (look.neat) 0f else .16f
            val made = strokes.map { s -> val t = s.turned(turn); InkStroke(look.pen, look.color, look.size, if (lean == 0f) t.points else t.mapped({ px, py -> px - (py - lift) * lean }, { _, py -> py }).points) }
            val first = made.firstOrNull()?.takeIf { it.count > 1 }
            // Связка: в быстром письме перо не отрывается между буквами, если они кончаются и начинаются внизу.
            val from = end
            if (link && !look.neat && from != null && first != null && abs(first.y(0) - from[1]) < h * .75f && first.x(0) > from[0] - h * .2f && first.x(0) - from[0] < h * 1.1f) out += bridge(from[0], from[1], first.x(0), first.y(0))
            out += made
            end = made.lastOrNull()?.let { floatArrayOf(it.x(it.count - 1), it.y(it.count - 1)) }
        }
        while (i < text.length) {
            val (c, set) = letter(text[i]); i++
            if (c == '^') { level = 1; if (text.getOrNull(i) == '(') { i++; level = 2 }; continue }
            if (level == 2 && c == ')') { level = 0; continue }
            if (c.isWhitespace()) { x += h * (.95f + jitter(.2f)); end = null; level = 0; continue }
            val at = if (set != 0) set else if (level > 0) 1 else 0
            val part = if (at == 0) 1f else .62f; val up = if (at > 0) -h * 1.05f else if (at < 0) h * .32f else 0f
            val sign = c.toString(); val found = find(sign)
            val gap = h * (if (look.neat) .2f else .13f) + jitter(h * .06f)
            when {
                found != null -> {
                    val glyph = if (dry) found.first.first() else pick(sign, found.first); val scale = k * part * found.second
                    put(glyph.strokes, x, up, scale, link = c.isLetter() && at == 0); x += glyph.width * scale + gap
                }
                drawn(c) -> { val (lines, width) = draw(c, h * part); put(lines.map(::line), x, up, 1f, link = false); x += width + gap }
                // Буквы нет — оставляем место: видно, что пропущено.
                else -> { x += h * .8f; end = null }
            }
            if (level == 1 && !text.getOrElse(i) { ' ' }.isLetterOrDigit()) level = 0
        }
        return Row(out, x)
    }

    private fun line(xy: FloatArray): InkStroke = InkStroke(look.pen, look.color, look.size, FloatArray(xy.size * 2) { val i = it / 4; when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 12f } })
    private fun bridge(ax: Float, ay: Float, bx: Float, by: Float): InkStroke {
        val sag = look.height * .12f
        return InkStroke(look.pen, look.color, look.size, FloatArray(7 * 4) { val i = it / 4; val t = i / 6f; when (it % 4) { 0 -> ax + (bx - ax) * t; 1 -> ay + (by - ay) * t + sag * 4 * t * (1 - t); 2 -> .32f; else -> i * 8f } })
    }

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

    private companion object { /** Строчные без хвостов вверх и вниз. */ const val LOW = "авгеиклмнопстхчшъыьэюяaceimnorsuvwxz" }
}

/** Строка конспекта. */
class Note(val kind: Kind, val text: String) {
    enum class Kind { Head, Text, Formula, Item }

    companion object {
        /** Обычный текст: `#` — заголовок, `-` — пункт, остальное — абзацы. */
        fun parse(text: String): List<Note> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { raw ->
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
        fun down() { y += at.step; if (y > at.bottom) { pages.add(ArrayList()); at = place(pages.size - 1); y = at.top } }
        fun put(row: Scribe.Row, x: Float) { pages.last() += row.strokes.map { it.turned(Turn.move(x, y)) } }
        for ((n, note) in notes.withIndex()) {
            val hand = if (note.kind == Note.Kind.Head) head else scribe; val indent = if (note.kind == Note.Kind.Item) height * 1.8f else if (note.kind == Note.Kind.Formula) height * 3 else 0f
            if (note.kind == Note.Kind.Head && n > 0) down()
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
