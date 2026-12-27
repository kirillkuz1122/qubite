package online.qubiteapp.app.ink.screen

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.lesson.Lessons
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Stamps
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Shelf
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Typing
import online.qubiteapp.app.ink.view.copyOut
import online.qubiteapp.app.ink.view.copySelection
import online.qubiteapp.app.ink.view.deleteSelection
import online.qubiteapp.app.ink.view.group
import online.qubiteapp.app.ink.view.lock
import online.qubiteapp.app.ink.view.paintSelection
import online.qubiteapp.app.ink.view.selectionPicture
import online.qubiteapp.app.ink.view.steady
import online.qubiteapp.app.ink.view.steadyable
import online.qubiteapp.app.ink.view.unlockAll
import online.qubiteapp.app.shell.MainActivity
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.SystemBars

/** Окно поверх листа. */
private sealed interface Window {
    data object More : Window
    data object Pages : Window
    data object Rename : Window
    data object Paper : Window
    data object Pen : Window
    data object Check : Window
    data object Crib : Window
    data object Workbook : Window
    data object History : Window
    class Crop(val item: Picture) : Window
    class Cells(val item: Table) : Window
    class Blocks(val item: Scheme) : Window
    class Hand(val text: String) : Window
}

/** Окошко под панелью инструментов. */
enum class Pop { Tool, Steady, Layers, Colors, Shapes, Kit, Insert, Graph, Lesson }

