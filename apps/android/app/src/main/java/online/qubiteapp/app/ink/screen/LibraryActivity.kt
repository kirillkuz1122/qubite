package online.qubiteapp.app.ink.screen

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ui.LocalStylusWrite
import online.qubiteapp.app.ui.StylusRequest
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Shelf
import online.qubiteapp.app.ink.tour.TourOffer
import online.qubiteapp.app.ink.tour.TourSheet
import online.qubiteapp.app.shell.UpdateCard
import online.qubiteapp.app.shell.Updates
import online.qubiteapp.app.ui.Bar
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.DotTitle
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Keep
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.NarrowPitch
import online.qubiteapp.app.ui.Notice
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.SystemBars
import online.qubiteapp.app.ui.WidePitch
import online.qubiteapp.app.ui.sideways

/** «Рисование»: все тетради и черновики. Работает и без сети. */
class LibraryActivity : ComponentActivity() {
    private lateinit var store: InkStore
    private lateinit var settings: InkSettings
    private var problem by mutableStateOf<String?>(null)
    private var importing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = InkStore.of(this); settings = InkSettings.of(this)
        setContent { QubiteTheme { Library() } }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    override fun onResume() {
        super.onResume()
        InkSync.poke(this, (application as QubiteApp).scope, wait = 200)
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            NEW_CANVAS -> create(canvas = true, settings.paper)
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::importPdf)
            Intent.ACTION_VIEW -> intent.data?.let(::importPdf)
        }
    }

    private fun create(canvas: Boolean, paper: Paper) = Shelf.create(this, canvas, paper)

    private fun importPdf(uri: Uri) {
        importing = true
        lifecycleScope.launch {
            val temp = File(cacheDir, "import.pdf")
            try {
                val name = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it) } } ?: throw IOException("Файл не открывается")
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                }
                if (temp.length() > MAX_PDF) throw IOException("PDF больше 80 МБ: разделите его на части")
                val book = InkSync.importPdf(this@LibraryActivity, store, name?.removeSuffix(".pdf")?.trim()?.take(200)?.ifEmpty { null } ?: "PDF", temp)
                EditorActivity.open(this@LibraryActivity, book.id)
            } catch (error: SecurityException) { problem = "Нет доступа к этому файлу. Откройте его через «+» → «Файл PDF»." }
            catch (error: IOException) { problem = error.message ?: "PDF не открывается" }
            finally { temp.delete(); importing = false }
        }
    }

    @Composable
    private fun Library() {
        val c = LocalColors.current
        SystemBars(c.dark)
        val books by store.notebooks.collectAsState()
        val sync by InkSync.state.collectAsState()
        var query by remember { mutableStateOf("") }
        var found by remember { mutableStateOf<Set<String>>(emptySet()) }
        var adding by remember { mutableStateOf(false) }
        var chosen by remember { mutableStateOf<Notebook?>(null) }
        var folder by remember { mutableStateOf("") }
        var kindFilter by remember { mutableStateOf("all") }
        var mine by remember { mutableStateOf(false) }
        /** Папка, которую правят целиком. */
        var place by remember { mutableStateOf<String?>(null) }
        var bin by remember { mutableStateOf(false) }
        var tour by remember { mutableStateOf(false) }
        // Обучение предлагаем один раз; дальше оно ждёт за значком и в «Ещё».
        var offer by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { if (!settings.toured) { delay(OFFER_MS); offer = true } }
        // Рисуют, не заходя на главную, — о новой версии сказать и здесь.
        val news by Updates.state.collectAsState(); var later by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { Updates.check(applicationContext) }
        fun offered(yes: Boolean) { settings.toured = true; offer = false; tour = yes }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::importPdf) }

        // Названия ищем здесь, рукописный текст — на сервере.
        LaunchedEffect(query) {
            found = emptySet()
            val q = query.trim()
            if (q.length < 2) return@LaunchedEffect
            delay(300)
            found = withContext(Dispatchers.IO) {
                try { Api(this@LibraryActivity).get("/api/v1/ink?q=" + URLEncoder.encode(q, "UTF-8")).getJSONArray("items").objects().mapTo(HashSet()) { it.getString("id") } }
                catch (_: IOException) { emptySet() }
            }
        }
        val q = query.trim().lowercase()
        val alive = books.values.filter { !it.deleted }
        val binned = alive.count { it.trashed > 0 }
        val folders = alive.filter { it.shown && it.folder.isNotEmpty() }.map { it.folder }.distinct().sorted()
        val folderCounts = alive.filter { it.shown && !it.service && it.folder.isNotEmpty() }.groupingBy { it.folder }.eachCount()
        if (bin && binned == 0) bin = false
        if (folder.isNotEmpty() && folder !in folders) folder = ""
        val service = alive.filter { it.service && it.shown }.sortedBy { it.title }
        val inRoot = !bin && folder.isEmpty() && q.isEmpty() && kindFilter == "all"
        val shownFolders = if (inRoot) folders else emptyList()
        val filtered = alive.filter {
            (it.trashed > 0) == bin &&
                (bin || !it.service) &&
                (bin || if (q.isNotEmpty() || kindFilter != "all") (folder.isEmpty() || it.folder == folder) else it.folder == folder) &&
                (when (kindFilter) { "books" -> !it.canvas; "canvas" -> it.canvas; else -> true }) &&
                (q.isEmpty() || q in it.title.lowercase() || it.id in found)
        }
        val shown = when {
            bin -> filtered.sortedByDescending { it.trashed }
            settings.librarySort == "title" -> filtered.sortedBy { it.title.lowercase() }
            settings.librarySort == "pages" -> filtered.sortedByDescending { it.pages.size }
            settings.librarySort == "kind" -> filtered.sortedWith(compareBy<Notebook> { it.canvas }.thenByDescending { it.updated })
            else -> filtered.sortedByDescending { it.updated }
        }
        val sorts = listOf("updated" to "По дате", "title" to "По имени", "pages" to "По листам", "kind" to "Умная")
        val scope = rememberCoroutineScope()
        var stylusReq by remember { mutableStateOf<StylusRequest?>(null) }
        var stylusText by remember { mutableStateOf("") }
        var stylusHand by remember { mutableStateOf<HandWriting?>(null) }
        var stylusCleared by remember { mutableIntStateOf(0) }
        fun openStylus(req: StylusRequest) {
            stylusReq = req
            stylusText = req.text
            stylusHand = HandWriting(this@LibraryActivity, scope) { next -> stylusText = next; req.onApply(next) }
        }
        fun closeStylus() {
            val req = stylusReq
            scope.launch {
                stylusHand?.settle()
                if (req != null) req.onApply(stylusText)
                stylusHand = null
                stylusReq = null
                stylusCleared++
            }
        }

        CompositionLocalProvider(LocalStylusWrite provides ::openStylus) {
        BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
            val wide = maxWidth >= 900.dp
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = if (wide) 40.dp else 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    DotTitle("РИСОВАНИЕ", c.ink, if (wide) WidePitch else NarrowPitch)
                    Spacer(Modifier.weight(1f))
                    IconButton(DotIcons.Back, "Назад в Qubite", { finish() })
                }
                QText(
                    when {
                        importing -> "открываю PDF…"
                        sync == InkSync.State.SignedOut -> "войдите в Qubite, и рисунки будут видны на компьютере"
                        sync == InkSync.State.Offline -> "нет сети: всё сохраняется здесь и отправится само"
                        sync == InkSync.State.Busy -> "обмениваюсь с компьютером…"
                        sync == InkSync.State.Error -> "часть рисунков ещё не отправлена, попробую снова"
                        else -> "тетради и черновики · видны на компьютере"
                    } + " · версия ${BuildConfig.VERSION_NAME}",
                    QText.small, c.mute, Modifier.padding(top = 8.dp, bottom = 24.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    QField(query, { query = it }, "Поиск по названию и почерку", Modifier.weight(1f, fill = false).widthIn(max = 460.dp).fillMaxWidth(), action = ImeAction.Search)
                    IconButton(if (settings.libraryList) DotIcons.Sheets else DotIcons.Paper, if (settings.libraryList) "Показать сеткой" else "Показать списком", { settings.libraryList = !settings.libraryList })
                    QButton("Новый рисунок", { adding = true }, kind = ButtonKind.Fill)
                    if (service.isNotEmpty()) IconButton(DotIcons.Star, "Мой почерк и библиотека", { mine = true })
                    IconButton(DotIcons.Learn, "Как это работает", { offered(true) })
                }
                problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(top = 12.dp)) }
                Row(Modifier.padding(top = 12.dp).sideways(c.bg), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (folder.isNotEmpty() && !bin) {
                        Chip("← Все папки", false) { folder = "" }
                        Chip(folder, true) { place = folder }
                    }
                    Chip("Все", !bin && kindFilter == "all") { bin = false; kindFilter = "all" }
                    Chip("Тетради", !bin && kindFilter == "books") { bin = false; kindFilter = "books" }
                    Chip("Черновики", !bin && kindFilter == "canvas") { bin = false; kindFilter = "canvas" }
                    if (binned > 0) Chip("Корзина: $binned", bin) { bin = true }
                    val sortNow = sorts.firstOrNull { it.first == settings.librarySort } ?: sorts.first()
                    if (!bin) Chip("Сорт.: ${sortNow.second}", false) {
                        val next = (sorts.indexOfFirst { it.first == sortNow.first } + 1) % sorts.size
                        settings.librarySort = sorts[next].first
                    }
                }
                if (shown.isEmpty() && shownFolders.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        DotIcon(DotIcons.Ink, c.orange, 56.dp)
                        QText(if (q.isEmpty()) "Здесь будут ваши конспекты" else "Ничего не нашлось", QText.body, c.mute)
                        if (q.isEmpty()) QButton("Начать тетрадь", { create(false, settings.paper) }, kind = ButtonKind.Fill)
                    }
                } else if (settings.libraryList) LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 16.dp, bottom = 40.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listItems(shownFolders, key = { "folder:$it" }) { name ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                SheetRow(DotIcons.Folder, name, "Файлов: ${folderCounts[name] ?: 0}", { folder = name }, tint = c.orange)
                            }
                            IconButton(DotIcons.More, "Папка «$name»", { place = name })
                        }
                    }
                    listItems(shown, key = { it.id }) { book ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                SheetRow(
                                    if (book.canvas) DotIcons.Canvas else DotIcons.Paper,
                                    book.title,
                                    whenChanged(book) + (if (book.canvas) " · черновик" else " · ${book.pages.size} л.") + if (book.folder.isEmpty()) "" else " · ${book.folder}",
                                    { if (book.trashed > 0) chosen = book else EditorActivity.open(this@LibraryActivity, book.id) },
                                )
                            }
                            IconButton(DotIcons.More, "Название, папка и корзина", { chosen = book })
                        }
                    }
                } else LazyVerticalGrid(
                    GridCells.Adaptive(if (wide) 190.dp else 148.dp), Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 24.dp, bottom = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    items(shownFolders, key = { "folder:$it" }) { name ->
                        FolderCard(name, folderCounts[name] ?: 0, { folder = name }, { place = name })
                    }
                    items(shown, key = { it.id }) { Cover(it, { if (it.trashed > 0) chosen = it else EditorActivity.open(this@LibraryActivity, it.id) }, { chosen = it }) }
                }
            }

            Keep(offer) { Bar(Modifier.navigationBarsPadding().padding(16.dp)) { TourOffer({ offered(true) }) { offered(false) } } }
            Keep(!later && !offer && news.update != null) { Notice({ later = true }) { UpdateCard(news, { Updates.install(application as QubiteApp) }) { later = true } } }
            Keep(tour) { TourSheet(this@LibraryActivity, settings, wide) { tour = false } }
            Keep(adding) { Sheet("Новый рисунок", { adding = false }, wide) {
                var paper by remember { mutableStateOf(settings.paper) }
                Segmented(Paper.entries.map { it to it.title }, paper, { paper = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                SheetRow(DotIcons.Paper, "Тетрадь", "Листы A4 один за другим", { adding = false; create(false, paper) })
                SheetRow(DotIcons.Canvas, "Черновик без краёв", "Место не кончается ни в одну сторону", { adding = false; create(true, paper) })
                SheetRow(DotIcons.Upload, "Файл PDF", "Писать поверх задачника или учебника", { adding = false; pick.launch(arrayOf("application/pdf")) })
            } }
            // Прописи и библиотека среди рисунков только отвлекают — им своё место.
            Keep(mine) { Sheet("Моё", { mine = false }, wide) {
                val known by produceState<Int?>(null) { value = withContext(MyHand.shade) { MyHand.knows(this@LibraryActivity).letters } }
                for (book in service) {
                    val isCopy = book.title == Copybook.TITLE
                    val subtitle = when {
                        !isCopy -> "Рисунки, которые вы сохранили звёздочкой"
                        (known ?: 0) >= 20 -> "Почерк уже изучен (${known}/33 букв)"
                        else -> "Прописи: по ним программа знает вашу руку"
                    }
                    SheetRow(if (isCopy) DotIcons.Ink else DotIcons.Star, book.title, subtitle, { mine = false; EditorActivity.open(this@LibraryActivity, book.id) })
                }
            } }
            // Папка — это имя у рисунков: правятся они сами, чужие не трогаем.
            Keep(place) { old -> Sheet("Папка", { place = null }, wide) {
                var name by remember(old) { mutableStateOf(old) }
                val inside = alive.filter { it.shown && it.mine && it.folder == old }.map { it.id }
                fun move(to: String) { inside.forEach { Shelf.move(this@LibraryActivity, it, to) }; folder = to; place = null }
                QField(name, { name = it }, "Название папки", Modifier.fillMaxWidth(), onAction = { if (name.isNotBlank()) move(name.trim()) })
                Spacer(Modifier.height(12.dp))
                QButton("Сохранить", { move(name.trim()) }, kind = ButtonKind.Fill, enabled = name.isNotBlank())
                Spacer(Modifier.height(8.dp))
                SheetRow(DotIcons.Folder, "Убрать папку", "Рисунки останутся, просто без папки", { move("") })
                SheetRow(DotIcons.Trash, "В корзину вместе с рисунками", "Вернуть их можно 30 дней", { inside.forEach { Shelf.delete(this@LibraryActivity, it) }; folder = ""; place = null }, tint = c.redInk)
            } }
            Keep(chosen) { book ->
                var name by remember(book.id) { mutableStateOf(book.title) }
                var place by remember(book.id) { mutableStateOf(book.folder) }
                var sure by remember(book.id) { mutableStateOf(false) }
                fun save() {
                    Shelf.rename(this@LibraryActivity, book.id, name)
                    if (place.trim() != book.folder) Shelf.move(this@LibraryActivity, book.id, place)
                    chosen = null
                }
                if (book.trashed > 0) Sheet("В корзине", { chosen = null }, wide) {
                    QText("«${book.title}» ждёт здесь 30 дней, потом удалится сам.", QText.body, c.ink, Modifier.padding(bottom = 16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Вернуть", { Shelf.restore(this@LibraryActivity, book.id); chosen = null }, kind = ButtonKind.Fill)
                        QButton(if (sure) "Точно насовсем?" else "Удалить насовсем", { if (!sure) sure = true else { Shelf.delete(this@LibraryActivity, book.id); chosen = null } })
                    }
                } else if (!book.mine) Sheet("Вам открыли", { chosen = null }, wide) {
                    QText("«${book.title}» — тетрадь другого человека. Уберёте у себя — у него она останется.", QText.body, c.ink, Modifier.padding(bottom = 16.dp))
                    QButton("Убрать у себя", { Shelf.delete(this@LibraryActivity, book.id); chosen = null })
                } else Sheet("Рисунок", { chosen = null }, wide) {
                    QField(name, { name = it }, "Название", Modifier.fillMaxWidth(), onAction = ::save)
                    Spacer(Modifier.height(8.dp))
                    QField(place, { place = it }, "Папка: без папки", Modifier.fillMaxWidth(), onAction = ::save)
                    if (folders.isNotEmpty()) Row(Modifier.padding(top = 8.dp).sideways(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (one in folders) Chip(one, place == one) { place = if (place == one) "" else one }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Сохранить", ::save, kind = ButtonKind.Fill)
                        if (book.folder.isNotEmpty()) QButton("Убрать из папки", { place = ""; save() })
                        QButton("В корзину", { Shelf.delete(this@LibraryActivity, book.id); chosen = null })
                    }
                    Spacer(Modifier.height(8.dp))
                    ShareRow(this@LibraryActivity, book)
                }
            }
            val writing = stylusHand
            if (writing != null) Bar(Modifier.widthIn(max = 760.dp).navigationBarsPadding().padding(8.dp)) {
                HandPanel(
                    writing = writing,
                    onKeyboard = { stylusHand = null; stylusReq = null },
                    onSend = ::closeStylus,
                    onClose = { stylusHand = null; stylusReq = null },
                    cleared = stylusCleared,
                    narrow = true,
                    text = stylusText,
                    sendLabel = "Готово",
                )
            }
        }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun FolderCard(name: String, count: Int, open: () -> Unit, more: () -> Unit) {
        val c = LocalColors.current
        val shape = RoundedCornerShape(10.dp)
        Column(
            Modifier.clip(shape)
                .combinedClickable(onLongClick = more, onLongClickLabel = "Настройки папки", onClick = open)
                .semantics { contentDescription = "Папка $name" },
        ) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(.78f).clip(shape).background(c.panel).border(1.dp, c.line, shape),
                contentAlignment = Alignment.Center,
            ) {
                DotIcon(DotIcons.Folder, c.orange, 48.dp)
            }
            Row(Modifier.padding(top = 8.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QText(name, QText.ui, c.ink, maxLines = 1)
                    QText("Папка · $count", QText.micro, c.mute, maxLines = 1)
                }
                IconButton(DotIcons.More, "Папка «$name»", more)
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun Cover(book: Notebook, open: () -> Unit, more: () -> Unit) {
        val c = LocalColors.current
        val shape = RoundedCornerShape(10.dp)
        val covers by store.covers.collectAsState()
        val picture by produceState<ImageBitmap?>(null, book.id, covers) {
            value = withContext(Dispatchers.IO) { store.cover(book.id).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }
        }
        Column(Modifier.clip(shape).combinedClickable(onLongClick = more, onLongClickLabel = "Название, папка и корзина", onClick = open).semantics { contentDescription = book.title }) {
            Box(Modifier.fillMaxWidth().aspectRatio(.78f).clip(shape).background(Color(0xFFFFFCF6)).border(1.dp, c.line, shape), contentAlignment = Alignment.Center) {
                val image = picture
                if (image != null) Image(image, null, Modifier.fillMaxSize(), alignment = Alignment.TopCenter, contentScale = if (book.canvas) ContentScale.Fit else ContentScale.Crop)
                else DotIcon(if (book.canvas) DotIcons.Canvas else DotIcons.Paper, Color(0xFF968D82), 32.dp)
            }
            Row(Modifier.padding(top = 8.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QText(book.title, QText.ui, c.ink, maxLines = 1)
                    QText(whenChanged(book) + (if (book.canvas) " · черновик" else " · ${book.pages.size} л.") + if (book.folder.isEmpty()) "" else " · ${book.folder}", QText.micro, c.mute, maxLines = 1)
                }
                IconButton(DotIcons.More, "Название, папка и корзина", more)
            }
        }
    }

    private fun whenChanged(book: Notebook): String {
        val time = Instant.ofEpochMilli(book.updated).atZone(ZoneId.systemDefault())
        return if (time.toLocalDate() == LocalDate.now()) time.format(DateTimeFormatter.ofPattern("HH:mm")) else time.format(DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("ru")))
    }

    companion object {
        private const val MAX_PDF = 80L * 1024 * 1024
        /** Сначала человек видит сам раздел, потом приглашение. */
        private const val OFFER_MS = 900L
        /** Сразу новый черновик: значок на рабочем столе и виджет. */
        const val NEW_CANVAS = "online.qubiteapp.app.NEW_CANVAS"
    }
}
