package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.File
import java.util.UUID
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Box as Area
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Stamps
import online.qubiteapp.app.ink.sync.Board
import online.qubiteapp.app.ink.sync.WebPage
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ink.view.insertPicture
import org.json.JSONObject
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.Pictures
import online.qubiteapp.app.ink.view.Sticker
import online.qubiteapp.app.ink.view.Stickers
import online.qubiteapp.app.ink.view.insertCard
import online.qubiteapp.app.ink.view.insertItems
import online.qubiteapp.app.ink.view.insertMates
import online.qubiteapp.app.ink.view.insertTable
import online.qubiteapp.app.ink.view.newScheme
import online.qubiteapp.app.ink.view.paste
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Loader
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.sideways

enum class InsertStep { Menu, Stickers, Qubite, Graph, Table, Link, Library, Drawing, AiImage }

/** «Вставить»: фото, картинка ИИ, наклейки, дела и документы из Qubite, таблица, ссылка или видео, свой рисунок из библиотеки, скопированное. */
@Composable
fun InsertPanel(activity: EditorActivity, view: InkView, start: InsertStep, scribe: () -> Unit, close: () -> Unit) {
    var step by remember(start) { mutableStateOf(start) }
    val title = when (step) { InsertStep.Menu -> "Вставить"; InsertStep.Stickers -> "Наклейки"; InsertStep.Qubite -> "Из Qubite"; InsertStep.Graph -> "График по формуле"; InsertStep.Table -> "Таблица"; InsertStep.Link -> "Ссылка или видео"; InsertStep.Library -> "Мои рисунки"; InsertStep.Drawing -> "Рисунок"; InsertStep.AiImage -> "Картинка (ИИ)" }
    var drawing by remember { mutableStateOf("") }
    Pane(title, when (step) { InsertStep.Menu -> null; InsertStep.Drawing -> ({ step = InsertStep.Library }); else -> ({ step = InsertStep.Menu }) }) {
        when (step) {
            InsertStep.Menu -> {
                SheetRow(DotIcons.Photo, "Фото или картинка", "Из галереи и файлов", { close(); activity.pickPicture() })
                SheetRow(DotIcons.Camera, "Снять камерой", "Доска, страница учебника, опыт", { close(); activity.takePhoto() })
                SheetRow(DotIcons.Palette, "Картинка (ИИ)", "Бесплатная генерация через DS Free (~50–70 с)", { step = InsertStep.AiImage })
                SheetRow(DotIcons.Sticker, "Наклейки и украшения", "Помощники, пометки, бумажки, ленты, рамки", { step = InsertStep.Stickers })
                SheetRow(DotIcons.Home, "Из Qubite", "Дело, документ, проект, событие или другой рисунок", { step = InsertStep.Qubite })
                SheetRow(DotIcons.Ink, "Моим почерком", "Планшет напишет ваш текст или конспект по теме", { close(); scribe() })
                SheetRow(DotIcons.Graph, "График по формуле", "Числа в ней можно двигать", { step = InsertStep.Graph })
                SheetRow(DotIcons.Group, "Схема", "Блоки и стрелки, которые тянутся следом", { close(); view.newScheme() })
                SheetRow(DotIcons.Table, "Таблица", "Писать в клетках от руки или печатать", { step = InsertStep.Table })
                SheetRow(DotIcons.Link, "Ссылка или видео", "Карточка с названием и картинкой", { step = InsertStep.Link })
                SheetRow(DotIcons.Star, "Из моей библиотеки", "Рисунки, которые вы сохранили", { step = InsertStep.Library })
                SheetRow(DotIcons.Paste, "Вставить скопированное", "Или разведите три пальца на листе", { close(); view.paste() })
            }
            InsertStep.Stickers -> StickerGrid(InkSettings.of(activity).stickers) { close(); activity.stick(it) }
            InsertStep.Qubite -> FromQubite(activity.board) { close(); view.insertMates(it) }
            InsertStep.Graph -> NewGraph(view, close)
            InsertStep.Table -> NewTable { rows, columns -> close(); view.insertTable(rows, columns) }
            InsertStep.Link -> NewLink(activity, view, close)
            InsertStep.Library -> Library(view, { drawing = it; step = InsertStep.Drawing }, close)
            InsertStep.Drawing -> SavedDrawing(drawing) { step = InsertStep.Library }
            InsertStep.AiImage -> NewAiImage(activity, view, close)
        }
    }
}

