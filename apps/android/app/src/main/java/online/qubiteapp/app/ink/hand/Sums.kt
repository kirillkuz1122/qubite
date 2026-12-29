package online.qubiteapp.app.ink.hand

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import online.qubiteapp.app.ink.math.Count
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.tight

/**
 * Читает написанный пример: «12·8 =». Цифры узнаёт по пробам человека и по тому, как их пишут люди, а знаки — по тому, куда вело
 * перо: у плюса сначала вбок, потом вниз, даже если он наклонён и похож на умножение. Сомнительные прочтения сравниваются
 * целиком — берётся то, у которого есть смысл.
 */
class Sums(hand: Hand, private val common: Map<Char, List<Shape>>) {
    /** [text] — «12·8=», [meaning] — что это значит, [sure] — насколько оно лучше ближайшего прочтения с другим смыслом, [cost] — чего стоит в пересчёте на штрих. */
    class Read(val text: String, val meaning: String, val sure: Float, val cost: Float)
    /** Итог чтения вместе с лучшими черновиками: без общего изменяемого поля между потоками. */
    class Outcome(val read: Read?, val guesses: List<String>)

    private val own = hand.forms
    /** Во сколько раз цифра выше строчной буквы. */
    private val rise = DIGITS.flatMap { own[it].orEmpty() }.map { it.height }.sorted().let { it.getOrNull(it.size / 2) ?: 1.5f }
    /** Как этот человек ведёт два штриха плюса и умножения: углы первого и второго. Не писал — как обычно пишут. */
    private val plus = hand['+'].mapNotNull { cross(it.strokes) }; private val times = (hand['×']).mapNotNull { cross(it.strokes) }

    /** Лучшие прочтения последней строки, даже без смысла: черновик для модели. */
    var guesses: List<String> = emptyList(); private set

    private class Sign(val text: String, val cost: Float)
    private class Way(val text: String, val cost: Float, val box: Box?)

    /** [meaning] — что значит запись, null — бессмыслица. [names] — буквы, которые уже что-то значат: `x`. [whole] — запись целиком: после «=» есть ответ. */
    fun read(strokes: List<InkStroke>, names: Set<Char> = emptySet(), whole: Boolean = false, meaning: (String) -> String?): Read? =
        inspect(strokes, names, whole, meaning).read

