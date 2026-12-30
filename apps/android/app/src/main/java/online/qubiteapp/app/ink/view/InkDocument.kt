package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Framed
import online.qubiteapp.app.ink.model.Gone
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.OutsideChange
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Sheet
import online.qubiteapp.app.ink.model.box

/** Лист на экране: содержимое и место на общем полотне. */
class DocPage(var info: PageInfo) {
    /** null — ещё читается с диска (или не читается вовсе — тогда [broken]). */
    var sheet: Sheet? = null
    /** Что на экране. */
    var content: Content?
        get() = sheet?.shown
        set(value) { sheet?.shown = checkNotNull(value) }
    var broken = false
    /** Новость, которая пришла, пока лист читался или писался. */
    var late: OutsideChange? = null
    var left = 0f
    var top = 0f
    /** Страница PDF картинкой. */
    var picture: Bitmap? = null
    var preparing = false
    val items get() = content?.items.orEmpty()
    /** Слой, на котором пишут. */
    var layer = Layer.FIRST
        get() { val chosen = field; val all = content?.layers ?: return chosen; return if (all.any { it.id == chosen }) chosen else all.last().id }
    val box get() = Box(left, top, left + info.width, top + info.height)
}

/**
 * Открытая тетрадь. Живёт на главном потоке; на диск пишет в [scope] приложения, чтобы закрытие экрана
 * не прервало сохранение.
 */
class InkDocument(private val store: InkStore, val id: String, private val scope: CoroutineScope, private val onSaved: () -> Unit) {
    /** Правка одного листа. Один шаг отмены — одна или несколько: предмет перенесли с листа на лист. */
    private class Edit(val page: String, val before: Content, val after: Content)
    /** [key] — ползунок: пока его тянут, это один шаг, а не двадцать. [made] — листы, которые завела программа ради этого шага. */
    private class Step(val edits: List<Edit>, val key: String? = null, val time: Long = System.currentTimeMillis(), val made: List<DocPage> = emptyList())

    private val book = checkNotNull(store[id]) { "нет тетради $id" }
    val canvas = book.canvas
    /** Тетрадь чужая: написанное здесь — не рука её хозяина. */
    val guest = !book.mine
    /** Файл тетради: картинка, шаблон, звук. */
    fun file(name: String) = store.file(id, name)
    /** Куда класть новые файлы; потом — [attached]. */
    val files get() = store.files(id)
    /** Файл появился: он уйдёт на сервер вместе с листами. */
    fun attached(name: String) { store.update(id) { it.copy(newFiles = it.newFiles - name + name) }; onSaved() }
    /** Предметы пришли из другой тетради: их картинки нужны и здесь. */
    fun borrow(items: List<InkItem>, from: String) {
        if (from == id || from.isEmpty()) return
        for (name in items.filterIsInstance<Framed>().flatMap { it.files }) if (store.lend(from, id, name)) attached(name)
    }
    var pages: List<DocPage> = book.pages.map(::DocPage)
        private set
    private val undone = ArrayDeque<Step>()
    private val done = ArrayDeque<Step>()
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set
    /** Растёт при каждом изменении числа листов. */
    var pagesVersion by mutableIntStateOf(0); private set
    /** Растёт при каждой правке содержимого: панель слоёв перечитывает его. */
    var version by mutableIntStateOf(0); private set
    var saving by mutableStateOf(false); private set
    /** Кому сказать, что лист поменялся: какие места перерисовать (в единицах листа); null — весь. */
    private val watchers = ArrayList<(DocPage?, List<Box>?) -> Unit>()
    /** Своя правка: новые предметы и стёртые. Уходит тем, кто рисует рядом ([online.qubiteapp.app.ink.sync.Live]). */
    var onEdit: ((page: String, added: List<InkItem>, gone: Set<UUID>) -> Unit)? = null
    fun watch(who: (DocPage?, List<Box>?) -> Unit) { watchers += who }
    fun unwatch(who: (DocPage?, List<Box>?) -> Unit) { watchers -= who }
    private fun onChange(page: DocPage?, places: List<Box>?) = watchers.toList().forEach { it(page, places) }
    /** Ластик ещё на листе: на экране уже новое, а правка не записана. Чужое пока ждёт. */
    var hold = false
        set(value) { field = value; while (!field) (later.removeFirstOrNull() ?: break)() }
    private val later = ArrayDeque<() -> Unit>()
    private val writing = Mutex()
    private var saveJob: Job? = null
    /** Сколько занимает запись: большой черновик незачем писать на диск после каждой буквы. */
    private var saveCost = 0L

