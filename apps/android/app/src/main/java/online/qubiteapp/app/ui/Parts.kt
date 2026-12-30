package online.qubiteapp.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun QText(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    BasicText(text, modifier, style.copy(color = color), overflow = TextOverflow.Ellipsis, maxLines = maxLines)

@Composable
fun DotIcon(dots: FloatArray, color: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) =
    Canvas(modifier.size(size)) {
        val k = this.size.width / 20f
        for (i in dots.indices step 3) drawCircle(color, dots[i + 2] * k, Offset(dots[i] * k, dots[i + 1] * k))
    }

/** Кнопка-значок: зона 44×44, под пальцем сжимается. Навели перо или задержали палец — под ней подпись ([Tip]). */
@Composable
fun IconButton(
    icon: FloatArray, label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, chosen: Boolean = false, fill: Boolean = false, tint: Color? = null,
) {
    val c = LocalColors.current
    Spot(label, onClick, modifier.size(44.dp), enabled, chosen, fill) { DotIcon(icon, tint ?: if (fill) c.onAccent else if (chosen || it) c.ink else c.mute) }
}

/** То же со своим рисунком внутри: [content] знает, навели ли на кнопку. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Spot(label: String, onClick: () -> Unit, modifier: Modifier, enabled: Boolean = true, chosen: Boolean = false, fill: Boolean = false, content: @Composable BoxScope.(Boolean) -> Unit) {
    val c = LocalColors.current; val menus = LocalMenus.current
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState(); val hovered by touch.collectIsHoveredAsState()
    val scale by animateFloatAsState(if (pressed) .86f else 1f, Motion.button, label = "press")
    val shape = RoundedCornerShape(10.dp); var held by remember { mutableStateOf(false) }
    Box(
        modifier.pointed(label).graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else .45f }
            .ring(touch, shape).clip(shape)
            .background(if (fill) c.orange else if (chosen) c.panel2 else Color.Transparent)
            // Задержали — человек спрашивает, что это: показать подпись, а не нажимать.
            .combinedClickable(touch, null, enabled, role = Role.Button, onLongClick = { held = true }, onClick = { menus.open = null; onClick() })
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) { content(hovered); Tip(label, touch, held) { held = false } }
}

enum class ButtonKind { Fill, Plain, Quiet }

/**
 * Кнопка действия: точка есть у главной и обычной, у тихой — никогда (DESIGN_SYSTEM §0.1). [busy] — идёт действие: вместо
 * точки бегут три, а текст прежний.
 */
@Composable
fun QButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, kind: ButtonKind = ButtonKind.Plain, enabled: Boolean = true, busy: Boolean = false) {
    val c = LocalColors.current
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState(); val hovered by touch.collectIsHoveredAsState()
    val scale by animateFloatAsState(if (pressed) .9f else 1f, Motion.button, label = "press")
    val shape = RoundedCornerShape(10.dp); val on = enabled && !busy
    val dot = if (kind == ButtonKind.Fill) c.onAccent else c.orange
    Row(
        modifier.heightIn(min = 44.dp).pointed(text)
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else .45f }
            .ring(touch, shape).clip(shape)
            .background(when (kind) { ButtonKind.Fill -> if (hovered) c.orangeHover else c.orange; ButtonKind.Plain -> if (hovered) c.panel2 else Color.Transparent; ButtonKind.Quiet -> if (pressed) c.panel2 else Color.Transparent })
            .then(if (kind == ButtonKind.Plain) Modifier.border(1.dp, if (pressed) c.mute else c.line2, shape) else Modifier)
            .clickable(touch, null, on, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (kind == ButtonKind.Quiet) 12.dp else 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) Loader(dot) else if (kind != ButtonKind.Quiet) Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(dot))
        QText(text, QText.ui, when (kind) { ButtonKind.Fill -> c.onAccent; ButtonKind.Plain -> c.ink; ButtonKind.Quiet -> if (hovered || pressed) c.ink else c.mute }, maxLines = 1)
    }
}

/** Три точки, как `Loader` на сайте: что-то идёт. */
@Composable
fun Loader(color: Color = LocalColors.current.orange, modifier: Modifier = Modifier) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(260); step = (step + 1) % 3 } }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) { for (i in 0..2) Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (i == step) color else color.copy(alpha = .3f))) }
}

