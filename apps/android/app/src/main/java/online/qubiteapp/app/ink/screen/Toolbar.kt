package online.qubiteapp.app.ink.screen

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.tour.Topics
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ui.Bubble
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Many
import online.qubiteapp.app.ui.Motion
import online.qubiteapp.app.ui.Option
import online.qubiteapp.app.ui.Picker
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.Spot
import online.qubiteapp.app.ui.picked
import online.qubiteapp.app.ui.pointed
import online.qubiteapp.app.ui.sideways

internal val PenKind.icon get() = when (this) { PenKind.Pen -> DotIcons.Pen; PenKind.Fountain -> DotIcons.Fountain; PenKind.Pencil -> DotIcons.Pencil; PenKind.Highlighter -> DotIcons.Highlighter }
/** Чем кисть отличается от остальных — там, где её выбирают. */
internal val PenKind.about get() = when (this) {
    PenKind.Pen -> "Ровная линия, от нажима чуть толще"
    PenKind.Fountain -> "Плоский кончик: вниз толсто, вбок тонко"
    PenKind.Pencil -> "Наклоните — заштрихует широко и мягко"
    PenKind.Highlighter -> "Прозрачный, ложится под чернила"
}

/** Цвет несут из ряда к листу: где он сейчас и что сделает, если его отпустить. */
class Pour(val color: Int) { var at by mutableStateOf(Offset.Zero); var says by mutableStateOf<String?>(null) }

/**
 * Ряд инструментов. Главный набор короткий: за одной кнопкой все кисти, за другой фигуры, за третьей всё остальное — зажали, повели,
 * отпустили на нужном ([Many]). Полный ([InkSettings.fullBar]) раскладывает то же по отдельным кнопкам. [add] — что кладут на лист,
 * [pour] — цвет подняли из ряда: точка окна, а отпустили — true. [roomy] — места хватает на подписи, [busy] — на листе лежит
 * линейка или открыта лупа.
 */
