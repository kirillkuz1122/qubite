package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.ink.strokes.Stroke
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper

/** Лист на экране: штрихи, их готовая геометрия и место на общем полотне. */
class DocPage(var info: PageInfo) {
    /** null — ещё читается с диска (или не читается вовсе — тогда [broken]). */
    var strokes: List<InkStroke>? = null
    var broken = false
    var left = 0f
    var top = 0f
    val meshes = ConcurrentHashMap<UUID, Stroke>()
    /** Геометрия построена: можно показывать, не задерживая кадр. */
    var ready = false
    var preparing = false
    var picture: Bitmap? = null
    fun mesh(stroke: InkStroke, dark: Boolean) = meshes.getOrPut(stroke.id) { Brushes.mesh(stroke, dark) }
}

/**
 * Открытая тетрадь. Живёт на главном потоке; на диск пишет в [scope] приложения, чтобы закрытие экрана
 * не прервало сохранение.
 */
class InkDocument(private val store: InkStore, val id: String, private val scope: CoroutineScope, private val onSaved: () -> Unit) {
    private class Edit(val page: String, val before: List<InkStroke>, val after: List<InkStroke>)

    private val book = checkNotNull(store[id]) { "нет тетради $id" }
    val canvas = book.canvas
    var pages: List<DocPage> = book.pages.map(::DocPage)
        private set
    private val undone = ArrayDeque<Edit>()
    private val done = ArrayDeque<Edit>()
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set
    /** Растёт при каждом изменении числа листов. */
    var pagesVersion by mutableIntStateOf(0); private set
    var saving by mutableStateOf(false); private set
    /** Содержимое листа поменялось (не пером): перерисовать. */
    var onChange: () -> Unit = {}
    private val writing = Mutex()
    private val dirty = LinkedHashSet<String>()
    private var saveJob: Job? = null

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

    /** Прочитать штрихи: сначала лист [first], потом остальные. */
    suspend fun load(first: Int) {
        val order = pages.indices.sortedBy { kotlin.math.abs(it - first) }.map { pages[it] }
        for (page in order) read(page)
    }

    private suspend fun read(page: DocPage) {
        if (page.strokes != null) return
        val strokes = withContext(Dispatchers.IO) { store.strokes(id, page.info.id) }
        if (page.strokes == null) { page.strokes = strokes; page.broken = strokes == null }
        onChange()
    }

    /** Новые штрихи листа одним шагом отмены. */
    fun edit(page: DocPage, after: List<InkStroke>, before: List<InkStroke> = page.strokes.orEmpty()) {
        if (page.strokes == null) return
        done.addLast(Edit(page.info.id, before, after))
        if (done.size > UNDO) done.removeFirst()
        undone.clear()
        put(page, after)
    }

    private fun put(page: DocPage, strokes: List<InkStroke>) {
        page.strokes = strokes
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        dirty += page.info.id
        saving = true
        if (saveJob?.isActive != true) saveJob = scope.launch(Dispatchers.Main.immediate) { delay(SAVE_MS); save() }
    }

    fun undo() = step(done, undone) { it.before }
    fun redo() = step(undone, done) { it.after }
    private fun step(from: ArrayDeque<Edit>, to: ArrayDeque<Edit>, pick: (Edit) -> List<InkStroke>) {
        val edit = from.removeLastOrNull() ?: return
        val page = page(edit.page)
        if (page == null) { canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty(); return }
        to.addLast(edit)
        put(page, pick(edit)); onChange()
    }

    /** Записать всё, что ещё не на диске. */
    fun flush(): Job = scope.launch(Dispatchers.Main.immediate) { save() }

    private suspend fun save() = writing.withLock {
        while (dirty.isNotEmpty()) {
            val page = page(dirty.first().also { dirty.remove(it) }) ?: continue
            val strokes = page.strokes ?: continue
            withContext(Dispatchers.IO) { store.saveStrokes(id, page.info.id, strokes) }
        }
        saving = false
        onSaved()
    }

    fun addPage(after: Int = pages.lastIndex, paper: Paper): DocPage {
        val before = pages.getOrNull(after); val next = pages.getOrNull(after + 1)
        val position = when { before == null -> 1.0; next == null -> before.info.position + 1; else -> (before.info.position + next.info.position) / 2 }
        val page = DocPage(PageInfo.blank(position, paper, before?.info?.width ?: PageInfo.WIDTH, before?.info?.height ?: PageInfo.HEIGHT))
        page.strokes = emptyList()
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
        onChange(); onSaved()
    }

    private fun pagesChanged() { layout(); pagesVersion++; onChange() }

    /** Лист пришёл с другого устройства, пока тетрадь открыта. */
    fun receive(info: PageInfo, before: Set<UUID>, strokes: List<InkStroke>) {
        val page = page(info.id)
        if (page == null) {
            pages = (pages + DocPage(info).also { it.strokes = strokes }).sortedBy { it.info.position }
            pagesChanged(); return
        }
        val local = page.strokes ?: return
        page.info = info
        page.strokes = if (info.id in dirty) InkMerge.merge(before, local, strokes) else strokes
        // Старые шаги отмены вернули бы лист без чужих штрихов.
        done.removeAll { it.page == info.id }; undone.removeAll { it.page == info.id }
        canUndo = done.isNotEmpty(); canRedo = undone.isNotEmpty()
        onChange()
    }

    companion object {
        /** Промежуток между листами. */
        const val GAP = 36f
        private const val SAVE_MS = 300L
        private const val UNDO = 200
    }
}
