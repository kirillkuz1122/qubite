package online.qubiteapp.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Откуда выезжает и куда смахивается обратно. */
enum class From(val x: Int, val y: Int) { Left(-1, 0), Right(1, 0), Top(0, -1), Bottom(0, 1) }

/** Движение того, что лежит в [Keep]: пришло — встаёт на место, убрали — уходит и только потом пропадает. */
@Composable
private fun rememberGlide(): Glide {
    val presence = LocalPresence.current; val scope = rememberCoroutineScope()
    val glide = remember { Glide(scope) }
    LaunchedEffect(presence.open) {
        // Смахнутое уже летит само: не сбивать ему скорость.
        val goal = if (presence.open) 1f else 0f
        if (glide.goal != goal) glide.to(goal)
        if (!presence.open) { snapshotFlow { glide.at }.first { it <= Glide.GONE }; presence.gone() }
    }
    return glide
}

/**
 * Тянется пальцем туда, откуда пришло ([from]), и закрывается, если смахнули; повернули палец — вернулось (D-1143).
 * Прокручиваемое содержимое отдаёт жест, только когда прокручивать больше нечего.
 */
@Composable
private fun Modifier.swipedAway(glide: Glide, from: From, close: () -> Unit): Modifier {
    val leave by rememberUpdatedState(close)
    val upright = from.y != 0; val sign = if (upright) from.y else from.x
    val nested = remember(glide, from) { object : NestedScrollConnection {
        private fun of(o: Offset) = (if (upright) o.y else o.x) * sign
        private fun back(d: Float) = if (upright) Offset(0f, d * sign) else Offset(d * sign, 0f)
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            // Окно уже сдвинуто — палец обратно сначала возвращает его.
            val d = of(available)
            if (source != NestedScrollSource.UserInput || !glide.held || glide.at >= 1f || d >= 0) return Offset.Zero
            glide.nudge(-d); return back(d)
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            val d = of(available)
            if (source != NestedScrollSource.UserInput || d <= 0) return Offset.Zero
            if (!glide.held) glide.grab()
            glide.nudge(-d); return back(d)
        }
        override suspend fun onPreFling(available: Velocity): Velocity {
            if (!glide.held || glide.at >= 1f) return Velocity.Zero
            if (glide.away(-(if (upright) available.y else available.x) * sign)) leave()
            return available
        }
    } }
    return nestedScroll(nested)
        .draggable(rememberDraggableState { glide.nudge(-it * sign) }, if (upright) Orientation.Vertical else Orientation.Horizontal,
            onDragStarted = { glide.grab() }, onDragStopped = { if (glide.away(-it * sign)) leave() })
}

/** Длина пути — размер самого окна. */
private fun Modifier.measured(glide: Glide, from: From) = onSizeChanged { glide.size = (if (from.y != 0) it.height else it.width).toFloat().coerceAtLeast(1f) }

/** За что тянут большое окно и место для письма: только за шапку — внутри рисуют и двигают. */
val LocalGrip = compositionLocalOf<Modifier> { Modifier }

/** Что под окном: темнеет вместе с его ходом, нажатие закрывает. */
@Composable
private fun Veil(glide: Glide, modifier: Modifier = Modifier, close: () -> Unit) {
    val leave by rememberUpdatedState(close)
    Box(modifier.fillMaxSize().graphicsLayer { alpha = glide.at.coerceIn(0f, 1f) }.background(LocalColors.current.veil).pointerInput(Unit) { detectTapGestures { leave() } })
}

@Composable
private fun Modifier.surface(shape: Shape): Modifier {
    val c = LocalColors.current
    // Касания окна не проваливаются на лист под ним.
    return clip(shape).background(c.panel).border(1.dp, c.line, shape).pointerInput(Unit) { detectTapGestures { } }
}

/** Шапка окна или панели: название, свои кнопки, крестик. [back] — шаг назад внутри окна. */
@Composable
fun Head(title: String, close: () -> Unit, closing: String = "Закрыть", back: (() -> Unit)? = null, extra: @Composable RowScope.() -> Unit = {}) {
    val c = LocalColors.current
    Row(LocalGrip.current.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(DotIcons.Back, "Назад", back, Modifier.offset(x = (-12).dp))
        QText(title, QText.window, c.ink, Modifier.weight(1f), maxLines = 2)
        extra()
        IconButton(DotIcons.Close, closing, close, Modifier.offset(x = 12.dp), tint = c.dim)
    }
}