@Composable
fun Tools(
    settings: InkSettings, view: InkView, pop: Pop?, open: (Pop?) -> Unit, add: List<Option>, loupe: () -> Unit, pour: (color: Int, at: Offset, done: Boolean) -> Unit,
    modifier: Modifier = Modifier, roomy: Boolean, busy: Boolean,
) {
    val c = LocalColors.current; val full = settings.fullBar
    fun toggle(kind: Pop) = open(if (pop == kind) null else kind)
    fun choose(tool: Tool, kind: Pop?) { if (settings.tool != tool) settings.tool = tool else if (kind != null) toggle(kind) }
    fun write(pen: PenKind) { settings.pen = pen; settings.tool = Tool.Write }
    val line = @Composable { Box(Modifier.padding(horizontal = 8.dp).width(1.dp).height(24.dp).background(c.line)) }
    FloatingPanel(modifier) {
        Row(Modifier.sideways().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            val writes = settings.tool == Tool.Write
            if (full) for (pen in PenKind.entries) { val on = writes && settings.pen == pen; IconButton(pen.icon, pen.title, { if (on) toggle(Pop.Tool) else write(pen) }, chosen = on) }
            else Many(settings.pen.icon, settings.pen.title, PenKind.entries.map { pen -> Option(pen.icon, pen.title, pen.about, settings.pen == pen) { write(pen) } }, { choose(Tool.Write, Pop.Tool) }, chosen = writes)
            Many(DotIcons.Eraser, "Ластик", listOf(
                Option(DotIcons.Eraser, "Штрих целиком", "Задели — исчез весь", settings.eraseWhole) { settings.eraseWhole = true; settings.tool = Tool.Erase },
                Option(DotIcons.Minus, "Только под собой", "Как резинкой", !settings.eraseWhole) { settings.eraseWhole = false; settings.tool = Tool.Erase },
            ), { choose(Tool.Erase, Pop.Tool) }, chosen = settings.tool == Tool.Erase)
            if (full) IconButton(DotIcons.Lasso, "Лассо", { choose(Tool.Lasso, null) }, chosen = settings.tool == Tool.Lasso)
            if (full) IconButton(DotIcons.Fill, "Заливка", { choose(Tool.Fill, Pop.Tool) }, chosen = settings.tool == Tool.Fill)
            Many(DotIcons.Shapes, "Фигуры", ShapeKind.entries.map { kind ->
                Option(null, kind.title, SHORT[kind], settings.tool == Tool.Shape && settings.shape == kind, { Sample(kind, it) }) { settings.shape = kind; settings.tool = Tool.Shape }
            }, { if (settings.tool != Tool.Shape) { settings.tool = Tool.Shape; open(Pop.Shapes) } else toggle(Pop.Shapes) }, chosen = settings.tool == Tool.Shape, columns = 4)
            if (full) IconButton(DotIcons.Text, "Текст", { choose(Tool.Text, null) }, chosen = settings.tool == Tool.Text)
            // Что взяли из «Инструментов», видно на самой кнопке.
            val rare = when (settings.tool) { Tool.Lasso -> DotIcons.Lasso.takeIf { !full }; Tool.Tape -> DotIcons.Tape; Tool.Laser -> DotIcons.Laser; Tool.Pick -> DotIcons.Pipette; Tool.Text -> DotIcons.Text.takeIf { !full }; Tool.Fill -> DotIcons.Fill.takeIf { !full }; else -> null }
            Many(rare ?: DotIcons.Ruler, "Инструменты", kit(settings, view, full, loupe), { toggle(Pop.Kit) }, chosen = rare != null || pop == Pop.Kit || busy || settings.symmetry != Symmetry.None)
            Many(DotIcons.Plus, "Вставить", add, { toggle(Pop.Insert) }, chosen = pop == Pop.Insert)
            // Цвета всегда на месте: ими и заливают, и возвращаются к перу, а ряд не прыгает от каждого инструмента.
            line(); Colors(settings, pop == Pop.Colors, pour) { toggle(Pop.Colors) }
            if (full) {
                line()
                Thickness(settings, pop == Pop.Tool, enabled = writes || settings.tool == Tool.Shape) { toggle(Pop.Tool) }
                SteadyButton(settings, pop == Pop.Steady, roomy) { toggle(Pop.Steady) }
            }
        }
    }
}

/** Всё, что не поместилось в ряд: кладут на лист, чтобы чертить, и редкие инструменты. */
private fun kit(settings: InkSettings, view: InkView, full: Boolean, loupe: () -> Unit): List<Option> = buildList {
    if (!full) {
        add(Option(DotIcons.Lasso, "Лассо", "Или просто обведите и замрите", settings.tool == Tool.Lasso) { settings.tool = Tool.Lasso })
        add(Option(DotIcons.Text, "Текст", "Печатать прямо на листе", settings.tool == Tool.Text) { settings.tool = Tool.Text })
        add(Option(DotIcons.Fill, "Заливка", "Или перетащите цвет из ряда внутрь контура", settings.tool == Tool.Fill) { settings.tool = Tool.Fill })
    }
    for (kind in RuleKind.entries) { val on = view.rule?.kind == kind; add(Option(null, kind.title, null, on, { RuleSketch(kind, it) }) { view.lay(if (on) null else kind) }) }
    add(Option(DotIcons.Tape, "Лента", "Закрыть ответ, коснуться — открыть", settings.tool == Tool.Tape) { settings.tool = Tool.Tape })
    add(Option(DotIcons.Laser, "Лазерная указка", "Светится и гаснет", settings.tool == Tool.Laser) { settings.tool = Tool.Laser })
    add(Option(DotIcons.Loupe, "Окно для мелкого письма", "Пишете крупно — выходит мелко") { loupe() })
}

