package online.qubiteapp.app.ink.model

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** Лист изменился не из редактора (пришёл с другого устройства): [before] — общие предметы до слияния. */
class OutsideChange(val notebook: String, val page: String, val before: Set<UUID>, val content: Content)

/**
 * Рисунки на устройстве: папка на тетрадь, файл на лист. Правда — здесь, сервер получает копию.
 *
 * Каждая запись атомарна (временный файл → fsync → переименование), поэтому внезапное закрытие оставляет либо прежний
 * лист, либо новый, но не половину. У каждого аккаунта своя папка: чужие рисунки не уйдут под другим именем.
 */
class InkStore private constructor(private val root: File) {
    private val lock = Any()
    private val books = MutableStateFlow<Map<String, Notebook>>(emptyMap())
    private val outside = MutableSharedFlow<OutsideChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notebooks: StateFlow<Map<String, Notebook>> = books
    val outsideChanges: SharedFlow<OutsideChange> = outside
    /** Растёт, когда обновилась чья-то обложка: картинка лежит файлом, список сам этого не заметит. */
    val covers = MutableStateFlow(0)

    init {
        root.mkdirs()
        books.value = root.listFiles().orEmpty().filter { it.isDirectory && it.name != BASES }.mapNotNull { dir ->
            try { Notebook.fromJson(JSONObject(File(dir, META).readText())) }
            catch (error: Exception) { Log.w(TAG, "тетрадь ${dir.name} не читается", error); null }
        }.associateBy { it.id }
        sweep(System.currentTimeMillis())
    }

    /** Корзина ждёт 30 дней; на сервере она чистится сама. */
    private fun sweep(now: Long) {
        for (book in books.value.values.toList()) {
            if (book.trashed > 0 && now - book.trashed > Notebook.KEEP_MS && !book.waiting) { forget(book.id); continue }
            val old = book.trash.filter { now - it.time > Notebook.KEEP_MS }
            if (old.isEmpty()) continue
            for (one in old) { pageFile(book.id, one.page.id).delete(); File(dir(book.id), "${one.page.id}.ids").delete() }
            update(book.id, touch = false) { it.copy(trash = it.trash - old.toSet()) }
        }
    }

    /** Свои основы листов: картинки из файлов, общие для всех тетрадей. */
    val bases = File(root, BASES)

    operator fun get(id: String): Notebook? = books.value[id]

    fun create(title: String, canvas: Boolean, paper: Paper, id: String = UUID.randomUUID().toString()): Notebook = synchronized(lock) {
        books.value[id] ?: save(Notebook(id, title, canvas, System.currentTimeMillis(), listOf(PageInfo.blank(1.0, paper))))
    }

    /** Тетрадь, о которой рассказал сервер: листы докачает [online.qubiteapp.app.ink.sync.InkSync]. */
    fun adopt(notebook: Notebook) = synchronized(lock) { if (notebook.id !in books.value) save(notebook) }

    fun update(id: String, touch: Boolean = true, change: (Notebook) -> Notebook): Notebook? = synchronized(lock) {
        val now = books.value[id] ?: return@synchronized null
        val next = change(now)
        if (next == now) now else save(if (touch) next.copy(updated = System.currentTimeMillis()) else next)
    }

    /** Удалить совсем: после того как об этом узнал сервер. */
    fun forget(id: String) = synchronized(lock) {
        books.value -= id
        dir(id).deleteRecursively()
    }

    /** null — файл листа есть, но не читается: такой лист нельзя показывать пустым и затирать. */
    fun content(notebook: String, page: String): Content? {
        val file = pageFile(notebook, page)
        if (!file.exists()) return Content()
        return try { InkCodec.decode(file.readBytes()) }
        catch (error: IOException) { Log.e(TAG, "лист $page не читается", error); null }
    }

    /**
     * Записать лист. [near] — предметы того, кто рисует рядом: они уже общие, на сервер их отправит он сам.
     * [mine] — здесь есть и своя правка: лист ждёт отправки.
     */
    fun save(notebook: String, page: String, content: Content, near: Set<UUID> = emptySet(), mine: Boolean = true) {
        val bytes = InkCodec.encode(content)
        synchronized(lock) {
            if (notebook !in books.value) return
            write(pageFile(notebook, page), bytes)
            if (near.isNotEmpty()) shared(notebook, page).let { known -> if (!known.containsAll(near)) write(File(dir(notebook), "$page.ids"), (known + near).joinToString("\n").toByteArray()) }
            if (mine) update(notebook) { book -> book.copy(pages = book.pages.map { if (it.id == page) it.copy(edits = it.edits + 1) else it }) }
        }
    }

    /** Предметы, общие с сервером после прошлого обмена. */
    fun shared(notebook: String, page: String): Set<UUID> = try {
        File(dir(notebook), "$page.ids").readLines().filter { it.isNotEmpty() }.mapTo(HashSet(), UUID::fromString)
    } catch (_: Exception) { emptySet() }

