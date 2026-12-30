package online.qubiteapp.app.ink.view

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.hand.Sums
import online.qubiteapp.app.ink.math.Count
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.tight
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.sync.Reading
import online.qubiteapp.app.ink.sync.Think

/**
 * Калькулятор на листе: написали пример и «=» — ответ дописывается сам, почерком человека и другим цветом. Буква, которой выше
 * дали значение («x = 5»), подставляется. Исправили пример — ответ пересчитан, стёрли «=» — ответ ушёл, отменили ответ — больше
 * не предлагается.
 *
 * Связь держится на самом листе: у ответа группа, имя которой получается из времени, когда написали «=». Поэтому она переживает
 * и перезапуск, и перенос примера на другое место.
 */
class Counting(private val context: Context, private val view: InkView, private val settings: InkSettings, private val scope: CoroutineScope) {
    /**
     * Что посчитано: на каком листе, когда написан знак «=», каким был пример ([look]) и что вышло. [uses] — чему были равны буквы,
     * если ответ от них зависит; null — неизвестно: ответ стоял на листе ещё до перезапуска.
     */
    private class Done(val page: String, val mark: List<Long>, val body: Set<Long>, val area: Box?, val text: String, val uses: Map<String, Double>?)
    /** По чему видно, что штрихи те же. Время переживает перенос примера, а число точек меняется, когда от штриха отрезали ластиком. */
    private fun look(ink: List<InkStroke>): Set<Long> = ink.mapTo(HashSet()) { it.place.born * 4_096 + it.count % 4_096 }
    private val done = HashMap<UUID, Done>()
    /** Что вышло у примера из таких штрихов: отменили правку — ответ снова этот, считать заново незачем. */
    private val answers = HashMap<Pair<UUID, Set<Long>>, String>()
    private val refused = HashSet<UUID>()
    private val jobs = HashMap<UUID, Job>()
    private val met = HashSet<String>()

    /** Прочитанное планшетом: [text] — пример без «=», [sure] — другого смысла в нём нет, [guesses] — черновик для модели. */
    private class Seen(val text: String?, val sure: Boolean, val guesses: List<String>)
    private val seen = object : LinkedHashMap<Pair<Set<Long>, Map<String, Double>>, Seen>(64, .75f, true) { override fun removeEldestEntry(eldest: Map.Entry<Pair<Set<Long>, Map<String, Double>>, Seen>) = size > SEEN }
    /** О чём уже спросили модель, не дожидаясь «=». */
    private val asked = object : LinkedHashMap<Set<Long>, Deferred<String?>>() { override fun removeEldestEntry(eldest: Map.Entry<Set<Long>, Deferred<String?>>) = (size > ASKED).also { if (it) eldest.value.cancel() } }
    private var ahead: Job? = null

    init { if (settings.counts) scope.launch(MyHand.swift) { MyHand.sums(context) } }

    /** Предложение построить график по формуле, написанной прямо на листе («y = x²»). */
    data class GraphOffer(val page: String, val area: Box, val formula: String, val look: Set<Long>)
    var graphOffer by mutableStateOf<GraphOffer?>(null); private set
    private val dismissedGraphs = HashSet<Set<Long>>()
    fun clearGraphOffer() { graphOffer = null }
    fun dismissGraphOffer(offer: GraphOffer) { dismissedGraphs += offer.look; if (graphOffer?.look == offer.look) graphOffer = null }

    /** Написан штрих. */
    fun wrote(page: DocPage, stroke: InkStroke) {
        if (!settings.counts || page.content == null) return
        val area = stroke.tight; meet(page, area)
        graphOffer?.let { offer ->
            if (offer.page != page.info.id || area.top > offer.area.bottom + offer.area.height * 2.5f || area.bottom < offer.area.top - offer.area.height * 2.5f) {
                graphOffer = null
            }
        }
        val ink = ink(page); val last = ink.takeLast(2); ahead?.cancel()
        if (last.size == 2 && last[1].id == stroke.id && stroke.place.born - last[0].place.born < PAIR_MS && Sums.equals(last[0], last[1])) {
            graphOffer = null; count(page, last, SETTLE_MS); return
        }
        // Пишут дальше сразу за «=» — ответ не нужен; дописали в сам пример — пересчитать.
        for ((key, job) in jobs) if (job.isActive && done[key] == null && follows(ink, key, area)) job.cancel()
        again(page, listOf(area)); prepare(page, ink)
    }