/**
 * Ряд цветов. Повели вбок — соседняя палитра: Qubite, Школа, Яркая… Потянули цвет к листу — он ляжет туда, где отпустят: внутри
 * контура зальёт, на линии перекрасит.
 */
@Composable
private fun RowScope.Colors(settings: InkSettings, on: Boolean, pour: (Int, Offset, Boolean) -> Unit, open: () -> Unit) {
    val view = LocalView.current; val scope = rememberCoroutineScope(); val step = with(LocalDensity.current) { 64.dp.toPx() }
    val pull = remember { Animatable(0f) }; var way by remember { mutableIntStateOf(1) }; var named by remember { mutableStateOf(false) }; var place by remember { mutableStateOf(Rect.Zero) }
    fun colors(name: String) = settings.palettes.first { it.name == name }.colors.ifEmpty { settings.recentColors.ifEmpty { InkSettings.PALETTE } }.take(5)
    fun back() { scope.launch { pull.animateTo(0f, Motion.flow) }; scope.launch { delay(NAMED_MS); named = false } }
    Box(Modifier.pointed(Topics.COLORS).onGloballyPositioned { place = it.boundsInWindow() }.clipToBounds().pointerInput(settings) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false); var lifts = false; var gone = 0f; var turned = false
            val isStylus = down.type == PointerType.Stylus || down.type == PointerType.Eraser
            val first = awaitTouchSlopOrCancellation(down.id) { change, over -> lifts = abs(over.y) > abs(over.x); gone = over.x; change.consume() } ?: return@awaitEachGesture
            val row = colors(settings.palette.name); val color = row.getOrNull((down.position.x / size.width * row.size).toInt().coerceIn(0, row.lastIndex)) ?: return@awaitEachGesture
            if (lifts) { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); pour(color, place.topLeft + first.position, false) }
            var last = first.position
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                if (change == null) { if (lifts) pour(color, Offset.Unspecified, true); break }
                val by = change.position.x - last.x; last = change.position; change.consume()
                if (lifts) { pour(color, place.topLeft + last, !change.pressed); if (!change.pressed) break; continue }
                if (!change.pressed) break
                // Переключать палитру свайпом можно только пальцем и строго один раз за жест (перо не должно сбивать цвет при заливке).
                if (isStylus || turned) continue
                gone += by
                if (abs(gone) > step) { way = if (gone < 0) 1 else -1; turned = true; settings.turnPalette(way); named = true; view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                scope.launch { pull.snapTo(Motion.rubber(gone, step)) }
            }
            if (!lifts) back()
        }
    }) {
        AnimatedContent(settings.palette.name, Modifier.graphicsLayer { translationX = pull.value }, transitionSpec = {
            (slideInHorizontally(GLIDE) { it * way } + fadeIn(Motion.sheet)) togetherWith (slideOutHorizontally(GLIDE) { -it * way } + fadeOut(Motion.sheet))
        }, label = "palette") { name -> Row { for (color in colors(name)) Swatch(color, settings.tool.colored && settings.shade == color, settings.darkPaper, 34) { settings.dip(color) } } }
        if (named) Bubble("Палитра: ${settings.palette.name}")
    }
    PaletteButton(settings, settings.shade.takeIf { settings.tool.colored && it !in colors(settings.palette.name) }, on, open)
}
private val GLIDE = spring(Motion.sheet.dampingRatio, Motion.sheet.stiffness, IntOffset.VisibilityThreshold)
/** Сколько ещё видно имя палитры, когда палец отпустили. */
private const val NAMED_MS = 900L

