package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Framed
import online.qubiteapp.app.ink.model.Gone
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.box

/** Лист на экране: содержимое и место на общем полотне. */
class DocPage(var info: PageInfo) {
    /** null — ещё читается с диска (или не читается вовсе — тогда [broken]). */
    var content: Content? = null
    var broken = false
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
    /** [key] — ползунок: пока его тянут, это один шаг, а не двадцать. */
    private class Step(val edits: List<Edit>, val key: String? = null, val time: Long = System.currentTimeMillis())

    private val book = checkNotNull(store[id]) { "нет тетради $id" }
    val canvas = book.canvas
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
    fun watch(who: (DocPage?, List<Box>?) -> Unit) { watchers += who }
    fun unwatch(who: (DocPage?, List<Box>?) -> Unit) { watchers -= who }
    private fun onChange(page: DocPage?, places: List<Box>?) = watchers.toList().forEach { it(page, places) }
    private val writing = Mutex()
    private val dirty = LinkedHashSet<String>()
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
        if (page.content != null) return
        val content = withContext(Dispatchers.IO) { store.content(id, page.info.id) }
        if (page.content == null) { page.content = content; page.broken = content == null }
        version++; onChange(page, null)
    }

    /** Новое содержимое листов одним шагом отмены. [before] — если лист уже показан в новом виде (ластик). */
    fun edit(changes: List<Pair<DocPage, Content>>, key: String? = null, before: (DocPage) -> Content? = { it.content }) {
        val edits = changes.mapNotNull { (page, after) -> before(page)?.let { Edit(page.info.id, it, after) } }
        if (edits.isEmpty()) return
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

    private fun put(page: DocPage, before: Content, after: Content) {
        page.content = after
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        dirty += page.info.id
        saving = true
        if (saveJob?.isActive != true) saveJob = scope.launch(Dispatchers.Main.immediate) { delay(maxOf(SAVE_MS, saveCost * 5)); save() }
        version++
        onChange(page, changed(before, after))
    }

    fun undo() = step(done, undone) { it.after to it.before }
    fun redo() = step(undone, done) { it.before to it.after }
    private fun step(from: ArrayDeque<Step>, to: ArrayDeque<Step>, pick: (Edit) -> Pair<Content, Content>) {
        val step = from.removeLastOrNull() ?: return
        // Лист успели удалить: его часть шага пропадает.
        val alive = step.edits.filter { page(it.page) != null }
        if (alive.isNotEmpty()) to.addLast(Step(alive))
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        for (edit in alive) { val (before, after) = pick(edit); page(edit.page)?.let { put(it, before, after) } }
    }

    /** Записать всё, что ещё не на диске. */
    fun flush(): Job = scope.launch(Dispatchers.Main.immediate) { save() }

    private suspend fun save() = writing.withLock {
        while (dirty.isNotEmpty()) {
            val page = page(dirty.first().also { dirty.remove(it) }) ?: continue
            val content = page.content ?: continue
            val start = System.nanoTime()
            withContext(Dispatchers.IO) { store.save(id, page.info.id, content) }
            saveCost = (System.nanoTime() - start) / 1_000_000
        }
        saving = false
        onSaved()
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
        page.content = content ?: Content(style = near?.content?.style?.takeIf { Copybook.sheet(it.template) < 0 } ?: PageStyle.PLAIN)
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
        copy.content = content.with(content.items.map { it.at(it.place) }); copy.picture = page.picture
        insert(at + 1, copy)
        copy.content?.let { put(copy, it, it) }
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

    /** Лист пришёл с другого устройства, пока тетрадь открыта. */
    fun receive(info: PageInfo, before: Set<UUID>, content: Content) {
        val page = page(info.id)
        if (page == null) {
            pages = (pages + DocPage(info).also { it.content = content }).sortedBy { it.info.position }
            pagesChanged(); return
        }
        val local = page.content ?: return
        val moved = page.info.position != info.position || page.info.width != info.width || page.info.height != info.height
        page.info = info
        page.content = if (info.id in dirty) InkMerge.merge(before, local, content) else content
        if (moved) { pages = pages.sortedBy { it.info.position }; pagesChanged() }
        // Старые шаги отмены вернули бы лист без чужих штрихов.
        done.removeAll { step -> step.edits.any { it.page == info.id } }; undone.removeAll { step -> step.edits.any { it.page == info.id } }
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        version++
        onChange(page, null)
    }

    companion object {
        /** Промежуток между листами. */
        const val GAP = 36f
        private const val SAVE_MS = 300L
        private const val UNDO = 200
        private const val SAME_MS = 1_500L

        /** Какие места отличаются: рамки добавленного и убранного. null — проще перерисовать всё. */
        fun changed(before: Content, after: Content): List<Box>? {
            if (before.layers != after.layers || before.style != after.style) return null
            val old = before.items.mapTo(HashSet()) { it.id }; val new = after.items.mapTo(HashSet()) { it.id }
            val touched = after.items.filter { it.id !in old } + before.items.filter { it.id !in new }
            // Состав тот же — поменялся порядок.
            if (touched.isEmpty()) return null
            return if (touched.size > 40) listOfNotNull(touched.box()) else touched.map { it.bounds }
        }
    }
}