    init { layout() }

    private fun layout() {
        var y = 0f
        for (page in pages) {
            if (canvas) { page.left = 0f; page.top = 0f; continue }
            page.left = -page.info.width / 2; page.top = y
            y += page.info.height + GAP
        }
    }
    /** Низ последнего листа. */
    val bottom get() = pages.lastOrNull()?.let { it.top + it.info.height } ?: 0f
    val widest get() = pages.maxOfOrNull { it.info.width } ?: PageInfo.WIDTH

    fun page(id: String) = pages.firstOrNull { it.info.id == id }

    /** Прочитать листы: сначала [first], потом остальные. */
    suspend fun load(first: Int) {
        val order = pages.indices.sortedBy { kotlin.math.abs(it - first) }.map { pages[it] }
        for (page in order) read(page)
    }

    private suspend fun read(page: DocPage) {
        if (page.sheet != null) return
        val (content, news) = withContext(Dispatchers.IO) { store.open(id, page.info.id) }
        if (page.sheet == null) { page.sheet = content?.let { Sheet(it, news) }; page.broken = content == null }
        version++; onChange(page, null)
        catchUp(page)
    }

    /** Чужая тетрадь, где можно только смотреть: лист не меняется, что ни нажми. */
    var closed by mutableStateOf(!book.mine && book.access < Access.Edit)

    /** Новое содержимое листов одним шагом отмены. [before] — если лист уже показан в новом виде (ластик). */
    fun edit(changes: List<Pair<DocPage, Content>>, key: String? = null, before: (DocPage) -> Content? = { it.content }) {
        val edits = changes.mapNotNull { (page, after) -> before(page)?.let { Edit(page.info.id, it, after) } }
        if (edits.isEmpty() || closed) return
        val last = done.lastOrNull()
        if (key != null && last?.key == key && System.currentTimeMillis() - last.time < SAME_MS && last.edits.map { it.page } == edits.map { it.page })
            done[done.lastIndex] = Step(edits.mapIndexed { i, edit -> Edit(edit.page, last.edits[i].before, edit.after) }, key)
        else done.addLast(Step(edits, key))
        if (done.size > UNDO) done.removeFirst()
        undone.clear()
        for (edit in edits) page(edit.page)?.let { put(it, edit.before, edit.after) }
    }
    fun edit(page: DocPage, after: List<InkItem>) { page.content?.let { edit(listOf(page to it.with(after))) } }
    fun edit(page: DocPage, after: Content, key: String? = null) = edit(listOf(page to after), key)

    /**
     * Дело программы, которое растёт по частям: рисунок Нейта, конспект почерком. Для человека это один шаг отмены, даже если он тем
     * временем писал сам, а листы, заведённые ради этого дела, чистыми после него не остаются.
     */
    inner class Act internal constructor() {
        private var step: Step? = null
        private val made = ArrayList<DocPage>()
        /** Шаг отменили, пока он рос: остальное не нужно. */
        val dead get() = step.let { mine -> mine != null && done.none { it === mine } }

        /** Добавить на лист и убрать с него [gone]; false — уже незачем или некуда. */
        fun put(page: DocPage, items: List<InkItem>, gone: Set<UUID> = emptySet()): Boolean {
            val now = page.content; val old = step; val at = if (old == null) -1 else done.indexOfLast { it === old }
            if (dead || now == null || closed || page !in pages || items.isEmpty() && gone.isEmpty()) return false
            fun Content.changed() = with((if (gone.isEmpty()) this.items else this.items.filterNot { it.id in gone }) + items)
            val was = old?.edits?.firstOrNull { it.page == page.info.id }; val before = was?.before ?: now; val whole = (was?.after ?: now).changed()
            val next = Step(old?.edits.orEmpty().filter { it.page != page.info.id } + Edit(page.info.id, before, whole), made = made.toList())
            if (old == null) { done.addLast(next); if (done.size > UNDO) done.removeFirst(); undone.clear() } else done[at] = next
            step = next
            put(page, now, now.changed())
            return true
        }
        /** Новый лист для этого дела. */
        fun page(after: Int, paper: Paper): DocPage = addPage(after, paper).also { made += it }
        /** Дело кончено: лист, на который ничего не легло, не нужен. */
        fun end() { for (page in made) unmake(page) }
    }
    fun act() = Act()

