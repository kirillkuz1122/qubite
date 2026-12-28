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

/**
 * Лист на диске изменился не из редактора (пришёл с сервера): теперь там [content]. [news] — номер новости, по нему [Sheet] видит,
 * что в нём уже есть; [known] — предметы, которые лежали у сервера до неё.
 */
class OutsideChange(val notebook: String, val info: PageInfo, val content: Content, val news: Long, val known: Set<UUID>)

/** Лист, готовый к отправке: содержимое, номер правки и стёртое ([erased]) сняты разом. [content] null — файл не читается. */
class Ready(val info: PageInfo, val content: Content?, val erased: Set<UUID>)

/**
 * Рисунки на устройстве: папка на тетрадь, файл на лист. Правда — здесь, сервер получает копию.
 *
 * Каждая запись атомарна (временный файл → fsync → переименование), поэтому внезапное закрытие оставляет либо прежний
 * лист, либо новый, но не половину. У каждого аккаунта своя папка: чужие рисунки не уйдут под другим именем.
 */
class InkStore internal constructor(private val root: File) {
    private val lock = Any()
    private val books = MutableStateFlow<Map<String, Notebook>>(emptyMap())
    private val outside = MutableSharedFlow<OutsideChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notebooks: StateFlow<Map<String, Notebook>> = books
    val outsideChanges: SharedFlow<OutsideChange> = outside
    /** Сколько раз лист менялся не из редактора с тех пор, как приложение запустилось. */
    private val news = HashMap<String, Long>()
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
            for (one in old) for (file in listOf(pageFile(book.id, one.page.id), sharedFile(book.id, one.page.id), erasedFile(book.id, one.page.id))) file.delete()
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
    fun adopt(notebook: Notebook) = synchronized(lock) {
        val old = books.value[notebook.id]
        if (old == null) save(notebook)
        // Такую же удалили насовсем, а сервер ещё не знает: заводим чистой, прошлые листы уходят и с него.
        else if (old.deleted) save(notebook.copy(created = old.created, gone = (old.gone + old.pages.map { it.id }).distinct()))
        else Unit
    }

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
    fun content(notebook: String, page: String): Content? = decode(page, bytes(notebook, page))

    /** Лист для редактора и последняя новость, которая в нём уже есть. */
    fun open(notebook: String, page: String): Pair<Content?, Long> {
        val (bytes, number) = synchronized(lock) { bytes(notebook, page) to (news[page] ?: 0) }
        return decode(page, bytes) to number
    }

    private fun bytes(notebook: String, page: String) = pageFile(notebook, page).takeIf { it.exists() }?.readBytes()
    private fun decode(page: String, bytes: ByteArray?): Content? = try { if (bytes == null) Content() else InkCodec.decode(bytes) }
        catch (error: IOException) { Log.e(TAG, "лист $page не читается", error); null }

    /** Записать лист, который в редакторе не открыт. */
    fun save(notebook: String, page: String, content: Content) = synchronized(lock) {
        val was = content(notebook, page)?.items.orEmpty().mapTo(HashSet()) { it.id }; val now = content.items.mapTo(HashSet()) { it.id }
        save(notebook, page, Sheet.Save(content, now - was, was - now, look = true, own = true, news = news[page] ?: 0))
        Unit
    }

    /** Записать правку открытого листа. Вернёт номер последней новости: она к этому времени на диске уже была и осталась. */
    fun save(notebook: String, page: String, step: Sheet.Save): Long {
        val bytes = InkCodec.encode(step.content)
        synchronized(lock) {
            val number = news[page] ?: 0
            if (notebook !in books.value) return number
            // Пока рисовали, с сервера пришёл новый лист: правка ложится поверх него.
            val fresh = if (number > step.news) content(notebook, page) else null
            write(pageFile(notebook, page), if (fresh == null) bytes else InkCodec.encode(InkMerge.over(step.content, fresh, step.added, step.gone, step.look)))
            erase(notebook, page, step.gone, step.added)
            if (step.own) update(notebook) { book -> book.copy(pages = book.pages.map { if (it.id == page) it.copy(edits = it.edits + 1) else it }) }
            return number
        }
    }

    /** Что общего с сервером: предметы и вид (слои, бумага) после прошлого обмена. */
    private class Shared(val ids: Set<UUID>, val look: Int?)
    private fun shared(notebook: String, page: String): Shared = try {
        val (look, ids) = sharedFile(notebook, page).readLines().filter { it.isNotEmpty() }.partition { it[0] == '#' }
        Shared(ids.mapTo(HashSet(), UUID::fromString), look.firstOrNull()?.drop(1)?.toIntOrNull())
    } catch (_: Exception) { Shared(emptySet(), null) }
    private fun look(content: Content) = 31 * content.layers.hashCode() + content.style.hashCode()
    private fun share(notebook: String, page: String, content: Content) =
        write(sharedFile(notebook, page), content.items.joinToString("\n", prefix = "#${look(content)}\n") { it.id.toString() }.toByteArray())

