package online.qubiteapp.app.ink

import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.OutsideChange
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Sheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun stroke(): InkItem = InkStroke(PenKind.Pen, 0, 2f, floatArrayOf(0f, 0f, .5f, 0f, 9f, 9f, .5f, 4f))
private fun Content.ids() = items.map { it.id }
private fun Sheet.draw(vararg items: InkItem) = shown.let { edit(it, it.with(it.items + items), items.mapTo(HashSet()) { i -> i.id }, emptySet()) }
private fun Sheet.erase(vararg items: InkItem) { val gone = items.mapTo(HashSet()) { it.id }; shown.let { edit(it, it.with(it.items.filter { i -> i.id !in gone }), emptySet(), gone) } }

/** Лист, который правят с двух планшетов сразу ([Sheet], [InkStore]). */
class SheetTest {
    // На обычном диске каждая запись ждёт его, а их здесь сотни тысяч.
    private val base = File(File("/dev/shm").takeIf { it.canWrite() } ?: File(System.getProperty("java.io.tmpdir")!!), "qubite-sheet-${UUID.randomUUID()}")
    private val jobs = Job()
    @After fun clean() { jobs.cancel(); base.deleteRecursively() }

    @Test fun neighbourIsSeenButNotWritten() {
        val common = stroke(); val theirs = stroke(); val mine = stroke()
        val sheet = Sheet(Content(listOf(common)))
        sheet.live(listOf(theirs), setOf(common.id), 0)
        assertEquals("рядом нарисовали и стёрли — на экране сразу", listOf(theirs.id), sheet.shown.ids())
        assertFalse("чужое на диск не пишем", sheet.dirty)
        sheet.draw(mine)
        assertEquals(listOf(theirs.id, mine.id), sheet.shown.ids())
        assertEquals(setOf(common.id, mine.id), sheet.begin().content.ids().toSet())
        // Сервер так и не подтвердил: сосед передумал, а сообщение потерялось.
        assertFalse(sheet.fade(Sheet.TRUST_MS)); assertTrue(sheet.fade(Sheet.TRUST_MS + 1))
        assertEquals(setOf(common.id, mine.id), sheet.shown.ids().toSet())
    }

    @Test fun strokeDrawnWhileSavingSurvivesTheNews() {
        val a = stroke(); val b = stroke(); val c = stroke(); val theirs = stroke()
        val sheet = Sheet(Content(listOf(a)))
        sheet.draw(b)
        val save = sheet.begin()
        sheet.draw(c)
        assertTrue(sheet.writing)
        // На диск сначала попал лист с сервера, потом наша запись.
        sheet.done(save, 1)
        sheet.receive(Content(listOf(a, theirs)), 1, setOf(a.id))
        assertEquals(setOf(a, b, c, theirs).map { it.id }.toSet(), sheet.shown.ids().toSet())
        assertTrue("этого вместе на диске ещё нет", sheet.dirty)
        // Та же новость второй раз ничего не меняет.
        val shown = sheet.shown; sheet.receive(Content(), 1, emptySet()); assertTrue(sheet.shown === shown)
    }

    @Test fun erasedStaysErasedUntilSomeoneBringsItBack() {
        val old = stroke(); val theirs = stroke()
        val sheet = Sheet(Content(listOf(old)))
        sheet.live(listOf(theirs), emptySet(), 0)
        sheet.erase(old, theirs); sheet.done(sheet.begin(), 0)
        // Сосед о стирании ещё не знал и прислал своё на сервер.
        sheet.receive(Content(listOf(theirs)), 1, setOf(old.id))
        assertEquals(emptyList<UUID>(), sheet.shown.ids()); assertTrue(sheet.begin().own)
        // Сервер принял лист без них; потом его вернули из истории на сайте — спорить не надо.
        sheet.receive(Content(listOf(old, theirs)), 2, emptySet())
        assertEquals(listOf(old.id, theirs.id), sheet.shown.ids())
    }

