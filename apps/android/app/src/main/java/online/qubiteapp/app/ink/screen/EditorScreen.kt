package online.qubiteapp.app.ink.screen

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.agent.Agent
import online.qubiteapp.app.ink.agent.Want
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.lesson.Lessons
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Stamps
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Shelf
import online.qubiteapp.app.ink.tour.Coach
import online.qubiteapp.app.ink.tour.CoachCard
import online.qubiteapp.app.ink.tour.Topic
import online.qubiteapp.app.ink.tour.TourSheet
import online.qubiteapp.app.ink.tour.tourHand
import online.qubiteapp.app.ink.view.Counting
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.ReadAhead
import online.qubiteapp.app.ink.view.Typing
import online.qubiteapp.app.ink.view.copyOut
import online.qubiteapp.app.ink.view.copySelection
import online.qubiteapp.app.ink.view.deleteSelection
import online.qubiteapp.app.ink.view.group
import online.qubiteapp.app.ink.view.insertGraph
import online.qubiteapp.app.ink.view.lined
import online.qubiteapp.app.ink.view.lock
import online.qubiteapp.app.ink.view.newScheme
import online.qubiteapp.app.ink.view.paintSelection
import online.qubiteapp.app.ink.view.paste
import online.qubiteapp.app.ink.view.selectionPicture
import online.qubiteapp.app.ink.view.steady
import online.qubiteapp.app.ink.view.steadyable
import online.qubiteapp.app.shell.MainActivity
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.Bar
import online.qubiteapp.app.ui.BigSheet
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Companion
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.Drawer
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.Flyout
import online.qubiteapp.app.ui.From
import online.qubiteapp.app.ui.Head
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Keep
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.LocalStylusWrite
import online.qubiteapp.app.ui.StylusRequest
import online.qubiteapp.app.ui.LocalGuide
import online.qubiteapp.app.ui.LocalMenus
import online.qubiteapp.app.ui.Many
import online.qubiteapp.app.ui.MenuLayer
import online.qubiteapp.app.ui.Menus
import online.qubiteapp.app.ui.Mood
import online.qubiteapp.app.ui.Motion
import online.qubiteapp.app.ui.Near
import online.qubiteapp.app.ui.Option
import online.qubiteapp.app.ui.Picker
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Said
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.SystemBars
import online.qubiteapp.app.ui.Toast
import online.qubiteapp.app.ui.sideways

/** Окно поверх листа. */
internal sealed interface Window {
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
    data object MyHand : Window
    data object Tour : Window
    class Saved(val page: String) : Window
}

/** Окошко под панелью инструментов. */
enum class Pop { Tool, Steady, Line, Colors, Shapes, Kit, Insert, Graph }

