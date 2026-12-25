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
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ui.ButtonKind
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
    var tuning by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<AskState?>(null) }
    var note by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(view) {
        view.onSelection = { selection = it }
        view.onViewport = { p, z -> page = p; zoom = z }
        view.onPenSeen = { note = "Стилус найден: теперь пальцы только двигают лист" }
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

    BackHandler(tuning || ask != null || window != null) { if (window != null) window = null else if (tuning) tuning = false else ask = null }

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
            if (wide) Tools(settings, tuning, { tuning = it })
            FloatingPanel {
                Row(Modifier.padding(4.dp)) {
                    IconButton(DotIcons.Undo, "Отменить", { view.finish(); view.select(null); doc.undo() }, enabled = doc.canUndo)
                    IconButton(DotIcons.Redo, "Вернуть", { view.finish(); view.select(null); doc.redo() }, enabled = doc.canRedo)
                    IconButton(DotIcons.More, "Ещё", { window = Window.More })
                }
            }
        }
        if (!wide) Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp)) { Tools(settings, tuning, { tuning = it }) }

        AnimatedVisibility(
            tuning, Modifier.align(if (wide) Alignment.TopCenter else Alignment.BottomCenter).safeDrawingPadding().padding(top = if (wide) 72.dp else 0.dp, bottom = if (wide) 0.dp else 72.dp),
            enter = scaleIn(spring(.6f, 500f), .9f) + fadeIn(), exit = scaleOut(targetScale = .95f) + fadeOut(),
        ) { Tuning(settings) { tuning = false } }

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
            if (ask == null) {
                val x = with(density) { ((box.left + box.right) / 2).toDp() - BAR / 2 }.coerceIn(8.dp, (screenWidth - BAR - 8.dp).coerceAtLeast(8.dp))
                val above = with(density) { box.top.toDp() } - 66.dp
                val y = if (above > 120.dp) above else (with(density) { box.bottom.toDp() } + 16.dp).coerceAtMost(screenHeight - 130.dp)
                Box(Modifier.offset { IntOffset(x.roundToPx(), y.roundToPx()) }.width(BAR), contentAlignment = Alignment.Center) {
                    FloatingPanel {
                        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            QButton("Спросить", { view.selectionPicture()?.let { ask = AskState(it) } }, kind = ButtonKind.Fill)
                            Spacer(Modifier.width(4.dp))
                            for (color in InkSettings.PALETTE.take(5)) Swatch(color, false, settings.darkPaper, 30) { view.paintSelection(color) }
                            IconButton(DotIcons.Copy, "Копия", { view.copySelection() })
                            IconButton(DotIcons.Trash, "Удалить", { view.deleteSelection() }, tint = c.redInk)
                        }
                    }
                }
            }
        }

        ask?.let { state ->
            Box(Modifier.align(if (wide) Alignment.CenterEnd else Alignment.BottomCenter).safeDrawingPadding().padding(8.dp).padding(top = if (wide) 68.dp else 0.dp)) {
                AskPanel(state, if (wide) Modifier.width(420.dp) else Modifier.fillMaxWidth()) { ask = null }
            }
        }

        val message = note ?: if (activity.broken) "Один из листов не читается. Он не показан и не будет перезаписан." else null
        if (message != null) FloatingPanel(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 76.dp, start = 16.dp, end = 16.dp)) {
            QText(message, QText.small, c.ink, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        }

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
                QSwitch("Зачеркнул — стёрлось", null, settings.scribbleErases) { settings.scribbleErases = it }
                Spacer(Modifier.height(8.dp))
                SheetRow(DotIcons.Share, "Поделиться PDF", "Все листы одним файлом", { share("application/pdf") { Export.pdf(activity, store, doc.id) } })
                SheetRow(DotIcons.Download, "Поделиться картинкой", if (doc.canvas) null else "Текущий лист", { doc.pages.getOrNull(page)?.let { at -> share("image/png") { Export.picture(activity, store, doc.id, at.info.id) } } })
                QText("Двумя пальцами — отменить, тремя — вернуть. Кнопка стилуса — ластик. Перо — из открытого проекта Folio (Allient, Apache 2.0).", QText.small, c.dim, Modifier.padding(top = 12.dp))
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

private val BAR = 400.dp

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
private fun Tools(settings: InkSettings, tuning: Boolean, tune: (Boolean) -> Unit) {
    val c = LocalColors.current
    FloatingPanel {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            val icons = mapOf(PenKind.Pen to DotIcons.Pen, PenKind.Fountain to DotIcons.Fountain, PenKind.Pencil to DotIcons.Pencil, PenKind.Highlighter to DotIcons.Highlighter)
            for (pen in PenKind.entries) {
                val on = settings.tool == Tool.Write && settings.pen == pen
                IconButton(icons.getValue(pen), pen.title, { if (on) tune(!tuning) else { settings.pen = pen; settings.tool = Tool.Write } }, chosen = on)
            }
            val erasing = settings.tool == Tool.Erase
            IconButton(DotIcons.Eraser, "Ластик", { if (erasing) tune(!tuning) else settings.tool = Tool.Erase }, chosen = erasing)
            IconButton(DotIcons.Lasso, "Лассо", { settings.tool = Tool.Lasso; tune(false) }, chosen = settings.tool == Tool.Lasso)
            if (settings.tool == Tool.Write) {
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(24.dp).background(c.line))
                for (color in InkSettings.PALETTE) Swatch(color, settings.color() == color, settings.darkPaper, 38) { settings.paint(color) }
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(24.dp).background(c.line))
                InkSettings.SIZES.getValue(settings.pen).forEachIndexed { i, size -> SizeDot(i, settings.size() == size, c.ink, c.panel2) { settings.resize(size) } }
            }
        }
    }
}

