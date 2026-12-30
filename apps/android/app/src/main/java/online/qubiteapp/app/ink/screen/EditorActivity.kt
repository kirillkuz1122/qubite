package online.qubiteapp.app.ink.screen

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.dev.GestureTape
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.sync.Board
import online.qubiteapp.app.ink.sync.Comments
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Live
import online.qubiteapp.app.ink.tour.Topics
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.PdfPages
import online.qubiteapp.app.ink.view.Pictures
import online.qubiteapp.app.ink.view.Sticker
import online.qubiteapp.app.ink.view.insertPicture
import online.qubiteapp.app.ink.view.insertSticker
import online.qubiteapp.app.shell.NoteWidget
import online.qubiteapp.app.ui.QubiteTheme

/** Открытая тетрадь или черновик. */
class EditorActivity : ComponentActivity() {
    private lateinit var store: InkStore
    lateinit var doc: InkDocument
        private set
    lateinit var view: InkView
        private set
    /** Те, кто сейчас рисует в этой же тетради. */
    lateinit var live: Live
        private set
    lateinit var comments: Comments
        private set
    /** Карточки Qubite на листах. */
    lateinit var board: Board
        private set
    private var pdf: PdfPages? = null
    /** Что пробуют в обучении: лист для этого временный и никуда не уходит. */
    private val topic by lazy { intent.getStringExtra(TOPIC)?.let(Topics::of) }
    var broken by mutableStateOf(false)
        private set
    /** Свои основы листов, свежие — первыми. */
    var templates by mutableStateOf<List<File>>(emptyList())
        private set