/** Фокус с клавиатуры: оранжевый контур вокруг (DESIGN_SYSTEM §2). */
@Composable
private fun Modifier.ring(touch: InteractionSource, shape: RoundedCornerShape): Modifier {
    val focused by touch.collectIsFocusedAsState()
    return if (focused) border(2.dp, LocalColors.current.orange, shape) else this
}

/** Отклик строк, плиток и карточек на палец и курсор: подложка чуть темнее, без кругов и волн. */
class Touched(private val c: QColors) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource, c)
    override fun equals(other: Any?) = other is Touched && other.c === c
    override fun hashCode() = c.hashCode()

    private class Node(private val source: InteractionSource, private val c: QColors) : Modifier.Node(), DrawModifierNode {
        private val held = HashSet<Any>()
        override fun onAttach() { coroutineScope.launch { source.interactions.collect { one ->
            when (one) {
                is PressInteraction.Press, is HoverInteraction.Enter, is FocusInteraction.Focus -> held += one
                is PressInteraction.Release -> held -= one.press
                is PressInteraction.Cancel -> held -= one.press
                is HoverInteraction.Exit -> held -= one.enter
                is FocusInteraction.Unfocus -> held -= one.focus
            }
            invalidateDraw()
        } } }
        override fun ContentDrawScope.draw() {
            drawContent()
            val veil = if (held.any { it is PressInteraction.Press }) .1f else if (held.any { it is HoverInteraction.Enter }) .05f else 0f
            if (veil > 0) drawRect(c.ink.copy(alpha = veil))
            if (held.any { it is FocusInteraction.Focus }) drawRoundRect(c.orange, cornerRadius = CornerRadius(8.dp.toPx()), style = Stroke(2.dp.toPx()))
        }
    }
}

/** Плавающая панель: то, что лежит поверх листа. */
@Composable
fun FloatingPanel(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val c = LocalColors.current
    val shape = RoundedCornerShape(14.dp)
    // Касания панели не проваливаются на лист под ней.
    Box(modifier.clip(shape).background(c.panel).border(1.dp, c.line, shape).pointerInput(Unit) { detectTapGestures { } }, content = content)
}

/** Запрос на рукописный ввод пером для любого [QField]. */
class StylusRequest(val label: String, val text: String, val onApply: (String) -> Unit)
val LocalStylusWrite = staticCompositionLocalOf<((StylusRequest) -> Unit)?>(defaultFactory = { null })

@Composable
fun QField(
    value: String, onValue: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    singleLine: Boolean = true, action: ImeAction = ImeAction.Done, onAction: () -> Unit = {},
    stylusFallback: Boolean = true,
) {
    val c = LocalColors.current
    val stylusWrite = if (stylusFallback) LocalStylusWrite.current else null
    val currentText by rememberUpdatedState(value)
    val currentOnValue by rememberUpdatedState(onValue)
    val shape = RoundedCornerShape(12.dp); val touch = remember { MutableInteractionSource() }; val focused by touch.collectIsFocusedAsState()
    val stylusMod = if (stylusWrite != null) {
        Modifier.pointerInput(stylusWrite, label) {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull() ?: continue
                    if (down.pressed && !down.previousPressed && down.type == PointerType.Stylus) {
                        down.consume()
                        stylusWrite(StylusRequest(label, currentText) { currentOnValue(it) })
                    }
                }
            }
        }
    } else Modifier
    BasicTextField(
        value, onValue,
        modifier.then(stylusMod).heightIn(min = 44.dp).clip(shape).background(c.bg2).border(1.dp, if (focused) c.orange else c.line2, shape)
            .semantics { contentDescription = label }, interactionSource = touch,
        textStyle = QText.body.copy(color = c.ink), singleLine = singleLine, maxLines = if (singleLine) 1 else 5,
        cursorBrush = SolidColor(c.orange),
        keyboardOptions = KeyboardOptions(imeAction = action),
        keyboardActions = KeyboardActions(onAny = { onAction() }),
        decorationBox = { field ->
            Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) QText(label, QText.body, c.dim, maxLines = 1)
                field()
            }
        },
    )
}

