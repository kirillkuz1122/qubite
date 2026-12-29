package online.qubiteapp.app.ink.view

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    private class Done(val page: String, val mark: List<Long>, val body: Set<Long>, val text: String, val uses: Map<String, Double>?)
    /** По чему видно, что штрихи те же. Время переживает перенос примера, а число точек меняется, когда от штриха отрезали ластиком. */
    private fun look(ink: List<InkStroke>): Set<Long> = ink.mapTo(HashSet()) { it.place.born * 4_096 + it.count % 4_096 }
    private val done = HashMap<UUID, Done>()
    /** Что вышло у примера из таких штрихов: отменили правку — ответ снова этот, считать заново незачем. */
    private val answers = HashMap<Pair<UUID, Set<Long>>, String>()
    private val refused = HashSet<UUID>()
    private val jobs = HashMap<UUID, Job>()
    private val met = HashSet<String>()

    /** Написан штрих. */
    fun wrote(page: DocPage, stroke: InkStroke) {
        if (!settings.counts || page.content == null) return
        val area = stroke.tight; meet(page, area)
        val ink = ink(page); val last = ink.takeLast(2)
        if (last.size == 2 && last[1].id == stroke.id && stroke.place.born - last[0].place.born < PAIR_MS && Sums.equals(last[0], last[1])) { count(page, last, SETTLE_MS); return }
        // Пишут дальше сразу за «=» — ответ не нужен; дописали в сам пример — пересчитать.
        for ((key, job) in jobs) if (job.isActive && done[key] == null && follows(ink, key, area)) job.cancel()
        again(page, listOf(area))
    }

    /** Лист изменился иначе; [gone] — что с него ушло, null — отменили или вернули шаг. */
    fun changed(page: DocPage, gone: List<InkItem>?) {
        if (!settings.counts || page.content == null) return
        val areas = gone?.map { it.bounds }
        if (areas == null) { met -= page.info.id; meet(page, null) } else areas.reduceOrNull(Box::union)?.let { meet(page, it) }
        val ink = ink(page); val shown = page.items.mapNotNullTo(HashSet()) { it.place.group }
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
            val body = look(Sums.before(mark, ink)); val text = answers[key to body]
            refused -= key; done[key] = Done(page.info.id, mark.map { it.place.born }, if (text == null && near != null && beside(mark, near)) emptySet() else body, text.orEmpty(), null)
        }
    }

    /** [area] — в той же строке, что «=» [mark], и не правее него. */
    private fun beside(mark: List<InkStroke>, area: Box): Boolean { val b = mark.box() ?: return false; return area.left < b.right && area.bottom > b.top - b.width * 3 && area.top < b.bottom + b.width * 3 }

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
            val own = (areas == null || areas.any { beside(mark, it) }) && look(Sums.before(mark, ink)) != one.body
            // Выше поправили то, откуда пример берёт значения букв: «x = 5» стало «x = 6».
            val given = one.uses?.isNotEmpty() != false && (areas == null || areas.any { it.top < sign.top })
            if (own || given) count(page, mark, EDIT_MS)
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
            val text = try { read(body + now, known) } catch (error: CancellationException) { throw error } catch (error: Exception) { Log.w("QubiteSums", "пример не прочитан", error); null }
            var answer = text?.let { Count.answer(it, known) }; var waits = 0
            // Буква пока ничему не равна — может быть, строку с её значением ещё читают.
            while (answer == null && text?.any(Char::isLetter) == true && waits++ < WAITS) { delay(WAIT_MS); known = givens(page, area); answer = Count.answer(text, known) }
            // Пока читали, «=» могли стереть, а пример поправить: прежний ответ уже не про него.
            val fresh = ink(page); val still = pick(fresh, times)
            if (still.size != 2) return@launch
            if (look(Sums.before(still, fresh)) != own) { count(page, still, EDIT_MS); return@launch }
            val uses = if (answer != null && Count.answer(text.orEmpty()) == answer) emptyMap() else known
            if (answer == null) { if (done.remove(key) != null) drop(page, key) } else put(page, now, body, answer, key, uses)
        }
    }

    /** Прочитать пример: свои буквы — сразу, а когда они не уверены, спросить модель, показав ей черновик. */
    private suspend fun read(line: List<InkStroke>, known: Map<String, Double>): String? {
        val (mine, guesses) = withContext(MyHand.shade) { MyHand.sums(context).let { sums -> sums.read(line, known.keys.filter { it.length == 1 }.mapTo(HashSet()) { it[0] }) { Count.answer(it, known) } to sums.guesses } }
        if (mine != null && mine.sure > SURE) return mine.text
        // Ни цифр, ни знаков — это не пример, а начало формулы: «F =».
        if (mine == null && guesses.none { g -> g.any(Char::isDigit) && g.dropLast(1).any { it in "+−·:/^√" } }) return null
        val told = "Это пример для счёта. Планшет прочитал: ${(listOfNotNull(mine?.text) + guesses).distinct().joinToString("  или  ")}. Верни только сам пример, как написан."
        val exact = withTimeoutOrNull(MODEL_MS) {
            try { MyHand.picture(line)?.let { Think.ask(context, "read", listOf(it), told).text.trim() } } catch (error: IOException) { null }
        }
        return exact?.takeIf { Count.answer(it, known) != null || it.any(Char::isLetter) && it.any(Char::isDigit) } ?: mine?.text
    }

    /** Чему равны буквы: «x = 5» выше на этом листе. Берём из уже прочитанного и напечатанного. */
    private suspend fun givens(page: DocPage, area: Box): Map<String, Double> = withContext(MyHand.shade) {
        val read = Reading.known(context, listOf(ink(page))).first().mapNotNull { (box, text) -> text?.let { box to it } }
        val typed = page.items.filterIsInstance<TextBox>().flatMap { t -> t.text.lines().map { t.bounds to it } }
        (read + typed).filter { (box, _) -> box.cy < area.cy }.sortedBy { (box, _) -> box.cy }.mapNotNull { (_, text) -> Count.given(text) }.toMap()
    }

    private suspend fun put(page: DocPage, mark: List<InkStroke>, body: List<InkStroke>, answer: String, key: UUID, uses: Map<String, Double>) {
        val was = done[key]; val now = Done(page.info.id, mark.map { it.place.born }, look(body), answer, uses)
        if (was?.text == answer) { done[key] = now; return }
        val sign = mark.box() ?: return; val line = body.map { it.tight }; val tallest = line.maxOf { it.height }
        val tall = line.filter { it.height > tallest * .4f }.sortedBy { it.left }; val high = tall.map { it.height }.sorted()[tall.size / 2]
        // Строка бывает наклонной: ответ встаёт на продолжение последних двух знаков.
        val low = tall.takeLast(2).map { it.bottom }.average().toFloat(); val x = sign.right + high * .35f; val pen = mark.last()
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
        const val SETTLE_MS = 420L
        const val EDIT_MS = 700L
        const val MODEL_MS = 6_000L
        /** Сколько раз и как часто проверять, не прочиталось ли значение буквы. */
        const val WAITS = 6
        const val WAIT_MS = 2_500L
        const val SURE = .22f
    }
}