    private val gallery = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) addPicture(uri) }
    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { done -> if (done) addPicture(Uri.fromFile(photo())) }
    private val base = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) addTemplate(uri) }
    private var basePage: String? = null
    private var baseAsPhoto = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = if (topic == null) InkStore.of(this) else InkStore.spare(this)
        val id = if (topic == null) intent.getStringExtra(ID) else store.create("Проба", false, Paper.Grid).id
        val settings = if (topic == null) InkSettings.of(this) else InkSettings.spare(this)
        var book = id?.let { store[it] }
        if (book == null || book.deleted) {
            // Рисунок из документа, который сюда ещё не приехал с сервера.
            if (id != null) fetch(id) else finish()
            return
        }
        if (book.pages.isEmpty()) book = store.update(book.id) { it.copy(pages = listOf(PageInfo.blank(1.0, settings.paper))) } ?: return finish()
        val app = application as QubiteApp
        doc = InkDocument(store, book.id, app.scope) { if (topic == null) InkSync.poke(app, app.scope) }
        view = InkView(this, doc, settings, lifecycleScope)
        live = Live(this, doc, lifecycleScope, view::near)
        comments = Comments(this, book.id); board = Board(this, doc)
        lifecycleScope.launch { live.talked.collect { if (it > 0 && comments.load() != null) { delay(2_000); comments.load() } } }
        readTemplates()
        if (topic == null) LessonService.rescue(app, book.id)
        setContent { QubiteTheme { EditorScreen(this, store, doc, view, settings, topic) } }
        lifecycleScope.launch {
            // Обычно PDF уже здесь, а если ещё едет с сервера — фон встанет под листы, когда приедет.
            store.notebooks.first { it[book.id]?.pdf == true && store.pdf(book.id).exists() }
            try {
                pdf = withContext(Dispatchers.IO) { PdfPages(store.pdf(book.id)) }
                view.pdf = pdf
            } catch (error: IOException) { Toast.makeText(this@EditorActivity, "PDF этой тетради не открывается", Toast.LENGTH_LONG).show() }
        }
        val aim = intent.getStringExtra(PAGE)
        lifecycleScope.launch {
            doc.load(doc.pages.indexOfFirst { it.info.id == aim }.coerceAtLeast(0)); broken = doc.pages.any { it.broken }
            // Дело могли сделать на сайте, документ — переименовать: сразу, после возвращения с сайта и раз в минуту.
            repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { board.refresh(); doc.fade(); delay(BOARD_MS) } }
        }
        // Пришли из поиска: показать лист и место на нём.
        if (aim != null && savedInstanceState == null) view.reveal(aim, intent.getFloatArrayExtra(AT)?.takeIf { it.size == 4 }?.let { Box(it[0], it[1], it[0] + it[2], it[1] + it[3]) })
        lifecycleScope.launch { store.outsideChanges.collect { change ->
            if (change.notebook == book.id && store[book.id]?.pages?.any { it.id == change.info.id } == true) doc.receive(change)
        } }
        lifecycleScope.launch { store.notebooks.map { all -> all[book.id]?.pages?.map { it.id } }.distinctUntilChanged().collect { doc.agree() } }
    }

    // ------------------------------------------------------------ картинки и основы листов

    fun pickPicture() = gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    private fun photo() = File(File(cacheDir, "share").apply { mkdirs() }, "photo.jpg")
    fun takePhoto() = try { camera.launch(FileProvider.getUriForFile(this, "$packageName.files", photo())) } catch (_: ActivityNotFoundException) { say("Нет приложения камеры") }

    private fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun addPicture(uri: Uri) {
        if (!::view.isInitialized) return
        lifecycleScope.launch {
            try {
                val (name, w, h) = withContext(Dispatchers.IO) { Pictures.import(this@EditorActivity, uri, doc.files) }
                doc.attached(name); view.insertPicture(name, w, h)
            } catch (error: IOException) { say(error.message ?: "Картинка не открывается") }
        }
    }

    fun stick(sticker: Sticker) {
        val settings = InkSettings.of(this); settings.stickers = (listOf(sticker.name) + settings.stickers.filter { it != sticker.name }).take(12)
        lifecycleScope.launch {
            try { val file = withContext(Dispatchers.IO) { sticker.save(doc.files) }; doc.attached(file); view.insertSticker(file, sticker.width, sticker.height) }
            catch (error: IOException) { say("Наклейка не сохранилась: ${error.message}") }
        }
    }

    /** Ссылка из буфера обмена, если там ссылка. */
    fun copiedLink(): String? {
        val board = getSystemService(ClipboardManager::class.java)
        if (board.primaryClipDescription?.hasMimeType("text/*") != true) return null
        return board.primaryClip?.getItemAt(0)?.text?.toString()?.trim()?.takeIf { it.startsWith("http") && ' ' !in it }
    }

    private fun readTemplates() { templates = store.bases.listFiles { file -> file.extension == "jpg" || file.extension == "png" }.orEmpty().sortedByDescending { it.lastModified() } }
    fun pickTemplate(page: DocPage) { basePage = page.info.id; baseAsPhoto = false; base.launch(arrayOf("image/*", "application/pdf")) }
    fun pickPhotoPage(page: DocPage) { basePage = page.info.id; baseAsPhoto = true; base.launch(arrayOf("image/*")) }

    private fun addTemplate(uri: Uri) {
        val asPhoto = baseAsPhoto
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) {
                    if (contentResolver.getType(uri) != "application/pdf") Pictures.import(this@EditorActivity, uri, store.bases).first
                    else {
                        val temp = File(cacheDir, "base.pdf")
                        try {
                            contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it) } } ?: throw IOException("Файл не открывается")
                            val picture = PdfPages(temp).use { it.picture(0, 2_000) } ?: throw IOException("В PDF нет страниц")
                            Pictures.save(picture.copy(Bitmap.Config.ARGB_8888, false).apply { setHasAlpha(false) }, store.bases).first
                        } finally { temp.delete() }
                    }
                }
                readTemplates()
                doc.page(basePage.orEmpty())?.let {
                    val file = File(store.bases, name)
                    if (asPhoto) usePhotoPage(it, file) else useTemplate(it, file)
                }
            } catch (error: IOException) { say(error.message ?: "Файл не открывается") }
        }
    }

    /** Основа ложится под рисунок; лист принимает её пропорции, своя разлиновка на нём не нужна. */
    fun useTemplate(page: DocPage, file: File) {
        val content = page.content ?: return
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) {
                val copy = File(doc.files.apply { mkdirs() }, file.name)
                if (!copy.exists()) file.copyTo(copy)
                Pictures.size(copy)
            } ?: return@launch
            doc.attached(file.name)
            doc.reshape(page) { it.copy(paper = Paper.Blank, height = if (doc.canvas) it.height else it.width * size.second / size.first) }
            doc.edit(page, (page.content ?: content).let { it.with(style = it.style.copy(template = file.name)) })
        }
    }

    /** Фото вместо страницы: без наложения умножением и без сетки — как обложка или готовый фон. */
    private fun usePhotoPage(page: DocPage, file: File) {
        val content = page.content ?: return
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) {
                val copy = File(doc.files.apply { mkdirs() }, file.name)
                if (!copy.exists()) file.copyTo(copy)
                Pictures.size(copy)
            } ?: return@launch
            doc.attached(file.name)
            doc.reshape(page) { it.copy(paper = Paper.Blank, height = if (doc.canvas) it.height else it.width * size.second / size.first) }
            doc.edit(page, (page.content ?: content).let { it.with(style = it.style.copy(template = PagePainter.PHOTO + file.name)) })
        }
    }

    /** Сохранить текущий лист картинкой в общую полку основ («Своя основа»). */
    fun saveAsTemplate(page: DocPage) {
        val content = page.content ?: return
        val info = page.info
        val bg = page.picture
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val shot = PagePainter { doc.file(it) }.picture(info, content, bg, canvasKind = false, pixels = 1_400)
                    try { Pictures.save(shot, store.bases) } finally { shot.recycle() }
                }
                readTemplates()
                say("Лист сохранён в «Своя основа»")
            } catch (error: IOException) { say(error.message ?: "Не удалось сохранить шаблон") }
        }
    }

    private fun fetch(id: String) {
        val app = application as QubiteApp
        Toast.makeText(this, "Загружаю рисунок…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            InkSync.run(app)
            finish()
            if (store[id]?.deleted == false) open(this@EditorActivity, id)
            else Toast.makeText(app, "Рисунка здесь пока нет: нужна сеть", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::view.isInitialized || topic != null) return
        view.record = if (InkSettings.of(this).tapes) GestureTape(application as QubiteApp, resources.displayMetrics.density) else null
        live.start()
        // Сколько комментариев ждут ответа — видно на кнопке; нет сети — кнопка просто без числа.
        if (store[doc.id]?.created == true) lifecycleScope.launch { comments.load() }
    }

    override fun onStop() {
        super.onStop()
        if (!::view.isInitialized) return
        view.finish(); view.record?.flush()
        // Смотреть, как рисует программа, уже некому: пусть остальное ляжет сразу.
        view.stage.rush()
        live.stop()
        if (topic != null) return
        val saved = doc.flush(); val id = doc.id
        // Обложка — сразу и без сети: в списке должен быть виден сам рисунок.
        (application as QubiteApp).scope.launch(Dispatchers.IO) {
            saved.join()
            try { InkSync.cover(store, id) } catch (error: IOException) { Log.w("Qubite", "обложка", error) }
            NoteWidget.refresh(applicationContext)
        }
        InkSync.poke(this, (application as QubiteApp).scope, wait = 1_000)
        // Приложение могут закрыть раньше, чем уйдёт запрос: дошлёт планировщик.
        InkSync.later(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        pdf?.close()
    }

    companion object {
        private const val ID = "id"
        private const val PAGE = "page"
        private const val AT = "at"
        private const val TOPIC = "topic"
        private const val BOARD_MS = 60_000L
        /** [page] и [at] (x, y, ширина, высота) — куда смотреть. */
        fun intent(context: Context, id: String, page: String? = null, at: FloatArray? = null): Intent = Intent(context, EditorActivity::class.java).putExtra(ID, id).putExtra(PAGE, page).putExtra(AT, at)
        fun open(context: Context, id: String, page: String? = null, at: FloatArray? = null) = context.startActivity(intent(context, id, page, at))
        /** Попробовать умение [topic] из обучения на отдельном листе. */
        fun practice(context: Context, topic: String): Intent = Intent(context, EditorActivity::class.java).putExtra(TOPIC, topic)
    }
}