@Composable
fun EditorScreen(activity: EditorActivity, store: InkStore, doc: InkDocument, view: InkView, settings: InkSettings) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    val books by store.notebooks.collectAsState()
    val book = books[doc.id]
    var selection by remember { mutableStateOf<RectF?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var window by remember { mutableStateOf<Window?>(null) }
    var pop by remember { mutableStateOf<Pop?>(null) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    /** Первое решение для сравнения: ждёт, пока обведут второе. */
    var first by remember { mutableStateOf<Cut?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf<Typing?>(null) }
    var toText by remember { mutableStateOf<Cut?>(null) }
    /** Панели спрятаны: виден только лист. */
    var bare by remember { mutableStateOf(false) }
    var loupe by remember { mutableStateOf(false) }
    // --- вместе ---
    val people by activity.live.people.collectAsState()
    val said by activity.comments.all.collectAsState()
    val waiting = said.count { it.parent == null && !it.done }
    var commenting by remember { mutableStateOf(false) }
    var comment by remember { mutableStateOf<String?>(null) }
    val access = book?.access ?: Access.Owner
    LaunchedEffect(access) { doc.closed = access < Access.Edit }
    // --- урок ---
    val recording by LessonService.recording.collectAsState()
    val saved by LessonService.changed.collectAsState()
    val lessons by produceState(emptyList<Lesson>(), saved, books[doc.id]?.newFiles) { value = withContext(Dispatchers.IO) { Lessons.all(store, doc.id) } }
    var player by remember { mutableStateOf<LessonPlayer?>(null) }
    var talk by remember { mutableStateOf(false) }
    /** Планшет сейчас пишет почерком человека. */
    var writing by remember { mutableStateOf<Timeline?>(null) }
    writing?.let { Writing(view, doc, it) { writing = null } }
    fun listen(lesson: Lesson?, at: Long? = null) {
        view.finish(); view.select(null); ask = null; pop = null; commenting = false
        val made = LessonPlayer(lesson, lesson?.let { Lessons.sound(store, doc.id, it) }, Timeline(doc.pages.flatMap { it.items }))
        if (made.broken) { note = "Звук этого урока ещё не приехал с другого устройства"; made.release(); return }
        player = made; talk = lesson != null && at == null
        if (at != null) made.seek(at)
        made.play()
    }
    LaunchedEffect(page) { LessonService.page = doc.pages.getOrNull(page)?.info?.id.orEmpty() }

    LaunchedEffect(view) {
        view.onSelection = { selection = it }
        view.onViewport = { p, z -> page = p; zoom = z }
        view.onNote = { note = it }
        view.onText = { typing = it }
        view.onAddPage = { doc.addPage(paper = settings.paper); view.showPage(doc.pages.lastIndex) }
        view.onScribed = { writing = it }
        view.onDeed = { if (it == Deed.Bare) { bare = !bare; pop = null } }
    }
    LaunchedEffect(c.dark) { view.desk = c.bg2.toArgb() }
    LaunchedEffect(note) { if (note != null) { delay(4_000); note = null } }
    // Взяли другой инструмент — недоделанная фигура встаёт на лист, а окошко прошлого инструмента не нужно.
    LaunchedEffect(settings.tool, settings.pen, settings.shape) { view.settleDraft(); if (pop == Pop.Tool || pop == Pop.Shapes && settings.tool != Tool.Shape) pop = null }

    fun share(type: String, make: suspend () -> File) {
        window = null
        scope.launch {
            view.finish(); doc.flush().join()
            try { Export.send(activity, make(), type) } catch (error: Exception) { note = error.message ?: "Не получилось поделиться" }
        }
    }

    BackHandler(pop != null || ask != null || window != null || selection != null || typing != null || toText != null || bare || loupe || player != null || commenting) {
        when {
            typing != null -> typing = null
            toText != null -> toText = null
            window != null -> window = null
            pop != null -> pop = null
            ask != null -> ask = null
            selection != null -> view.select(null)
            loupe -> loupe = false
            player != null -> player = null
            commenting -> commenting = false
            else -> bare = false
        }
    }

    // У черновика под полосами — сама бумага, у тетради — стол цвета темы.
    SystemBars(if (doc.canvas) settings.darkPaper else c.dark)
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg2)) {
        val wide = maxWidth >= 900.dp
        val screenWidth = maxWidth; val screenHeight = maxHeight
        AndroidView({ view }, Modifier.fillMaxSize())

        // --- верх: назад и название, инструменты, отмена ---
        if (!bare) Row(
            Modifier.fillMaxWidth().onSizeChanged { view.topInset = it.height }.safeDrawingPadding().padding(8.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top,
        ) {
            FloatingPanel {
                Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(DotIcons.Back, "К рисункам", { activity.finish() })
                    Row(
                        Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { window = Window.Rename }.height(44.dp).padding(end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        QText(book?.title.orEmpty(), QText.ui, c.ink, Modifier.widthIn(max = if (screenWidth >= 1360.dp) 200.dp else 120.dp), maxLines = 1)
                        SyncDot(doc.saving || book?.waiting == true)
                    }
                }
            }
            if (wide && !doc.closed) Tools(settings, pop, { pop = it }, Modifier.weight(1f, fill = false).padding(horizontal = 8.dp), roomy = screenWidth >= 1360.dp, busy = view.rule != null || loupe)
            FloatingPanel {
                Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (people > 1) Counted(DotIcons.Team, people, "Сейчас в тетради: $people", c.green) {}
                    if (doc.closed) QText(if (access == Access.Comment) "Можно комментировать" else "Только смотреть", QText.small, c.mute, Modifier.padding(horizontal = 12.dp))
                    if (waiting > 0 || commenting || access == Access.Comment) Counted(DotIcons.Talk, waiting, "Комментарии", c.orangeInk, commenting) { commenting = !commenting; player = null; ask = null; pop = null }
                    if (!doc.closed) {
                        IconButton(DotIcons.Mic, "Урок: запись и повтор", { pop = if (pop == Pop.Lesson) null else Pop.Lesson }, chosen = pop == Pop.Lesson || player != null, tint = if (recording != null) c.red else null)
                        IconButton(DotIcons.Layers, "Слои", { pop = if (pop == Pop.Layers) null else Pop.Layers }, chosen = pop == Pop.Layers)
                        IconButton(DotIcons.Undo, "Отменить", { view.finish(); view.select(null); doc.undo() }, enabled = doc.canUndo)
                        IconButton(DotIcons.Redo, "Вернуть", { view.finish(); view.select(null); doc.redo() }, enabled = doc.canRedo)
                    }
                    IconButton(DotIcons.More, "Ещё", { window = Window.More })
                }
            }
        } else FloatingPanel(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp).graphicsLayer { alpha = .7f }) { IconButton(DotIcons.Eye, "Показать панели", { bare = false }) }
        if (!wide && !bare && !loupe && !doc.closed) Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp)) { Tools(settings, pop, { pop = it }, roomy = true, busy = view.rule != null) }

        for (kind in Pop.entries) AnimatedVisibility(
            pop == kind, Modifier.align(if (!wide) Alignment.BottomCenter else if (kind == Pop.Layers || kind == Pop.Graph || kind == Pop.Lesson) Alignment.TopEnd else Alignment.TopCenter)
                .safeDrawingPadding().padding(top = if (wide) 72.dp else 0.dp, bottom = if (wide) 0.dp else 72.dp),
            enter = scaleIn(spring(.6f, 500f), .9f) + fadeIn(), exit = scaleOut(targetScale = .95f) + fadeOut(),
        ) {
            val close = { pop = null }
            when (kind) {
                Pop.Tool -> Tuning(settings, close)
                Pop.Steady -> SteadyPanel(settings, view.lastStroke, if (selection != null && view.steadyable) ({ view.steady(settings.steady) }) else null, close)
                Pop.Layers -> doc.pages.getOrNull(page)?.let { LayersPanel(doc, view, it, selection != null, close) }
                Pop.Colors -> ColorPanel(settings, close)
                Pop.Shapes -> ShapesPanel(settings, close)
                Pop.Kit -> KitPanel(settings, view, { loupe = true }, { window = Window.Pen }, close)
                Pop.Insert -> InsertPanel(activity, view, { window = Window.Hand("") }, close)
                Pop.Graph -> GraphPanel(view, close)
                Pop.Lesson -> LessonsPane(activity, doc, lessons, { listen(it) }, close)
            }
        }

        // --- низ: лист и масштаб ---
        if (!bare && !loupe && player == null && (wide || ask == null)) FloatingPanel(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(8.dp).padding(bottom = if (wide) 0.dp else 68.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!doc.canvas) {
                    doc.pagesVersion
                    Box(Modifier.clickable(role = Role.Button) { window = Window.Pages }.height(44.dp).padding(horizontal = 14.dp).semantics { contentDescription = "Все листы" }, contentAlignment = Alignment.Center) {
                        QText("${page + 1} / ${doc.pages.size}", QText.small, c.ink)
                    }
                }
                Box(Modifier.clickable(role = Role.Button) { view.fitWidth() }.height(44.dp).padding(horizontal = 14.dp).semantics { contentDescription = "Весь лист" }, contentAlignment = Alignment.Center) {
                    QText("${(zoom * 100).roundToInt()}%", QText.small, c.mute)
                }
            }
        }
        RecordingBar(activity, Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(8.dp).padding(bottom = if (wide) 0.dp else 68.dp))
        player?.let { on ->
            PlayerBar(on, view, talk, { talk = !talk }, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp).widthIn(max = 820.dp)) { player = null }
            // Описание могло дополниться, пока слушают: расшифровка идёт рядом.
            val lesson = on.lesson?.let { now -> lessons.firstOrNull { it.id == now.id } ?: now }
            if (talk && lesson != null) Box(Modifier.align(if (wide) Alignment.CenterEnd else Alignment.TopCenter).safeDrawingPadding().padding(8.dp).padding(top = 68.dp, bottom = 68.dp)) {
                TalkPanel(activity, doc, view, lesson, on, if (wide) Modifier.width(400.dp) else Modifier.fillMaxWidth()) { talk = false }
            }
        }
        if (commenting) CommentsPanel(activity.comments, activity.live, doc, view, access >= Access.Comment, access == Access.Owner, comment, { comment = it },
            Modifier.align(if (wide) Alignment.CenterEnd else Alignment.BottomCenter).safeDrawingPadding().padding(8.dp).padding(top = if (wide) 68.dp else 220.dp, bottom = if (wide) 60.dp else 0.dp).then(if (wide) Modifier.width(400.dp) else Modifier.fillMaxWidth())) { commenting = false }
        if (loupe) (doc.pages.getOrNull(page) ?: doc.pages.firstOrNull())?.let { LoupePanel(view, doc, settings, it, Modifier.align(Alignment.BottomCenter)) { loupe = false } }

        selection?.let { box ->
            if (ask == null && pop != Pop.Layers) SelectionBar(activity, view, settings, box, screenWidth, screenHeight, { ask = AskState(it) }, { toText = it }, { window = it }, { pop = it }, { note = it },
                // Обведённое написано на уроке — можно услышать, что тогда говорили.
                view.selection?.items?.mapNotNull { it.place.born.takeIf { t -> t > 0 } }?.minOrNull()?.let { born -> lessons.firstOrNull { born in it.start..it.end + 5_000 }?.let { { listen(it, born - it.start - 6_000) } } })
        }

        ask?.let { state ->
            Box(Modifier.align(if (wide) Alignment.CenterEnd else Alignment.BottomCenter).safeDrawingPadding().padding(8.dp).padding(top = if (wide) 68.dp else 0.dp)) {
                AskPanel(state, view, settings.textSize, first, { first = it; if (it != null) note = "Теперь обведите второе решение и нажмите «Сравнить с первым»" }, { ask = null; pop = Pop.Graph }, { ask = null; window = Window.Hand(it) }, if (wide) Modifier.width(420.dp) else Modifier.fillMaxWidth()) { ask = null }
            }
        }

        val message = note ?: if (activity.broken) "Один из листов не читается. Он не показан и не будет перезаписан." else null
        if (message != null) FloatingPanel(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 76.dp, start = 16.dp, end = 16.dp)) {
            QText(message, QText.small, c.ink, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        }

        typing?.let { key(it) { TextEditor(it, view, settings) { typing = null } } }
        toText?.let { ToText(it, view, wide) { toText = null } }

        val close = { window = null }
        when (val open = window) {
            Window.More -> More(activity, store, doc, view, settings, page, wide, access, ::share, { window = it }, { bare = true; window = null }, { commenting = true; player = null; ask = null; window = null }, close)
            Window.History -> doc.pages.getOrNull(page)?.let { HistoryPanel(activity, doc, it, wide, { say -> note = say }, close) }
            Window.Pages -> PagesPanel(doc, view, store, page, close)
            Window.Paper -> doc.pages.getOrNull(page)?.let { PaperPanel(activity, doc, it, settings, wide, close) }
            Window.Pen -> PenPanel(settings, wide, { window = Window.Check }, close)
            Window.Check -> PenCheck(settings) { window = Window.Pen }
            Window.Rename -> Rename(book?.title.orEmpty(), wide, { Shelf.rename(activity, doc.id, it) }, close)
            Window.Crib -> CribPanel(activity, store, doc, page, close)
            Window.Workbook -> WorkbookPanel(activity, store, doc, page, wide, close)
            is Window.Crop -> CropPanel(view, open.item, close)
            is Window.Cells -> TablePanel(view, open.item, close)
            is Window.Blocks -> SchemePanel(view, open.item, close)
            is Window.Hand -> ScribePanel(activity, view, settings, open.text, lessons, wide, close)
            null -> {}
        }
    }
}