    /** Лист изменился иначе; [gone] — что с него ушло, null — отменили или вернули шаг. */
    fun changed(page: DocPage, gone: List<InkItem>?) {
        if (!settings.counts || page.content == null) return
        val areas = gone?.map { it.bounds }
        if (areas == null) { met -= page.info.id; meet(page, null) } else areas.reduceOrNull(Box::union)?.let { meet(page, it) }
        val ink = ink(page); val shown = page.items.mapNotNullTo(HashSet()) { it.place.group }
        graphOffer?.let { offer ->
            if (offer.page == page.info.id && (areas == null || !offer.look.all { it in look(ink) })) graphOffer = null
        }
        for ((key, one) in done.toMap()) {
            if (one.page != page.info.id) continue
            // Ластик мог оставить от черты огрызок: время у него прежнее, а знака «=» уже нет.
            val whole = pick(ink, one.mark).let { it.size == 2 && Sums.equals(it[0], it[1]) }
            // Ответ убрали, а «=» на месте: человек решил иначе.
            if (key !in shown) { if (whole) refused += key; done -= key } else if (!whole) { done -= key; drop(page, key) }
        }
        again(page, areas)
    }

    /** Штрихи, написанные рукой, по порядку: ответы программы примером не бывают. */
    private fun ink(page: DocPage) = page.items.filterIsInstance<InkStroke>().filter { it.place.by != By.Machine && Handwriting.reads(it) }
    private fun key(mark: List<InkStroke>): UUID = UUID.nameUUIDFromBytes("sum:${mark.last().place.born}".toByteArray())
    private fun pick(ink: List<InkStroke>, times: List<Long>) = ink.filter { it.place.born in times }

    /**
     * Лист видим впервые или шаг отменили: вспомнить, какие ответы на нём стоят. Написанные до перезапуска рядом с правкой [near]
     * проверить заново.
     */
    private fun meet(page: DocPage, near: Box?) {
        if (!met.add(page.info.id)) return
        val ink = ink(page); val shown = page.items.mapNotNullTo(HashSet()) { it.place.group }
        for (n in 1 until ink.size) {
            val mark = listOf(ink[n - 1], ink[n]); val key = key(mark)
            if (key !in shown) continue
            val strokes = Sums.before(mark, ink); val body = look(strokes); val area = strokes.box(); val text = answers[key to body]
            refused -= key; done[key] = Done(page.info.id, mark.map { it.place.born }, if (text == null && near != null && beside(mark, area, near)) emptySet() else body, area, text.orEmpty(), null)
        }
    }

    /** [area] — в той же строке, что «=» [mark], или в границах тела примера (включая высокие вложенные дроби). */
    private fun beside(mark: List<InkStroke>, bodyArea: Box?, area: Box): Boolean {
        val b = mark.box() ?: return false
        val reach = maxOf(b.width, b.height) * 4.5f
        if (area.left < b.right && area.bottom > b.top - reach && area.top < b.bottom + reach) return true
        val body = bodyArea ?: return false
        val pad = maxOf(b.width, b.height) * 2.5f
        return area.left < body.right + pad && area.right > body.left - pad &&
            area.bottom > body.top - pad && area.top < body.bottom + pad
    }