    /** Стёртое здесь, о чём сервер ещё не знает. */
    private fun erased(notebook: String, page: String): Set<UUID> = try {
        erasedFile(notebook, page).readLines().filter { it.isNotEmpty() }.mapTo(HashSet(), UUID::fromString)
    } catch (_: Exception) { emptySet() }
    private fun erase(notebook: String, page: String, more: Set<UUID>, less: Set<UUID>) {
        val was = erased(notebook, page); val now = was + more - less
        if (now == was) return
        if (now.isEmpty()) erasedFile(notebook, page).delete() else write(erasedFile(notebook, page), now.joinToString("\n").toByteArray())
    }

    /** Лист для отправки; null — такого листа уже нет. */
    fun ready(notebook: String, page: String): Ready? {
        val (info, bytes, erased) = synchronized(lock) {
            val info = books.value[notebook]?.pages?.firstOrNull { it.id == page } ?: return null
            Triple(info, bytes(notebook, page), erased(notebook, page))
        }
        return Ready(info, decode(page, bytes), erased)
    }

    /** Сервер принял лист [ready] как версию [revision]. */
    fun sent(notebook: String, ready: Ready, revision: Long) = synchronized(lock) {
        val id = ready.info.id; val content = ready.content ?: return@synchronized
        val now = books.value[notebook]?.pages?.firstOrNull { it.id == id } ?: return@synchronized
        // Ответ опоздал: с тех пор успели забрать лист новее.
        if (now.revision >= revision) return@synchronized
        share(notebook, id, content)
        erase(notebook, id, emptySet(), ready.erased)
        update(notebook, touch = false) { book -> book.copy(pages = book.pages.map { if (it.id == id) it.copy(sent = ready.info.edits, revision = revision) else it }) }
    }

    /** Пришёл лист с сервера: сливаем с тем, что нарисовано здесь. */
    fun receive(notebook: String, info: PageInfo, server: Content) = synchronized(lock) {
        val book = books.value[notebook] ?: return@synchronized
        val mine = book.pages.firstOrNull { it.id == info.id }
        val local = if (mine?.waiting == true) content(notebook, info.id) else null
        // Свой лист не читается — берём с сервера, а не считаем всё стёртым; испорченный файл оставляем рядом.
        if (mine?.waiting == true && local == null) pageFile(notebook, info.id).let { it.renameTo(File(it.path + ".bad")) }
        val known = shared(notebook, info.id)
        val merged = if (local == null) server else InkMerge.merge(known.ids, local, server, erased(notebook, info.id), ours = known.look != look(local))
        val same = merged.layers == server.layers && merged.style == server.style && merged.items.size == server.items.size && merged.items.indices.all { merged.items[it].id == server.items[it].id }
        write(pageFile(notebook, info.id), InkCodec.encode(merged))
        share(notebook, info.id, server)
        if (same) erasedFile(notebook, info.id).delete()
        val edits = (mine?.edits ?: 0) + 1
        val page = info.copy(edits = edits, sent = if (same) edits else edits - 1, read = if (same) edits else mine?.read ?: 0)
        update(notebook, touch = false) { b ->
            b.copy(pages = (b.pages.filterNot { it.id == info.id } + page).sortedBy { it.position })
        }
        val number = (news[info.id] ?: 0) + 1
        news[info.id] = number
        outside.tryEmit(OutsideChange(notebook, page, merged, number, known.ids))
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
    private fun sharedFile(notebook: String, page: String) = File(dir(notebook), "${UUID.fromString(page)}.ids")
    private fun erasedFile(notebook: String, page: String) = File(dir(notebook), "${UUID.fromString(page)}.gone")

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

        /** [account] — чья полка: обмен с сервером называет его сам, чтобы вход другого человека посередине ничего не перепутал. */
        fun of(context: Context, account: String? = account(context)): InkStore = synchronized(stores) {
            val name = account ?: NOBODY
            stores.getOrPut(name) { InkStore(File(File(context.filesDir, "ink"), name)) }
        }

        /** Пустая полка на время, для пробы в обучении: на сервер она не уходит. */
        fun spare(context: Context) = InkStore(File(context.cacheDir, "tour").apply { deleteRecursively() })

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