    /** Потокобезопасное чтение: возвращает и итог, и лучшие черновики без гонки по общему полю. */
    fun inspect(strokes: List<InkStroke>, names: Set<Char> = emptySet(), whole: Boolean = false, meaning: (String) -> String?): Outcome {
        val line = order(strokes); val m = line.size
        if (m == 0 || m > MOST) return Outcome(null, emptyList())
        val boxes = line.map { it.tight }; val tallest = boxes.maxOf { it.height }
        // Одно тире или подчёркивание: ни у одного штриха нет высоты, мерить строку нечем.
        if (tallest <= 0f) return Outcome(null, emptyList())
        // Показатель степени меньше и стоит выше соседа: ни роста цифр, ни низа строки по нему не меряют.
        val grown = boxes.filter { it.height > tallest * .35f }
        val tall = grown.filterNot { b -> grown.any { abs(it.cx - b.cx) < tallest * 2 && b.height < it.height * .85f && it.bottom - b.bottom > it.height * .42f } }.ifEmpty { grown }; val high = tall.map { it.height }.sorted()[tall.size / 2].coerceAtLeast(1e-3f)
        // Строка бывает наклонной: верх и низ у каждого места свои — по ближним высоким знакам.
        fun level(at: Float, of: (Box) -> Float): Float { var sum = 0f; var weight = 0f; for (b in tall) { val d = (at - b.cx) / (high * 2); val w = exp(-d * d) + 1e-6f; sum += w * of(b); weight += w }; return sum / weight }
        // Самый широкий просвет строки, в ростах цифры: записи разделяет он, а не случайная щель между цифрами.
        var wide = 0f; run { var right = Float.MAX_VALUE; for (b in boxes.sortedBy { it.left }) { wide = max(wide, (b.left - right) / high); right = if (right == Float.MAX_VALUE) b.right else max(right, b.right) } }
        val ways = Array(m + 1) { ArrayList<Way>() }; ways[0] += Way("", 0f, null)
        for (from in 0 until m) {
            if (ways[from].size > BEAM) { val best = ways[from].sortedBy { it.cost }.take(BEAM); ways[from].clear(); ways[from] += best }
            for (count in 1..min(3, m - from)) {
                val part = line.subList(from, from + count); val box = boxes.subList(from, from + count).reduce(Box::union)
                val signs = signs(part, box, high, level(box.cx) { it.top }, level(box.cx) { it.bottom }, names)
                if (signs.isEmpty()) continue
                // Между штрихами одного знака дыры не бывает.
                if (count > 1 && holes(boxes.subList(from, from + count)) > high * .16f) break
                for (way in ways[from]) {
                    // Знаки стоят рядом, а не друг на друге.
                    val over = way.box?.let { ((it.right - box.left) / min(it.width, box.width).coerceAtLeast(high * .1f)).coerceIn(0f, 1f) } ?: 0f
                    // Через просвет — может быть, уже другая запись: «x = 5   2x + 2 =».
                    val apart = way.box?.let { (box.left - it.right) / high } ?: 0f; val split = apart > NEXT && '=' in way.text.substringAfterLast(STOP)
                    for (sign in signs) {
                        val to = if (sign.text.isEmpty()) way.box else box; val cost = way.cost + sign.cost * count + .05f + if (over > .35f) .5f * over else 0f
                        ways[from + count] += Way(way.text + sign.text, cost + rule(way.text, sign.text, whole) + if (split) .3f * (apart - NEXT) else 0f, to)
                        if (split && sign.text.isNotEmpty()) ways[from + count] += Way(way.text + STOP + sign.text, cost + rule("", sign.text, whole) + .4f * max(0f, wide - apart), to)
                    }
                }
            }
        }
        val best = ways[m].sortedBy { it.cost }.distinctBy { it.text }.take(CHOICE)
        val foundGuesses = best.take(4).map { it.text }
        guesses = foundGuesses
        val fit = best.mapNotNull { way -> meaning(way.text)?.let { way to it } }
        val (way, means) = fit.firstOrNull() ?: return Outcome(null, foundGuesses)
        if (way.cost / way.text.length.coerceAtLeast(1) > POOR) return Outcome(null, foundGuesses)
        return Outcome(Read(way.text, means, (fit.firstOrNull { it.second != means }?.first?.cost ?: (way.cost + 2f)) - way.cost, way.cost / m), foundGuesses)
    }

    /** Слева направо; что перекрывается — вместе и в том порядке, в каком писали: плюс — два штриха подряд. */
    private fun order(strokes: List<InkStroke>): List<InkStroke> {
        class Group(var left: Float, var right: Float) { val all = ArrayList<Int>() }
        val groups = ArrayList<Group>()
        for (n in strokes.indices.sortedBy { strokes[it].tight.left }) {
            val b = strokes[n].tight; val last = groups.lastOrNull()
            if (last != null && last.right - b.left > .3f * min(b.width, last.right - last.left).coerceAtLeast(1e-3f)) { last.right = max(last.right, b.right); last.all += n } else groups += Group(b.left, b.right).also { it.all += n }
        }
        return groups.flatMap { group -> group.all.sorted().map(strokes::get) }
    }