@Composable
private fun Rename(title: String, wide: Boolean, save: (String) -> Unit, close: () -> Unit) {
    var name by remember { mutableStateOf(title) }
    fun done() { save(name); close() }
    Sheet("Название", close, wide) {
        QField(name, { name = it }, "Название", Modifier.fillMaxWidth(), onAction = ::done)
        Spacer(Modifier.height(16.dp))
        QButton("Сохранить", ::done, kind = ButtonKind.Fill)
    }
}

/** «Ещё»: бумага, привычки пера, поделиться. */
@Composable
private fun More(
    activity: EditorActivity, store: InkStore, doc: InkDocument, view: InkView, settings: InkSettings, page: Int, wide: Boolean, access: Access,
    share: (String, suspend () -> File) -> Unit, open: (Window) -> Unit, hide: () -> Unit, comment: () -> Unit, close: () -> Unit,
) = Sheet("Рисунок", close, wide) {
    val c = LocalColors.current
    val out = @Composable {
        SheetRow(DotIcons.Share, "Поделиться PDF", "Все листы одним файлом", { share("application/pdf") { Export.pdf(activity, store, doc.id) } })
        SheetRow(DotIcons.Download, "Поделиться картинкой", if (doc.canvas) null else "Текущий лист", { doc.pages.getOrNull(page)?.let { at -> share("image/png") { Export.picture(activity, store, doc.id, at.info.id) } } })
    }
    // Всё, что живёт на сервере, появляется, когда тетрадь туда дошла.
    if (store[doc.id]?.created == true) {
        if (access >= Access.Comment) SheetRow(DotIcons.Talk, "Комментарии", "К месту на листе: ваши и тех, кому открыто", comment)
        if (access == Access.Owner) SheetRow(DotIcons.Team, "Открыть другому", "Ссылка: смотреть, комментировать или рисовать вместе", { MainActivity.open(activity, "/ink/${doc.id}?pane=access") })
        if (access == Access.Owner) SheetRow(DotIcons.Link, "К чему относится", "Предмет, домашка или проект", { MainActivity.open(activity, "/ink/${doc.id}?pane=place") })
        SheetRow(DotIcons.History, "История листа", "Посмотреть прошлый вид" + (if (doc.closed) "" else " и вернуть его"), { open(Window.History) })
    }
    if (doc.closed) { out(); SheetRow(DotIcons.EyeOff, "Спрятать панели", "Останется только лист", hide); return@Sheet }
    SheetRow(DotIcons.Paper, "Бумага", if (doc.canvas) "Клетка, цвет, своя основа" else "Клетка, поля, цвет, размер, своя основа", { open(Window.Paper) })
    if (!doc.canvas) SheetRow(DotIcons.Sheets, "Все листы", "Переставить, скопировать, корзина", { open(Window.Pages) })
    SheetRow(DotIcons.Check, "Шпаргалка", "Главное с листа: PDF или лента чекового принтера", { open(Window.Crib) })
    if (doc.pages.any { it.info.pdfPage != null }) SheetRow(DotIcons.Upload, "Рабочая тетрадь из учебника", "Задания со страниц и место для решения", { open(Window.Workbook) })
    SheetRow(DotIcons.Pen, "Кнопка пера и жесты", "И проверка нажима, наклона, задержки", { open(Window.Pen) })
    SheetRow(DotIcons.EyeOff, "Спрятать панели", "Останется только лист", hide)
    QSwitch("Тёмная бумага", "Только на этом устройстве, чернила посветлеют", settings.darkPaper) { settings.darkPaper = it; view.repaper() }
    QSwitch("Рисовать пальцем", "Выключено — пальцы двигают лист", settings.fingerDraws) { settings.fingerDraws = it; settings.penSeen = true }
    QSwitch("Ровные фигуры", "Замрите в конце линии, и она выровняется", settings.holdShapes) { settings.holdShapes = it }
    QSwitch("Обвёл и задержал — выделилось", "Без лассо: обведите написанное и замрите", settings.loopSelects) { settings.loopSelects = it }
    QSwitch("Зачеркнул — стёрлось", null, settings.scribbleErases) { settings.scribbleErases = it }
    Spacer(Modifier.height(8.dp))
    doc.pages.getOrNull(page)?.let { at -> if (at.items.any { it.place.locked }) SheetRow(DotIcons.Lock, "Открепить всё на листе", null, { close(); view.unlockAll(at) }) }
    out()
    QText("Сжать три пальца — скопировать выделенное, развести — вставить. Перо — из открытого проекта Folio (Allient, Apache 2.0).", QText.small, c.dim, Modifier.padding(top = 12.dp))
}