/** Наклейки по разделам, сверху — недавние ([recent]). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StickerGrid(recent: List<String>, put: (Sticker) -> Unit) {
    val context = LocalContext.current
    val groups by produceState(emptyList<Stickers.Group>()) { value = withContext(Dispatchers.IO) { Stickers.groups(context) } }
    val all = remember(groups, recent) { val known = groups.flatMap { it.all }.associateBy { it.name }; (if (recent.isEmpty()) emptyList() else listOf(Stickers.Group("Недавние", recent.mapNotNull(known::get)))) + groups }
    var chosen by remember { mutableStateOf<String?>(null) }
    val shown = all.firstOrNull { it.title == chosen } ?: all.firstOrNull() ?: return Loader(modifier = Modifier.padding(16.dp))
    // Разделы — все на виду: за краем ряда их не ищут.
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) { for (group in all) Chip(group.title, group === shown) { chosen = group.title } }
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().padding(top = 8.dp).height(LIST + 40.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(shown.all, key = { it.name }) { one ->
            val picture by produceState<Bitmap?>(null, one) { value = withContext(Dispatchers.IO) { Stickers.preview(one) } }
            Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { put(one) }.semantics { contentDescription = one.title }.padding(8.dp), contentAlignment = Alignment.Center) {
                picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            }
        }
    }
}

/** Выбрать, что из Qubite лежит на этом листе: можно сразу несколько. */
@Composable
private fun FromQubite(board: Board, put: (List<Card>) -> Unit) {
    val c = LocalColors.current
    var words by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf<Mate.Kind?>(null) }
    var found by remember { mutableStateOf<Board.Found?>(null) }
    val chosen = remember { mutableStateListOf<Card>() }
    LaunchedEffect(words, kind) { if (found != null) delay(TYPING_MS); found = board.find(words, kind) }
    QField(words, { words = it }, "Найти по названию", Modifier.fillMaxWidth(), action = ImeAction.Search)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp).sideways(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((one, title) in KINDS) Chip(title, kind == one) { kind = one }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(LIST).verticalScroll(rememberScrollState())) {
        val now = found
        if (now == null) Loader(modifier = Modifier.padding(16.dp))
        else {
            if (now.offline) QText("Нет связи с Qubite. Пока можно положить только рисунки.", QText.small, c.mute, Modifier.padding(8.dp))
            else if (now.cards.isEmpty()) QText(if (words.isBlank()) "Здесь пока пусто." else "Ничего не нашлось.", QText.small, c.mute, Modifier.padding(8.dp))
            for (card in now.cards) card.mate?.let { mate ->
                val on = chosen.any { it.mate?.id == mate.id }
                MateRow(card, mate, on) { if (on) chosen.removeAll { it.mate?.id == mate.id } else chosen += card }
            }
        }
    }
    QButton(if (chosen.size > 1) "Положить на лист: ${chosen.size}" else "Положить на лист", { put(chosen.toList()) }, Modifier.fillMaxWidth(), ButtonKind.Fill, enabled = chosen.isNotEmpty())
}

@Composable
private fun MateRow(card: Card, mate: Mate, on: Boolean, pick: () -> Unit) {
    val c = LocalColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(8.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Checkbox, onClick = pick).semantics { selected = on }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DotIcon(when (mate.kind) { Mate.Kind.Doc -> DotIcons.Docs; Mate.Kind.Event -> DotIcons.Calendar; Mate.Kind.Ink -> DotIcons.Ink; Mate.Kind.Project -> DotIcons.Folder; Mate.Kind.Task -> DotIcons.Planner }, c.mute)
        Column(Modifier.weight(1f)) {
            QText(card.title, QText.ui, c.ink, maxLines = 2)
            QText("${mate.kind.title} · ${mate.line(card.note)}", QText.micro, if (mate.late()) c.redInk else c.mute, maxLines = 1)
        }
        if (on) DotIcon(DotIcons.Check, c.orange)
    }
}

private val KINDS = listOf(null to "Всё", Mate.Kind.Task to "Дела", Mate.Kind.Doc to "Документы", Mate.Kind.Project to "Проекты", Mate.Kind.Event to "События", Mate.Kind.Ink to "Рисунки")
private val LIST = 320.dp
/** Пауза после буквы, прежде чем искать. */
private const val TYPING_MS = 250L

@Composable
private fun NewTable(make: (Int, Int) -> Unit) {
    var rows by remember { mutableIntStateOf(4) }
    var columns by remember { mutableIntStateOf(3) }
    Count("Строк", rows, 1..30) { rows = it }
    Count("Столбцов", columns, 1..12) { columns = it }
    QButton("Вставить таблицу", { make(rows, columns) }, Modifier.fillMaxWidth().padding(top = 12.dp), ButtonKind.Fill)
}

/** Число с кнопками «меньше» и «больше». */
@Composable
fun Count(label: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    val c = LocalColors.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        QText(label, QText.ui, c.ink, Modifier.weight(1f))
        IconButton(DotIcons.Minus, "$label: меньше", { change(value - 1) }, enabled = value > range.first)
        Box(Modifier.width(40.dp), contentAlignment = Alignment.Center) { QText("$value", QText.ui, c.ink) }
        IconButton(DotIcons.Plus, "$label: больше", { change(value + 1) }, enabled = value < range.last)
    }
}