    /** Чем может быть эта группа штрихов. [high] — рост цифры, [top] и [low] — верх и низ строки здесь. */
    private fun signs(part: List<InkStroke>, box: Box, high: Float, top: Float, low: Float, names: Set<Char>): List<Sign> {
        val out = ArrayList<Sign>(); val place = (box.cy - top) / (low - top).coerceAtLeast(1e-3f)
        val size = max(box.width, box.height)
        if (part.size == 1 && size < high * .2f) {
            // Точка: посередине — умножить, внизу — дробь. А может, перо просто задело лист.
            out += Sign("·", .1f + max(0f, abs(place - .5f) - .24f)); out += Sign(",", .14f + (if (place > .72f) 0f else .5f)); out += Sign("", .42f)
        } else if (part.size == 1 && box.height < high * .8f && box.width < high * .4f && (box.top - top) / (low - top).coerceAtLeast(1e-3f) > .5f) out += Sign(",", .12f)
        if (part.size == 2 && part.all { max(it.tight.width, it.tight.height) < high * .2f } && box.width < high * .3f && box.height > high * .15f) out += Sign(":", .12f)
        val ways = part.map { Way2(it) }
        if (part.size == 1) ways[0].let { w -> level(w, high)?.let { out += Sign("−", it + .4f * max(0f, abs(place - .55f) - .25f)) } }
        if (part.size == 2) {
            val (a, b) = ways; val first = level(a, high); val second = level(b, high); val boxes = part.map { it.tight }
            if (first != null && second != null) {
                val apart = abs(boxes[0].cy - boxes[1].cy) / high; val shared = min(boxes[0].right, boxes[1].right) - max(boxes[0].left, boxes[1].left)
                if (apart in .06f..0.9f && shared > .35f * min(boxes[0].width, boxes[1].width) && turn(a.angle, b.angle) < 35) out += Sign("=", (first + second) / 2)
            }
            cross(part)?.let { angles ->
                fun off(known: List<Pair<Float, Float>>, usual: List<Pair<Float, Float>>): Float { val of = known.ifEmpty { usual }; return of.minOf { (turn(it.first, angles.first) + turn(it.second, angles.second)) / 2 } + if (known.isEmpty() && (plus.isNotEmpty() || times.isNotEmpty())) 8f else 0f }
                val p = off(plus, PLUS); val t = off(times, TIMES)
                if (p < 45) out += Sign("+", .08f + (p / 45).pow(1.5f) * .5f); if (t < 45) out += Sign("·", RARE + (t / 45).pow(1.5f) * .5f)
            }
        }
        // Цифры, скобки, корень и буквы — по форме.
        val shape = Shape.of(part, high / rise, box.bottom); val raised = (low - box.bottom) / high > .42f && box.height < high * .85f
        val letters = DIGITS + names.joinToString("") + "()/√"
        for (sign in letters) {
            val mine = own[sign].orEmpty().minOfOrNull { shape.cost(it) } ?: 9f; val their = common[sign].orEmpty().minOfOrNull { shape.cost(it) + if (mine < 9f) .1f else .04f } ?: 9f
            val cost = min(mine, their)
            // Цифры в строке одного роста и стоят в ряд; мельче и выше — степень, ниже — это уже запятая.
            val short = if (raised || sign !in DIGITS) 0f else .9f * max(0f, .72f - box.height / high) + .5f * max(0f, (box.top - top) / high - .3f)
            if (cost > LIMIT) continue
            // Дробная черта наклонена сильнее единицы.
            if (sign == '/' && (part.size > 1 || box.width < box.height * .4f)) continue
            // Цифры показателя — надстрочные: стоят подряд — это одно число, 2¹², а не степень степени.
            out += Sign(if (raised && sign.isDigit()) UP[sign - '0'].toString() else if (raised && sign in names) "^$sign" else sign.toString(), cost + short)
        }
        return out.sortedBy { it.cost }.take(7)
    }