/** Что сделать с обведённым. */
@Composable
private fun BoxScope.SelectionBar(
    activity: EditorActivity, view: InkView, settings: InkSettings, box: RectF, screenWidth: Dp, screenHeight: Dp,
    ask: (Cut) -> Unit, read: (Cut) -> Unit, open: (Window) -> Unit, pop: (Pop) -> Unit, say: (String) -> Unit, hear: (() -> Unit)?,
) {
    val c = LocalColors.current; val density = LocalDensity.current; val scope = rememberCoroutineScope(); val context = LocalContext.current
    val bar = minOf(BAR, screenWidth - 16.dp)
    val x = with(density) { ((box.left + box.right) / 2).toDp() - bar / 2 }.coerceIn(8.dp, (screenWidth - bar - 8.dp).coerceAtLeast(8.dp))
    // Выше ручки поворота: она на 26 dp над рамкой.
    val above = with(density) { box.top.toDp() } - 98.dp
    val y = if (above > 120.dp) above else (with(density) { box.bottom.toDp() } + 16.dp).coerceAtMost(screenHeight - 130.dp)
    val items = view.selection?.items.orEmpty(); val one = items.singleOrNull()
    Box(Modifier.offset { IntOffset(x.roundToPx(), y.roundToPx()) }.width(bar), contentAlignment = Alignment.Center) {
        FloatingPanel {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (one is Card) QButton(if (one.film) "Смотреть" else "Открыть", {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, one.url.toUri())) } catch (_: ActivityNotFoundException) { say("Нет приложения, чтобы открыть ссылку") }
                }, kind = ButtonKind.Fill)
                else if (one is Graph) QButton("Двигать числа", { pop(Pop.Graph) }, kind = ButtonKind.Fill)
                else QButton("Спросить", { view.selectionPicture()?.let(ask) }, kind = ButtonKind.Fill)
                when {
                    one is TextBox -> { QButton("Править", { view.retype() }, kind = ButtonKind.Quiet); IconButton(DotIcons.Ink, "Моим почерком", { open(Window.Hand(one.text)) }) }
                    one is Table -> QButton("Править", { open(Window.Cells(one)) }, kind = ButtonKind.Quiet)
                    one is Scheme -> QButton("Править", { open(Window.Blocks(one)) }, kind = ButtonKind.Quiet)
                    one is Picture -> IconButton(DotIcons.Crop, "Обрезать", { open(Window.Crop(one)) })
                    items.any { it is InkStroke } -> IconButton(DotIcons.Text, "Печатным текстом", { view.selectionPicture()?.let(read) })
                }
                Spacer(Modifier.width(4.dp))
                if (one !is Picture && one !is Card && one !is Graph) for (color in settings.palette.colors.ifEmpty { InkSettings.PALETTE }.take(5)) Swatch(color, false, settings.darkPaper, 30) { view.paintSelection(color) }
                if (view.outline != null) QButton("Оставить фигурой", { view.keepOutline() })
                if (hear != null) IconButton(DotIcons.Mic, "Что говорили в этот момент", hear)
                IconButton(DotIcons.Copy, "Копия", { view.copySelection() })
                IconButton(DotIcons.Paste, "Скопировать, чтобы вставить в другом месте", { view.copyOut() })
                val grouped = view.selection?.grouped == true
                if (items.size > 1) IconButton(DotIcons.Group, if (grouped) "Разгруппировать" else "Сгруппировать", { view.group() }, chosen = grouped)
                if (view.steadyable) IconButton(DotIcons.Steady, "Сгладить", { pop(Pop.Steady) })
                IconButton(DotIcons.Star, "В мою библиотеку", {
                    scope.launch { withContext(Dispatchers.IO) { Stamps.save(context, items, view.doc.id) }; InkSync.poke(context, (activity.application as QubiteApp).scope); say("Рисунок в библиотеке: «+» → «Из моей библиотеки»") }
                })
                IconButton(DotIcons.Lock, "Закрепить", { view.lock() })
                IconButton(DotIcons.Trash, "Удалить", { view.deleteSelection() }, tint = c.redInk)
            }
        }
    }
}

