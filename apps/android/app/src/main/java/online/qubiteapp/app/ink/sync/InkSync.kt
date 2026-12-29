package online.qubiteapp.app.ink.sync

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Gone
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.PdfPages
import org.json.JSONArray
import org.json.JSONObject

/**
 * Обмен с сервером: сначала отдаём своё, потом забираем новое. Всё можно оборвать в любой момент и повторить —
 * каждый шаг записан в тетради ([Notebook.waiting]), дублей не будет.
 */
object InkSync {
    enum class State { Idle, Busy, Offline, SignedOut, Error }

    private const val TAG = "QubiteSync"
    private const val WORK = "ink-sync"
    /** Сразу после паузы в письме, но не после каждой буквы. */
    private const val CALM_MS = 4_000L
    /** Пишут без пауз — отправляем и так: сосед ждёт, да и планшет может разрядиться. */
    private const val MOST_MS = 20_000L
    private const val PICTURE = 1_600
    private const val COVER = 420

    private val lock = Mutex()
    private val current = MutableStateFlow(State.Idle)
    val state: StateFlow<State> = current
    private val taken = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** Сервер принял правки этой тетради. */
    val pushed: SharedFlow<String> = taken
    private var soon: Job? = null
    /** Когда попросили отправить в первый раз из тех, что ещё не отправлены; 0 — никто не просил. */
    private var asked = 0L

    /** Что-то изменилось: отправить, когда рука отдохнёт. Не вышло сейчас — доделает [Worker], когда будет сеть. */
    @Synchronized fun poke(context: Context, scope: CoroutineScope, wait: Long = CALM_MS) {
        val app = context.applicationContext; val now = SystemClock.elapsedRealtime()
        soon?.cancel()
        if (asked == 0L) asked = now
        val left = (asked + MOST_MS - now).coerceIn(0, wait)
        soon = scope.launch(Dispatchers.Default) {
            delay(left)
            synchronized(InkSync) { asked = 0 }
            // Отдельно от ожидания: новая просьба не обрывает начатый обмен.
            scope.launch(Dispatchers.Default) { if (!run(app)) later(app) }
        }
    }