/**
 * Окно, как `Sheet` на сайте: на планшете вырастает по центру, на телефоне выезжает снизу. Смахнули вниз, нажали мимо
 * или «Назад» — закрылось. [foot] — главная кнопка под прокруткой, [back] — шаг назад внутри окна. Класть в [Keep], чтобы оно уходило, а не пропадало.
 */
@Composable
fun Sheet(title: String, onClose: () -> Unit, wide: Boolean, foot: (@Composable ColumnScope.() -> Unit)? = null, back: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Window(onClose, wide, Modifier.semantics { paneTitle = title }) { most ->
    val side = if (wide) 24.dp else 16.dp; val end = if (wide) Modifier else Modifier.navigationBarsPadding()
    Column(Modifier.heightIn(max = most)) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).then(if (foot == null) end else Modifier).padding(side, if (wide) 8.dp else 16.dp, side, if (foot == null) 24.dp else 8.dp)) {
            Head(title, onClose, back = back)
            Spacer(Modifier.height(8.dp))
            content()
        }
        // Главная кнопка не прокручивается: она на виду, сколько бы ни раскрыли выше.
        if (foot != null) Column(end.padding(side, 8.dp, side, 24.dp), content = foot)
    }
}

/** Большое окно почти во весь экран: обрезка, таблица, схема, все листы. */
@Composable
fun BigSheet(onClose: () -> Unit, wide: Boolean, content: @Composable ColumnScope.() -> Unit) = Window(onClose, wide, Modifier, big = true) {
    Column(Modifier.fillMaxSize().padding(16.dp), content = content)
}

@Composable
private fun Window(onClose: () -> Unit, wide: Boolean, modifier: Modifier, big: Boolean = false, content: @Composable (Dp) -> Unit) {
    val glide = rememberGlide(); val c = LocalColors.current
    BackHandler(LocalPresence.current.open) { onClose() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Veil(glide, close = onClose)
        val high = maxHeight
        // Большому окну по краям нужен воздух: видно, что под ним.
        val box = if (big) Modifier.fillMaxSize().safeDrawingPadding().padding(if (wide) 24.dp else 8.dp) else Modifier.fillMaxSize().imePadding().then(if (wide) Modifier.safeDrawingPadding().padding(24.dp) else Modifier)
        Box(box, contentAlignment = if (wide || big) Alignment.Center else Alignment.BottomCenter) {
            val shape = if (wide || big) RoundedCornerShape(12.dp) else RoundedCornerShape(12.dp, 12.dp, 0.dp, 0.dp)
            Box(
                modifier.then(if (big) Modifier.widthIn(max = 1_120.dp).fillMaxSize() else Modifier.widthIn(max = if (wide) 480.dp else Dp.Infinity).fillMaxWidth())
                    .graphicsLayer {
                        val v = glide.at; val part = v.coerceIn(0f, 1f)
                        if (wide || big) {
                            alpha = part
                            translationY = if (glide.held) (1 - part) * size.height else (1 - v) * 16.dp.toPx()
                            if (!glide.held) { scaleX = .95f + .05f * v; scaleY = scaleX }
                        } else translationY = (1 - part) * size.height
                    }
                    .measured(glide, From.Bottom).then(if (big) Modifier else Modifier.swipedAway(glide, From.Bottom, onClose)).surface(shape),
            ) {
                CompositionLocalProvider(LocalGrip provides if (big) Modifier.swipedAway(glide, From.Bottom, onClose) else Modifier) { content(if (wide) minOf(high * .8f, 720.dp) else high * .86f) }
                if (!wide && !big) Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).size(60.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(c.dim))
            }
        }
    }
}

/**
 * Боковая панель. На планшете — у края [from] во всю высоту, на телефоне то же, но снизу; смахнули обратно — закрылась.
 * Лист под ней остаётся рабочим. Класть в [Keep].
 */
