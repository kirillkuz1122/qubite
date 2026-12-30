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
import online.qubiteapp.app.ink.math.Expr
import online.qubiteapp.app.ink.math.ExprError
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
    private sealed class Container(val box: Box) {
        abstract fun allStrokes(): List<InkStroke>
        abstract fun frameStrokes(): List<InkStroke>
        class Frac(val bar: InkStroke, val above: List<InkStroke>, val below: List<InkStroke>, box: Box) : Container(box) {
            override fun allStrokes() = above + below + bar
            override fun frameStrokes() = listOf(bar)
        }
        class Rad(val mark: InkStroke, val inside: List<InkStroke>, box: Box) : Container(box) {
            override fun allStrokes() = inside + mark
            override fun frameStrokes() = listOf(mark)
        }
    }
    private sealed class Piece {
        class One(val stroke: InkStroke) : Piece()
        class Group(val box: Box, val signs: List<Sign>) : Piece()
    }

    /** [meaning] — что значит запись, null — бессмыслица. [names] — буквы, которые уже что-то значат: `x`. [whole] — запись целиком: после «=» есть ответ. */
    fun read(strokes: List<InkStroke>, names: Set<Char> = emptySet(), whole: Boolean = false, meaning: (String) -> String?): Read? =
        inspect(strokes, names, whole, meaning).read

    /** Потокобезопасное чтение: возвращает и итог, и лучшие черновики без гонки по общему полю. */
    fun inspect(strokes: List<InkStroke>, names: Set<Char> = emptySet(), whole: Boolean = false, meaning: (String) -> String?): Outcome =
        inspectInner(strokes, names, whole, depth = 0, meaning = meaning)

    private fun inspectInner(
        strokes: List<InkStroke>,
        names: Set<Char>,
        whole: Boolean,
        depth: Int,
        meaning: (String) -> String?,
    ): Outcome {
        if (strokes.isEmpty() || strokes.size > MOST) return Outcome(null, emptyList())
        val best = decodeWays(strokes, names, whole, depth)
        if (best.isEmpty()) {
            if (depth == 0) guesses = emptyList()
            return Outcome(null, emptyList())
        }
        val foundGuesses = best.take(4).map { it.text }
        if (depth == 0) guesses = foundGuesses
        val fit = best.mapNotNull { way -> meaning(way.text)?.let { way to it } }
        val (way, means) = fit.firstOrNull() ?: return Outcome(null, foundGuesses)
        // Если более вероятный разбор — деление на ноль («5/0», «5:0») или корень из отрицательного,
        // нельзя молча подменять его худшим вариантом вроде «5/4 = 1,25».
        if (best.any { it.cost < way.cost && isUndefinedMath(it.text, names) }) {
            return Outcome(null, foundGuesses)
        }
        val unitLen = way.text.count { it != '(' && it != ')' }.coerceAtLeast(1)
        if (way.cost / unitLen > POOR) return Outcome(null, foundGuesses)
        return Outcome(
            Read(
                way.text,
                means,
                (fit.firstOrNull { it.second != means }?.first?.cost ?: (way.cost + 2f)) - way.cost,
                way.cost / strokes.size,
            ),
            foundGuesses,
        )
    }

    /** Лучшие прочтения штрихов (с учётом вертикальных дробей числитель/знаменатель и корня с крышей √(…)). */
    private fun decodeWays(strokes: List<InkStroke>, names: Set<Char>, whole: Boolean, depth: Int): List<Way> {
        val rawContainers = if (depth < 3) extractContainers(strokes) else emptyList()
        val nameSet = names.mapTo(HashSet()) { it.toString() }
        fun validPart(text: String): Boolean {
            val t = text.trim()
            if (t.isEmpty() || '=' in t || ';' in t) return false
            // Сохраняем синтаксически верные, но неопределённые части («5:0» в числителе), чтобы
            // inspectInner увидел их как лучшее прочтение и не подменил на ложное «5:4».
            return try {
                Expr.parse(t, nameSet)
                true
            } catch (_: ExprError) {
                false
            }
        }

        val resolved = ArrayList<Pair<Container, List<Sign>>>()
        for (container in rawContainers) {
            when (container) {
                is Container.Frac -> {
                    val nums = decodeWays(container.above, names, whole = false, depth = depth + 1)
                        .filter { validPart(it.text) }
                        .take(4)
                    val dens = decodeWays(container.below, names, whole = false, depth = depth + 1)
                        .filter { validPart(it.text) }
                        .take(4)
                    if (nums.isEmpty() || dens.isEmpty()) continue
                    val combo = ArrayList<Sign>()
                    for (n in nums) {
                        for (d in dens) {
                            combo += Sign("((${n.text})/(${d.text}))", n.cost + d.cost)
                        }
                    }
                    resolved += container to combo.sortedBy { it.cost }.distinctBy { it.text }.take(8)
                }
                is Container.Rad -> {
                    val inner = decodeWays(container.inside, names, whole = false, depth = depth + 1)
                        .filter { validPart(it.text) }
                        .take(4)
                    if (inner.isEmpty()) continue
                    val signs = inner.map { Sign("√(${it.text})", it.cost + .12f) }
                    resolved += container to signs
                }
            }
        }

        val claimed = HashSet<InkStroke>()
        val frames = HashSet<InkStroke>()
        for ((c, _) in resolved) {
            claimed += c.allStrokes()
            frames += c.frameStrokes()
        }
        val rest = strokes.filter { it !in claimed }

        // Всё выражение — одна дробь или один корень с крышей (например «4/2», «(4+1)/2», «√((-1)²)»).
        if (rest.isEmpty() && resolved.size == 1) {
            val (c, signs) = resolved[0]
            return signs.map { Way(it.text, it.cost, c.box) }
        }

        val pieces = buildPieces(rest, resolved)
        val m = pieces.size
        if (m == 0) return emptyList()
        val sampleStrokes = strokes.filter { it !in frames }.ifEmpty { strokes }
        val sampleBoxes = sampleStrokes.map { it.tight }
        val tallest = sampleBoxes.maxOf { it.height }
        // Одно тире или подчёркивание: ни у одного штриха нет высоты, мерить строку нечем.
        if (tallest <= 0f) return emptyList()
        // Показатель степени меньше и стоит выше соседа: ни роста цифр, ни низа строки по нему не меряют.
        val grown = sampleBoxes.filter { it.height > tallest * .35f }
        val tall = grown.filterNot { b -> grown.any { abs(it.cx - b.cx) < tallest * 2 && b.height < it.height * .85f && it.bottom - b.bottom > it.height * .42f } }.ifEmpty { grown }
        val high = tall.map { it.height }.sorted()[tall.size / 2].coerceAtLeast(1e-3f)
        // Строка бывает наклонной: верх и низ у каждого места свои — по ближним высоким знакам.
        fun level(at: Float, of: (Box) -> Float): Float { var sum = 0f; var weight = 0f; for (b in tall) { val d = (at - b.cx) / (high * 2); val w = exp(-d * d) + 1e-6f; sum += w * of(b); weight += w }; return sum / weight }
        val pieceBoxes = pieces.map { when (it) { is Piece.One -> it.stroke.tight; is Piece.Group -> it.box } }
        // Самый широкий просвет строки, в ростах цифры: записи разделяет он, а не случайная щель между цифрами.
        var wide = 0f; run { var right = Float.MAX_VALUE; for (b in pieceBoxes.sortedBy { it.left }) { wide = max(wide, (b.left - right) / high); right = if (right == Float.MAX_VALUE) b.right else max(right, b.right) } }
        val ways = Array(m + 1) { ArrayList<Way>() }; ways[0] += Way("", 0f, null)
        for (from in 0 until m) {
            if (ways[from].size > BEAM) { val best = ways[from].sortedBy { it.cost }.take(BEAM); ways[from].clear(); ways[from] += best }
            when (val head = pieces[from]) {
                is Piece.Group -> {
                    val box = head.box
                    for (way in ways[from]) {
                        val over = way.box?.let { ((it.right - box.left) / min(it.width, box.width).coerceAtLeast(high * .1f)).coerceIn(0f, 1f) } ?: 0f
                        val apart = way.box?.let { (box.left - it.right) / high } ?: 0f
                        val split = apart > NEXT && '=' in way.text.substringAfterLast(STOP)
                        for (sign in head.signs) {
                            val cost = way.cost + sign.cost + .05f + if (over > .35f) .5f * over else 0f
                            ways[from + 1] += Way(way.text + sign.text, cost + rule(way.text, sign.text, whole) + if (split) .3f * (apart - NEXT) else 0f, box)
                            if (split) ways[from + 1] += Way(way.text + STOP + sign.text, cost + rule("", sign.text, whole) + .4f * max(0f, wide - apart), box)
                        }
                    }
                }
                is Piece.One -> {
                    for (count in 1..min(3, m - from)) {
                        val sub = pieces.subList(from, from + count)
                        if (sub.any { it !is Piece.One }) break
                        val part = sub.map { (it as Piece.One).stroke }
                        val partBoxes = part.map { it.tight }
                        val box = partBoxes.reduce(Box::union)
                        val signs = signs(part, box, high, level(box.cx) { it.top }, level(box.cx) { it.bottom }, names)
                        if (signs.isEmpty()) continue
                        // Между штрихами одного знака дыры не бывает.
                        if (count > 1 && holes(partBoxes) > high * .16f) break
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
            }
        }
        return ways[m].sortedBy { it.cost }.distinctBy { it.text }.take(CHOICE)
    }

    /** Объединяет обычные штрихи и 2D-блоки (дроби, корни с крышей) в общий порядок слева направо. */
    private fun buildPieces(rest: List<InkStroke>, groups: List<Pair<Container, List<Sign>>>): List<Piece> {
        if (groups.isEmpty()) return order(rest).map { Piece.One(it) }
        class Bucket(var left: Float, var right: Float, val strokes: ArrayList<Int> = ArrayList(), val group: Piece.Group? = null)
        val buckets = ArrayList<Bucket>()
        for (n in rest.indices.sortedBy { rest[it].tight.left }) {
            val b = rest[n].tight; val last = buckets.lastOrNull()
            if (last != null && last.right - b.left > .3f * min(b.width, last.right - last.left).coerceAtLeast(1e-3f)) {
                last.right = max(last.right, b.right); last.strokes += n
            } else {
                buckets += Bucket(b.left, b.right).also { it.strokes += n }
            }
        }
        for ((c, signs) in groups) {
            buckets += Bucket(c.box.left, c.box.right, group = Piece.Group(c.box, signs))
        }
        return buckets.sortedBy { it.left }.flatMap { bucket ->
            if (bucket.group != null) listOf(bucket.group) else bucket.strokes.sorted().map { Piece.One(rest[it]) }
        }
    }

    /**
     * Ищет 2D-конструкции верхнего уровня: корни с крышей «√(…)» и вертикальные дроби «(…)/(…)».
     * Более крупные контейнеры разбираются первыми, чтобы вложенные (например дробь под корнем)
     * достались рекурсивному проходу.
     */
    private fun extractContainers(strokes: List<InkStroke>): List<Container> {
        if (strokes.size < 2) return emptyList()
        val heights = strokes.map { it.tight.height }.filter { it > 0f }.sorted()
        val refH = heights.getOrNull(heights.size / 2)?.coerceAtLeast(1f) ?: return emptyList()
        val eqStrokes = HashSet<InkStroke>()
        for (i in 1 until strokes.size) {
            val a = strokes[i - 1]; val b = strokes[i]
            if (!equals(a, b)) continue
            // Дробная черта и минус отрицательного числителя/знаменателя («4/(−2)», «(−4)/2») — не знак «=».
            val upper = if (a.tight.cy < b.tight.cy) a else b
            val lower = if (upper === a) b else a
            val ub = upper.tight; val lb = lower.tight
            val upperHasAbove = strokes.any { s ->
                s !== upper && s !== lower &&
                    s.tight.cy < ub.cy &&
                    s.tight.bottom <= ub.bottom + refH * .35f &&
                    s.tight.bottom >= ub.top - refH * 1.1f &&
                    s.tight.cx in (ub.left - refH * .3f)..(ub.right + refH * .3f)
            }
            val lowerHasSibling = strokes.any { s ->
                s !== upper && s !== lower &&
                    s.tight.height > refH * .4f &&
                    abs(s.tight.cy - lb.cy) < refH * .5f &&
                    s.tight.cx in (ub.left - refH * .3f)..(ub.right + refH * .3f) &&
                    (s.tight.left > lb.right - refH * .2f || s.tight.right < lb.left + refH * .2f)
            }
            val lowerHasBelow = strokes.any { s ->
                s !== upper && s !== lower &&
                    s.tight.cy > lb.cy &&
                    s.tight.top >= lb.top - refH * .35f &&
                    s.tight.top <= lb.bottom + refH * 1.1f &&
                    s.tight.cx in (lb.left - refH * .3f)..(lb.right + refH * .3f)
            }
            val upperHasSibling = strokes.any { s ->
                s !== upper && s !== lower &&
                    s.tight.height > refH * .4f &&
                    abs(s.tight.cy - ub.cy) < refH * .5f &&
                    s.tight.cx in (lb.left - refH * .3f)..(lb.right + refH * .3f) &&
                    (s.tight.left > ub.right - refH * .2f || s.tight.right < ub.left + refH * .2f)
            }
            val isFracBarPair =
                upperHasAbove && (lowerHasSibling || ub.width > lb.width * 1.6f) ||
                    lowerHasBelow && (upperHasSibling || lb.width > ub.width * 1.6f)
            if (!isFracBarPair) { eqStrokes += a; eqStrokes += b }
        }

        val candidates = ArrayList<Triple<Float, Float, () -> Container?>>()

        // 1. Корни с горизонтальной крышей «√(…)».
        for (s in strokes) {
            if (s in eqStrokes) continue
            val roof = radicalRoof(s) ?: continue
            val inside = radicalInside(s, roof, strokes)
            if (inside.isEmpty()) continue
            val box = (inside + s).map { it.tight }.reduce(Box::union)
            candidates += Triple(box.width * box.height, s.tight.width) { Container.Rad(s, inside, box) }
        }

        // 2. Вертикальные дроби «(…)/(…)».
        if (strokes.size >= 3) {
            for (s in strokes) {
                if (s in eqStrokes || !isFractionBar(s) || s.tight.width < refH * .68f || isCrossed(s, strokes, refH) || isInlineMinus(s, strokes, refH) || isDigitCap(s, strokes, refH)) continue
                val (above, below) = fractionParts(s, strokes.filter { it !== s }, refH)
                if (above.isEmpty() || below.isEmpty()) continue
                val box = (above + below + s).map { it.tight }.reduce(Box::union)
                candidates += Triple(box.width * box.height, s.tight.width) { Container.Frac(s, above, below, box) }
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val claimed = HashSet<InkStroke>()
        val found = ArrayList<Container>()
        for ((_, _, make) in candidates.sortedWith(compareByDescending<Triple<Float, Float, () -> Container?>> { it.first }.thenByDescending { it.second })) {
            val raw = make() ?: continue
            if (raw.frameStrokes().any { it in claimed }) continue
            val free = strokes.filter { it !in claimed }
            val container: Container? = when (raw) {
                is Container.Rad -> {
                    val roof = radicalRoof(raw.mark) ?: continue
                    val inside = radicalInside(raw.mark, roof, free).toHashSet()
                    if (inside.isEmpty()) null else {
                        val ordered = strokes.filter { it in inside }
                        Container.Rad(raw.mark, ordered, (ordered + raw.mark).map { it.tight }.reduce(Box::union))
                    }
                }
                is Container.Frac -> {
                    val (above, below) = fractionParts(raw.bar, free.filter { it !== raw.bar }, refH)
                    if (above.isEmpty() || below.isEmpty()) null else {
                        val aSet = above.toHashSet(); val bSet = below.toHashSet()
                        val orderedA = strokes.filter { it in aSet }; val orderedB = strokes.filter { it in bSet }
                        Container.Frac(raw.bar, orderedA, orderedB, (orderedA + orderedB + raw.bar).map { it.tight }.reduce(Box::union))
                    }
                }
            }
            if (container != null) {
                found += container
                claimed += container.allStrokes()
            }
        }
        return found
    }

    /** Синтаксически верное выражение, у которого результат не определён (5/0, 5:0, √(-1), в том числе после «x = 5;»). */
    private fun isUndefinedMath(text: String, names: Set<Char>): Boolean {
        var known: Map<String, Double> = emptyMap()
        val tail = if (';' in text) {
            known = Count.twins(Count.givens(text.substringBeforeLast(';')) ?: return false)
            text.substringAfterLast(';')
        } else text
        val body = tail.trim().trimEnd('=', '?', ' ').substringAfterLast('=').trim()
        if (body.isEmpty()) return false
        val nameSet = names.mapTo(HashSet()) { it.toString() } + known.keys
        return try {
            val expr = Expr.parse(body, nameSet)
            if (!expr.names().all { it in known }) return false
            val v = expr.value(known)
            v.isNaN() || v.isInfinite()
        } catch (_: ExprError) {
            false
        }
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
            c in "+·:/=)" -> if (last in "+−·:/(") .8f else 0f
            // Унарный минус сразу после «(» (как «(−1)²») — нормальная запись.
            c == '−' -> if (last in "+−·:/") .8f else 0f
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
            val sign = mark.map { it.tight }.reduce(Box::union)
            var high = max(max(sign.width, sign.height) * 1.2f, least)
            var middle = sign.cy
            var left = sign.left
            val out = HashSet<InkStroke>()
            val tall = ArrayList<Float>()
            val candidates = all.filter { it !in mark && it.tight.left < sign.left }

            fun sweepLeft() {
                for (s in candidates.sortedByDescending { it.tight.right }) {
                    if (s in out) continue
                    val b = s.tight
                    if (b.right < left - high * 1.5f) break
                    val isRad = radicalRoof(s) != null
                    val barBand = if (isFractionBar(s) || isRad) max(high * 1.15f, b.width * .45f) else high * .95f
                    val maxH = if (isRad) high * 5f else high * 3.5f
                    if (abs(b.cy - middle) > barBand || b.height > maxH) continue
                    out += s; left = min(left, b.left)
                    // Рост цифр (верхняя четверть высот, чтобы короткие штрихи плюса и четвёрки не занижали его)
                    // и середину строки узнаём по ходу: следим за наклоном строки, но не даём числителю/знаменателю дроби сдвинуть середину.
                    if (!isRad && b.height > high * .5f) {
                        tall += b.height
                        high = tall.sorted()[tall.size * 3 / 4]
                        val stacked = out.any {
                            it !== s && isFractionBar(it) && it.tight.width >= high * .68f &&
                                b.cx in it.tight.left..it.tight.right && abs(b.cy - it.tight.cy) > high * .35f
                        }
                        if (!stacked && abs(b.cy - middle) <= high * .55f) {
                            middle = (middle + b.cy) / 2
                        }
                    }
                }
            }

            sweepLeft()

            // Если в строке встретилась черта вертикальной дроби или крыша корня — добираем содержимое,
            // а если слева от блока есть начало примера («1 + (4+1)/2 =»), дотягиваем и его.
            var grew = true
            while (grew) {
                grew = false
                val pool = candidates.filter { it.tight.right <= sign.left + high * .25f }
                val bars = out.filter {
                    isFractionBar(it) &&
                        it.tight.width >= high * .68f &&
                        !isCrossed(it, candidates, high) &&
                        !isInlineMinus(it, out.toList(), high) &&
                        !isDigitCap(it, out.toList(), high)
                }
                for (bar in bars) {
                    val (above, below) = fractionParts(bar, pool.filter { it !== bar }, high)
                    if (above.isEmpty() || below.isEmpty()) continue
                    for (s in above + below) {
                        if (out.add(s)) {
                            grew = true
                            left = min(left, s.tight.left)
                            if (s.tight.height > high * .5f) {
                                tall += s.tight.height
                                high = tall.sorted()[tall.size * 3 / 4]
                            }
                        }
                    }
                }
                for (rad in out.toList()) {
                    val roof = radicalRoof(rad) ?: continue
                    for (s in radicalInside(rad, roof, pool)) {
                        if (out.add(s)) {
                            grew = true
                            left = min(left, s.tight.left)
                            if (s.tight.height > high * .5f) {
                                tall += s.tight.height
                                high = tall.sorted()[tall.size * 3 / 4]
                            }
                        }
                    }
                }
                if (grew) {
                    val beforeSweep = out.size
                    sweepLeft()
                    if (out.size > beforeSweep) grew = true
                }
            }
            return all.filter { it in out }
        }

        /**
         * Знак корня «√» с горизонтальной крышей над подкоренным выражением:
         * галочка вниз → крутой подъём до верхнего пика → длинная горизонтальная крыша вправо.
         * Возвращает `(peakX, roofTop, roofRight)`.
         */
        private fun radicalRoof(s: InkStroke): Triple<Float, Float, Float>? {
            if (s.count < 6) return null
            val b = s.tight
            if (b.width <= 0f || b.height <= 0f || b.width < b.height * .85f) return null
            var total = 0f
            val dist = FloatArray(s.count)
            for (i in 1 until s.count) {
                total += hypot(s.x(i) - s.x(i - 1), s.y(i) - s.y(i - 1))
                dist[i] = total
            }
            if (total <= 0f) return null
            var valleyIdx = -1
            var valleyY = Float.NEGATIVE_INFINITY
            for (i in 0 until s.count) {
                if (dist[i] <= total * .6f && s.y(i) > valleyY) {
                    valleyY = s.y(i); valleyIdx = i
                }
            }
            if (valleyIdx < 0 || valleyY < b.top + b.height * .65f) return null
            var peakIdx = -1
            for (i in valleyIdx + 1 until s.count) {
                if (s.y(i) <= b.top + b.height * .22f) {
                    peakIdx = i; break
                }
            }
            if (peakIdx < 0 || peakIdx >= s.count - 2) return null
            val peakX = s.x(peakIdx)
            val endX = s.x(s.count - 1)
            if (endX - peakX < b.height * .55f || endX < b.right - b.width * .15f) return null
            var maxTailY = b.top
            for (i in peakIdx until s.count) {
                if (s.y(i) > maxTailY) maxTailY = s.y(i)
            }
            if (maxTailY - b.top > b.height * .42f) return null
            return Triple(peakX, b.top, endX)
        }

        /** Штрихи, лежащие под горизонтальной крышей корня [rad]. Операторы справа от крыши не захватываем. */
        private fun radicalInside(
            rad: InkStroke,
            roof: Triple<Float, Float, Float>,
            pool: List<InkStroke>,
        ): List<InkStroke> {
            val (peakX, roofTop, roofRight) = roof
            val rb = rad.tight
            val padRight = rb.height * .18f
            return pool.filter { s ->
                if (s === rad) return@filter false
                val b = s.tight
                b.left < roofRight &&
                    b.cx in (peakX - rb.height * .1f)..(roofRight + padRight) &&
                    b.bottom >= roofTop &&
                    b.top <= rb.bottom + rb.height * .25f &&
                    b.cy in (roofTop - rb.height * .25f)..(rb.bottom + rb.height * .35f)
            }
        }

        /** Горизонтальная черта, подходящая на роль дробной (прямая и существенно шире своей высоты). */
        private fun isFractionBar(s: InkStroke): Boolean {
            val b = s.tight
            if (b.width <= 0f || b.width < b.height * 2.2f) return false
            val w = Way2(s)
            return w.straight > .84f && min(turn(w.angle, 0f), turn(w.angle, 180f)) < 25f
        }

        /** Есть ли штрих, перечёркивающий черту поперёк (например, вертикальная палочка плюса «+»). */
        private fun isCrossed(bar: InkStroke, all: List<InkStroke>, refH: Float): Boolean {
            val bb = bar.tight
            val eps = refH * .15f
            return all.any { s ->
                s !== bar &&
                    s.tight.left < bb.right &&
                    s.tight.right > bb.left &&
                    s.tight.top < bb.top - eps &&
                    s.tight.bottom > bb.bottom + eps
            }
        }

        /** Верхняя «шапочка» цифры (например, верхний штрих «5» или «7»): касается верхнего края штриха под собой и не шире самой цифры. */
        private fun isDigitCap(bar: InkStroke, peers: List<InkStroke>, refH: Float): Boolean {
            val bb = bar.tight
            val tol = refH * .1f
            return peers.any { s ->
                s !== bar &&
                    s.tight.height > refH * .5f &&
                    abs(s.tight.top - bb.cy) <= tol &&
                    bb.width <= s.tight.width * 1.25f &&
                    abs(bb.left - s.tight.left) <= refH * .22f &&
                    min(s.tight.right, bb.right) - max(s.tight.left, bb.left) > bb.width * .25f
            }
        }

        /**
         * Короткая черта между двумя высокими знаками той же строки (как «−» в «12 − 5») — это минус,
         * а не дробная черта: не должна подтягивать цифры с соседних плотных строк.
         */
        private fun isInlineMinus(bar: InkStroke, peers: List<InkStroke>, refH: Float): Boolean {
            val bb = bar.tight
            if (bb.width > refH * 1.15f) return false
            val hasLeft = peers.any { s ->
                s !== bar &&
                    s.tight.height > refH * .5f &&
                    abs(s.tight.cy - bb.cy) < refH * .45f &&
                    s.tight.right in (bb.left - refH * .9f)..(bb.left + refH * .2f)
            }
            val hasRight = peers.any { s ->
                s !== bar &&
                    s.tight.height > refH * .5f &&
                    abs(s.tight.cy - bb.cy) < refH * .45f &&
                    s.tight.left in (bb.right - refH * .2f)..(bb.right + refH * .9f)
            }
            return hasLeft && hasRight
        }

        /**
         * Находит числитель (над [bar]) и знаменатель (под [bar]) внутри горизонтального размаха черты,
         * наращивая связные кластеры вверх и вниз без прыжка через пустую строку к соседнему примеру.
         */
        private fun fractionParts(
            bar: InkStroke,
            pool: List<InkStroke>,
            refH: Float,
        ): Pair<List<InkStroke>, List<InkStroke>> {
            val bb = bar.tight
            val padX = max(refH * .18f, bb.width * .1f)
            val aligned = pool.filter { s ->
                val b = s.tight
                // Штрих числителя или знаменателя должен реально перекрываться по X с самой дробной чертой,
                // а не лежать целиком справа/слева от неё (как близкий «+» в «4/2 + 3»).
                b.left < bb.right &&
                    b.right > bb.left &&
                    b.cx in (bb.left - padX)..(bb.right + padX)
            }
            val rawAbove = aligned.filter {
                it.tight.cy < bb.cy &&
                    it.tight.bottom <= bb.bottom + refH * .35f &&
                    !(isFractionBar(it) && it.tight.width > bb.width * 1.05f)
            }
            val rawBelow = aligned.filter {
                it.tight.cy > bb.cy &&
                    it.tight.top >= bb.top - refH * .35f &&
                    !(isFractionBar(it) && it.tight.width > bb.width * 1.05f)
            }
            if (rawAbove.isEmpty() || rawBelow.isEmpty()) return emptyList<InkStroke>() to emptyList()

            val firstReach = max(refH * .75f, min(bb.width * .45f, refH * 1.05f))
            val tightGap = refH * .25f
            fun attachable(cand: InkStroke, existing: List<InkStroke>, goingUp: Boolean): Boolean {
                val cb = cand.tight
                for (prev in existing) {
                    val pb = prev.tight
                    val horizNear = cb.left <= pb.right + refH * .45f && cb.right >= pb.left - refH * .45f
                    if (horizNear) {
                        val gap = if (goingUp) pb.top - cb.bottom else cb.top - pb.bottom
                        if (gap <= tightGap) return true
                    }
                    // Вложенная дробная черта внутри числителя или знаменателя тянет свой числитель/знаменатель.
                    if (isFractionBar(prev) && pb.width >= refH * .68f && pb.width <= bb.width * 1.05f) {
                        val subPad = max(refH * .35f, pb.width * .15f)
                        if (cb.cx in (pb.left - subPad)..(pb.right + subPad)) {
                            val subReach = max(refH * .75f, min(pb.width * .45f, refH * 1.05f))
                            val ok = if (goingUp) cb.bottom >= pb.top - subReach else cb.top <= pb.bottom + subReach
                            if (ok) return true
                        }
                    }
                    // И наоборот: если сначала взяли знаменатель/числитель вложенной дроби («(8/2)/2»),
                    // подтягиваем её дробную черту (строго не шире текущей), а затем её вторую половину.
                    if (isFractionBar(cand) && cb.width >= refH * .68f && cb.width <= bb.width * 1.05f && !isCrossed(cand, pool, refH) && !isDigitCap(cand, pool, refH)) {
                        val subPad = max(refH * .35f, cb.width * .15f)
                        if (pb.cx in (cb.left - subPad)..(cb.right + subPad)) {
                            val subReach = max(refH * .75f, min(cb.width * .45f, refH * 1.05f))
                            val ok = if (goingUp) pb.top <= cb.bottom + subReach else pb.bottom >= cb.top - subReach
                            if (ok) return true
                        }
                    }
                }
                return false
            }

            val above = ArrayList<InkStroke>()
            val aboveUsed = HashSet<InkStroke>()
            for (s in rawAbove) {
                if (s.tight.bottom >= bb.top - firstReach) { aboveUsed += s; above += s }
            }
            var added = true
            while (added) {
                added = false
                for (s in rawAbove) {
                    if (s !in aboveUsed && attachable(s, above, goingUp = true)) {
                        aboveUsed += s; above += s; added = true
                    }
                }
            }

            val below = ArrayList<InkStroke>()
            val belowUsed = HashSet<InkStroke>()
            for (s in rawBelow) {
                if (s.tight.top <= bb.bottom + firstReach) { belowUsed += s; below += s }
            }
            added = true
            while (added) {
                added = false
                for (s in rawBelow) {
                    if (s !in belowUsed && attachable(s, below, goingUp = false)) {
                        belowUsed += s; below += s; added = true
                    }
                }
            }

            // Знак деления «÷» — две мелкие точки сверху и снизу — не дробь.
            if (above.size == 1 && below.size == 1) {
                val a = above[0].tight; val b = below[0].tight
                if (max(a.width, a.height) < refH * .25f && max(b.width, b.height) < refH * .25f) {
                    return emptyList<InkStroke>() to emptyList()
                }
            }
            return above to below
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