    /** Убрать лист, который завела программа, если на нём пусто: возвращать в нём нечего, поэтому и в корзине ему не место. */
    private fun unmake(page: DocPage) {
        if (page !in pages || page.items.isNotEmpty()) return
        scope.launch(Dispatchers.Main.immediate) {
            save()
            if (page !in pages || page.items.isNotEmpty() || pages.size < 2) return@launch
            pages = pages - page
            store.update(id) { book -> page.info = book.pages.firstOrNull { it.id == page.info.id } ?: page.info; book.copy(pages = book.pages.filterNot { it.id == page.info.id }, gone = book.gone + page.info.id) }
            pagesChanged(); onSaved()
        }
    }
    /** Шаг вернули — и лист его тоже. */
    private fun remake(page: DocPage) {
        if (page in pages) return
        page.info = page.info.copy(edits = page.info.edits + 1)
        store.update(id) { it.copy(pages = (it.pages + page.info).sortedBy { p -> p.position }, gone = it.gone - page.info.id) }
        pages = (pages + page).sortedBy { it.info.position }
        pagesChanged(); onSaved()
    }

    /** Дополнить последний шаг: отменится вместе с ним. */
    fun extend(page: DocPage, after: Content) {
        val before = page.content ?: return; val last = done.lastOrNull()
        if (closed) return
        if (last == null || last.edits.none { it.page == page.info.id }) { edit(page, after); return }
        done[done.lastIndex] = Step(last.edits.map { if (it.page == page.info.id) Edit(it.page, it.before, after) else it }, last.key, last.time)
        put(page, before, after)
    }

    private fun put(page: DocPage, before: Content, after: Content) {
        val difference = Difference(before, after); val gone = difference.gone.mapTo(HashSet()) { it.id }
        page.sheet?.edit(before, after, difference.added.mapTo(HashSet()) { it.id }, gone)
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        saving = true
        saveSoon()
        version++
        onChange(page, difference.places)
        if (difference.added.isNotEmpty() || gone.isNotEmpty()) onEdit?.invoke(page.info.id, difference.added, gone)
    }
    private fun saveSoon(wait: Long = maxOf(SAVE_MS, saveCost * 5)) { if (saveJob?.isActive != true) saveJob = scope.launch(Dispatchers.Main.immediate) { delay(wait); save() } }

    /** Правка того, кто рисует рядом. Отмена её не трогает: у каждого своя. */
    fun live(id: String, added: List<InkItem>, gone: Set<UUID>) {
        if (hold) { later.addLast { live(id, added, gone) }; return }
        look(page(id) ?: return) { it.live(added, gone, System.currentTimeMillis()) }
    }
    /** Связь с теми, кто рисует рядом, пропала. */
    fun parted() { for (page in pages) page.sheet?.parted() }
    /** Убрать с экрана чужое, которое так и не дошло до сервера. */
    fun fade() { if (!hold) for (page in pages) look(page) { it.fade(System.currentTimeMillis()) } }

    /** Перемена на экране, которой нет в отмене: перерисовать только её. */
    private fun look(page: DocPage, change: (Sheet) -> Unit) {
        val sheet = page.sheet ?: return; val before = sheet.shown
        change(sheet)
        if (sheet.shown === before) return
        val difference = Difference(before, sheet.shown)
        if (difference.added.isEmpty() && difference.gone.isEmpty()) return
        version++
        onChange(page, difference.places)
    }