@Composable
fun BoxScope.SidePanel(onClose: () -> Unit, wide: Boolean, from: From = From.Right, content: @Composable ColumnScope.() -> Unit) {
    val glide = rememberGlide()
    BackHandler(LocalPresence.current.open) { onClose() }
    Side(glide, if (wide) from else From.Bottom, if (wide) SIDE else Dp.Infinity, onClose, content)
}

/** Панель, которую ещё и вытягивают пальцем от края ([Glide] держит тот, кто ловит жест). [veiled] — лист под ней ждёт. */
@Composable
fun BoxScope.Drawer(glide: Glide, from: From, veiled: Boolean, content: @Composable ColumnScope.() -> Unit) {
    if (!glide.seen) return
    BackHandler(glide.goal == 1f) { glide.to(0f) }
    if (veiled) Veil(glide, Modifier.swipedAway(glide, from) {}) { glide.to(0f) }
    Side(glide, from, SIDE, {}, content)
}

@Composable
private fun BoxScope.Side(glide: Glide, from: From, wide: Dp, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val upright = from.y != 0; val shape = RoundedCornerShape(12.dp)
    Box(Modifier.align(when (from) { From.Left -> Alignment.CenterStart; From.Right -> Alignment.CenterEnd; From.Top -> Alignment.TopCenter; From.Bottom -> Alignment.BottomCenter }).safeDrawingPadding().imePadding().padding(8.dp)) {
        BoxWithConstraints {
            Column(
                Modifier.graphicsLayer {
                    // Чуть дальше своего размера: у края не остаётся полоски.
                    val gone = 1 - glide.at.coerceIn(0f, 1f)
                    translationX = from.x * gone * (size.width + 24.dp.toPx()); translationY = from.y * gone * (size.height + 24.dp.toPx())
                }.measured(glide, from).swipedAway(glide, from, close).surface(shape)
                    .then(if (upright) Modifier.fillMaxWidth().heightIn(max = maxHeight * .6f) else Modifier.width(minOf(wide, maxWidth - 32.dp)).fillMaxHeight()).padding(16.dp),
                Arrangement.spacedBy(12.dp), content = content,
            )
        }
    }
}

/**
 * Окошко настроек у панели инструментов: вырастает под ней (на телефоне — над ней) и смахивается туда же. [aside] — сбоку:
 * то, что настраивают, лежит посередине листа. [bottom] — место снизу, которое уже занято (например, карточкой обучения). Класть в [Keep].
 */
@Composable
fun BoxScope.Flyout(onClose: () -> Unit, wide: Boolean, aside: Boolean = false, bottom: Dp = 0.dp, content: @Composable () -> Unit) {
    val glide = rememberGlide(); val from = if (wide) From.Top else From.Bottom
    Box(
        Modifier.align(if (!wide) Alignment.BottomCenter else if (aside) Alignment.TopEnd else Alignment.TopCenter).safeDrawingPadding().imePadding().padding(top = if (wide) 64.dp else 0.dp, bottom = if (wide) bottom else 64.dp)
            .graphicsLayer {
                val v = glide.at; val part = v.coerceIn(0f, 1f)
                alpha = part
                translationY = from.y * if (glide.held) (1 - part) * size.height else (1 - v) * 16.dp.toPx()
                if (!glide.held) { scaleX = .95f + .05f * v; scaleY = scaleX }
            }.measured(glide, from).swipedAway(glide, from, onClose),
    ) { content() }
}

/**
 * Окошко у места [place] окна: у кончика пера, у кнопки. Вырастает из него вверх или вниз ([below]), а не помещается — в другую
 * сторону. Лист под ним рабочий: коснулись — хозяин сам его уберёт. Класть в [Keep].
 */