    /** Лист правки [edits] принят сервером как [revision]. */
    fun sent(notebook: String, page: String, edits: Long, revision: Long, content: Content) = synchronized(lock) {
        if (notebook !in books.value) return@synchronized
        write(File(dir(notebook), "$page.ids"), ids(content))
        update(notebook, touch = false) { book -> book.copy(pages = book.pages.map { if (it.id == page) it.copy(sent = edits, revision = revision) else it }) }
    }

    /** Пришёл лист с сервера: сливаем с тем, что нарисовано здесь. */
    fun receive(notebook: String, info: PageInfo, server: Content) = synchronized(lock) {
        val book = books.value[notebook] ?: return@synchronized
        val mine = book.pages.firstOrNull { it.id == info.id }
        val before = shared(notebook, info.id)
        val local = (if (mine == null) null else content(notebook, info.id)) ?: Content()
        val merged = if (mine?.waiting == true) InkMerge.merge(before, local, server) else server
        val same = merged.layers == server.layers && merged.items.size == server.items.size && merged.items.indices.all { merged.items[it].id == server.items[it].id }
        write(pageFile(notebook, info.id), InkCodec.encode(merged))
        write(File(dir(notebook), "${info.id}.ids"), ids(server))
        val edits = (mine?.edits ?: 0) + 1
        val page = info.copy(edits = edits, sent = if (same) edits else edits - 1, read = if (same) edits else mine?.read ?: 0)
        update(notebook, touch = false) { b ->
            b.copy(pages = (b.pages.filterNot { it.id == info.id } + page).sortedBy { it.position })
        }
        outside.tryEmit(OutsideChange(notebook, info.id, before, merged))
    }

    /** Картинка, звук или шаблон тетради. Имена даём сами: `<uuid>.<тип>`; `cover:<id>` — обложка другого рисунка, он лежит на доске карточкой. */
    fun file(notebook: String, name: String): File? = when {
        FILE.matches(name) -> File(files(notebook), name)
        name.startsWith(COVER) -> try { cover(name.removePrefix(COVER)) } catch (_: IllegalArgumentException) { null }
        else -> null
    }
    fun files(notebook: String) = File(dir(notebook), "files")
    /** Скопировать файл из тетради в тетрадь; false — он там уже есть или его нет и здесь. */
    fun lend(from: String, to: String, name: String): Boolean {
        val source = file(from, name)?.takeIf { it.exists() } ?: return false; val target = file(to, name) ?: return false
        if (target.exists()) return false
        files(to).mkdirs(); source.copyTo(target)
        return true
    }

    private fun ids(content: Content) = content.items.joinToString("\n") { it.id.toString() }.toByteArray()

    fun pdf(notebook: String) = File(dir(notebook), "source.pdf")
    fun cover(notebook: String) = File(dir(notebook), "cover.webp")

    fun saveCover(notebook: String, picture: Bitmap) {
        if (notebook !in books.value) return
        val file = cover(notebook); val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { picture.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it) }
        temp.renameTo(file)
        covers.update { it + 1 }
    }

    private fun save(notebook: Notebook): Notebook {
        dir(notebook.id).mkdirs()
        write(File(dir(notebook.id), META), notebook.toJson().toString().toByteArray())
        books.value += notebook.id to notebook
        return notebook
    }

    private fun dir(id: String) = File(root, UUID.fromString(id).toString())
    private fun pageFile(notebook: String, page: String) = File(dir(notebook), "${UUID.fromString(page)}.qink")

    private fun write(file: File, bytes: ByteArray) {
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        if (!temp.renameTo(file)) throw IOException("не удалось записать ${file.name}")
    }

    companion object {
        const val COVER = "cover:"
        private const val TAG = "QubiteInk"
        private const val META = "meta.json"
        private const val BASES = "bases"
        private val FILE = Regex("[0-9a-f-]{36}\\.[a-z0-9]{1,5}")
        /** До первого входа рисунки лежат здесь, потом достаются вошедшему. */
        private const val NOBODY = "local"
        private val stores = HashMap<String, InkStore>()

        private fun prefs(context: Context) = context.getSharedPreferences("account", Context.MODE_PRIVATE)
        fun account(context: Context): String? = prefs(context).getString("id", null)

        fun of(context: Context): InkStore = synchronized(stores) {
            val name = account(context) ?: NOBODY
            stores.getOrPut(name) { InkStore(File(File(context.filesDir, "ink"), name)) }
        }

        /** Кто вошёл на сайте. true — аккаунт сменился, открытые экраны рисования надо перечитать. */
        fun signedIn(context: Context, account: String): Boolean = synchronized(stores) {
            val id = UUID.fromString(account).toString()
            val was = account(context)
            if (was == id) return@synchronized false
            val base = File(context.filesDir, "ink"); val target = File(base, id)
            if (was == null && !target.exists()) { File(base, NOBODY).renameTo(target); stores.remove(NOBODY) }
            prefs(context).edit().putString("id", id).commit()
            true
        }
    }
}
