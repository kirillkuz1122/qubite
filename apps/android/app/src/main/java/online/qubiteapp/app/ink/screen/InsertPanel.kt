package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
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

private enum class Step { Menu, Stickers, Qubite, Graph, Table, Link, Library }

/** «Вставить»: фото, наклейки, дела и документы из Qubite, таблица, ссылка или видео, свой рисунок из библиотеки, скопированное. */
@Composable
fun InsertPanel(activity: EditorActivity, view: InkView, scribe: () -> Unit, close: () -> Unit) {
    var step by remember { mutableStateOf(Step.Menu) }
    val title = when (step) { Step.Menu -> "Вставить"; Step.Stickers -> "Наклейки"; Step.Qubite -> "Из Qubite"; Step.Graph -> "График по формуле"; Step.Table -> "Таблица"; Step.Link -> "Ссылка или видео"; Step.Library -> "Мои рисунки" }
    Pane(title, if (step == Step.Menu) null else ({ step = Step.Menu })) {
        when (step) {
            Step.Menu -> {
                SheetRow(DotIcons.Photo, "Фото или картинка", "Из галереи и файлов", { close(); activity.pickPicture() })
                SheetRow(DotIcons.Camera, "Снять камерой", "Доска, страница учебника, опыт", { close(); activity.takePhoto() })
                SheetRow(DotIcons.Sticker, "Наклейки и украшения", "Помощники, пометки, бумажки, ленты, рамки", { step = Step.Stickers })
                SheetRow(DotIcons.Home, "Из Qubite", "Дело, документ, проект, событие или другой рисунок", { step = Step.Qubite })
                SheetRow(DotIcons.Ink, "Моим почерком", "Планшет напишет ваш текст или конспект по теме", { close(); scribe() })
                SheetRow(DotIcons.Graph, "График по формуле", "Числа в ней можно двигать", { step = Step.Graph })
                SheetRow(DotIcons.Group, "Схема", "Блоки и стрелки, которые тянутся следом", { close(); view.newScheme() })
                SheetRow(DotIcons.Table, "Таблица", "Писать в клетках от руки или печатать", { step = Step.Table })
                SheetRow(DotIcons.Link, "Ссылка или видео", "Карточка с названием и картинкой", { step = Step.Link })
                SheetRow(DotIcons.Star, "Из моей библиотеки", "Рисунки, которые вы сохранили", { step = Step.Library })
                SheetRow(DotIcons.Paste, "Вставить скопированное", "Или разведите три пальца на листе", { close(); view.paste() })
            }
            Step.Stickers -> StickerGrid(InkSettings.of(activity).stickers) { close(); activity.stick(it) }
            Step.Qubite -> FromQubite(activity.board) { close(); view.insertMates(it) }
            Step.Graph -> NewGraph(view, close)
            Step.Table -> NewTable { rows, columns -> close(); view.insertTable(rows, columns) }
            Step.Link -> NewLink(activity, view, close)
            Step.Library -> Library(view, close)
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Library(view: InkView, close: () -> Unit) {
    val c = LocalColors.current; val context = LocalContext.current; val scope = rememberCoroutineScope()
    val books by InkStore.of(context).notebooks.collectAsState()
    val pages = books[Stamps.id(context)]?.takeIf { !it.deleted }?.pages.orEmpty().sortedByDescending { it.position }
    var doomed by remember { mutableStateOf<String?>(null) }
    if (pages.isEmpty()) { QText("Пока пусто. Обведите рисунок лассо и нажмите звёздочку — он появится здесь.", QText.small, c.mute); return }
    QText("Нажмите, чтобы вставить. Задержите — убрать из библиотеки.", QText.small, c.mute, Modifier.padding(bottom = 12.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in pages.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (page in row) {
                val shape = RoundedCornerShape(10.dp); val picture by produceState<Bitmap?>(null, page.id, page.edits) { value = withContext(Dispatchers.Default) { preview(context, page) } }
                Column(Modifier.weight(1f)) {
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(Color(0xFFFFFCF6)).border(1.dp, c.line, shape)
                            .combinedClickable(onLongClick = { doomed = page.id }, onClick = {
                                scope.launch { val items = withContext(Dispatchers.IO) { Stamps.items(context, page.id) }; close(); view.insertItems(items, Stamps.id(context)) }
                            }).semantics { contentDescription = "Рисунок из библиотеки" }.padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) { picture?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Fit) } }
                    if (doomed == page.id) QButton("Убрать", { Stamps.remove(context, page.id); doomed = null }, Modifier.fillMaxWidth(), ButtonKind.Quiet)
                }
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

private fun preview(context: android.content.Context, page: PageInfo): Bitmap? {
    val store = InkStore.of(context); val id = Stamps.id(context)
    val content = store.content(id, page.id) ?: return null
    return PagePainter { store.file(id, it) }.picture(page, content, null, false, 260, Area(0f, 0f, page.width, page.height))
}