@Composable
fun BoxScope.Near(place: Rect, below: Boolean = false, content: @Composable () -> Unit) {
    val glide = rememberGlide()
    Box(Modifier.align(Alignment.TopStart).layout { measurable, limits ->
        val edge = 8.dp.roundToPx(); val gap = (if (below) 8.dp else 28.dp).roundToPx()
        val made = measurable.measure(limits.copy(minWidth = 0, minHeight = 0, maxHeight = (limits.maxHeight - edge * 2).coerceAtLeast(0)))
        val x = (place.center.x.roundToInt() - made.width / 2).coerceIn(edge, (limits.maxWidth - made.width - edge).coerceAtLeast(edge))
        val up = place.top.roundToInt() - made.height - gap; val down = place.bottom.roundToInt() + gap; val low = down + made.height + edge <= limits.maxHeight
        val under = if (below) low || up < edge else up < edge && low
        layout(limits.maxWidth, limits.maxHeight) { made.placeWithLayer(x, (if (under) down else up).coerceIn(edge, (limits.maxHeight - made.height - edge).coerceAtLeast(edge))) {
            val v = glide.at; alpha = v.coerceIn(0f, 1f); scaleX = .7f + .3f * v; scaleY = scaleX
            transformOrigin = TransformOrigin(((place.center.x - x) / made.width).coerceIn(0f, 1f), if (under) 0f else 1f)
        } }
    }) { content() }
}

/**
 * Полоса у нижнего края: проигрыватель, окно мелкого письма, место для письма от руки. [close] — её смахивают вниз,
 * но только за шапку ([LocalGrip]): на остальном ведут пальцем и пером. Класть в [Keep].
 */
@Composable
fun BoxScope.Bar(modifier: Modifier = Modifier, close: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val glide = rememberGlide()
    Box(modifier.align(Alignment.BottomCenter).measured(glide, From.Bottom).graphicsLayer { translationY = (1 - glide.at.coerceIn(0f, 1f)) * size.height }) {
        CompositionLocalProvider(LocalGrip provides if (close == null) Modifier else Modifier.swipedAway(glide, From.Bottom, close), content = content)
    }
}

/** Известие сверху: выезжает из-за края и смахивается вверх (D-1144). Класть в [Keep]. */
@Composable
fun BoxScope.Notice(close: () -> Unit, content: @Composable () -> Unit) {
    val glide = rememberGlide()
    Box(
        Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(16.dp).widthIn(max = 480.dp)
            .graphicsLayer { translationY = -(1 - glide.at.coerceIn(0f, 1f)) * (size.height + 48.dp.toPx()) }.measured(glide, From.Top).swipedAway(glide, From.Top, close),
    ) { content() }
}

/** Короткое сообщение: [undo] — «Отменить» или другое действие справа. */
class Said(val text: String, val bad: Boolean = false, val label: String = "Отменить", val undo: (() -> Unit)? = null)

/** Сообщение внизу, как `Toast`: поднимается, пять секунд держится и гаснет. Класть в [Keep]. */
@Composable
fun BoxScope.Toast(said: Said, modifier: Modifier = Modifier, done: () -> Unit) {
    val c = LocalColors.current; val glide = rememberGlide(); val shape = RoundedCornerShape(12.dp); val density = LocalDensity.current
    LaunchedEffect(said) { delay(HOLD_MS); done() }
    Row(
        modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp, 0.dp, 16.dp, 80.dp).widthIn(max = 480.dp)
            .graphicsLayer { val v = glide.at; alpha = v.coerceIn(0f, 1f); translationY = (1 - v) * with(density) { 24.dp.toPx() } }
            .measured(glide, From.Bottom).swipedAway(glide, From.Bottom, done).clip(shape).background(c.panel).border(1.dp, c.line2, shape).padding(start = 16.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (said.bad) c.red else if (said.undo != null) c.green else c.sky))
        QText(said.text, QText.small, c.ink, Modifier.weight(1f, fill = false).padding(vertical = 12.dp).then(if (said.undo == null) Modifier.padding(end = 16.dp) else Modifier))
        said.undo?.let { undo ->
            Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button) { undo(); done() }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { QText(said.label, QText.small, c.orangeInk) }
        }
    }
}

/** Строка выбора в окне: значок, название, пояснение. */
@Composable
fun SheetRow(icon: FloatArray, title: String, hint: String?, onClick: () -> Unit, tint: androidx.compose.ui.graphics.Color? = null) {
    val c = LocalColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).pointed(title).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        DotIcon(icon, tint ?: c.mute)
        Column(Modifier.weight(1f)) {
            QText(title, QText.ui, tint ?: c.ink)
            if (hint != null) QText(hint, QText.small, c.mute)
        }
    }
}

private val SIDE = 400.dp
private const val HOLD_MS = 5_000L