/** Капля цвета с пружинной инерцией: не загораживает кончик стилуса и оставляет прицел на точке попадания. */
@Composable
fun PourDrop(pour: Pour, dark: Boolean) {
    val c = LocalColors.current
    val density = LocalDensity.current
    val shape = RoundedCornerShape(8.dp)
    val drop = 36.dp
    val tip = 12.dp
    val shift = with(density) { Offset(-28.dp.toPx(), -46.dp.toPx()) }
    val lead by animateOffsetAsState(
        targetValue = pour.at + shift,
        animationSpec = spring(dampingRatio = 0.56f, stiffness = 380f),
        label = "pourDrop",
    )
    val dropColor = Color(Brushes.visible(pour.color, dark))
    Canvas(Modifier.fillMaxSize()) {
        drawLine(dropColor.copy(alpha = 0.55f), start = lead, end = pour.at, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
    }
    Box(
        Modifier.offset { IntOffset(pour.at.x.roundToInt() - (tip / 2).roundToPx(), pour.at.y.roundToInt() - (tip / 2).roundToPx()) }
            .size(tip)
            .clip(CircleShape)
            .border(2.dp, c.panel, CircleShape)
            .padding(2.dp)
            .border(1.5.dp, dropColor, CircleShape),
    )
    Box(
        Modifier.offset { IntOffset(lead.x.roundToInt() - (drop / 2).roundToPx(), lead.y.roundToInt() - (drop / 2).roundToPx()) }
            .size(drop)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(dropColor.copy(alpha = .94f))
            .border(2.5.dp, c.panel, CircleShape),
    )
    pour.says?.let {
        QText(
            it,
            QText.small,
            c.ink,
            Modifier.offset { IntOffset(lead.x.roundToInt() + (drop / 2 + 8.dp).roundToPx(), lead.y.roundToInt() - 16.dp.roundToPx()) }
                .clip(shape)
                .background(c.panel2)
                .border(1.dp, c.line2, shape)
                .padding(10.dp, 6.dp),
        )
    }
}

/** Все цвета. Взят цвет не из ряда — он виден здесь. Зажали — выбрать палитру. */
@Composable
private fun PaletteButton(settings: InkSettings, other: Int?, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    Many(DotIcons.Palette, "Все цвета", settings.palettes.filter { it.colors.isNotEmpty() }.map { one ->
        Option(null, one.name, null, settings.palette.name == one.name, {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { for (color in one.colors.take(5)) Box(Modifier.size(16.dp).clip(CircleShape).background(Color(Brushes.visible(color, c.dark)))) }
        }) { settings.palette = one }
    }, open, chosen = on) { hovered ->
        if (other == null) DotIcon(DotIcons.Palette, if (on || hovered) c.ink else c.mute)
        else Box(Modifier.size(24.dp).clip(CircleShape).background(Color(Brushes.visible(other, settings.darkPaper))).border(2.dp, c.orange, CircleShape))
    }
}

/** Толщина пера точкой: нажать — ползунки. */
@Composable
private fun Thickness(settings: InkSettings, on: Boolean, enabled: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    val sizes = InkSettings.SIZES.getValue(settings.pen)
    Spot("Толщина и прозрачность", open, Modifier.size(44.dp), enabled, chosen = on) {
        val part = ((settings.size() - sizes.first() * .4f) / (sizes.last() * 1.6f)).coerceIn(0f, 1f)
        // «Чернила» — цветом текста панели: чёрная точка на тёмной панели не видна.
        val color = if (settings.color() == 0) c.ink else Color(settings.color())
        Canvas(Modifier.size(26.dp)) { drawCircle(color.copy(alpha = settings.opacity().coerceAtLeast(.15f)), (2f + 10f * part).dp.toPx()) }
    }
}

/** Сила стабилизации словами. */
internal fun Steady.shown() = if (rope) "верёвка" else "${(strength * 100).roundToInt()}%"

/** «Стабилизация» с её силой. Зажали — готовые наборы. */
@Composable
private fun SteadyButton(settings: InkSettings, on: Boolean, roomy: Boolean, open: () -> Unit) {
    val c = LocalColors.current; val now = settings.steady
    Many(DotIcons.Steady, "Стабилизация", Steady.PRESETS.map { (name, one) -> Option(DotIcons.Steady, name, null, one == now) { settings.steady = one } }, open, chosen = on)
    if (roomy) QText(now.shown(), QText.small, c.ink, Modifier.padding(end = 12.dp), maxLines = 1)
}

/**
 * Палитра у кончика пера: кисти, цвета и отмена — там, где рука, наверх тянуться не нужно. Открылась под удержанным пером —
 * [picker] ведёт выбор дальше, не отрывая: где отпустили, то и взято. Выбрали — ушла.
 */
@Composable
fun NearPalette(settings: InkSettings, doc: InkDocument, picker: Picker, does: (Deed) -> Unit, onSwitchRadial: (() -> Unit)? = null, done: () -> Unit) = FloatingPanel {
    val c = LocalColors.current
    @Composable fun one(key: Any, icon: FloatArray, title: String, on: Boolean, enabled: Boolean = true, act: () -> Unit) =
        IconButton(icon, title, act, Modifier.picked(picker, key, act).clip(RoundedCornerShape(10.dp)).background(if (picker.under == key) c.panel2 else Color.Transparent), enabled = enabled, chosen = on)
    Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row {
            for (pen in PenKind.entries) one(pen, pen.icon, pen.title, settings.tool == Tool.Write && settings.pen == pen) { settings.pen = pen; settings.tool = Tool.Write; done() }
            one(Tool.Erase, DotIcons.Eraser, "Ластик", settings.tool == Tool.Erase) { settings.tool = Tool.Erase; done() }
            one(Tool.Lasso, DotIcons.Lasso, "Лассо", settings.tool == Tool.Lasso) { settings.tool = Tool.Lasso; done() }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            for (color in settings.palette.colors.ifEmpty { InkSettings.PALETTE }.take(5)) {
                val take = { settings.dip(color); done() }
                Box(Modifier.picked(picker, color, take).clip(CircleShape).background(if (picker.under == color) c.panel2 else Color.Transparent)) { Swatch(color, settings.shade == color, settings.darkPaper, 36, take) }
            }
            // Отменять можно подряд: палитра ждёт.
            one(Deed.Undo, DotIcons.Undo, "Отменить", false, doc.canUndo) { does(Deed.Undo) }; one(Deed.Redo, DotIcons.Redo, "Вернуть", false, doc.canRedo) { does(Deed.Redo) }
        }
        if (onSwitchRadial != null) {
            Box(
                Modifier.padding(top = 2.dp, bottom = 2.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(role = Role.Button, onClick = onSwitchRadial)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                QText("Колесо", QText.micro, c.mute, maxLines = 1)
            }
        }
    }
}

private val paletteNames = buildMap<Int, String> {
    fun names(index: Int, vararg labels: String) = putAll(InkSettings.PALETTES[index].colors.zip(labels.toList()))
    names(1, "Синий", "Чёрный", "Красный", "Зелёный", "Серый", "Фиолетовый")
    names(2, "Жёлтый", "Персиковый", "Розовый", "Салатовый", "Голубой", "Сиреневый")
    names(3, "Розовый", "Охра", "Оливковый", "Бирюзовый", "Синий", "Лиловый")
}

internal fun colorName(color: Int) = when (color) {
    0 -> "Чернила"; InkSettings.PALETTE[1] -> "Оранжевый"; InkSettings.PALETTE[2] -> "Голубой"; InkSettings.PALETTE[3] -> "Зелёный"; InkSettings.PALETTE[4] -> "Красный"; InkSettings.YELLOW -> "Жёлтый"
    else -> paletteNames[color] ?: ("Цвет " + String.format(Locale.ROOT, "%06X", color and 0xFFFFFF))
}

@Composable
fun Swatch(color: Int, on: Boolean, dark: Boolean, zone: Int, pick: () -> Unit) {
    val c = LocalColors.current
    val scale by animateFloatAsState(if (on) 1f else .68f, spring(.44f, 314f), label = "swatch")
    val name = colorName(color)
    Box(
        Modifier.size(zone.dp, 44.dp).clickable(remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = pick)
            .semantics { contentDescription = name; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(24.dp).graphicsLayer { scaleX = scale; scaleY = scale }.clip(CircleShape).background(Color(Brushes.visible(color, dark))).border(1.dp, c.line2, CircleShape))
    }
}

/** Толщина линии. По кривой: у тонких линий важна каждая десятая. */
@Composable
fun ThicknessSlider(pen: PenKind, size: Float, modifier: Modifier = Modifier, send: (Float) -> Unit) {
    val sizes = InkSettings.SIZES.getValue(pen); val low = sizes.first() * .4f; val high = sizes.last() * 2f
    QSlider("Толщина", sqrt(((size - low) / (high - low)).coerceIn(0f, 1f)), { send(low + it * it * (high - low)) }, String.format(Locale.ROOT, "%.1f мм", size / 4.76f).replace('.', ','), modifier)
}

/** Настройка выбранного инструмента: второе нажатие на него. [steady] — к стабилизации, если своей кнопки у неё нет. */
@Composable
fun Tuning(settings: InkSettings, steady: (() -> Unit)?) {
    val c = LocalColors.current; val writes = settings.tool == Tool.Write
    Pane(when (settings.tool) { Tool.Erase -> "Ластик"; Tool.Fill -> "Заливка"; Tool.Shape -> "Линия фигуры"; else -> settings.pen.title }) {
        val fade = @Composable { QSlider("Прозрачность", settings.opacity(), { settings.fade((it * 20).roundToInt().coerceAtLeast(1) / 20f) }, "${(settings.opacity() * 100).roundToInt()}%") }
        when (settings.tool) {
            Tool.Erase -> {
                Segmented(listOf(true to "Штрих целиком", false to "Только под собой"), settings.eraseWhole, { settings.eraseWhole = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                QSlider("Размер", (settings.eraserSize - 8f) / 72f, { settings.eraserSize = 8f + it * 72f }, "${settings.eraserSize.roundToInt()}")
                QText("Заливка стирается только целиком.", QText.small, c.mute)
                QSwitch("Стёр — и снова перо", "Прежний инструмент возвращается сам", settings.eraseOnce) { settings.eraseOnce = it }
            }
            Tool.Fill -> {
                QSlider("Щели", settings.fillGap / 24f, { settings.fillGap = it * 24f }, if (settings.fillGap < .5f) "не закрывать" else "до ${settings.fillGap.roundToInt()}")
                QText("Линии сошлись не до конца — такая щель считается закрытой.", QText.small, c.mute, Modifier.padding(bottom = 12.dp))
                fade()
                QText("Нажмите внутри фигуры или перетащите туда цвет из ряда. На залитое — перекрасится.", QText.small, c.mute)
            }
            else -> {
                if (writes) {
                    Segmented(PenKind.entries.map { it to it.title }, settings.pen, { settings.pen = it }, Modifier.fillMaxWidth())
                    QText(settings.pen.about, QText.small, c.mute, Modifier.padding(vertical = 8.dp))
                }
                val sizes = InkSettings.SIZES.getValue(settings.pen)
                ThicknessSlider(settings.pen, settings.size(), send = settings::resize)
                Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Тонко", "Обычно", "Толсто", "Очень").forEachIndexed { i, name -> QButton(name, { settings.resize(sizes[i]) }, Modifier.weight(1f), if (settings.size() == sizes[i]) ButtonKind.Fill else ButtonKind.Quiet) }
                }
                fade()
                if (writes && settings.pen != PenKind.Highlighter) QSlider("Отклик на нажим", settings.sensitivity, { settings.sensitivity = it }, "${(settings.sensitivity * 100).roundToInt()}%")
                if (writes && steady != null) SheetRow(DotIcons.Steady, "Стабилизация: ${settings.steady.shown()}", "Убирает дрожь руки", steady)
            }
        }
    }
}