@Composable
fun EditorScreen(activity: EditorActivity, store: InkStore, doc: InkDocument, view: InkView, settings: InkSettings, topic: Topic? = null) {
    val c = LocalColors.current; val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val books by store.notebooks.collectAsState()
    val book = books[doc.id]
    var selection by remember { mutableStateOf<RectF?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var window by remember { mutableStateOf<Window?>(null) }
    var pop by remember { mutableStateOf<Pop?>(null) }
    /** Первое решение для сравнения: ждёт, пока обведут второе. */
    var first by remember { mutableStateOf<Cut?>(null) }
    var said by remember { mutableStateOf<Said?>(null) }
    fun say(text: String) { said = Said(text) }
    var typing by remember { mutableStateOf<Typing?>(null) }
    var toText by remember { mutableStateOf<Cut?>(null) }
    /** Панели спрятаны: виден только лист. */
    var bare by remember { mutableStateOf(false) }
    var loupe by remember { mutableStateOf(false) }
    /** Палитра у пера: где она; [picker] ведёт выбор, пока перо не подняли. */
    var near by remember { mutableStateOf<Offset?>(null) }; val picker = remember { Picker() }
    /** Списки, которые выпадают из кнопок; цвет, который несут к листу; с чего открыть «Вставить». */
    val menus = remember { Menus() }; var drop by remember { mutableStateOf<Pour?>(null) }; var insertAt by remember { mutableStateOf(InsertStep.Menu) }
    /** Пишут под самыми кнопками: они уступают. */
    var under by remember { mutableStateOf(false) }
    // --- боковые панели ---
    val side = remember { SideMenus(scope, with(density) { 400.dp.toPx() }, with(density) { 500.dp.toPx() }) }
    val agent = remember { Agent(activity, store, doc, view, settings, activity.lifecycleScope) }
    agent.onGraph = { pop = Pop.Graph }; agent.onNoHand = { window = Window.Hand(it) }
    // Рисует сам — следит за своим стилусом.
    val look = { (view.stage.eye ?: view.gaze())?.let { (x, y) -> Offset(x, y) } }
    // --- обучение ---
    val coach = remember { topic?.let { Coach(it, view, doc, settings, InkSettings.of(activity), side) } }
    val hand = if (coach == null) null else tourHand().value
    if (coach != null && hand != null) LaunchedEffect(coach.topic) { pop = null; near = null; window = null; loupe = false; coach.run(hand, { pop }, { loupe }, { menus.open != null }) }
    // --- вместе ---
    val people by activity.live.people.collectAsState()
    val comments by activity.comments.all.collectAsState()
    val waiting = comments.count { it.parent == null && !it.done }
    var comment by remember { mutableStateOf<String?>(null) }
    val access = book?.access ?: Access.Owner
    LaunchedEffect(access) { doc.closed = access < Access.Edit }
    // --- урок ---
    val recording by LessonService.recording.collectAsState()
    val saved by LessonService.changed.collectAsState()
    val lessons by produceState(emptyList<Lesson>(), saved, books[doc.id]?.newFiles) { value = withContext(Dispatchers.IO) { Lessons.all(store, doc.id) } }
    var player by remember { mutableStateOf<LessonPlayer?>(null) }
    var talk by remember { mutableStateOf(false) }
    var liveTalk by remember { mutableStateOf(false) }
    LaunchedEffect(recording == null) { if (recording == null) liveTalk = false }
    fun listen(lesson: Lesson?, at: Long? = null) {
        view.finish(); view.select(null); pop = null; side.close(); liveTalk = false
        val made = LessonPlayer(lesson, lesson?.let { Lessons.sound(store, doc.id, it) }, Timeline(doc.pages.flatMap { it.items }))
        if (made.broken) { say("Звук этого урока ещё не приехал с другого устройства"); made.release(); return }
        player = made; talk = lesson != null && at == null
        if (at != null) made.seek(at)
        made.play()
    }
    LaunchedEffect(page) { LessonService.page = doc.pages.getOrNull(page)?.info?.id.orEmpty() }

    // Справа место одно: текст урока, живая расшифровка и лупа его уже заняли.
    side.free = !talk && !liveTalk && !loupe
    side.onShow = { pop = null; near = null; view.finish() }
    // Клавиатура сама за своим полем не уходит и закрывала бы пол-листа: окошко сменилось или взялись за лист — её нет.
    val keys = LocalSoftwareKeyboardController.current; val focus = LocalFocusManager.current
    fun hush() { focus.clearFocus(); keys?.hide() }
    var stylusReq by remember { mutableStateOf<StylusRequest?>(null) }
    var stylusText by remember { mutableStateOf("") }
    var stylusHand by remember { mutableStateOf<HandWriting?>(null) }
    var stylusCleared by remember { mutableIntStateOf(0) }
    fun openStylus(req: StylusRequest) {
        hush()
        stylusReq = req
        stylusText = req.text
        stylusHand = HandWriting(activity, scope) { next -> stylusText = next; req.onApply(next) }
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
    LaunchedEffect(pop, window, typing, side.right.goal) { if (window == null && typing == null) hush() }
    val counting = remember(view) { Counting(activity, view, settings, activity.lifecycleScope) }
    LaunchedEffect(view) {
        view.onSelection = { selection = it }
        view.onViewport = { p, z -> page = p; zoom = z }
        view.onNote = { say(it) }
        view.onCopied = { said = Said("Скопировано. Разведите три пальца там, куда вставить", label = "Вставить") { view.paste() } }
        // Взялись за лист — окошко инструмента больше не нужно. Ползунки графика ждут: сам график ещё двигают.
        view.onHand = { writes -> near = null; menus.open = null; if (!writes) counting.clearGraphOffer(); if (typing == null) hush(); if (pop != null && (writes || pop != Pop.Graph)) pop = null }
        // Обвели при открытом агенте — дальше разговор про обведённое.
        view.onChosen = { if (side.shows(SideTab.Agent)) view.selectionPicture()?.let { agent.cut = it } }
        view.onText = { typing = it }
        view.onAddPage = { doc.addPage(paper = settings.paper); view.showPage(doc.pages.lastIndex) }
        val ahead = ReadAhead(activity, activity.lifecycleScope)
        view.onWrote = { at, stroke -> counting.wrote(at, stroke); if (coach == null) ahead.wrote(at) }; view.onChanged = counting::changed; doc.onTurned = { counting.changed(it, null) }
        view.onRing = { card -> scope.launch { activity.board.tick(card)?.let(::say) } }
        view.onDeed = { deed ->
            if (deed == Deed.Bare) { bare = !bare; pop = null; side.close() }
            if (deed == Deed.Near) near = if (near == null) view.gaze()?.let { (x, y) -> Offset(x, y) } else null
        }
        view.onUnder = { under = it }
        // Перо задержали, и под ним открылась палитра: ведут дальше, не отрывая, — отпустили на нужном.
        view.onLead = { x, y, up ->
            if (picker.move(Offset(x, y))) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (up) {
                val chosen = picker.under != null
                picker.drop()
                if (!chosen && settings.radialMenu && settings.radialCloseOnLift) near = null
            }
        }
        view.swipes = side
    }
    LaunchedEffect(c.dark) { view.desk = c.bg2.toArgb(); view.accent = c.orange.toArgb() }
    // Взяли другой инструмент — недоделанная фигура встаёт на лист, а окошко прошлого инструмента не нужно.
    LaunchedEffect(settings.tool, settings.pen, settings.shape) { view.settleDraft(); menus.open = null; near = null; if (pop == Pop.Tool && settings.tool != Tool.Write || pop == Pop.Shapes && settings.tool != Tool.Shape) pop = null }

    fun share(type: String, make: suspend () -> File) {
        window = null
        scope.launch {
            view.finish(); doc.flush().join()
            try { Export.send(activity, make(), type) } catch (error: Exception) { said = Said(error.message ?: "Не получилось поделиться", bad = true) }
        }
    }

    // Окна и панели закрывают себя сами: их «Назад» ближе.
    BackHandler(near != null || pop != null || selection != null || typing != null || bare || loupe || player != null) {
        when {
            near != null -> near = null
            typing != null -> typing = null
            pop != null -> pop = null
            selection != null -> view.select(null)
            loupe -> loupe = false
            player != null -> player = null
            else -> bare = false
        }
    }

    // У черновика под полосами — сама бумага, у тетради — стол цвета темы.
    SystemBars(if (doc.canvas) settings.darkPaper else c.dark)
    fun insert(step: InsertStep) { insertAt = step; pop = Pop.Insert }
    val add = listOf(
        Option(DotIcons.Photo, "Фото или картинка", "Из галереи и файлов") { activity.pickPicture() }, Option(DotIcons.Camera, "Снять камерой", "Доска, страница, опыт") { activity.takePhoto() },
        Option(DotIcons.Palette, "Картинка (ИИ)", "Бесплатно через DS Free (~50–70 с)") { insert(InsertStep.AiImage) },
        Option(DotIcons.Sticker, "Наклейки", "Помощники, пометки, рамки") { insert(InsertStep.Stickers) }, Option(DotIcons.Graph, "График", "По формуле, числа двигаются") { insert(InsertStep.Graph) },
        Option(DotIcons.Table, "Таблица", null) { insert(InsertStep.Table) }, Option(DotIcons.Group, "Схема", "Блоки и стрелки") { view.newScheme() },
        Option(DotIcons.Star, "Моя библиотека", "Рисунки, которые вы сохранили") { insert(InsertStep.Library) }, Option(DotIcons.Paste, "Вставить скопированное", null) { view.paste() },
    )
    fun openPop(next: Pop?) { insertAt = InsertStep.Menu; pop = next }
    /** Цвет подняли из ряда и несут: где он, что сделает здесь, отпустили. */
    fun pour(color: Int, at: Offset, done: Boolean) {
        if (done) { drop = null; view.previewPour(0, Float.NaN, Float.NaN); if (at.isSpecified) view.pour(color, at.x, at.y); return }
        val one = drop?.takeIf { it.color == color } ?: Pour(color).also { drop = it; pop = null }
        one.at = at; one.says = view.pours(at.x, at.y)
        if (at.isSpecified) view.previewPour(color, at.x, at.y)
    }
    CompositionLocalProvider(LocalStylusWrite provides ::openStylus) {
    Guided(coach?.point, menus, Modifier.fillMaxSize().background(c.bg2)) {
        val wide = maxWidth >= 900.dp
        val lessonOpen = (talk && player?.lesson != null) || (liveTalk && recording != null)
        // На телефоне панель закрывает лист, а смотреть, как он рисует, надо на листе.
        agent.onWork = { if (!wide) side.close() }
        val screenWidth = maxWidth; val screenHeight = maxHeight
        AndroidView({ view }, Modifier.fillMaxSize())
        // Лист и верхний ряд отъезжают от любой открытой правой панели, включая расшифровку урока.
        if (wide && !doc.canvas) LaunchedEffect(side, lessonOpen) {
            snapshotFlow { if (lessonOpen) 1f else side.right.at.coerceIn(0f, 1f) }.collect {
                view.rightInset = it * (side.right.size + with(density) { 16.dp.toPx() })
            }
        }

        // Место, которое на планшете заняла правая панель: верхний ряд и номер листа отъезжают вместе с листом.
        val beside = Modifier.layout { measurable, limits ->
            val cutAt = if (lessonOpen) 1f else side.right.at.coerceIn(0f, 1f)
            val cut = if (wide) (cutAt * (side.right.size + 8.dp.toPx())).roundToInt().coerceIn(0, limits.maxWidth / 2) else 0
            val shown = measurable.measure(limits.copy(minWidth = minOf(limits.minWidth, limits.maxWidth - cut), maxWidth = limits.maxWidth - cut))
            layout(shown.width + cut, shown.height) { shown.place(0, 0) }
        }
        val opened = wide && (side.right.goal == 1f || lessonOpen)
        val yields by animateFloatAsState(if (under) .12f else 1f, Motion.sheet, label = "under"); val yielding = Modifier.graphicsLayer { alpha = yields.coerceIn(0f, 1f) }

        // --- верх: назад и название, инструменты, отмена ---
        Shown(!bare, From.Top, yielding) {
            TopRow(Modifier.fillMaxWidth().onSizeChanged { view.topInset = it.height }.systemBarsPadding().displayCutoutPadding().then(beside).padding(8.dp), {
                FloatingPanel {
                    Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(DotIcons.Back, "К рисункам", { activity.finish() })
                        Row(
                            Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { if (access == Access.Owner) window = Window.Rename else side.left.to(1f) }.height(44.dp).padding(end = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            QText(book?.title.orEmpty(), QText.ui, c.ink, Modifier.weight(1f, fill = false).widthIn(max = 200.dp), maxLines = 1)
                            SyncDot(doc.saving || book?.waiting == true)
                        }
                    }
                }
            }, { if (wide && !doc.closed) Tools(settings, view, pop, ::openPop, add, { loupe = true; side.close() }, ::pour, roomy = screenWidth >= 1360.dp && !opened, busy = view.rule != null || loupe) }) {
                FloatingPanel {
                    Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (people > 1) Counted(DotIcons.Team, people, "Сейчас в тетради: $people", c.green) { say("Сейчас в тетради: $people. Рисуете вместе") }
                        if (doc.closed) QText(if (access == Access.Comment) "Можно комментировать" else "Только смотреть", QText.small, c.mute, Modifier.padding(horizontal = 12.dp))
                        // Открытая панель показывает то же вкладками: место нужнее инструментам. На телефоне места на это нет вовсе.
                        if (!opened) {
                            if (waiting > 0 || access == Access.Comment) Counted(DotIcons.Talk, waiting, "Комментарии", c.orangeInk) { side.show(SideTab.Talk) }
                            if (!doc.closed && wide && (settings.fullBar || recording != null || player != null)) {
                                IconButton(DotIcons.Mic, "Урок: запись и повтор", { side.show(SideTab.Lesson) }, chosen = player != null, tint = if (recording != null) c.red else null)
                                IconButton(DotIcons.Layers, "Слои", { side.show(SideTab.Layers) })
                            }
                        }
                        if (!doc.closed) {
                            IconButton(DotIcons.Undo, "Отменить", { view.finish(); view.select(null); doc.undo() }, enabled = doc.canUndo)
                            IconButton(DotIcons.Redo, "Вернуть", { view.finish(); view.select(null); doc.redo() }, enabled = doc.canRedo)
                        }
                        IconButton(DotIcons.More, "Ещё", { window = Window.More })
                        if (!opened) AgentButton(agent, { view.touched }, look) { side.show(SideTab.Agent) }
                    }
                }
            }
        }
        Shown(bare, From.Top, Modifier.align(Alignment.TopEnd)) { FloatingPanel(Modifier.safeDrawingPadding().padding(8.dp).graphicsLayer { alpha = .7f }) { IconButton(DotIcons.Eye, "Показать панели", { bare = false }) } }
        val low = !wide && !bare && !loupe && !doc.closed; SideEffect { if (!low) view.lowInset = 0 }
        Shown(low, From.Bottom, Modifier.align(Alignment.BottomCenter).then(yielding)) { Box(Modifier.onSizeChanged { view.lowInset = it.height }.navigationBarsPadding().padding(8.dp)) { Tools(settings, view, pop, ::openPop, add, { loupe = true; side.close() }, ::pour, roomy = true, busy = view.rule != null) } }

        // --- низ: лист и масштаб ---
        val lift = if (wide) 0.dp else 64.dp
        Shown(!bare && !loupe && player == null && coach == null, From.Bottom, Modifier.align(Alignment.BottomEnd)) {
            FloatingPanel(Modifier.then(beside).navigationBarsPadding().padding(8.dp).padding(bottom = lift)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!doc.canvas) {
                        doc.pagesVersion
                        Box(Modifier.clickable(role = Role.Button) { side.toggle(SideTab.Pages) }.height(44.dp).padding(horizontal = 12.dp).semantics { contentDescription = "Все листы" }, contentAlignment = Alignment.Center) {
                            QText("${page + 1} / ${doc.pages.size}", QText.small, c.ink)
                        }
                    }
                    Box(Modifier.clickable(role = Role.Button) { view.fitWidth() }.height(44.dp).padding(horizontal = 12.dp).semantics { contentDescription = "Весь лист" }, contentAlignment = Alignment.Center) {
                        QText("${(zoom * 100).roundToInt()}%", QText.small, c.mute)
                    }
                }
            }
        }
        RecordingBar(activity, liveTalk, { liveTalk = !liveTalk; if (liveTalk) { talk = false; side.right.to(0f) } }, Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(8.dp).padding(bottom = lift))
        Keep(player) { on ->
            Bar(Modifier.widthIn(max = 820.dp).navigationBarsPadding().padding(8.dp)) { PlayerBar(on, view, talk, { talk = !talk; if (talk) { liveTalk = false; side.right.to(0f) } }) { player = null } }
        }
        Keep(loupe) { (doc.pages.getOrNull(page) ?: doc.pages.firstOrNull())?.let { at -> Bar { LoupePanel(view, doc, settings, at) { loupe = false } } } }

        selection?.let { box ->
            if (!side.shows(SideTab.Layers)) SelectionBar(activity, view, settings, box, if (opened) screenWidth - 408.dp else screenWidth, screenHeight, { cut, does -> agent.cut = cut; side.show(SideTab.Agent); does(agent) }, { toText = it }, { window = it }, { pop = it }, ::say,
                { page -> said = Said("Рисунок в библиотеке: «+» → «Из моей библиотеки»", label = "Назвать") { window = Window.Saved(page) } },
                // Обведённое написано на уроке — можно услышать, что тогда говорили.
                view.selection?.items?.mapNotNull { it.place.born.takeIf { t -> t > 0 } }?.minOrNull()?.let { born -> lessons.firstOrNull { born in it.start..it.end + 5_000 }?.let { { listen(it, born - it.start - 6_000) } } })
        }

        // Написали формулу кривой прямо на листе («y = x²») — предложить построить график в одно касание.
        counting.graphOffer?.let { offer ->
            val offerPage = doc.pages.firstOrNull { it.info.id == offer.page }
            if (offerPage != null && selection == null && typing == null && pop == null && window == null && !bare && !loupe) {
                val (sx, sy) = view.toScreen(offerPage, offer.area.cx, offer.area.bottom)
                val sw = with(density) { (if (opened) screenWidth - 408.dp else screenWidth).toPx() }
                val sh = with(density) { screenHeight.toPx() }
                if (sx in -80f..(sw + 80f) && sy in 0f..(sh + 80f)) {
                    val chipW = 196.dp
                    val cx = with(density) { sx.toDp() - chipW / 2 }.coerceIn(8.dp, ((if (opened) screenWidth - 408.dp else screenWidth) - chipW - 8.dp).coerceAtLeast(8.dp))
                    val cy = (with(density) { sy.toDp() } + 10.dp).coerceIn(80.dp, (screenHeight - 96.dp).coerceAtLeast(80.dp))
                    Box(Modifier.offset { IntOffset(cx.roundToPx(), cy.roundToPx()) }) {
                        FloatingPanel {
                            Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                QButton("Построить", {
                                    counting.dismissGraphOffer(offer)
                                    try {
                                        val draft = Graphs.make(listOf(Graph.Curve(offer.formula, Graphs.COLORS.first())))
                                        view.insertGraph(draft.curves, draft.params, draft.span, near = offer.area, on = offerPage)
                                    } catch (_: Exception) {}
                                }, kind = ButtonKind.Fill)
                                IconButton(DotIcons.Close, "Скрыть предложение графика", { counting.dismissGraphOffer(offer) })
                            }
                        }
                    }
                }
            }
        }

        Keep(pop) { kind ->
            val close = { pop = null }
            Flyout(close, wide, aside = kind == Pop.Graph || kind == Pop.Line, bottom = if (coach != null && !loupe) 204.dp else 0.dp) {
                when (kind) {
                    Pop.Tool -> Tuning(settings, if (settings.fullBar) null else ({ pop = Pop.Steady }))
                    Pop.Line -> LinePanel(view)
                    Pop.Steady -> SteadyPanel(settings, view.lastStroke, if (selection != null && view.steadyable) ({ view.steady(settings.steady) }) else null)
                    Pop.Colors -> ColorPanel(settings, close)
                    Pop.Shapes -> ShapesPanel(settings)
                    Pop.Kit -> KitPanel(settings, view, { loupe = true; side.close() }, { window = Window.Pen }, close)
                    Pop.Insert -> InsertPanel(activity, view, insertAt, { window = Window.Hand("") }, close)
                    Pop.Graph -> GraphPanel(view, close)
                }
            }
        }

        if (settings.radialMenu) {
            near?.let { at ->
                RadialMenu(
                    center = at,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    settings = settings,
                    canvas = doc.canvas,
                    picker = picker,
                    onAddPage = { doc.addPage(paper = settings.paper); view.showPage(doc.pages.lastIndex) },
                    onOpenColors = { openPop(Pop.Colors) },
                    onOpenNate = { side.show(SideTab.Agent) },
                    onSwitchFlat = { settings.radialMenu = false },
                    done = { near = null },
                )
            }
        } else {
            Keep(near) { at -> Near(Rect(at, 0f)) { NearPalette(settings, doc, picker, { view.perform(it) }, onSwitchRadial = { settings.radialMenu = true }) { near = null } } }
        }

        // Проба ведёт снизу, а где низ занят — под верхним рядом.
        if (coach != null) Box(Modifier.align(if (wide && !loupe) Alignment.BottomCenter else Alignment.TopCenter).fillMaxWidth().then(beside).safeDrawingPadding().padding(8.dp).padding(top = if (wide && !loupe) 0.dp else 64.dp), contentAlignment = Alignment.Center) {
            CoachCard(coach, hand, wide, { view.touched }) { activity.finish() }
        }

        // --- справа: текст урока, живая расшифровка или панель с вкладками ---
        // Стабильный ключ (тетрадь + время старта): обновления partial/commit не пересоздают панель и не сбрасывают прокрутку.
        Keep(recording?.takeIf { liveTalk }?.let { it.notebook to it.start }) { (recNotebook, _) ->
            val sameNotebook = recNotebook == doc.id
            LiveLessonPanel(
                activity,
                wide,
                sameNotebook = sameNotebook,
                onAskNate = {
                    liveTalk = false
                    if (sameNotebook) side.show(SideTab.Agent)
                    else EditorActivity.open(activity, recNotebook)
                },
            ) { liveTalk = false }
        }
        Keep(player?.takeIf { talk && it.lesson != null }) { on ->
            // Описание могло дополниться, пока слушают: расшифровка идёт рядом.
            on.lesson?.let { now -> LessonText(activity, doc, view, lessons.firstOrNull { it.id == now.id } ?: now, on, wide) { talk = false } }
        }
        val tabs = SideTab.entries.filter { when (it) { SideTab.Agent -> true; SideTab.Pages -> !doc.canvas; SideTab.Layers, SideTab.Lesson -> !doc.closed; SideTab.Talk -> book?.created == true } }
        if (side.tab !in tabs) side.tab = SideTab.Agent
        Drawer(side.right, From.Right, veiled = !wide) {
            SideTabs(tabs, side.tab, { side.tab = it }, { side.right.to(0f) }) { tab ->
                when (tab) {
                    SideTab.Agent -> {
                        val cutSheet = agent.cut?.page?.let { p -> doc.pages.indexOf(p) + 1 }?.takeIf { it > 0 && !doc.canvas } ?: 0
                        AgentTab(agent, first, { first = it; if (it != null) say("Теперь обведите второе решение и нажмите «Сравнить с первым»") }, if (doc.canvas) 0 else page + 1, { view.touched }, look, cutSheet = cutSheet, canUndo = doc.canUndo, onUndo = { view.finish(); view.select(null); doc.undo() })
                    }
                    SideTab.Pages -> PagesTab(doc, view, store, page, { if (!wide) side.right.to(0f) }, { said = it }) { window = Window.Pages }
                    SideTab.Layers -> doc.pages.getOrNull(page)?.let { LayersTab(doc, view, it, selection != null) }
                    SideTab.Talk -> CommentsTab(activity.comments, activity.live, doc, view, access >= Access.Comment, access == Access.Owner, comment) { comment = it }
                    SideTab.Lesson -> LessonTab(activity, doc, lessons, { listen(it) }) { side.right.to(0f) }
                }
            }
        }
        // --- слева: другие рисунки ---
        Drawer(side.left, From.Left, veiled = true) { Notebooks(activity, store, doc.id) { side.left.to(0f) } }

        val broken = if (activity.broken) Said("Один из листов не читается. Он не показан и не будет перезаписан.", bad = true) else null
        Keep(said ?: broken) { Toast(it) { said = null } }

        typing?.let { key(it) { TextEditor(it, view, settings) { typing = null } } }
        Keep(toText) { ToText(it, view, wide) { toText = null } }

        drop?.let { PourDrop(it, settings.darkPaper) }

        val close = { window = null }
        Keep(window) { open ->
            when (open) {
                Window.More -> More(activity, store, doc, view, settings, page, wide, access, ::share, { window = it }, { bare = true; window = null; side.close() }, { window = null; side.show(SideTab.Talk) }, close)
                Window.History -> doc.pages.getOrNull(page)?.let { HistoryPanel(activity, doc, it, wide, ::say, close) }
                Window.Pages -> BigSheet(close, wide) { Head("Листы", close); PagesTab(doc, view, store, page, close, { said = it }, null) }
                Window.Paper -> doc.pages.getOrNull(page)?.let { PaperPanel(activity, doc, it, settings, wide, onDarkPaper = { view.repaper() }, close = close) }
                Window.Pen -> PenPanel(settings, wide, { window = Window.Check }, close)
                Window.Check -> PenCheck(settings) { window = Window.Pen }
                Window.Rename -> Rename(book?.title.orEmpty(), wide, { Shelf.rename(activity, doc.id, it) }, close) { book?.let { ShareRow(activity, it) } }
                Window.Crib -> CribPanel(activity, store, doc, page, close)
                Window.Workbook -> WorkbookPanel(activity, store, doc, page, wide, close)
                is Window.Crop -> CropPanel(view, open.item, close)
                is Window.Cells -> TablePanel(view, open.item, close)
                is Window.Blocks -> SchemePanel(view, open.item, close)
                is Window.Hand -> ScribePanel(activity, view, settings, open.text, lessons, wide, { window = Window.MyHand }, close)
                Window.MyHand -> HandPage(activity, settings, wide, close)
                Window.Tour -> TourSheet(activity, settings, wide, close)
                is Window.Saved -> Sheet("Рисунок в библиотеке", close, wide) { SavedDrawing(open.page, close) }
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

/** Экран, на котором обучение может показать на кнопку с подписью [point], а из кнопок выпадают списки [menus]. */
@Composable
private fun Guided(point: String?, menus: Menus, modifier: Modifier, content: @Composable BoxWithConstraintsScope.() -> Unit) =
    CompositionLocalProvider(LocalGuide provides point, LocalMenus provides menus) { BoxWithConstraints(modifier) { content(); MenuLayer(menus) } }

/** Панель у края экрана: приходит и уходит пружиной, а не пропадает. */
@Composable
private fun Shown(on: Boolean, from: From, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val at by animateFloatAsState(if (on) 1f else 0f, Motion.sheet, label = "bar")
    if (!on && at <= .02f) return
    Box(modifier.graphicsLayer { alpha = at.coerceIn(0f, 1f); translationY = from.y * (1 - at) * size.height }) { content() }
}

@Composable
private fun Rename(title: String, wide: Boolean, save: (String) -> Unit, close: () -> Unit, more: @Composable () -> Unit) {
    var name by remember { mutableStateOf(title) }
    fun done() { save(name); close() }
    Sheet("Название", close, wide) {
        QField(name, { name = it }, "Название", Modifier.fillMaxWidth(), onAction = ::done)
        Spacer(Modifier.height(16.dp))
        QButton("Сохранить", ::done, kind = ButtonKind.Fill)
        Spacer(Modifier.height(8.dp))
        more()
    }
}

/** Ссылка на тетрадь для другого человека. Пока тетрадь не дошла до сервера, открывать нечего — об этом и сказано. */
@Composable
fun ShareRow(context: Context, book: Notebook) {
    if (book.created) SheetRow(DotIcons.Team, "Открыть другому", "Ссылка: смотреть, комментировать или рисовать вместе", { MainActivity.open(context, "/ink/${book.id}?pane=access") })
    else SheetRow(DotIcons.Team, "Открыть другому", "Сначала рисунок должен дойти до сервера: войдите в Qubite и дождитесь сети", {}, LocalColors.current.dim)
}

/** Что сделать с обведённым: один компактный ряд — большая кнопка «Нейт» (нажать или зажать) и значки правки. */
@Composable
private fun BoxScope.SelectionBar(
    activity: EditorActivity, view: InkView, settings: InkSettings, box: RectF, screenWidth: Dp, screenHeight: Dp,
    ask: (Cut, (Agent) -> Unit) -> Unit, read: (Cut) -> Unit, open: (Window) -> Unit, pop: (Pop) -> Unit, say: (String) -> Unit, kept: (String) -> Unit, hear: (() -> Unit)?,
) {
    val c = LocalColors.current; val density = LocalDensity.current; val scope = rememberCoroutineScope(); val context = LocalContext.current
    val items = view.selection?.items.orEmpty(); val one = items.singleOrNull()
    /** Есть что решать и объяснять, а не карточка или график. */
    val asks = one !is Card && one !is Graph
    val bar = minOf(if (settings.fullBar) BAR else 460.dp, screenWidth - 16.dp)
    val x = with(density) { ((box.left + box.right) / 2).toDp() - bar / 2 }.coerceIn(8.dp, (screenWidth - bar - 8.dp).coerceAtLeast(8.dp))
    // Выше ручки поворота: она на 26 dp над рамкой.
    val above = with(density) { box.top.toDp() } - 98.dp
    val y = if (above > 96.dp) above else (with(density) { box.bottom.toDp() } + 16.dp).coerceAtMost(screenHeight - 130.dp)
    fun ask(does: (Agent) -> Unit) { view.selectionPicture()?.let { ask(it, does) } }
    val mate = (one as? Card)?.mate
    val hasLead = asks || (mate != null && !mate.gone) || (one is Card && mate == null) || one is Graph
    val swatchColor = items.firstNotNullOfOrNull {
        when (it) {
            is InkStroke -> it.color; is Area -> it.color; is TextBox -> it.color
            is Table -> it.color; is Tape -> it.color; is Scheme -> it.color
            else -> null
        }
    }
    Box(Modifier.offset { IntOffset(x.roundToPx(), y.roundToPx()) }.width(bar), contentAlignment = Alignment.Center) {
        FloatingPanel {
            Row(Modifier.sideways().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (asks) {
                    val neit = listOf(
                        Option(DotIcons.Check, "Реши", "Решить пример или задачу") { ask { it.ask(Want.Solve.title, Want.Solve) } },
                        Option(DotIcons.Eye, "Проверь", "Найти ошибки и отметить на слое проверки") { ask { it.check() } },
                        Option(DotIcons.Learn, "Подскажи", "Намекнуть на следующий шаг") { ask { it.hint() } },
                        Option(DotIcons.Talk, "Объясни", "Разобрать шаг за шагом") { ask { it.ask(Want.Explain.title, Want.Explain) } },
                        Option(DotIcons.Agent, "Спросить…", "Написать Нейту свой вопрос") { ask { } },
                    )
                    Many(DotIcons.Agent, "Нейт", neit, null, corner = true, fill = true) {
                        Row(Modifier.padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(c.onAccent))
                            QText("Нейт", QText.ui, c.onAccent, maxLines = 1)
                        }
                    }
                } else if (mate != null) {
                    if (!mate.gone) QButton("Открыть", { if (mate.kind == Mate.Kind.Ink) EditorActivity.open(activity, mate.id) else MainActivity.open(activity, mate.path) }, kind = ButtonKind.Fill)
                    if (mate.kind == Mate.Kind.Task && !mate.gone) QButton(if (mate.done) "Вернуть" else "Готово", { view.onRing(one) }, kind = ButtonKind.Quiet)
                } else if (one is Card) QButton(if (one.film) "Смотреть" else "Открыть", {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, one.url.toUri())) } catch (_: ActivityNotFoundException) { say("Нет приложения, чтобы открыть ссылку") }
                }, kind = ButtonKind.Fill)
                else if (one is Graph) QButton("Двигать числа", { pop(Pop.Graph) }, kind = ButtonKind.Fill)

                if (hasLead) Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(24.dp).background(c.line))

                when {
                    one is TextBox -> { IconButton(DotIcons.Edit, "Править", { view.retype() }); IconButton(DotIcons.Ink, "Моим почерком", { open(Window.Hand(one.text)) }) }
                    one is Table -> IconButton(DotIcons.Edit, "Править", { open(Window.Cells(one)) })
                    one is Scheme -> IconButton(DotIcons.Edit, "Править", { open(Window.Blocks(one)) })
                    one is Picture -> IconButton(DotIcons.Crop, "Обрезать", { open(Window.Crop(one)) })
                    items.any { it is InkStroke } -> IconButton(DotIcons.Text, "Печатным текстом", { view.selectionPicture()?.let(read) })
                }
                if (swatchColor != null) {
                    val palette = settings.palette.colors.ifEmpty { InkSettings.PALETTE }.take(5)
                    val colorOptions = palette.map { color ->
                        Option(null, colorName(color), null, swatchColor == color, {
                            Box(Modifier.size(24.dp).clip(CircleShape).background(Color(Brushes.visible(color, settings.darkPaper))).border(1.dp, c.line2, CircleShape))
                        }) { view.paintSelection(color) }
                    }
                    Many(DotIcons.Palette, "Цвет выделенного", colorOptions, null, columns = 3, corner = true) {
                        Box(Modifier.size(20.dp).clip(CircleShape).background(Color(Brushes.visible(swatchColor, settings.darkPaper))).border(1.dp, c.line2, CircleShape))
                    }
                }
                if (view.outline != null) IconButton(DotIcons.Shapes, "Оставить фигурой", { view.keepOutline() }, chosen = true, tint = c.orange)
                val grouped = view.selection?.grouped == true
                // Нужное не каждый раз: в главном наборе — за «Ещё», словами.
                val rest = listOfNotNull(
                    hear?.let { Option(DotIcons.Mic, "Что говорили", "В этот момент урока", pick = it) },
                    Option(DotIcons.Paste, "Скопировать", "Вставить в другом месте или тетради") { view.copyOut() },
                    if (items.size > 1) Option(DotIcons.Group, if (grouped) "Разгруппировать" else "Сгруппировать", "Двигается как одно целое", grouped) { view.group() } else null,
                    Option(DotIcons.Star, "В мою библиотеку", "Потом вставить через «+»") {
                        scope.launch { withContext(Dispatchers.IO) { Stamps.save(context, items, view.doc.id) }?.let(kept); InkSync.poke(context, (activity.application as QubiteApp).scope) }
                    },
                    Option(DotIcons.Lock, "Закрепить", "Не сдвинется и не сотрётся") { view.lock() },
                )
                IconButton(DotIcons.Copy, "Копия", { view.copySelection() })
                if (view.lined) IconButton(DotIcons.Steady, "Линия: толщина, плавность, нажим", { pop(Pop.Line) })
                if (settings.fullBar) for (extra in rest) extra.icon?.let { IconButton(it, extra.title, extra.pick, chosen = extra.on) }
                IconButton(DotIcons.Trash, "Удалить", { view.deleteSelection() }, tint = c.redInk)
                if (!settings.fullBar) Many(DotIcons.More, "Ещё с выделенным", rest, null)
            }
        }
    }
}