    /** Карточки Qubite узнали новое: название, срок, «готово». Человек лист не правил, поэтому отменять нечего. */
    fun know(page: DocPage, cards: List<Card>) {
        val sheet = page.sheet ?: return
        if (cards.isEmpty() || closed || hold) return
        val news = cards.associateBy { it.id }
        val places = page.items.filter { it.id in news }.flatMap { listOf(it.bounds, news.getValue(it.id).bounds) }
        sheet.know(news)
        saving = true
        saveSoon()
        version++
        onChange(page, places)
    }

    /** Разложить на первом листе новое задание: отменять после него нечего. */
    fun lay(items: List<InkItem>) {
        val page = pages.first(); val before = page.content ?: return
        done.clear(); undone.clear()
        put(page, before, Content(items))
    }

    fun undo() { val last = done.lastOrNull(); step(done, undone) { it.after to it.before }; for (page in last?.made.orEmpty()) unmake(page) }
    fun redo() { for (page in undone.lastOrNull()?.made.orEmpty()) remake(page); step(undone, done) { it.before to it.after } }
    private fun step(from: ArrayDeque<Step>, to: ArrayDeque<Step>, pick: (Edit) -> Pair<Content, Content>) {
        val step = from.removeLastOrNull() ?: return
        // Лист успели удалить: его часть шага пропадает.
        val alive = step.edits.filter { page(it.page) != null }
        if (alive.isNotEmpty()) to.addLast(Step(alive, made = step.made))
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        for (edit in alive) { val (before, after) = pick(edit); page(edit.page)?.let { page -> page.content?.let { now -> put(page, now, InkMerge.replay(now, before, after)); onTurned(page) } } }
    }
    /** Шаг отменили или вернули. */
    var onTurned: (DocPage) -> Unit = {}

    /** Записать всё, что ещё не на диске. */
    fun flush(): Job = scope.launch(Dispatchers.Main.immediate) { save() }

    private suspend fun save() = writing.withLock {
        var mine = false
        while (true) {
            val page = pages.firstOrNull { it.sheet?.dirty == true } ?: break
            val sheet = page.sheet ?: break; val step = sheet.begin()
            val start = System.nanoTime()
            val disk = try { withContext(Dispatchers.IO) { store.save(id, page.info.id, step) } } catch (error: IOException) {
                // Кончилось место: нарисованное остаётся на экране, запись повторим.
                Log.e("QubiteInk", "лист не записан", error)
                sheet.failed(step); saveJob = null; saveSoon(RETRY_MS)
                if (mine) onSaved()
                return@withLock
            }
            sheet.done(step, disk); mine = mine || step.own
            saveCost = (System.nanoTime() - start) / 1_000_000
            catchUp(page)
        }
        saving = false
        if (mine) onSaved()
    }

    /** Место между листами [after] и следующим. */
    private fun between(after: Int): Double {
        val before = pages.getOrNull(after)?.info?.position; val next = pages.getOrNull(after + 1)?.info?.position
        return when { before == null -> if (next == null) 1.0 else next - 1; next == null -> before + 1; else -> (before + next) / 2 }
    }

    /** Новый лист — такой же, как соседний: размер, разлиновка, цвет. [paper] — если соседа нет или это страница PDF. */
    fun addPage(after: Int = pages.lastIndex, paper: Paper = Paper.Grid, content: Content? = null): DocPage {
        val near = pages.getOrNull(after)?.takeIf { it.info.pdfPage == null }
        val size = pages.getOrNull(after)?.info
        val page = DocPage(PageInfo.blank(between(after), near?.info?.paper ?: paper, size?.width ?: PageInfo.WIDTH, size?.height ?: PageInfo.HEIGHT))
        page.sheet = Sheet(content ?: Content(style = near?.content?.style?.takeIf { Copybook.sheet(it.template) < 0 } ?: PageStyle.PLAIN))
        insert(after + 1, page)
        // Чистый обычный лист записывать незачем: пустой файл — то же самое.
        page.content?.let { if (it.items.isNotEmpty() || it.style != PageStyle.PLAIN) put(page, it, it) }
        return page
    }

    private fun insert(at: Int, page: DocPage) {
        pages = pages.toMutableList().apply { add(at, page) }
        store.update(id) { it.copy(pages = (it.pages + page.info).sortedBy { p -> p.position }) }
        pagesChanged(); onSaved()
    }