    /** Новый штрих лёг сразу справа от «=», где ответ ещё только считается. */
    private fun follows(ink: List<InkStroke>, key: UUID, area: Box): Boolean {
        val at = (1 until ink.size).lastOrNull { key(listOf(ink[it - 1], ink[it])) == key } ?: return false; val mark = listOf(ink[at - 1], ink[at]).box() ?: return false
        return area.left > mark.cx && area.left < mark.right + mark.width * 6 && area.cy in mark.top - mark.width * 1.5f..mark.bottom + mark.width * 1.5f
    }

    /** Пересчитать примеры, в которых что-то поменялось. [areas] — где правили; null — смотреть все. */
    private fun again(page: DocPage, areas: List<Box>?) {
        val ink = ink(page)
        for (one in done.values.toList()) {
            val mark = pick(ink, one.mark); val sign = mark.takeIf { it.size == 2 }?.box() ?: continue
            val own = (areas == null || areas.any { beside(mark, one.area, it) }) && look(Sums.before(mark, ink)) != one.body
            // Выше поправили то, откуда пример берёт значения букв: «x = 5» стало «x = 6».
            val given = one.uses?.isNotEmpty() != false && (areas == null || areas.any { it.top < sign.top })
            if (own || given) count(page, mark, EDIT_MS)
        }
    }

    /** Пример ещё пишут, а он уже читается: к «=» ответ готов. А если написали формулу графика («y = x²») — предложить построить. */
    private fun prepare(page: DocPage, ink: List<InkStroke>) {
        val last = ink.lastOrNull() ?: return
        ahead = scope.launch {
            delay(AHEAD_MS)
            val body = withContext(MyHand.swift) { Sums.before(listOf(last), ink, ink.takeLast(8).maxOf { it.tight.height }) + last }
            if (body.size !in 3..MOST) return@launch
            val area = body.box() ?: return@launch; val look = look(body)
            if (body.size >= 4 && Sums.equal(body) && look !in dismissedGraphs) {
                val hasGraphNear = page.items.any { it is Graph && abs(it.bounds.top - area.bottom) < area.height * 4f && it.bounds.left < area.right + 500f && it.bounds.right > area.left - 100f }
                if (!hasGraphNear) {
                    val formula = detectGraphFormula(body)
                    if (formula != null) {
                        graphOffer = GraphOffer(page.info.id, area, formula, look)
                        return@launch
                    } else if (graphOffer?.page == page.info.id) {
                        graphOffer = null
                    }
                }
            }
            val one = glance(body, look, givens(page, area))
            if (one.sure || !counted(one) || look in asked) return@launch
            delay(THINK_MS)
            asked[look] = scope.async { exact(body, one) }
        }
    }

    /** Проверить строку с «=» на формулу графика без ложных срабатываний на линейные уравнения («5x + 2 = 0»). */
    private suspend fun detectGraphFormula(body: List<InkStroke>): String? {
        val cached = withContext(Dispatchers.IO) { Reading.known(context, listOf(body)).first().singleOrNull()?.second }
        if (cached != null) return Count.plottable(cached)
        val local = withContext(MyHand.swift) {
            val sums = MyHand.sumsNow(context)
            // Допускаем и уравнения, и обычные примеры, чтобы «5x + 2 = 0» честно победил «5x + y = 0».
            val read = sums.read(body, GRAPH_VARS, whole = true) { candidate ->
                Count.plottable(candidate)
                    ?: Count.facts(candidate).takeIf { it.isNotEmpty() }?.let { "eq" }
                    ?: Count.sense(candidate)?.let { "ok" }
            }
            read?.takeIf { it.cost < GRAPH_COST }?.let { Count.plottable(it.text) }
        }
        if (local != null) return local
        return withContext(Dispatchers.IO) {
            Handwriting.open(waitDownload = false).use { reader ->
                if (!reader.able) null
                else reader.lines(body, most = 2).singleOrNull()?.variants?.firstOrNull()?.let(Count::plottable)
            }
        }
    }