/** Нейт в углу экрана: смотрит, что пишут; думает и радуется здесь же, пока панель закрыта. Нажать — поговорить. */
@Composable
private fun AgentButton(agent: Agent, touches: () -> Boolean, look: () -> Offset?, open: () -> Unit) {
    val c = LocalColors.current
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = open).semantics { contentDescription = "Нейт, агент в тетради" + if (agent.fresh) ": ответил" else "" },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Companion(Atom.Neit, if (agent.fresh && agent.mood == Mood.Idle) Mood.Happy else agent.mood, 1.9.dp, busy = touches, look = look)
        if (agent.fresh) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(8.dp).clip(RoundedCornerShape(2.dp)).background(c.orange))
    }
}

private val BAR = 640.dp

/** Значок с числом: люди рядом, комментарии. */
@Composable
private fun Counted(icon: FloatArray, count: Int, label: String, color: Color, on: Boolean = false, open: () -> Unit) {
    val c = LocalColors.current
    Row(
        Modifier.height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = label; selected = on }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { DotIcon(icon, if (on) c.ink else color); if (count > 0) QText(count.toString(), QText.small, c.ink) }
}

/**
 * Верхний ряд: слева [name], справа [rest], между ними [tools]. Тесно — уступает название: его конец никому не нужен, а кнопка
 * за краем пропала бы. Совсем тесно (открыта панель справа) — инструменты прокручиваются.
 */
@Composable
private fun TopRow(modifier: Modifier, name: @Composable () -> Unit, tools: @Composable () -> Unit, rest: @Composable () -> Unit) = Layout(listOf(name, tools, rest), modifier) { (first, second, third), limits ->
    val gap = 8.dp.roundToPx(); val wide = limits.maxWidth; val free = limits.copy(minWidth = 0, minHeight = 0)
    val right = third.single().measure(free); val middle = second.singleOrNull(); val room = (wide - right.width - gap).coerceAtLeast(0)
    val need = middle?.let { it.maxIntrinsicWidth(limits.maxHeight) + gap } ?: 0
    val left = first.single().measure(free.copy(maxWidth = (room - need).coerceAtLeast(76.dp.roundToPx()).coerceAtMost(room)))
    val center = middle?.measure(free.copy(maxWidth = (room - left.width - gap).coerceAtLeast(0)))
    layout(wide, maxOf(left.height, right.height, center?.height ?: 0)) {
        left.place(0, 0); right.place(wide - right.width, 0); center?.place(left.width + (wide - left.width - right.width - center.width) / 2, 0)
    }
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