    fun copyPage(page: DocPage) {
        val at = pages.indexOf(page); val content = page.content ?: return
        if (at < 0) return
        val copy = DocPage(page.info.copy(id = UUID.randomUUID().toString(), position = between(at), revision = 0, edits = 1, sent = 0, read = 0))
        copy.sheet = Sheet(content.with(content.items.map { it.at(it.place) })); copy.picture = page.picture
        insert(at + 1, copy)
        copy.content?.let { put(copy, it, it) }
    }

    /** Добавить чистую обложку первым листом тетради. */
    fun addCover(tint: Int = 0x1A1816): DocPage {
        val first = pages.firstOrNull()?.info
        val cover = DocPage(PageInfo.blank(between(-1), Paper.Blank, first?.width ?: PageInfo.WIDTH, first?.height ?: PageInfo.HEIGHT))
        cover.sheet = Sheet(Content(style = PageStyle(tint = tint)))
        insert(0, cover)
        cover.content?.let { put(cover, it, it) }
        return cover
    }

    /** Скопировать выбранные листы в другую тетрадь вместе с картинками и фото-фонами. */
    fun copyPagesTo(targetId: String, ids: Set<String>): Int {
        if (targetId == id || ids.isEmpty()) return 0
        val target = store[targetId] ?: return 0
        val chosen = pages.filter { it.info.id in ids && it.content != null }
        if (chosen.isEmpty()) return 0
        var pos = (target.pages.maxOfOrNull { it.position } ?: 0.0)
        val borrowed = LinkedHashSet<String>()
        val addedPages = ArrayList<PageInfo>(chosen.size)
        val saved = ArrayList<Pair<PageInfo, Content>>(chosen.size)
        for (page in chosen) {
            val content = page.content ?: continue
            pos += 1.0
            val copyInfo = page.info.copy(id = UUID.randomUUID().toString(), position = pos, pdfPage = null, revision = 0, edits = 1, sent = 0, read = 0)
            val copied = content.with(content.items.map { it.at(it.place) })
            for (name in copied.items.filterIsInstance<Framed>().flatMap { it.files }) if (store.lend(id, targetId, name)) borrowed += name
            val tpl = copied.style.template.removePrefix(PagePainter.PHOTO)
            if (tpl.isNotEmpty() && !tpl.startsWith("preset:") && Copybook.sheet(tpl) < 0 && store.lend(id, targetId, tpl)) borrowed += tpl
            addedPages += copyInfo
            saved += copyInfo to copied
        }
        store.update(targetId) { book ->
            book.copy(
                pages = (book.pages + addedPages).sortedBy { it.position },
                newFiles = (book.newFiles - borrowed + borrowed),
            )
        }
        for ((info, copied) in saved) store.save(targetId, info.id, copied)
        onSaved()
        return addedPages.size
    }

    /** Лист — в корзину: вернуть можно 30 дней. */
    fun removePage(page: DocPage) {
        if (pages.size < 2) return
        scope.launch(Dispatchers.Main.immediate) {
            save() // последние штрихи тоже должны вернуться
            if (page !in pages) return@launch
            pages = pages - page
            store.update(id) { book ->
                val info = book.pages.firstOrNull { it.id == page.info.id } ?: page.info
                book.copy(pages = book.pages.filterNot { it.id == info.id }, gone = book.gone + info.id, trash = book.trash + Gone(info, System.currentTimeMillis()))
            }
            pagesChanged(); onSaved()
        }
    }

    fun restorePage(gone: Gone) {
        val page = DocPage(gone.page.copy(edits = gone.page.edits + 1))
        store.update(id) { it.copy(pages = (it.pages + page.info).sortedBy { p -> p.position }, gone = it.gone - page.info.id, trash = it.trash.filterNot { one -> one.page.id == page.info.id }) }
        pages = (pages + page).sortedBy { it.info.position }
        pagesChanged(); onSaved()
        scope.launch(Dispatchers.Main.immediate) { read(page) }
    }

