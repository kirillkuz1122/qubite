package online.qubiteapp.app.ink.screen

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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Typing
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

private enum class Window { More, Pages, Rename }

@Composable
fun EditorScreen(activity: EditorActivity, store: InkStore, doc: InkDocument, view: InkView, settings: InkSettings) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val books by store.notebooks.collectAsState()
    val book = books[doc.id]
    var selection by remember { mutableStateOf<RectF?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var window by remember { mutableStateOf<Window?>(null) }
    var pop by remember { mutableStateOf<Pop?>(null) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf<Typing?>(null) }
    var toText by remember { mutableStateOf<InkView.Cut?>(null) }

    LaunchedEffect(view) {
        view.onSelection = { selection = it }
        view.onViewport = { p, z -> page = p; zoom = z }
        view.onNote = { note = it }
        view.onText = { typing = it }
        view.onAddPage = { doc.addPage(paper = settings.paper); view.showPage(doc.pages.lastIndex) }
    }
    LaunchedEffect(c.dark) { view.desk = c.bg2.toArgb() }
    LaunchedEffect(note) { if (note != null) { delay(4_000); note = null } }

    fun share(type: String, make: suspend () -> File) {
        window = null
        scope.launch {
            view.finish(); doc.flush().join()
            try { Export.send(activity, make(), type) } catch (error: Exception) { note = error.message ?: "Не получилось поделиться" }
        }
    }

    BackHandler(pop != null || ask != null || window != null || selection != null || typing != null || toText != null) { if (typing != null) typing = null else if (toText != null) toText = null else if (window != null) window = null else if (pop != null) pop = null else if (ask != null) ask = null else view.select(null) }

    // У черновика под полосами — сама бумага, у тетради — стол цвета темы.
    SystemBars(if (doc.canvas) settings.darkPaper else c.dark)
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg2)) {
        val wide = maxWidth >= 900.dp
        val screenWidth = maxWidth; val screenHeight = maxHeight
        AndroidView({ view }, Modifier.fillMaxSize())

        // --- верх: назад и название, инструменты, отмена ---
        Row(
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
                        QText(book?.title.orEmpty(), QText.ui, c.ink, Modifier.widthIn(max = if (wide) 200.dp else 120.dp), maxLines = 1)
                        SyncDot(doc.saving || book?.waiting == true)
                    }
                }
            }
            if (wide) Tools(settings, pop, { pop = it }, Modifier.weight(1f, fill = false).padding(horizontal = 8.dp))
            FloatingPanel {
                Row(Modifier.padding(4.dp)) {
                    IconButton(DotIcons.Layers, "Слои", { pop = if (pop == Pop.Layers) null else Pop.Layers }, chosen = pop == Pop.Layers)
                    IconButton(DotIcons.Undo, "Отменить", { view.finish(); view.select(null); doc.undo() }, enabled = doc.canUndo)
                    IconButton(DotIcons.Redo, "Вернуть", { view.finish(); view.select(null); doc.redo() }, enabled = doc.canRedo)
                    IconButton(DotIcons.More, "Ещё", { window = Window.More })
                }
            }
        }
        if (!wide) Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp)) { Tools(settings, pop, { pop = it }) }

        for (kind in Pop.entries) AnimatedVisibility(
            pop == kind, Modifier.align(if (!wide) Alignment.BottomCenter else if (kind == Pop.Layers) Alignment.TopEnd else Alignment.TopCenter)
                .safeDrawingPadding().padding(top = if (wide) 72.dp else 0.dp, bottom = if (wide) 0.dp else 72.dp),
            enter = scaleIn(spring(.6f, 500f), .9f) + fadeIn(), exit = scaleOut(targetScale = .95f) + fadeOut(),
        ) {
            when (kind) {
                Pop.Tool -> Tuning(settings) { pop = null }
                Pop.Steady -> SteadyPanel(settings, view.lastStroke, if (selection != null && view.steadyable) ({ view.steady(settings.steady) }) else null) { pop = null }
                Pop.Layers -> doc.pages.getOrNull(page)?.let { LayersPanel(doc, view, it, selection != null) { pop = null } }
            }
        }

        // --- низ: лист и масштаб ---
        if (wide || ask == null) FloatingPanel(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(8.dp).padding(bottom = if (wide) 0.dp else 68.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!doc.canvas) {
                    doc.pagesVersion
                    Box(Modifier.clickable(role = Role.Button) { window = Window.Pages }.height(44.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                        QText("${page + 1} / ${doc.pages.size}", QText.small, c.ink)
                    }
                }
                Box(Modifier.clickable(role = Role.Button) { view.fitWidth() }.height(44.dp).padding(horizontal = 14.dp).semantics { contentDescription = "Весь лист" }, contentAlignment = Alignment.Center) {
                    QText("${(zoom * 100).roundToInt()}%", QText.small, c.mute)
                }
            }
        }

        // --- что сделать с обведённым ---
        selection?.let { box ->
            if (ask == null && pop != Pop.Layers) {
                val bar = minOf(BAR, screenWidth - 16.dp)
                val x = with(density) { ((box.left + box.right) / 2).toDp() - bar / 2 }.coerceIn(8.dp, (screenWidth - bar - 8.dp).coerceAtLeast(8.dp))
                // Выше ручки поворота: она на 26 dp над рамкой.
                val above = with(density) { box.top.toDp() } - 98.dp
                val y = if (above > 120.dp) above else (with(density) { box.bottom.toDp() } + 16.dp).coerceAtMost(screenHeight - 130.dp)
                Box(Modifier.offset { IntOffset(x.roundToPx(), y.roundToPx()) }.width(bar), contentAlignment = Alignment.Center) {
                    FloatingPanel {
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            QButton("Спросить", { view.selectionPicture()?.let { ask = AskState(it) } }, kind = ButtonKind.Fill)
                            if (view.selection?.items?.singleOrNull() is TextBox) QButton("Править", { view.retype() }, kind = ButtonKind.Quiet)
                            else if (view.selection?.items?.any { it is InkStroke } == true) IconButton(DotIcons.Text, "Печатным текстом", { toText = view.selectionPicture() })
                            Spacer(Modifier.width(4.dp))
                            for (color in InkSettings.PALETTE.take(5)) Swatch(color, false, settings.darkPaper, 30) { view.paintSelection(color) }
                            if (view.outline != null) QButton("Оставить фигурой", { view.keepOutline() })
                            IconButton(DotIcons.Copy, "Копия", { view.copySelection() })
                            val grouped = view.selection?.grouped == true
                            if ((view.selection?.items?.size ?: 0) > 1) IconButton(DotIcons.Group, if (grouped) "Разгруппировать" else "Сгруппировать", { view.group() }, chosen = grouped)
                            if (view.steadyable) IconButton(DotIcons.Steady, "Сгладить", { pop = Pop.Steady })
                            IconButton(DotIcons.Lock, "Закрепить", { view.lock() })
                            IconButton(DotIcons.Trash, "Удалить", { view.deleteSelection() }, tint = c.redInk)
                        }
                    }
                }
            }
        }

        ask?.let { state ->
            Box(Modifier.align(if (wide) Alignment.CenterEnd else Alignment.BottomCenter).safeDrawingPadding().padding(8.dp).padding(top = if (wide) 68.dp else 0.dp)) {
                AskPanel(state, view, if (wide) Modifier.width(420.dp) else Modifier.fillMaxWidth()) { ask = null }
            }
        }

        val message = note ?: if (activity.broken) "Один из листов не читается. Он не показан и не будет перезаписан." else null
        if (message != null) FloatingPanel(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 76.dp, start = 16.dp, end = 16.dp)) {
            QText(message, QText.small, c.ink, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        }

        typing?.let { key(it) { TextEditor(it, view, settings) { typing = null } } }
        toText?.let { ToText(it, view, wide) { toText = null } }

        when (window) {
            Window.More -> Sheet("Рисунок", { window = null }, wide) {
                QText("Бумага", QText.small, c.mute, Modifier.padding(bottom = 4.dp))
                Segmented(Paper.entries.map { it to it.title }, doc.pages.getOrNull(page)?.info?.paper ?: settings.paper, { paper ->
                    settings.paper = paper
                    doc.pages.getOrNull(page)?.let { if (it.info.pdfPage == null) doc.setPaper(it, paper) }
                }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                QSwitch("Тёмная бумага", "Только на этом устройстве, чернила посветлеют", settings.darkPaper) { settings.darkPaper = it; view.repaper() }
                QSwitch("Рисовать пальцем", "Выключено — пальцы двигают лист", settings.fingerDraws) { settings.fingerDraws = it; settings.penSeen = true }
                QSwitch("Ровные фигуры", "Замрите в конце линии, и она выровняется", settings.holdShapes) { settings.holdShapes = it }
                QSwitch("Обвёл и задержал — выделилось", "Без лассо: обведите написанное и замрите", settings.loopSelects) { settings.loopSelects = it }
                QSwitch("Зачеркнул — стёрлось", null, settings.scribbleErases) { settings.scribbleErases = it }
                Spacer(Modifier.height(8.dp))
                SheetRow(DotIcons.Paste, "Вставить скопированное", "Или разведите три пальца на листе", { window = null; view.paste() })
                doc.pages.getOrNull(page)?.let { at -> if (at.items.any { it.place.locked }) SheetRow(DotIcons.Lock, "Открепить всё на листе", null, { window = null; view.unlockAll(at) }) }
                SheetRow(DotIcons.Share, "Поделиться PDF", "Все листы одним файлом", { share("application/pdf") { Export.pdf(activity, store, doc.id) } })
                SheetRow(DotIcons.Download, "Поделиться картинкой", if (doc.canvas) null else "Текущий лист", { doc.pages.getOrNull(page)?.let { at -> share("image/png") { Export.picture(activity, store, doc.id, at.info.id) } } })
                QText("Коснуться двумя пальцами — отменить, тремя — вернуть. Сжать три пальца — скопировать выделенное, развести — вставить. Кнопка стилуса — ластик. Перо — из открытого проекта Folio (Allient, Apache 2.0).", QText.small, c.dim, Modifier.padding(top = 12.dp))
            }
            Window.Pages -> Sheet("Лист ${page + 1} из ${doc.pages.size}", { window = null }, wide) {
                val last = doc.pages.lastIndex
                if (last > 0) QSlider("Перейти", page / last.toFloat(), { view.showPage((it * last).roundToInt()) }, "${page + 1}")
                SheetRow(DotIcons.Plus, "Новый лист после этого", null, { doc.addPage(page, settings.paper); view.showPage(page + 1); window = null })
                if (last > 0) SheetRow(DotIcons.Trash, "Удалить лист", "Вернуть его будет нельзя", { doc.pages.getOrNull(page)?.let { view.select(null); doc.removePage(it) }; window = null }, tint = c.redInk)
            }
            Window.Rename -> {
                var name by remember { mutableStateOf(book?.title.orEmpty()) }
                fun save() {
                    val title = name.trim().replace(Regex("\\s+"), " ").take(200)
                    if (title.isNotEmpty() && title != book?.title) { store.update(doc.id) { it.copy(title = title, titleWaiting = true) }; InkSync.poke(activity, (activity.application as online.qubiteapp.app.QubiteApp).scope) }
                    window = null
                }
                Sheet("Название", { window = null }, wide) {
                    QField(name, { name = it }, "Название", Modifier.fillMaxWidth(), onAction = ::save)
                    Spacer(Modifier.height(16.dp))
                    QButton("Сохранить", ::save, kind = ButtonKind.Fill)
                }
            }
            null -> {}
        }
    }
}