    private fun count(page: DocPage, mark: List<InkStroke>, wait: Long) {
        val key = key(mark); val times = mark.map { it.place.born }
        if (key in refused) return
        jobs.remove(key)?.cancel()
        jobs[key] = scope.launch {
            delay(wait)
            val ink = ink(page); val now = pick(ink, times)
            if (now.size != 2) return@launch
            val body = Sums.before(now, ink); val own = look(body); val area = body.box() ?: return@launch
            var known = givens(page, area); val was = done[key]
            // Пример тот же, и буквы равны тому же — ответ верен.
            if (was != null && was.body == own && was.uses == known) return@launch
            var text = try { read(body, own, known) { view.wondering(key, page, now) } } catch (error: CancellationException) { throw error } catch (error: Exception) { Log.w("QubiteSums", "пример не прочитан", error); null } finally { view.wondering(key, null, now) }
            var answer = text?.let { Count.answer(it, known) }; var waits = 0
            // Буква пока ничему не равна (или уравнение выше ещё дочитывается) — подождать чуть-чуть.
            while (answer == null && (text?.any(Char::isLetter) == true || text == null && hasEquationAbove(ink, area)) && waits++ < WAITS) {
                delay(WAIT_MS)
                val nextKnown = givens(page, area)
                if (nextKnown != known) {
                    known = nextKnown
                    if (text == null) text = try { read(body, own, known) {} } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                }
                answer = text?.let { Count.answer(it, known) }
            }
            // Пока читали, «=» могли стереть, а пример поправить: прежний ответ уже не про него.
            val fresh = ink(page); val still = pick(fresh, times)
            if (still.size != 2) return@launch
            if (look(Sums.before(still, fresh)) != own) { count(page, still, EDIT_MS); return@launch }
            val uses = if (answer != null && Count.answer(text.orEmpty()) == answer) emptyMap() else known
            if (answer == null) { if (done.remove(key) != null) drop(page, key) } else put(page, now, body, answer, key, uses)
        }
    }

    private fun hasEquationAbove(ink: List<InkStroke>, area: Box): Boolean =
        Handwriting.lines(ink).flatMap(Sums::phrases).any { row ->
            row.size in 3..GIVEN && Sums.equal(row) && row.box()?.let { it.cy < area.cy - area.height * .4f && it.bottom < area.bottom } == true
        }