private val BAR = 640.dp

/** Значок с числом: люди рядом, комментарии. */
@Composable
private fun Counted(icon: FloatArray, count: Int, label: String, color: Color, on: Boolean = false, open: () -> Unit) {
    val c = LocalColors.current
    Row(
        Modifier.height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = label; selected = on }.padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) { DotIcon(icon, if (on) c.ink else color); if (count > 0) QText(count.toString(), QText.small, c.ink) }
}

/** Точка обмена: оранжевая — ещё не на сервере, зелёная — всё видно на компьютере. */
@Composable
private fun SyncDot(waiting: Boolean) {
    val c = LocalColors.current
    val state by InkSync.state.collectAsState()
    val color = when { state == InkSync.State.SignedOut -> c.mute; waiting -> c.orange; else -> c.green }
    val label = when { state == InkSync.State.SignedOut -> "Войдите в Qubite, чтобы рисунки были на компьютере"; waiting -> "Сохранено здесь, ждёт отправки"; else -> "Сохранено и видно на компьютере" }
    Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color).semantics { contentDescription = label })
}

/** [roomy] — места хватает и на подписи; [busy] — на листе лежит линейка или открыта лупа. */
@Composable
private fun Tools(settings: InkSettings, pop: Pop?, open: (Pop?) -> Unit, modifier: Modifier = Modifier, roomy: Boolean, busy: Boolean) {
    val c = LocalColors.current
    fun toggle(kind: Pop) = open(if (pop == kind) null else kind)
    val line = @Composable { Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(24.dp).background(c.line)) }
    FloatingPanel(modifier) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            val icons = mapOf(PenKind.Pen to DotIcons.Pen, PenKind.Fountain to DotIcons.Fountain, PenKind.Pencil to DotIcons.Pencil, PenKind.Highlighter to DotIcons.Highlighter)
            for (pen in PenKind.entries) {
                val on = settings.tool == Tool.Write && settings.pen == pen
                IconButton(icons.getValue(pen), pen.title, { if (on) toggle(Pop.Tool) else { settings.pen = pen; settings.tool = Tool.Write } }, chosen = on)
            }
            fun choose(tool: Tool, kind: Pop?) { if (settings.tool != tool) settings.tool = tool else if (kind != null) toggle(kind) }
            IconButton(DotIcons.Eraser, "Ластик", { choose(Tool.Erase, Pop.Tool) }, chosen = settings.tool == Tool.Erase)
            IconButton(DotIcons.Lasso, "Лассо", { choose(Tool.Lasso, null) }, chosen = settings.tool == Tool.Lasso)
            IconButton(DotIcons.Fill, "Заливка", { choose(Tool.Fill, Pop.Tool) }, chosen = settings.tool == Tool.Fill)
            IconButton(DotIcons.Shapes, "Фигуры", { if (settings.tool != Tool.Shape) { settings.tool = Tool.Shape; open(Pop.Shapes) } else toggle(Pop.Shapes) }, chosen = settings.tool == Tool.Shape)
            IconButton(DotIcons.Text, "Текст", { choose(Tool.Text, null) }, chosen = settings.tool == Tool.Text)
            IconButton(DotIcons.Plus, "Вставить", { toggle(Pop.Insert) }, chosen = pop == Pop.Insert)
            val rare = when (settings.tool) { Tool.Tape -> DotIcons.Tape; Tool.Laser -> DotIcons.Laser; Tool.Pick -> DotIcons.Pipette; else -> null }
            IconButton(rare ?: DotIcons.Ruler, "Инструменты", { toggle(Pop.Kit) }, chosen = rare != null || pop == Pop.Kit || busy || settings.symmetry != online.qubiteapp.app.ink.engine.Symmetry.None)
            line()
            if (settings.tool.colored) {
                val colors = settings.palette.colors.ifEmpty { settings.recentColors.ifEmpty { InkSettings.PALETTE } }.take(5)
                for (color in colors) Swatch(color, settings.shade == color, settings.darkPaper, 34) { settings.shade = color }
                PaletteButton(settings.shade.takeIf { it !in colors }, settings.darkPaper, pop == Pop.Colors) { toggle(Pop.Colors) }
                line()
            }
            if (settings.tool == Tool.Write || settings.tool == Tool.Shape) Thickness(settings, pop == Pop.Tool) { toggle(Pop.Tool) }
            SteadyButton(settings.steady.strength, settings.steady.rope, pop == Pop.Steady, roomy) { toggle(Pop.Steady) }
        }
    }
}