    @Test fun paperChangedNearbyDoesNotComeBack() {
        val a = stroke(); val mine = stroke(); val lined = PageStyle(step = 30f); val named = listOf(Layer(Layer.FIRST, "Чертёж"))
        val sheet = Sheet(Content(listOf(a)))
        sheet.draw(mine)
        sheet.receive(Content(listOf(a), named, lined), 1, setOf(a.id))
        assertEquals("рисовал здесь, а бумагу поменяли рядом", lined, sheet.shown.style); assertEquals(named, sheet.shown.layers)
        assertEquals(listOf(a.id, mine.id), sheet.shown.ids())
        // Поменял порядок, пока рядом рисуют: порядок запомнится и у себя на диске.
        sheet.live(listOf(stroke()), emptySet(), 0)
        sheet.shown.let { sheet.edit(it, it.with(it.items.reversed()), emptySet(), emptySet()) }
        assertEquals(listOf(mine.id, a.id), sheet.begin().content.ids())
    }

    /** Сервер: принимает лист, только если его правили от последней версии. */
    private class Server(var content: Content) {
        var revision = 1L
        fun put(base: Long, new: Content): Long? = if (base != revision) null else { content = new; ++revision }
    }

    private inner class Tablet(val name: String, private val server: Server, start: Content) {
        lateinit var peer: Tablet
        private val store = InkStore(File(base, UUID.randomUUID().toString()))
        private val news = ArrayDeque<OutsideChange>()
        private val job = CoroutineScope(jobs + Dispatchers.Unconfined).launch { store.outsideChanges.collect { news += it } }
        lateinit var sheet: Sheet
        private val undo = ArrayList<InkItem>()
        private var step: Sheet.Save? = null
        private var disk: Long? = null
        private val inbox = ArrayDeque<Pair<List<InkItem>, Set<UUID>>>()
        private var exchange: Iterator<Unit>? = null
        private var reading: Iterator<Unit>? = null
        private var time = 0L

        init {
            store.adopt(Notebook(BOOK, "Лист", false, 0, emptyList(), created = true))
            store.receive(BOOK, info(server.revision), start)
            news.clear(); open()
        }

        private fun info(revision: Long) = PageInfo(PAGE, 1.0, 1000f, 1414f, Paper.Grid, null, revision)
        private val page get() = checkNotNull(store[BOOK]).pages.single()
        val onDisk get() = checkNotNull(store.content(BOOK, PAGE))
        private fun open() { val (content, number) = store.open(BOOK, PAGE); sheet = Sheet(checkNotNull(content), number); undo.clear() }
        fun stop() = job.cancel()

        private fun send(items: List<InkItem>, gone: Set<UUID>) { peer.inbox += items to gone }
        private fun take() = store.receive(BOOK, info(server.revision), server.content)
        private fun exchanging() = iterator {
            if (page.waiting) for (turn in 0..2) {
                val ready = checkNotNull(store.ready(BOOK, PAGE)); yield(Unit)
                val revision = server.put(ready.info.revision, checkNotNull(ready.content)); yield(Unit)
                if (revision != null) { store.sent(BOOK, ready, revision); break }
                take(); yield(Unit)
            }
            if (page.revision < server.revision) take()
        }
        /** Почерк прочитан: лист уходит ещё раз, вместе с текстом. */
        private fun reading() = iterator {
            val ready = checkNotNull(store.ready(BOOK, PAGE))
            if (ready.info.waiting) return@iterator
            repeat(3) { yield(Unit) }
            val revision = server.put(ready.info.revision, checkNotNull(ready.content)); yield(Unit)
            if (revision != null) store.sent(BOOK, ready, revision)
        }

        /** Одно случайное действие; [busy] — человек ещё рисует. */
        fun act(random: Random, busy: Boolean, want: Wanted) {
            // Полсекунды на действие: за минуту без подтверждения чужое уходит с экрана.
            time += 500; sheet.fade(time)
            val can = ArrayList<String>()
            if (busy) { can += listOf("add", "erase", "undo"); if (!sheet.dirty && news.isEmpty() && step == null) can += "open" }
            if (sheet.dirty && step == null) repeat(3) { can += "begin" }
            if (step != null) repeat(3) { can += if (disk == null) "write" else "done" }
            if (news.isNotEmpty() && !sheet.writing) repeat(3) { can += "news" }
            if (inbox.isNotEmpty()) repeat(3) { can += "live" }
            repeat(4) { can += "exchange" }
            if (busy || reading != null) can += "read"
            when (can.random(random)) {
                "add" -> stroke().let { want.alive += it.id; sheet.draw(it); send(listOf(it), emptySet()) }
                "erase" -> sheet.shown.items.randomOrNull(random)?.let { want.gone += name to it.id; undo += it; sheet.erase(it); send(emptyList(), setOf(it.id)) }
                "undo" -> undo.removeLastOrNull()?.takeIf { one -> sheet.shown.items.none { it.id == one.id } }?.let { want.gone -= name to it.id; want.back += it.id; sheet.draw(it); send(listOf(it), emptySet()) }
                "open" -> open()
                "begin" -> step = sheet.begin()
                "write" -> disk = store.save(BOOK, PAGE, checkNotNull(step))
                "done" -> { sheet.done(checkNotNull(step), checkNotNull(disk)); step = null; disk = null }
                "news" -> news.removeFirst().let { sheet.receive(it.content, it.news, it.known) }
                "live" -> if (random.nextInt(10) == 0) { for (one in listOf(this, peer)) { one.inbox.clear(); one.sheet.parted() } } else inbox.removeFirst().let { (items, gone) -> sheet.live(items, gone, time) }
                "exchange" -> exchange = (exchange ?: exchanging()).let { if (it.hasNext()) { it.next(); it } else null }
                "read" -> reading = (reading ?: reading()).let { if (it.hasNext()) { it.next(); it } else null }
            }
        }
    }