@Composable
private fun NewLink(activity: EditorActivity, view: InkView, close: () -> Unit) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(activity.copiedLink().orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    fun add() {
        val url = WebPage.url(text)
        if (url == null) { problem = true; return }
        busy = true
        scope.launch {
            val (page, file) = withContext(Dispatchers.IO) { WebPage.read(url).let { it to it.picture?.let { picture -> try { Pictures.save(picture, view.doc.files).first } catch (_: java.io.IOException) { null } } } }
            file?.let(view.doc::attached)
            close()
            view.insertCard(page.url, page.title, page.note, file.orEmpty(), page.film)
        }
    }
    QField(text, { text = it; problem = false }, "Адрес: https://…", Modifier.fillMaxWidth(), action = ImeAction.Done, onAction = ::add)
    QText(if (problem) "Это не похоже на ссылку." else "Название и картинку возьму со страницы. Видео откроется по нажатию.", QText.small, if (problem) c.redInk else c.mute, Modifier.padding(vertical = 12.dp))
    QButton(if (busy) "Открываю страницу…" else "Вставить", ::add, Modifier.fillMaxWidth(), ButtonKind.Fill, enabled = !busy && text.isNotBlank())
}

/** Рисунок из библиотеки: его лист, имя с полкой и как он выглядит. */
private class Saved(val page: PageInfo, val label: Stamps.Label, val picture: Bitmap?)

