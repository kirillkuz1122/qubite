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
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.PageInfo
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
    /** Лист поменялся: перерисовать эти места (в единицах листа); null — весь. */
    var onChange: (DocPage?, List<Box>?) -> Unit = { _, _ -> }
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

    fun addPage(after: Int = pages.lastIndex, paper: Paper): DocPage {
        val before = pages.getOrNull(after); val next = pages.getOrNull(after + 1)
        val position = when { before == null -> 1.0; next == null -> before.info.position + 1; else -> (before.info.position + next.info.position) / 2 }
        val page = DocPage(PageInfo.blank(position, paper, before?.info?.width ?: PageInfo.WIDTH, before?.info?.height ?: PageInfo.HEIGHT))
        page.content = Content()
        pages = pages.toMutableList().apply { add(after + 1, page) }
        store.update(id) { it.copy(pages = (it.pages + page.info).sortedBy { p -> p.position }) }
        pagesChanged(); onSaved()
        return page
    }

    fun removePage(page: DocPage) {
        if (pages.size < 2) return
        pages = pages - page
        dirty -= page.info.id
        store.update(id) { it.copy(pages = it.pages.filterNot { p -> p.id == page.info.id }, gone = it.gone + page.info.id) }
        pagesChanged(); onSaved()
    }

    fun setPaper(page: DocPage, paper: Paper) {
        page.info = page.info.copy(paper = paper)
        store.update(id) { it.copy(pages = it.pages.map { p -> if (p.id == page.info.id) p.copy(paper = paper, edits = p.edits + 1) else p }) }
        onChange(page, null); onSaved()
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
        page.info = info
        page.content = if (info.id in dirty) InkMerge.merge(before, local, content) else content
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