    private class Wanted(val alive: MutableSet<UUID>, val gone: MutableSet<Pair<String, UUID>> = HashSet(), val back: MutableSet<UUID> = HashSet())

    @Test fun twoTabletsAlwaysMeet() {
        for (seed in 0 until SEEDS) {
            val random = Random(seed); val start = Content(listOf(stroke(), stroke()))
            val server = Server(start); val want = Wanted(start.ids().toMutableSet())
            val a = Tablet("Кирилл", server, start); val b = Tablet("Аня", server, start)
            a.peer = b; b.peer = a
            fun play(steps: Int, busy: Boolean) = repeat(steps) { (if (random.nextBoolean()) a else b).act(random, busy, want) }
            fun everywhere() = listOf(server.content, a.sheet.shown, b.sheet.shown, a.onDisk, b.onDisk).map { it.ids().sorted() }
            play(30, true); play(900, false)
            val left = want.alive - want.gone.mapTo(HashSet()) { it.second }
            assertEquals("зерно $seed: у всех одно и то же", 1, everywhere().distinct().size)
            assertEquals("зерно $seed: ничего не пропало", emptySet<UUID>(), left - server.content.ids().toSet())
            assertEquals("зерно $seed: ничего не удвоилось", server.content.items.size, server.content.ids().toSet().size)
            // Стёрли оба, а отменил один — предмет возвращается. Остальное стёртое не вернулось.
            assertEquals("зерно $seed: стёртое стёрто", emptySet<UUID>(), server.content.ids().toSet() - left - want.back)

            // На сайте вернули лист, каким он был вначале: у всех становится так. Штрих, который один стёр, другой вернул, а первый
            // стёр опять, — не в счёт: тут не отличить возврат из истории от опоздавшей отмены соседа, и стирание важнее.
            val old = Content(start.items.filter { it.id !in want.back })
            server.put(server.revision, old); play(600, false)
            assertEquals("зерно $seed: лист вернули из истории", listOf(old.ids().sorted()), everywhere().distinct())
            a.stop(); b.stop(); base.deleteRecursively()
        }
    }

    private companion object {
        const val BOOK = "0190a000-0000-7000-8000-00000000b00c"
        const val PAGE = "0190a000-0000-7000-8000-0000000000a1"
        const val SEEDS = 400
    }
}