/** Библиотека своих рисунков: коснулись — вставили; «⋯» у рисунка или долгое нажатие — назвать, переложить, поправить, убрать. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Library(view: InkView, edit: (String) -> Unit, close: () -> Unit) {
    val c = LocalColors.current; val context = LocalContext.current; val scope = rememberCoroutineScope()
    val books by InkStore.of(context).notebooks.collectAsState()
    val pages = books[Stamps.id(context)]?.takeIf { !it.deleted }?.pages.orEmpty().sortedByDescending { it.position }
    if (pages.isEmpty()) { QText("Пока пусто. Обведите рисунок лассо и нажмите звёздочку — он появится здесь.", QText.small, c.mute); return }
    val all by produceState<List<Saved>?>(null, pages) { value = withContext(Dispatchers.Default) { pages.map { saved(context, it) } } }
    var shelf by remember { mutableStateOf("") }; var words by remember { mutableStateOf("") }
    val known = all ?: return Loader(modifier = Modifier.padding(16.dp))
    val shelves = known.map { it.label.shelf }.filter { it.isNotEmpty() }.distinct().sorted()
    if (shelf !in shelves) shelf = ""
    if (known.size > 8) QField(words, { words = it }, "Найти по имени", Modifier.fillMaxWidth().padding(bottom = 8.dp), action = ImeAction.Search)
    if (shelves.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        Chip("Все", shelf.isEmpty()) { shelf = "" }; for (one in shelves) Chip(one, shelf == one) { shelf = one }
    }
    val shown = known.filter { (shelf.isEmpty() || it.label.shelf == shelf) && (words.isBlank() || words.trim().lowercase() in it.label.text.lowercase()) }
    if (shown.isEmpty()) QText("Ничего не нашлось.", QText.small, c.mute, Modifier.padding(8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in shown.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (one in row) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                val shape = RoundedCornerShape(10.dp); val name = one.label.name.ifEmpty { "Рисунок" }
                Box(
                    Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(Color(0xFFFFFCF6)).border(1.dp, c.line, shape)
                        .combinedClickable(onLongClick = { edit(one.page.id) }, onClick = {
                            scope.launch { val items = withContext(Dispatchers.IO) { Stamps.items(context, one.page.id) }; close(); view.insertItems(items, Stamps.id(context)) }
                        }).semantics { contentDescription = "Вставить: $name" },
                    contentAlignment = Alignment.Center,
                ) {
                    one.picture?.let { Image(it.asImageBitmap(), null, Modifier.padding(8.dp), contentScale = ContentScale.Fit) }
                    IconButton(DotIcons.More, "Назвать, переложить, убрать: $name", { edit(one.page.id) }, Modifier.align(Alignment.TopEnd), tint = Color(0xFF968D82))
                }
                if (one.label.name.isNotEmpty()) QText(one.label.name, QText.micro, c.mute, Modifier.padding(top = 4.dp), maxLines = 1)
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    QText("Коснитесь — рисунок встанет на лист.", QText.small, c.mute, Modifier.padding(top = 12.dp))
}

/** Один рисунок библиотеки: имя, полка, правка, удаление. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SavedDrawing(page: String, done: () -> Unit) {
    val c = LocalColors.current; val context = LocalContext.current; val scope = rememberCoroutineScope()
    val books by InkStore.of(context).notebooks.collectAsState(); val pages = books[Stamps.id(context)]?.pages.orEmpty()
    val one by produceState<Saved?>(null, page) { value = pages.firstOrNull { it.id == page }?.let { withContext(Dispatchers.Default) { saved(context, it) } } }
    val shelves by produceState(emptyList<String>(), page) { value = withContext(Dispatchers.Default) { pages.mapNotNull { InkStore.of(context).content(Stamps.id(context), it.id)?.let { all -> Stamps.Label.of(all).shelf } }.filter { it.isNotEmpty() }.distinct().sorted() } }
    val now = one ?: return Loader(modifier = Modifier.padding(16.dp))
    var name by remember(now) { mutableStateOf(now.label.name) }; var shelf by remember(now) { mutableStateOf(now.label.shelf) }; var sure by remember { mutableStateOf(false) }
    fun save() { scope.launch { withContext(Dispatchers.IO) { Stamps.name(context, page, Stamps.Label(shelf, name)) }; done() } }
    now.picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFFFFCF6)).padding(8.dp), contentScale = ContentScale.Fit) }
    Spacer(Modifier.height(12.dp))
    QField(name, { name = it }, "Имя рисунка", Modifier.fillMaxWidth(), onAction = ::save)
    Spacer(Modifier.height(8.dp))
    QField(shelf, { shelf = it }, "Полка: без полки", Modifier.fillMaxWidth(), onAction = ::save)
    if (shelves.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) { for (old in shelves) Chip(old, shelf == old) { shelf = if (shelf == old) "" else old } }
    QButton("Сохранить", ::save, Modifier.fillMaxWidth().padding(top = 12.dp), ButtonKind.Fill)
    Spacer(Modifier.height(8.dp))
    SheetRow(DotIcons.Edit, "Открыть и поправить", "Уже вставленные копии не изменятся", { EditorActivity.open(context, Stamps.id(context), page) })
    SheetRow(DotIcons.Trash, if (sure) "Точно убрать?" else "Убрать из библиотеки", "Вставленные копии останутся", { if (!sure) sure = true else { Stamps.remove(context, page); done() } }, tint = c.redInk)
}

private fun saved(context: android.content.Context, page: PageInfo) = Saved(page, InkStore.of(context).content(Stamps.id(context), page.id)?.let(Stamps.Label::of) ?: Stamps.Label(), preview(context, page))

/** Генерация картинки через бесплатный `ds-free` (`gigachat-image`) и вставка прямо на лист. */
@Composable
private fun NewAiImage(activity: EditorActivity, view: InkView, close: () -> Unit) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun generate() {
        val clean = prompt.trim()
        if (clean.isEmpty() || busy) return
        busy = true; problem = null
        scope.launch {
            try {
                val (name, w, h) = withContext(Dispatchers.IO) {
                    val body = JSONObject().put("request_id", UUID.randomUUID().toString()).put("prompt", clean)
                    val res = Api(activity).send("POST", "/api/v1/ink/image", body, slow = true)
                    val bytes = Base64.decode(res.getString("image"), Base64.DEFAULT)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val ext = if (res.optString("mime").contains("png")) "png" else "jpg"
                    val fileName = "${UUID.randomUUID()}.$ext"
                    val out = File(view.doc.files.apply { mkdirs() }, fileName)
                    out.writeBytes(bytes)
                    Triple(fileName, bounds.outWidth.coerceAtLeast(1), bounds.outHeight.coerceAtLeast(1))
                }
                view.doc.attached(name)
                view.insertPicture(name, w, h)
                close()
            } catch (error: ApiException) {
                problem = if (error.status == 401) "Войдите в Qubite, чтобы генерировать картинки" else error.message
            } catch (error: Exception) {
                problem = error.message ?: "Не удалось сгенерировать картинку"
            } finally {
                busy = false
            }
        }
    }
    QField(prompt, { prompt = it.take(1_000) }, "Что нарисовать (например, схема опыта)", Modifier.fillMaxWidth(), singleLine = false, action = ImeAction.Done, onAction = ::generate)
    Spacer(Modifier.height(8.dp))
    if (busy) {
        QText("Рисую через DS Free (~50–70 с)…", QText.small, c.mute)
        Thinking()
    }
    problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(top = 4.dp)) }
    QButton(if (busy) "Генерирую…" else "Сгенерировать", ::generate, Modifier.fillMaxWidth().padding(top = 8.dp), ButtonKind.Fill, enabled = !busy && prompt.isNotBlank(), busy = busy)
}

private fun preview(context: android.content.Context, page: PageInfo): Bitmap? {
    val store = InkStore.of(context); val id = Stamps.id(context)
    val content = store.content(id, page.id) ?: return null
    return PagePainter { store.file(id, it) }.picture(page, content, null, false, 260, Area(0f, 0f, page.width, page.height))
}