/**
 * Выбор одного из нескольких, как `Segmented`: подложка перетекает к выбранному, её можно и тащить пальцем.
 * Края подложки движутся с разной массой — поэтому она тянется, как капля.
 */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, value: T, onPick: (T) -> Unit, modifier: Modifier = Modifier) {
    val c = LocalColors.current; val shape = RoundedCornerShape(12.dp); val gap = 4.dp
    val pick by rememberUpdatedState(onPick); val all by rememberUpdatedState(options)
    val index = options.indexOfFirst { it.first == value }
    /** Где палец держит подложку: номер пункта с долями; null — не держит. */
    var held by remember { mutableStateOf<Float?>(null) }
    val goal = held ?: index.coerceAtLeast(0).toFloat()
    // Пункт занимает место по длине подписи; [edges] — где он начинается, в долях ширины.
    val shares = options.map { it.second.length.coerceAtLeast(4) + 3f }; val total = shares.sum()
    val edges = shares.runningFold(0f) { sum, one -> sum + one / total }
    val places by rememberUpdatedState(edges)
    val first by animateFloatAsState(goal, if (held != null) snap<Float>() else Motion.flow, label = "flow")
    val second by animateFloatAsState(goal, if (held != null) snap<Float>() else Motion.sheet, label = "tail")
    Box(
        modifier.height(IntrinsicSize.Min).clip(shape).background(c.bg2).border(1.dp, c.line, shape).padding(gap)
            .drawBehind {
                if (index < 0) return@drawBehind
                val g = gap.toPx(); val wide = size.width - g * options.lastIndex
                fun left(at: Float): Float { val i = at.toInt().coerceIn(0, options.lastIndex); val next = edges[minOf(i + 1, options.lastIndex)]; return (edges[i] + (next - edges[i]) * (at - i)) * wide + at * g }
                fun right(at: Float): Float { val i = at.toInt().coerceIn(0, options.lastIndex); val next = edges[minOf(i + 2, options.size)]; return (edges[i + 1] + (next - edges[i + 1]) * (at - i)) * wide + at * g }
                val a = left(minOf(first, second)); val b = right(maxOf(first, second))
                drawRoundRect(c.panel2, Offset(a, 0f), Size((b - a).coerceAtLeast(0f), size.height), CornerRadius(8.dp.toPx()))
            }
            .pointerInput(Unit) {
                // Номер пункта с долями под пальцем: середина пункта — целое число.
                fun under(x: Float): Float { val part = (x / size.width).coerceIn(0f, 1f); val i = (places.indexOfLast { it <= part }).coerceIn(0, all.lastIndex); return (i + (part - places[i]) / (places[i + 1] - places[i]) - .5f).coerceIn(0f, all.lastIndex.toFloat()) }
                detectHorizontalDragGestures(
                    onDragStart = { held = under(it.x) },
                    onDragEnd = { held?.let { pick(all[it.roundToInt()].first) }; held = null }, onDragCancel = { held = null },
                ) { change, _ -> change.consume(); held = under(change.position.x) }
            },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            options.forEachIndexed { i, (option, text) ->
                Box(
                    Modifier.weight(shares[i]).fillMaxHeight().heightIn(min = 44.dp).clip(RoundedCornerShape(8.dp))
                        .clickable(remember { MutableInteractionSource() }, null, role = Role.Tab) { pick(option) }.semantics { selected = i == index }.padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) { QText(text, QText.small.copy(textAlign = TextAlign.Center), if (i == index) c.ink else c.mute, maxLines = 2) }
            }
        }
    }
}

/** Ряд, который листают вбок. Тает у края, за которым есть ещё: иначе спрятанную кнопку не найти. [ground] — цвет под рядом. */
@Composable
fun Modifier.sideways(ground: Color = LocalColors.current.panel): Modifier {
    val scroll = rememberScrollState()
    return drawWithContent {
        drawContent()
        val wide = 32.dp.toPx(); val none = ground.copy(alpha = 0f)
        if (scroll.canScrollBackward) drawRect(Brush.horizontalGradient(listOf(ground, none), 0f, wide), size = Size(wide, size.height))
        if (scroll.canScrollForward) drawRect(Brush.horizontalGradient(listOf(none, ground), size.width - wide, size.width), Offset(size.width - wide, 0f), Size(wide, size.height))
    }.horizontalScroll(scroll)
}