    /** Поставить лист на место [to] в нынешнем порядке. */
    fun movePage(page: String, to: Int) {
        val from = pages.indexOfFirst { it.info.id == page }
        if (from < 0 || to !in pages.indices || from == to) return
        val one = pages[from]
        pages = pages - one
        val position = between(to - 1)
        pages = pages.toMutableList().apply { add(to, one) }
        // Между соседями больше не помещается дробь: пронумеровать заново.
        val tight = listOfNotNull(pages.getOrNull(to - 1), pages.getOrNull(to + 1)).any { kotlin.math.abs(it.info.position - position) < 1e-7 }
        if (tight) pages.forEachIndexed { i, p -> shape(p) { it.copy(position = i + 1.0) } } else shape(one) { it.copy(position = position) }
        pagesChanged(); onSaved()
    }

    /** Размер и разлиновка листа. */
    fun reshape(page: DocPage, change: (PageInfo) -> PageInfo) {
        shape(page, change)
        pagesChanged(); onSaved()
    }
    private fun shape(page: DocPage, change: (PageInfo) -> PageInfo) {
        store.update(id) { book -> book.copy(pages = book.pages.map { p -> if (p.id == page.info.id) change(p).copy(edits = p.edits + 1).also { page.info = it } else p }.sortedBy { it.position }) }
    }

    private fun pagesChanged() { layout(); pagesVersion++; onChange(null, null) }

    /** Лист пришёл с сервера, пока тетрадь открыта. */
    fun receive(change: OutsideChange) {
        if (hold) { later.addLast { receive(change) }; return }
        val info = change.info; val page = page(info.id)
        if (page == null) {
            pages = (pages + DocPage(info).also { it.sheet = Sheet(change.content, change.news) }).sortedBy { it.info.position }
            pagesChanged(); return
        }
        val sheet = page.sheet
        val busy = sheet?.writing ?: !page.broken
        if (busy) { page.late = change; return }
        val moved = page.info.position != info.position || page.info.width != info.width || page.info.height != info.height
        page.info = info
        if (sheet == null) { page.sheet = Sheet(change.content, change.news); page.broken = false } else sheet.receive(change.content, change.news, change.known)
        if (moved) { pages = pages.sortedBy { it.info.position }; pagesChanged() }
        if (page.sheet?.dirty == true) saveSoon()
        version++
        onChange(page, null)
    }
    /** Листы, которые удалили на другом устройстве, уходят и с экрана. Лист, на котором здесь как раз рисуют, остаётся и вернётся и там. */
    fun agree() {
        if (hold) { later.addLast(::agree); return }
        val here = store[id]?.pages?.mapTo(HashSet()) { it.id } ?: return
        val (busy, gone) = pages.filter { it.info.id !in here }.partition { page -> page.sheet?.let { it.dirty || it.writing } == true }
        if (busy.isNotEmpty()) {
            store.update(id) { book ->
                val back = busy.map { page -> (book.trash.firstOrNull { it.page.id == page.info.id }?.page ?: page.info).let { it.copy(edits = it.edits + 1) } }
                book.copy(pages = (book.pages + back).sortedBy { it.position }, trash = book.trash.filterNot { one -> back.any { it.id == one.page.id } })
            }
            onSaved()
        }
        if (gone.isNotEmpty()) { pages = pages - gone.toSet(); pagesChanged() }
    }
    private fun catchUp(page: DocPage) { page.late?.let { change -> page.late = null; if (page in pages) receive(change) } }

    companion object {
        /** Промежуток между листами. */
        const val GAP = 36f
        private const val SAVE_MS = 300L
        private const val RETRY_MS = 5_000L
        private const val UNDO = 200
        private const val SAME_MS = 1_500L
    }
}

/** Чем один вид листа отличается от другого. */
class Difference(before: Content, after: Content) {
    private val old = before.items.mapTo(HashSet()) { it.id }
    private val new = after.items.mapTo(HashSet()) { it.id }
    val added = after.items.filter { it.id !in old }
    val gone = before.items.filter { it.id !in new }
    /** Какие места перерисовать: рамки добавленного и убранного. null — проще всё. */
    val places: List<Box>? = (added + gone).let { touched -> when {
        before.layers != after.layers || before.style != after.style -> null
        // Состав тот же — поменялся порядок.
        touched.isEmpty() -> null
        touched.size > 40 -> listOfNotNull(touched.box())
        else -> touched.map { it.bounds }
    } }
}