/** Все цвета. Взят цвет не из ряда — он виден здесь. */
@Composable
private fun PaletteButton(other: Int?, dark: Boolean, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open).semantics { contentDescription = "Все цвета" }, contentAlignment = Alignment.Center) {
        if (other == null) DotIcon(DotIcons.Palette, if (on) c.ink else c.mute)
        else Box(Modifier.size(24.dp).clip(CircleShape).background(Color(Brushes.visible(other, dark))).border(2.dp, c.orange, CircleShape))
    }
}

/** Толщина пера точкой: нажать — ползунки. */
@Composable
private fun Thickness(settings: InkSettings, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    val sizes = InkSettings.SIZES.getValue(settings.pen)
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = "Толщина и прозрачность" },
        contentAlignment = Alignment.Center,
    ) {
        val part = ((settings.size() - sizes.first() * .4f) / (sizes.last() * 1.6f)).coerceIn(0f, 1f)
        // «Чернила» — цветом текста панели: чёрная точка на тёмной панели не видна.
        val color = if (settings.color() == 0) c.ink else Color(settings.color())
        Canvas(Modifier.size(26.dp)) { drawCircle(color.copy(alpha = settings.opacity().coerceAtLeast(.15f)), (2f + 10f * part).dp.toPx()) }
    }
}