/** Один из фильтров в ряду: папка, вид. [role] — кнопка, если это не выбор, а действие; [on] тогда — главное из них. */
@Composable
fun Chip(text: String, on: Boolean, role: Role = Role.Tab, pick: () -> Unit) {
    val c = LocalColors.current; val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier.heightIn(min = 44.dp).clip(shape).background(if (on) c.panel2 else Color.Transparent).border(1.dp, if (on) c.orange else c.line, shape)
            .clickable(role = role, onClick = pick).then(if (role != Role.Button) Modifier.semantics { selected = on } else Modifier).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { QText(text, QText.small, if (on) c.ink else c.mute, maxLines = 1) }
}

/** Строка настройки: [now] — что выбрано. Нажали — подробное раскрывается под ней, а если не поместилось, окно подвигается к нему само. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Unfold(label: String, now: String, open: Boolean, onOpen: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalColors.current; val scope = rememberCoroutineScope(); val near = remember { BringIntoViewRequester() }
    val turn by animateFloatAsState(if (open) 180f else 0f, Motion.sheet, label = "unfold")
    val size = spring(Motion.sheet.dampingRatio, Motion.sheet.stiffness, IntSize.VisibilityThreshold)
    Column(Modifier.bringIntoViewRequester(near).onSizeChanged { if (open) scope.launch { near.bringIntoView() } }) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { onOpen(!open) }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            QText(label, QText.ui, c.ink, Modifier.weight(1f)); QText(now, QText.small, c.orangeInk, maxLines = 1)
            DotIcon(DotIcons.Down, c.dim, modifier = Modifier.rotate(turn))
        }
        AnimatedVisibility(open, enter = expandVertically(size) + fadeIn(Motion.sheet), exit = shrinkVertically(size) + fadeOut(Motion.sheet)) { Column(Modifier.padding(bottom = 8.dp), content = content) }
    }
}

/** Ползунок с подписью и значением. */
@Composable
fun QSlider(label: String, value: Float, onValue: (Float) -> Unit, shown: String, modifier: Modifier = Modifier) {
    val c = LocalColors.current
    var width by remember { mutableIntStateOf(1) }
    val send by rememberUpdatedState(onValue)
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            QText(label, QText.small, c.ink)
            QText(shown, QText.small, c.mute)
        }
        Canvas(
            Modifier.fillMaxWidth().height(44.dp).onSizeChanged { width = it.width.coerceAtLeast(1) }
                .pointerInput(Unit) { detectTapGestures { send((it.x / width).coerceIn(0f, 1f)) } }
                .pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> change.consume(); send((change.position.x / width).coerceIn(0f, 1f)) } }
                .semantics { contentDescription = "$label: $shown" },
        ) {
            val y = size.height / 2; val r = 10.dp.toPx(); val end = r + (size.width - 2 * r) * value.coerceIn(0f, 1f)
            val h = 4.dp.toPx()
            drawRoundRect(c.panel2, Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h / 2))
            drawRoundRect(c.orange, Offset(0f, y - h / 2), Size(end, h), CornerRadius(h / 2))
            drawCircle(c.orange, r, Offset(end, y))
        }
    }
}

@Composable
fun QSwitch(label: String, hint: String?, on: Boolean, onChange: (Boolean) -> Unit) {
    val c = LocalColors.current
    val place by animateFloatAsState(if (on) 1f else 0f, Motion.switch, label = "switch")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Switch) { onChange(!on) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            QText(label, QText.ui, c.ink)
            if (hint != null) QText(hint, QText.small, c.mute)
        }
        Canvas(Modifier.size(44.dp, 26.dp)) {
            drawRoundRect(if (on) c.orange else c.panel2, cornerRadius = CornerRadius(size.height / 2))
            val r = size.height / 2 - 4.dp.toPx()
            drawCircle(if (on) c.onAccent else c.mute, r, Offset(size.height / 2 + (size.width - size.height) * place, size.height / 2))
        }
    }
}