    /** Прочитать пример [line]: свои буквы — сразу, а когда они не уверены, спросить модель; [waits] — ответа придётся подождать. */
    private suspend fun read(line: List<InkStroke>, look: Set<Long>, known: Map<String, Double>, waits: () -> Unit): String? {
        val one = glance(line, look, known)
        if (one.sure || !counted(one)) return one.text
        waits()
        val pre = asked[look]
        val exact = withTimeoutOrNull(MODEL_MS) {
            val got = if (pre != null) try { pre.await() } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } else null
            if (got != null) got else {
                if (pre != null && asked[look] === pre) asked.remove(look)
                exact(line, one)
            }
        }
        return exact?.takeIf { Count.answer(it, known) != null || it.any(Char::isLetter) && it.any(Char::isDigit) } ?: one.text
    }

    private suspend fun glance(line: List<InkStroke>, look: Set<Long>, known: Map<String, Double>): Seen {
        val key = look to known.toMap()
        seen[key]?.let { return it }
        return withContext(MyHand.swift) {
            val sums = MyHand.sumsNow(context); val names = known.keys.filter { it.length == 1 }.mapTo(HashSet(if (Sums.equal(line)) LETTERS else emptySet())) { it[0] }
            val out = sums.inspect(line, names, whole = true) { Count.answer("$it=", known) }
            Seen(out.read?.text, out.read != null && out.read.sure > SURE, out.guesses)
        }.also { seen[key] = it }
    }
    /** Есть ли тут что считать. Ни цифр, ни знаков — это не пример, а начало формулы: «F =». */
    private fun counted(one: Seen) = one.text != null || one.guesses.any { g -> g.any(Char::isDigit) && g.any { it in "+−·:/^√" } }

    private suspend fun exact(line: List<InkStroke>, one: Seen): String? {
        val told = "Это пример для счёта. Планшет прочитал: ${(listOfNotNull(one.text) + one.guesses).distinct().joinToString("  или  ")}. Верни только сам пример, как написан; вертикальные дроби пиши со скобками через «/», например (4+1)/2; несколько записей в строке раздели знаком «;»."
        return try { MyHand.picture(line)?.let { Think.ask(context, "read", listOf(it), told).text.trim() } } catch (error: IOException) { null }
    }

    /**
     * Чему равны буквы: «x = 5» или линейное уравнение «5x + 2 = 0» выше на этом листе или левее в той же строке. Написанное
     * читает сам планшет, тут же; чего он не разобрал, берём из прочитанного моделью, остальное — из напечатанного.
     */
    private suspend fun givens(page: DocPage, area: Box): Map<String, Double> {
        fun before(box: Box) = box.cy < area.cy - area.height * .4f && box.bottom < area.bottom || box.right < area.left && box.cy in area.top..area.bottom
        val ink = ink(page)
        val typed = page.items.filterIsInstance<TextBox>().flatMap { item ->
            item.text.lines().filter { it.isNotBlank() }.map { item.bounds to it }
        }
        return withContext(MyHand.swift) {
            val told = Reading.known(context, listOf(ink)).first().mapNotNull { (box, text) -> text?.let { box to it } }
            val own = Handwriting.lines(ink).flatMap(Sums::phrases).filter { it.size in 3..GIVEN }.mapNotNull { row ->
                row.box()?.takeIf { before(it) && Sums.equal(row) }?.let { box -> givenText(row)?.let { box to it } }
            }
            val statements = (own + typed + told).filter { (box, _) -> before(box) }.sortedBy { (box, _) -> box.cy }
            val acc = LinkedHashMap<String, Double>()
            for ((_, text) in statements) {
                val found = Count.facts(text, acc)
                if (found.isNotEmpty()) acc.putAll(Count.twins(found))
            }
            Count.twins(acc)
        }
    }
    /** Что сказано в строке с «=»: пусто — не определение и не уравнение. Сохраняем и зависимые уравнения («5x + a = 0»). */
    private val saidText = object : LinkedHashMap<Set<Long>, String>(64, .75f, true) { override fun removeEldestEntry(eldest: Map.Entry<Set<Long>, String>) = size > SEEN }
    private fun givenText(row: List<InkStroke>): String? = saidText.getOrPut(look(row)) {
        // Принимаем и обычные числовые равенства («2 + 2 = 4»), чтобы они честно побеждали ложные «2 + z = 4».
        val read = MyHand.sumsNow(context).read(row, LETTERS, whole = true) { candidate ->
            Count.facts(candidate).takeIf { it.isNotEmpty() }?.entries?.joinToString()
                ?: Count.hasEquationVars(candidate).takeIf { it }?.let { "var:$candidate" }
                ?: Count.sense(candidate)?.let { "ok" }
        }
        read?.takeIf { it.sure > SURE && (Count.facts(it.text).isNotEmpty() || Count.hasEquationVars(it.text)) }?.text.orEmpty()
    }.ifEmpty { null }

    private suspend fun put(page: DocPage, mark: List<InkStroke>, body: List<InkStroke>, answer: String, key: UUID, uses: Map<String, Double>) {
        val was = done[key]; val now = Done(page.info.id, mark.map { it.place.born }, look(body), body.box(), answer, uses)
        if (was?.text == answer) { done[key] = now; return }
        val sign = mark.box() ?: return; val line = body.map { it.tight }; val tallest = line.maxOf { it.height }
        val tall = line.filter { it.height > tallest * .4f }.sortedBy { it.left }; val high = tall.map { it.height }.sorted()[tall.size / 2]
        // Строка бывает наклонной: ответ встаёт на продолжение последних двух знаков; у вертикальной дроби — ровно напротив «=».
        val rawLow = tall.takeLast(2).map { it.bottom }.average().toFloat()
        val signLow = sign.cy + high * .42f
        val low = if (kotlin.math.abs(rawLow - signLow) > high * .55f) signLow else rawLow
        val x = sign.right + high * .35f; val pen = mark.last()
        val hand = withContext(MyHand.shade) { MyHand.hand(context) }
        val place = Place(pen.place.layer, key, born = System.currentTimeMillis(), by = By.Machine)
        val scribe = Scribe(hand, Scribe.Look(high / RISE, settings.scribeManner, COLOR, pen.pen, pen.size, settings.scribePress, settings.scribeSmooth), key.hashCode())
        // Не хватает хотя бы одной цифры или буквы единицы — весь ответ печатными: «19,6» вместо «19,6 Н» — другой ответ.
        val items = if (scribe.missing(answer).isNotEmpty()) print(answer, x, low, high, place) else scribe.write(answer).strokes.map { it.turned(Turn.move(x, low)).at(place) }
        val room = items.map { it.bounds }.reduce(Box::union); val own = (body + mark).mapTo(HashSet()) { it.place.born }
        // За край листа не пишем и на написанное не ложимся: там уже ответил сам человек — рукой или печатными буквами.
        if (!view.fits(page, room) || page.items.any { it.place.group != key && it.place.born !in own && written(it).any(room::touches) }) { done -= key; drop(page, key); return }
        done[key] = now; answers[key to now.body] = answer
        view.answer(page, key, items, fresh = was == null)
    }

    /** Где у предмета что-то написано. На фото и под маркером место свободно: поверх них и пишут. */
    private fun written(item: InkItem): List<Box> = when (item) {
        is InkStroke -> if (Handwriting.reads(item)) listOf(item.tight) else emptyList()
        is TextBox -> RichText.lines(item)
        is Table, is Card, is Graph, is Scheme -> listOf(item.bounds)
        else -> emptyList()
    }

    /** Пока почерк неизвестен — печатными знаками. */
    private fun print(answer: String, x: Float, low: Float, high: Float, place: Place): List<InkItem> {
        val size = high * 1.35f; val width = RichText.width(answer, size, size * answer.length); val height = RichText.height(answer, size, width)
        return listOf(TextBox(answer, size, COLOR, Frame(x + width / 2, low - high / 2, width, height), place = place))
    }

    private fun drop(page: DocPage, key: UUID) { if (page.items.any { it.place.group == key }) view.answer(page, key, emptyList(), fresh = false) }

    private companion object {
        /** Ответ — другим цветом: видно, что написала программа. */
        val COLOR = InkSettings.PALETTE[1]
        /** Цифра во столько раз выше строчной буквы. */
        const val RISE = 1.5f
        const val PAIR_MS = 3_000L
        /** Вдруг после «=» сразу пишут дальше: тогда ответ не нужен. */
        const val SETTLE_MS = 260L
        /** Перо подняли на столько — прочитать, что уже есть; ещё через столько — спросить модель. */
        const val AHEAD_MS = 180L
        const val THINK_MS = 500L
        const val SEEN = 300
        const val ASKED = 3
        /** Столько штрихов бывает в примере и в уравнении («5x + 2 = 0», «12x − 5 = 19»). */
        const val MOST = 40
        const val GIVEN = 24
        val GRAPH_VARS = setOf('x', 'y', 'a', 'b', 'k', 'r', 't', 'f')
        const val GRAPH_COST = .55f
        /** Имена величин. Прописные, похожие на строчные, — те же ([Count.twins]). */
        val LETTERS = ("abcdefghijklmnpqrstuvwxyz" + "ABDEFGHILNQRT").toSet()
        const val EDIT_MS = 700L
        const val MODEL_MS = 6_000L
        /** Сколько раз и как часто проверять, не прочиталось ли значение буквы. */
        const val WAITS = 6
        const val WAIT_MS = 1_500L
        const val SURE = .22f
    }
}