/** «Стабилизация» с её силой: самая нужная настройка всегда на виду. */
@Composable
private fun SteadyButton(strength: Float, rope: Boolean, on: Boolean, roomy: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    val shown = if (!roomy) null else if (rope) "верёвка" else "${(strength * 100).roundToInt()}%"
    Row(
        Modifier.height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = "Стабилизация" }.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) { DotIcon(DotIcons.Steady, if (on) c.ink else c.mute); if (shown != null) QText(shown, QText.small, c.ink, maxLines = 1) }
}

@Composable
fun Swatch(color: Int, on: Boolean, dark: Boolean, zone: Int, pick: () -> Unit) {
    val c = LocalColors.current
    val scale by animateFloatAsState(if (on) 1f else .68f, spring(.44f, 314f), label = "swatch")
    val name = when (color) {
        0 -> "Чернила"; InkSettings.PALETTE[1] -> "Оранжевый"; InkSettings.PALETTE[2] -> "Голубой"; InkSettings.PALETTE[3] -> "Зелёный"; InkSettings.PALETTE[4] -> "Красный"; InkSettings.YELLOW -> "Жёлтый"
        else -> "Цвет " + String.format(Locale.ROOT, "%06X", color and 0xFFFFFF)
    }
    Box(
        Modifier.size(zone.dp, 44.dp).clickable(remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = pick)
            .semantics { contentDescription = name; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(24.dp).graphicsLayer { scaleX = scale; scaleY = scale }.clip(CircleShape).background(Color(Brushes.visible(color, dark))).border(1.dp, c.line2, CircleShape))
    }
}