@Composable
private fun Swatch(color: Int, on: Boolean, dark: Boolean, zone: Int, pick: () -> Unit) {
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

@Composable
private fun SizeDot(index: Int, on: Boolean, ink: Color, back: Color, pick: () -> Unit) = Box(
    Modifier.size(34.dp, 44.dp).clickable(remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = pick)
        .semantics { contentDescription = "Толщина ${index + 1}"; selected = on },
    contentAlignment = Alignment.Center,
) {
    if (on) Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(back))
    Canvas(Modifier.size(20.dp)) { drawCircle(ink, (2 + index * 2.4f).dp.toPx() / 1.2f) }
}

private val PRESETS = listOf(.15f to "Естественно", .45f to "Адаптивно", .8f to "Каллиграфия")

/** Настройка выбранного инструмента: второе нажатие на него. */
@Composable
private fun Tuning(settings: InkSettings, close: () -> Unit) {
    val c = LocalColors.current
    FloatingPanel(Modifier.padding(8.dp).widthIn(max = 380.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QText(if (settings.tool == Tool.Erase) "Ластик" else settings.pen.title, QText.window, c.ink, Modifier.weight(1f))
                IconButton(DotIcons.Close, "Закрыть", close)
            }
            if (settings.tool == Tool.Erase) {
                Segmented(listOf(true to "Штрих целиком", false to "Только под собой"), settings.eraseWhole, { settings.eraseWhole = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                QSlider("Размер", (settings.eraserSize - 8f) / 72f, { settings.eraserSize = 8f + it * 72f }, "${settings.eraserSize.roundToInt()}")
            } else {
                val near = PRESETS.minBy { kotlin.math.abs(it.first - settings.stabilization) }.first
                Segmented(PRESETS, if (kotlin.math.abs(near - settings.stabilization) < .02f) near else -1f, { settings.stabilization = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                QSlider("Стабилизация", settings.stabilization, { settings.stabilization = it }, "${(settings.stabilization * 100).roundToInt()}%")
                QText("Медленная линия ровнее, быстрая не отстаёт, углы остаются углами.", QText.small, c.mute)
                Spacer(Modifier.height(12.dp))
                QSlider("Отклик на нажим", settings.sensitivity, { settings.sensitivity = it }, "${(settings.sensitivity * 100).roundToInt()}%")
            }
        }
    }
}