private val BAR = 560.dp
/** Окошко под панелью инструментов. */
enum class Pop { Tool, Steady, Layers }

/** Точка обмена: оранжевая — ещё не на сервере, зелёная — всё видно на компьютере. */
@Composable
private fun SyncDot(waiting: Boolean) {
    val c = LocalColors.current
    val state by InkSync.state.collectAsState()
    val color = when { state == InkSync.State.SignedOut -> c.mute; waiting -> c.orange; else -> c.green }
    val label = when { state == InkSync.State.SignedOut -> "Войдите в Qubite, чтобы рисунки были на компьютере"; waiting -> "Сохранено здесь, ждёт отправки"; else -> "Сохранено и видно на компьютере" }
    Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color).semantics { contentDescription = label })
}

@Composable
private fun Tools(settings: InkSettings, pop: Pop?, open: (Pop?) -> Unit, modifier: Modifier = Modifier) {
    val c = LocalColors.current
    FloatingPanel(modifier) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            fun tune() = open(if (pop == Pop.Tool) null else Pop.Tool)
            val icons = mapOf(PenKind.Pen to DotIcons.Pen, PenKind.Fountain to DotIcons.Fountain, PenKind.Pencil to DotIcons.Pencil, PenKind.Highlighter to DotIcons.Highlighter)
            for (pen in PenKind.entries) {
                val on = settings.tool == Tool.Write && settings.pen == pen
                IconButton(icons.getValue(pen), pen.title, { if (on) tune() else { settings.pen = pen; settings.tool = Tool.Write } }, chosen = on)
            }
            fun choose(tool: Tool) { if (settings.tool == tool) tune() else settings.tool = tool }
            IconButton(DotIcons.Eraser, "Ластик", { choose(Tool.Erase) }, chosen = settings.tool == Tool.Erase)
            IconButton(DotIcons.Fill, "Заливка", { choose(Tool.Fill) }, chosen = settings.tool == Tool.Fill)
            IconButton(DotIcons.Text, "Текст", { settings.tool = Tool.Text; if (pop == Pop.Tool) open(null) }, chosen = settings.tool == Tool.Text)
            IconButton(DotIcons.Lasso, "Лассо", { settings.tool = Tool.Lasso; if (pop == Pop.Tool) open(null) }, chosen = settings.tool == Tool.Lasso)
            Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(24.dp).background(c.line))
            if (settings.tool == Tool.Write || settings.tool == Tool.Fill || settings.tool == Tool.Text) {
                for (color in InkSettings.PALETTE) Swatch(color, settings.color() == color, settings.darkPaper, 38) { settings.paint(color) }
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(24.dp).background(c.line))
            }
            if (settings.tool == Tool.Write) Thickness(settings, pop == Pop.Tool, ::tune)
            SteadyButton(settings.steady.strength, settings.steady.rope, pop == Pop.Steady) { open(if (pop == Pop.Steady) null else Pop.Steady) }
        }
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
private fun SteadyButton(strength: Float, rope: Boolean, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    val shown = if (rope) "верёвка" else "${(strength * 100).roundToInt()}%"
    Row(
        Modifier.height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = "Стабилизация" }.padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) { DotIcon(DotIcons.Steady, if (on) c.ink else c.mute); QText(shown, QText.small, c.ink, maxLines = 1) }
}

@Composable
fun Swatch(color: Int, on: Boolean, dark: Boolean, zone: Int, pick: () -> Unit) {
    val c = LocalColors.current
    val scale by animateFloatAsState(if (on) 1f else .68f, spring(.44f, 314f), label = "swatch")
    val name = when (color) { 0 -> "Чернила"; InkSettings.PALETTE[1] -> "Оранжевый"; InkSettings.PALETTE[2] -> "Голубой"; InkSettings.PALETTE[3] -> "Зелёный"; InkSettings.PALETTE[4] -> "Красный"; else -> "Жёлтый" }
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
    FloatingPanel(Modifier.padding(8.dp).widthIn(max = 380.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QText(when (settings.tool) { Tool.Erase -> "Ластик"; Tool.Fill -> "Заливка"; else -> settings.pen.title }, QText.window, c.ink, Modifier.weight(1f))
                IconButton(DotIcons.Close, "Закрыть", close)
            }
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
                    QSlider("Отклик на нажим", settings.sensitivity, { settings.sensitivity = it }, "${(settings.sensitivity * 100).roundToInt()}%")
                }
            }
        }
    }
}