/** Настройка выбранного инструмента: второе нажатие на него. */
@Composable
private fun Tuning(settings: InkSettings, close: () -> Unit) {
    val c = LocalColors.current
    Pane(when (settings.tool) { Tool.Erase -> "Ластик"; Tool.Fill -> "Заливка"; Tool.Shape -> "Линия фигуры"; else -> settings.pen.title }, close) {
        val fade = @Composable { QSlider("Прозрачность", settings.opacity(), { settings.fade((it * 20).roundToInt().coerceAtLeast(1) / 20f) }, "${(settings.opacity() * 100).roundToInt()}%") }
        when (settings.tool) {
            Tool.Erase -> {
                Segmented(listOf(true to "Штрих целиком", false to "Только под собой"), settings.eraseWhole, { settings.eraseWhole = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                QSlider("Размер", (settings.eraserSize - 8f) / 72f, { settings.eraserSize = 8f + it * 72f }, "${settings.eraserSize.roundToInt()}")
                QText("Заливка стирается только целиком.", QText.small, c.mute)
            }
            Tool.Fill -> {
                QSlider("Щели", settings.fillGap / 24f, { settings.fillGap = it * 24f }, if (settings.fillGap < .5f) "не закрывать" else "до ${settings.fillGap.roundToInt()}")
                QText("Линии сошлись не до конца — такая щель считается закрытой.", QText.small, c.mute, Modifier.padding(bottom = 12.dp))
                fade()
                QText("Нажмите внутри фигуры. Нажмите на залитое другим цветом — перекрасится.", QText.small, c.mute)
            }
            else -> {
                val sizes = InkSettings.SIZES.getValue(settings.pen)
                val low = sizes.first() * .4f; val high = sizes.last() * 2f
                // По кривой: у тонких линий важна каждая десятая.
                QSlider("Толщина", sqrt(((settings.size() - low) / (high - low)).coerceIn(0f, 1f)), { settings.resize(low + it * it * (high - low)) }, String.format(Locale.ROOT, "%.1f мм", settings.size() / 4.76f).replace('.', ','))
                Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Тонко", "Обычно", "Толсто", "Очень").forEachIndexed { i, name -> QButton(name, { settings.resize(sizes[i]) }, Modifier.weight(1f), if (settings.size() == sizes[i]) ButtonKind.Fill else ButtonKind.Quiet) }
                }
                fade()
                if (settings.tool == Tool.Write) QSlider("Отклик на нажим", settings.sensitivity, { settings.sensitivity = it }, "${(settings.sensitivity * 100).roundToInt()}%")
            }
        }
    }
}