    fun later(context: Context) {
        val request = OneTimeWorkRequestBuilder<Worker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, request)
    }

    class Worker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
        override suspend fun doWork(): Result = if (run(applicationContext) || runAttemptCount > 8) Result.success() else Result.retry()
    }

    /** true — всё обменяли (или пока незачем: не вошли). Почерк читается после обмена и его не задерживает. */
    suspend fun run(context: Context): Boolean {
        val clean = exchange(context)
        if (clean && current.value == State.Idle) reading.withLock {
            withContext(Dispatchers.IO) { try { val who = InkStore.account(context); read(context, InkStore.of(context, who), Api(context, who)) } catch (error: IOException) { Log.i(TAG, "почерк подождёт: ${error.message}") } }
        }
        return clean
    }

    private val reading = Mutex()
    private suspend fun exchange(context: Context): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            // Один раз на весь обмен: войдёт другой человек — сервер откажет, а чужие рисунки к нему не уедут.
            val who = InkStore.account(context); val store = InkStore.of(context, who); val api = Api(context, who)
            if (!api.signedIn) { current.value = State.SignedOut; return@withContext true }
            current.value = State.Busy
            try {
                var clean = true
                for (book in store.notebooks.value.values.filter { it.waiting }) clean = try { push(store, api, book.id).also { taken.tryEmit(book.id) } } catch (error: ApiException) {
                    // Хозяин оставил в своей тетради только просмотр, а здесь уже рисовали: ниже узнаем и перестанем отправлять.
                    if (error.status == 403 && !book.mine) continue
                    // Одна тетрадь не должна держать остальные. 404 — её удалили на другом устройстве: правки остаются здесь.
                    if (error.status == 401 || error.status == 403 || error.status == 429 || error.status >= 500) throw error
                    Log.w(TAG, "тетрадь ${book.id}: ${error.status} ${error.code}")
                    error.status == 404
                } && clean
                pull(store, api)
                current.value = if (clean) State.Idle else State.Error
                clean
            } catch (error: CancellationException) { current.value = State.Idle; throw error }
            catch (error: ApiException) {
                Log.w(TAG, "сервер: ${error.status} ${error.code}")
                current.value = if (error.status == 401) State.SignedOut else State.Error
                error.status == 401 || error.status == 403
            } catch (error: IOException) {
                Log.i(TAG, "нет связи: ${error.message}")
                current.value = State.Offline
                false
            }
        }
    }

    private fun push(store: InkStore, api: Api, id: String): Boolean {
        val path = "/api/v1/ink/$id"
        var book = store[id] ?: return true
        if (book.deleted) {
            // Чужую тетрадь убирают только у себя.
            if (book.created) api.delete(if (book.mine) path else "$path/members/${api.account}")
            store.forget(id)
            return true
        }
        if (!book.created) {
            try { api.send("POST", "/api/v1/ink", JSONObject().put("id", id).put("title", book.title).put("kind", if (book.canvas) "canvas" else "pages")) }
            catch (error: ApiException) {
                // Тетрадь удалили на другом устройстве, а здесь её правили: оставляем у себя под прежним видом.
                if (error.code == "taken") { Log.w(TAG, "тетрадь $id на сервере удалена"); return true }
                throw error
            }
            val sent = book.title
            book = store.update(id, touch = false) { it.copy(created = true, placeWaiting = it.title != sent || it.folder.isNotEmpty() || it.trashed > 0) } ?: return true
        }
        if (book.placeWaiting) {
            val sent = book
            api.send("PATCH", path, JSONObject().put("title", sent.title).put("folder", sent.folder).put("trashed", sent.trashed > 0))
            store.update(id, touch = false) { it.copy(placeWaiting = it.title != sent.title || it.folder != sent.folder || (it.trashed > 0) != (sent.trashed > 0)) }
        }
        if (book.pdf && !book.pdfSent) {
            api.upload("$path/pdf", store.pdf(id), "application/pdf")
            store.update(id, touch = false) { it.copy(pdfSent = true) }
        }
        // Файлы раньше листов: другой планшет, получив лист, сразу найдёт и картинку.
        for (name in book.newFiles) {
            try { store.file(id, name)?.takeIf { it.exists() }?.let { api.upload("$path/files/$name", it, "application/octet-stream") } }
            catch (error: ApiException) {
                // Такой файл сервер не возьмёт никогда (велик или повреждён): он остаётся здесь и не держит листы.
                if (error.status != 400 && error.status != 413) throw error
                Log.w(TAG, "файл $name остался на планшете: ${error.status}")
            }
            store.update(id, touch = false) { it.copy(newFiles = it.newFiles - name) }
        }
        for (page in book.gone) {
            api.delete("$path/pages/$page")
            store.update(id, touch = false) { it.copy(gone = it.gone - page) }
        }
        val waiting = store[id]?.pages.orEmpty().filter { it.waiting }
        if (waiting.isEmpty() || book.access < Access.Edit) return true
        var clean = true
        val painter = PagePainter { store.file(id, it) }
        val pdf = if (book.pdf && store.pdf(id).exists()) try { PdfPages(store.pdf(id)) } catch (error: IOException) { null } else null
        pdf.use { source ->
            for (page in waiting) clean = pushPage(store, api, id, page.id, painter, source) && clean
        }
        return clean
    }

    private fun pushPage(store: InkStore, api: Api, id: String, pageId: String, painter: PagePainter, pdf: PdfPages?): Boolean {
        val path = "/api/v1/ink/$id/pages/$pageId"
        repeat(3) {
            val book = store[id] ?: return true
            val ready = store.ready(id, pageId) ?: return true
            val info = ready.info; val content = ready.content ?: return false
            val background = info.pdfPage?.let { pdf?.picture(it, PICTURE) }
            val picture = painter.picture(info, content, background, book.canvas, PICTURE)
            if (info.id == book.pages.first().id) store.saveCover(id, shrink(picture))
            val body = JSONObject().put("base_revision", info.revision).put("position", info.position)
                .put("width", info.width.toDouble()).put("height", info.height.toDouble()).put("paper", info.paper.key)
                .put("pdf_page", info.pdfPage ?: JSONObject.NULL).put("data", base64(InkCodec.encode(content))).put("preview", base64(webp(picture)))
            try {
                val revision = api.send("PUT", path, body, slow = true).getLong("revision")
                store.sent(id, ready, revision)
                Log.i(TAG, "лист $pageId отправлен: версия $revision, предметов ${content.items.size}")
                return true
            } catch (error: ApiException) {
                if (error.status != 409) throw error
                // Лист правили и на другом устройстве: забрать, слить, отправить снова.
                take(store, api, id, pageId)
            }
        }
        return false
    }

    /** Забрать лист с сервера и слить со здешним. */
    private fun take(store: InkStore, api: Api, id: String, page: String) {
        val server = api.get("/api/v1/ink/$id/pages/$page"); val info = pageOf(server)
        val content = InkCodec.decode(Base64.decode(server.getString("data"), Base64.DEFAULT))
        store.receive(id, info, content)
        Log.i(TAG, "лист $page с сервера: версия ${info.revision}, предметов ${content.items.size}")
    }

    private fun pull(store: InkStore, api: Api) {
        val items = api.get("/api/v1/ink").getJSONArray("items").objects()
        val bin = api.get("/api/v1/ink?trash=true").getJSONArray("items").objects()
        val known = store.notebooks.value
        for (item in items + bin) {
            val id = item.getString("id"); val mine = known[id]
            val trashed = if (item.isNull("trashed_at")) 0L else millis(item.getString("trashed_at"))
            // Чужая корзина этому планшету не нужна: вернут — приедет.
            if (mine?.deleted == true || (mine == null && trashed > 0)) continue
            val access = Access.of(item.optString("access"))
            // Название, папка и корзина — кто изменил последним; здесь изменённое ещё уйдёт на сервер.
            if (mine != null && !mine.placeWaiting) store.update(id, touch = false) { it.copy(title = item.getString("title"), folder = item.optString("folder"), trashed = trashed, access = access) }
            val updated = millis(item.getString("updated_at"))
            // По номеру версии, а не по времени: часы планшета и сервера расходятся.
            if (trashed > 0 || mine?.seen == item.getLong("revision")) continue
            val full = api.get("/api/v1/ink/$id")
            if (mine == null) store.adopt(Notebook(id, item.getString("title"), item.getString("kind") == "canvas", updated, emptyList(), created = true, pdf = full.getBoolean("pdf"), pdfSent = true, folder = item.optString("folder"), access = access))
            if (full.getBoolean("pdf")) {
                if (!store.pdf(id).exists()) api.download("/api/v1/ink/$id/pdf", store.pdf(id))
                // Тетрадь приехала раньше своего PDF, а теперь он на месте.
                store.update(id, touch = false) { if (it.pdf) it else it.copy(pdf = true, pdfSent = true) }
            }
            full.optJSONArray("files")?.let { names -> for (i in 0 until names.length()) {
                val file = store.file(id, names.getString(i)) ?: continue
                if (!file.exists()) { file.parentFile?.mkdirs(); api.download("/api/v1/ink/$id/files/${names.getString(i)}", file) }
            } }
            val pages = full.getJSONArray("pages").objects()
            for (page in pages) {
                val pageId = page.getString("id")
                val here = store[id]?.pages?.firstOrNull { it.id == pageId }
                if (here != null && here.revision >= page.getLong("revision")) continue
                if (pageId in store[id]?.gone.orEmpty()) continue
                take(store, api, id, pageId)
            }
            // Удалённое на другом устройстве и не тронутое здесь — в корзину и здесь.
            val there = pages.mapTo(HashSet()) { it.getString("id") }
            store.update(id, touch = false) { book ->
                val (left, gone) = book.pages.partition { it.id in there || it.revision == 0L || it.waiting }
                val back = book.trash.filter { it.page.id !in there }
                if (left.isEmpty()) book else book.copy(pages = left, updated = maxOf(book.updated, updated), trash = back + gone.map { Gone(it, System.currentTimeMillis()) }, seen = full.getLong("revision"))
            }
            cover(store, id)
        }
        // Тетради, удалённые на другом устройстве.
        val there = (items + bin).mapTo(HashSet()) { it.getString("id") }
        for (book in store.notebooks.value.values) if (book.created && !book.waiting && book.id !in there && gone(api, book.id)) store.forget(book.id)
    }

    /** Тетради правда больше нет? В списке сервера только пятьсот последних, и отсутствие в нём ещё ничего не значит. */
    private fun gone(api: Api, id: String) = try { api.get("/api/v1/ink/$id"); false } catch (error: ApiException) { if (error.status == 404) true else throw error }

    private fun millis(time: String) = try { OffsetDateTime.parse(time).toInstant().toEpochMilli() } catch (_: Exception) { System.currentTimeMillis() }

    /** Обложка для списка: первый лист тетради или весь черновик. */
    fun cover(store: InkStore, id: String) {
        val book = store[id] ?: return
        val page = book.pages.firstOrNull() ?: return
        val content = store.content(id, page.id) ?: return
        val background = page.pdfPage?.let { index -> try { PdfPages(store.pdf(id)).use { it.picture(index, COVER) } } catch (_: IOException) { null } }
        store.saveCover(id, PagePainter { store.file(id, it) }.picture(page, content, background, book.canvas, COVER))
    }

    /** Лист, который модель не дочитала: каким он был, когда пробовали; [text] — черновик, который сервер уже получил. */
    private class Unread(val edits: Long, val at: Long, val text: String?)
    private val unread = HashMap<String, Unread>()
    /** Не чаще раза в столько пробуем дочитать: модель может быть занята, а бюджет — кончиться до завтра. */
    private const val AGAIN_MS = 15 * 60_000L

    /** Прочитать почерк на изменившихся листах и отдать текст поиску вместе с местами строк. Не вышло — не беда, попробуем позже. */
    private suspend fun read(context: Context, store: InkStore, api: Api) {
        val now = SystemClock.elapsedRealtime()
        val todo = store.notebooks.value.values.filter { it.created && it.shown && it.access >= Access.Edit }
            .flatMap { book -> book.pages.filter { page -> !page.waiting && page.read != page.edits && unread[page.id].let { it == null || it.edits != page.edits.toLong() || now - it.at > AGAIN_MS } }.map { book.id to it } }
        if (todo.isEmpty()) return
        try {
            Handwriting.open().use { reader ->
                for ((id, one) in todo) {
                    val ready = store.ready(id, one.id) ?: continue
                    val page = ready.info; val content = ready.content ?: continue
                    if (page.waiting) continue
                    // Прописи читать незачем: там известно, что написано.
                    val read = if (content.style.template.startsWith(Copybook.PREFIX)) Reading.Read(emptyList(), true) else Reading.lines(context, reader, content.items.filterIsInstance<InkStroke>())
                    val lines = read.lines
                    // Прочитали — заодно научились: теперь известно, где тут какая буква и как он её пишет.
                    if (store[id]?.mine == true) MyHand.study(context, lines.filter { it.exact }.map { it.text to it.strokes })
                    val typed = content.items.mapNotNull { item -> printed(item).takeIf { it.isNotBlank() }?.let { Reading.Line(it.take(2_000), "", item.bounds) } }
                    val all = lines + typed; val text = all.joinToString("\n") { it.text + (if (it.draft.isEmpty()) "" else "\n" + it.draft) }.take(200_000)
                    // Черновик планшета поиску уже отдан, а нового модель так и не сказала — второй раз не пересылаем.
                    val before = unread[page.id]?.takeIf { it.edits == page.edits.toLong() }?.text
                    fun tried(sent: String?) { unread[page.id] = Unread(page.edits.toLong(), SystemClock.elapsedRealtime(), sent) }
                    if (read.whole) unread -= page.id else tried(before)
                    if (!read.whole && before == text) continue
                    val body = JSONObject().put("base_revision", page.revision).put("position", page.position)
                        .put("width", page.width.toDouble()).put("height", page.height.toDouble()).put("paper", page.paper.key)
                        .put("pdf_page", page.pdfPage ?: JSONObject.NULL).put("data", base64(InkCodec.encode(content)))
                        .put("text", text)
                        .put("lines", JSONArray(all.filter { it.text.isNotBlank() }.take(2_000).map { JSONObject().put("t", it.text).put("b", JSONArray(listOf(it.box.left, it.box.top, it.box.width, it.box.height).map { v -> v.toDouble() })) }))
                    val revision = try { api.send("PUT", "/api/v1/ink/$id/pages/${page.id}", body, slow = true).getLong("revision") }
                        catch (error: ApiException) { if (error.status == 409 || error.status == 404) continue else throw error }
                    store.sent(id, ready, revision)
                    // Только теперь: оборвалась отправка — в следующий раз пошлём ещё раз.
                    if (!read.whole) tried(text)
                    if (read.whole) store.update(id, touch = false) { book -> book.copy(pages = book.pages.map { if (it.id == page.id) it.copy(read = page.edits) else it }) }
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: IOException) { throw error }
        catch (error: Exception) { Log.w(TAG, "почерк не прочитан", error) }
    }

    /** Текст, который читать не надо: он напечатан. */
    fun printed(item: InkItem) = when (item) {
        is TextBox -> item.text
        is Card -> "${item.title} ${item.note}".trim()
        is Table -> item.cells.joinToString("\n") { it.joinToString(" | ") }
        is Scheme -> item.nodes.joinToString("\n") { it.text }
        is Graph -> item.curves.joinToString("\n") { it.text }
        else -> ""
    }

    private fun pageOf(o: JSONObject) = PageInfo(o.getString("id"), o.getDouble("position"), o.getDouble("width").toFloat(), o.getDouble("height").toFloat(),
        Paper.of(o.getString("paper")), if (o.isNull("pdf_page")) null else o.getInt("pdf_page"), o.getLong("revision"))

    private fun shrink(picture: Bitmap): Bitmap =
        if (picture.width <= COVER) picture else Bitmap.createScaledBitmap(picture, COVER, (picture.height.toLong() * COVER / picture.width).toInt().coerceAtLeast(1), true)

    /** Обложка, лист для агента: втрое легче PNG, а рукопись читается так же. */
    fun webp(picture: Bitmap) = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, it) }.toByteArray()
    fun png(picture: Bitmap): ByteArray = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    fun base64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    /** Файл PDF становится тетрадью: страница PDF — лист. */
    suspend fun importPdf(context: Context, store: InkStore, title: String, source: File): Notebook = withContext(Dispatchers.IO) {
        PdfPages(source).use { pdf ->
            val pages = List(pdf.count) { PageInfo.blank(it + 1.0, Paper.Blank, height = pdf.height(it, PageInfo.WIDTH)).copy(pdfPage = it) }
            if (pages.isEmpty()) throw IOException("В PDF нет страниц")
            val book = Notebook(java.util.UUID.randomUUID().toString(), title, false, System.currentTimeMillis(), pages, pdf = true)
            // Сначала PDF целиком на своём месте, потом сама тетрадь: оборвалось — её просто нет.
            val target = store.pdf(book.id); val folder = checkNotNull(target.parentFile); val part = File(folder, "source.part")
            try { folder.mkdirs(); source.copyTo(part, overwrite = true); if (!part.renameTo(target)) throw IOException("Не удалось сохранить PDF") }
            catch (error: IOException) { folder.deleteRecursively(); throw IOException("Не удалось сохранить PDF: не хватает места?", error) }
            store.adopt(book)
            pdf.picture(0, COVER)?.let { store.saveCover(book.id, it) }
            book
        }
    }
}