    /** Штрих как черта: куда вели перо и прямо ли. Крючок в начале и в конце не в счёт. */
    private class Way2(s: InkStroke) {
        val angle: Float; val straight: Float; val length: Float
        init {
            var all = 0f; for (i in 1 until s.count) all += hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
            fun at(part: Float): Pair<Float, Float> {
                var gone = 0f
                for (i in 1 until s.count) { val d = hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1)); if (d > 0 && gone + d >= all * part) { val t = (all * part - gone) / d; return s.x(i - 1) + (s.x(i) - s.x(i - 1)) * t to s.y(i - 1) + (s.y(i) - s.y(i - 1)) * t }; gone += d }
                return s.x(s.count - 1) to s.y(s.count - 1)
            }
            val (ax, ay) = at(.18f); val (bx, by) = at(.94f); val chord = hypot(bx - ax, by - ay)
            angle = atan2(by - ay, bx - ax) * 180 / PI.toFloat(); straight = if (all > 0) chord / (all * .76f) else 0f; length = all
        }
    }
    /** Насколько штрих не похож на горизонтальную черту; null — это не она. */
    private fun level(w: Way2, high: Float): Float? {
        val tilt = min(turn(w.angle, 0f), turn(w.angle, 180f))
        return if (w.straight < .86f || tilt > 40 || w.length !in high * .12f..high * 1.7f) null else .08f + (tilt / 40).pow(2) * .25f + (if (w.length < high * .22f) .1f else 0f)
    }
    /** Два штриха крест-накрест: углы первого и второго. */
    private fun cross(part: List<InkStroke>): Pair<Float, Float>? {
        if (part.size != 2) return null
        val (a, b) = part.map { it.tight }; val (first, second) = part.map { Way2(it) }
        val meet = min(a.right, b.right) - max(a.left, b.left) > -.1f * max(a.width, b.width) && min(a.bottom, b.bottom) - max(a.top, b.top) > -.1f * max(a.height, b.height)
        return if (meet && first.straight > .8f && second.straight > .8f && turn(first.angle, second.angle).let { min(it, 180 - it) } > 40) first.angle to second.angle else null
    }

    /** Самая широкая щель между штрихами по ширине. */
    private fun holes(boxes: List<Box>): Float { var right = Float.MAX_VALUE; var most = 0f; for (b in boxes.sortedBy { it.left }) { if (right < Float.MAX_VALUE) most = max(most, b.left - right); right = if (right == Float.MAX_VALUE) b.right else max(right, b.right) }; return most }

    /** Что за чем не пишут. */
    private fun rule(text: String, next: String, whole: Boolean): Float {
        if (next.isEmpty()) return 0f
        val c = next[0]; val power = c == '^' || c in UP
        val last = text.lastOrNull() ?: return if (power || c in "·:/=,)") .8f else 0f
        return when {
            last == '=' -> if (!whole && !NAMED.containsMatchIn(text)) 1.2f else if (power || c in "+·:/=,)") .8f else 0f
            c == ',' -> if (last.isDigit() && ',' !in text.takeLastWhile { it.isDigit() || it == ',' }) 0f else .8f
            last == ',' -> if (c.isDigit()) 0f else .8f
            power -> if (last in UP && c in UP) 0f else if (last.isLetterOrDigit() || last == ')') .1f else .8f
            // После показателя цифра на строку уже не встаёт.
            last in UP && c.isDigit() -> .8f
            c in "+−·:/=)" -> if (last in "+−·:/(") .8f else 0f
            else -> 0f
        }
    }

    companion object {
        /** Эти два штриха — знак «=». */
        fun equals(a: InkStroke, b: InkStroke): Boolean {
            val first = a.tight; val second = b.tight; val wide = max(first.width, second.width)
            if (wide <= 0f || min(first.width, second.width) < wide * .35f) return false
            val one = Way2(a); val two = Way2(b); fun flat(w: Way2) = w.straight > .86f && min(turn(w.angle, 0f), turn(w.angle, 180f)) < 40
            return flat(one) && flat(two) && turn(one.angle, two.angle).let { min(it, 180 - it) } < 30 &&
                min(first.right, second.right) - max(first.left, second.left) > .35f * min(first.width, second.width) && abs(first.cy - second.cy) in wide * .12f..wide * 1.3f
        }

        /**
         * Пример слева от знака [mark]: штрихи той же строки, пока между ними нет дыры. По порядку письма, как в [all]. [least] — рост
         * цифр, если сам знак мал: по точке его не узнать.
         */
        fun before(mark: List<InkStroke>, all: List<InkStroke>, least: Float = 0f): List<InkStroke> {
            val sign = mark.map { it.tight }.reduce(Box::union); var high = max(max(sign.width, sign.height) * 1.2f, least); var middle = sign.cy; var left = sign.left
            val out = HashSet<InkStroke>(); val tall = ArrayList<Float>()
            for (s in all.filter { it !in mark && it.tight.left < sign.left }.sortedByDescending { it.tight.right }) {
                val b = s.tight
                if (b.right < left - high * 1.5f) break
                if (abs(b.cy - middle) > high * .95f || b.height > high * 3.5f) continue
                out += s; left = min(left, b.left)
                // Рост цифр и середину строки узнаём по ходу: высокие знаки поправляют и то и другое.
                if (b.height > high * .5f) { tall += b.height; high = tall.sorted()[tall.size / 2]; middle = (middle + b.cy) / 2 }
            }
            return all.filter { it in out }
        }

        /** Строка — по записям: между ними широкий просвет. */
        fun phrases(row: List<InkStroke>): List<List<InkStroke>> {
            val tall = row.map { it.tight.height }.sorted().let { it.getOrNull(it.size * 3 / 4) } ?: return emptyList()
            val out = ArrayList<ArrayList<InkStroke>>(); var right = Float.NEGATIVE_INFINITY
            for (s in row.sortedBy { it.tight.left }) { val b = s.tight; if (b.left - right > tall * 1.5f) out += ArrayList<InkStroke>(); out.last() += s; right = max(right, b.right) }
            return out.map { part -> val ids = part.mapTo(HashSet()) { it.id }; row.filter { it.id in ids } }
        }
        /** Есть ли среди штрихов знак «=»: его пишут двумя чертами подряд. */
        fun equal(row: List<InkStroke>) = (1 until row.size).any { equals(row[it - 1], row[it]) }

        /** Между записями одной строки. */
        const val STOP = ';'
        /** Просвет, в ростах цифры, с которого может начаться новая запись. */
        private const val NEXT = .5f
        /** «x =»: за таким «=» идёт число, а не ответ. */
        private val NAMED = Regex("""(^|;)\p{L}=$""")
        private const val DIGITS = "0123456789"
        private const val UP = "⁰¹²³⁴⁵⁶⁷⁸⁹"
        /** В тетради умножают точкой: крестик — почти всегда плюс, и умножением он читается, только если наклонён точно как «×». */
        private const val RARE = .24f
        private const val MOST = 60
        private const val BEAM = 60
        private const val CHOICE = 24
        private const val LIMIT = .95f
        private const val POOR = .68f
        private val PLUS = listOf(0f to 90f, 90f to 0f, 180f to 90f, 0f to -90f)
        private val TIMES = listOf(45f to 135f, 135f to 45f, 45f to -45f, -45f to 45f)
        private fun turn(a: Float, b: Float) = abs(a - b).let { if (it > 180) 360 - it else it }
    }
}

/**
 * Черновик строки для модели: пример — цифрами и знаками, остальное — буквами. На картинке наклонный плюс — вылитое умножение, а
 * здесь видно, куда вело перо. Слово, прочитанное примером, выходит заметно дороже, чем буквами, — по этому они и различаются.
 */
fun draft(row: List<InkStroke>, letters: Reader, sums: Sums): String? {
    val words = letters.best(row)
    // Уверенно прочитанные слова примером не проверяем: это и долго, и незачем.
    if (words != null && words.second < CLEAR && words.first.length > 2 && words.first.count(Char::isDigit) < 2) return words.first
    val sum = sums.read(row, NAMES, whole = true, meaning = Count::sense)
    return if (sum != null && sum.cost < (words?.second?.plus(DEARER) ?: ALONE)) sum.text else letters.read(row)
}
private val NAMES = setOf('x', 'y', 'a', 'b')
private const val CLEAR = .3f
private const val DEARER = .07f
/** Букв человека ещё не знаем: пример берём, только если он прочитан чисто. */
private const val ALONE = .2f
