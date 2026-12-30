package online.qubiteapp.app.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Выбор не отрывая пальца: каждый пункт знает своё место на экране; тот, над которым палец, подсвечен, отпустили — выбран. Ведёт
 * тот, у кого касание: кнопка ([Many]) или сам лист под пером.
 */
@Stable
class Picker {
    private class Spot(val box: Rect, val act: () -> Unit)
    private val spots = LinkedHashMap<Any, Spot>()
    /** Над чем палец. */
    var under by mutableStateOf<Any?>(null); private set

    fun put(key: Any, box: Rect, act: () -> Unit) { spots[key] = Spot(box, act) }
    fun remove(key: Any) { spots -= key }
    /** Палец в точке окна [at]; true — перешёл на другой пункт. */
    fun move(at: Offset): Boolean { val was = under; under = spots.entries.firstOrNull { it.value.box.contains(at) }?.key; return under != null && under != was }
    /** Отпустили; true — что-то выбрано. */
    fun drop(): Boolean { val spot = under?.let(spots::get); under = null; spot?.act?.invoke(); return spot != null }
}

/** Пункт [key] выбора [picker]: на нём отпустили палец — случилось [act]. */
@Composable
fun Modifier.picked(picker: Picker, key: Any, act: () -> Unit): Modifier {
    val now by rememberUpdatedState(act)
    DisposableEffect(picker, key) { onDispose { picker.remove(key) } }
    return onGloballyPositioned { picker.put(key, it.boundsInWindow()) { now() } }
}

/** Одно из нескольких за общей кнопкой: [hint] — чем отличается, [art] — свой рисунок вместо значка. */
class Option(val icon: FloatArray?, val title: String, val hint: String? = null, val on: Boolean = false, val art: (@Composable (Color) -> Unit)? = null, val pick: () -> Unit)

/** Список, который выпал из кнопки на месте [anchor]; [columns] больше одного — плитками. */
class Menu(val anchor: Rect, val options: List<Option>, val columns: Int) { val picker = Picker() }
/** Открытый список: на экране он один. */
@Stable
class Menus { var open by mutableStateOf<Menu?>(null) }
val LocalMenus = staticCompositionLocalOf { Menus() }

/**
 * Кнопка, за которой несколько инструментов: уголок из точек это и показывает. Нажали — [onClick]; своего дела у кнопки нет — тоже
 * список. Зажали — под ней выпал список, и, не отпуская, ведут к нужному; отпустили сразу — список ждёт обычного нажатия.
 */
@Composable
fun Many(
    icon: FloatArray, label: String, options: List<Option>, onClick: (() -> Unit)?, modifier: Modifier = Modifier,
    chosen: Boolean = false, columns: Int = 1, corner: Boolean = onClick != null, fill: Boolean = false,
    content: (@Composable BoxScope.(Boolean) -> Unit)? = null,
) {
    val c = LocalColors.current; val menus = LocalMenus.current; val view = LocalView.current; val touch = remember { MutableInteractionSource() }
    val hovered by touch.collectIsHoveredAsState(); var pressed by remember { mutableStateOf(false) }; var place by remember { mutableStateOf(Rect.Zero) }
    val click by rememberUpdatedState(onClick); val all by rememberUpdatedState(options)
    val scale by animateFloatAsState(if (pressed) .86f else 1f, Motion.button, label = "press")
    fun drop(): Menu { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); return Menu(place, all, columns).also { menus.open = it } }
    fun press() { val mine = menus.open?.anchor == place; menus.open = null; val act = click; if (act != null) act() else if (!mine) menus.open = Menu(place, all, columns) }
    val bg = when {
        fill -> if (hovered) c.orangeHover else c.orange
        chosen -> c.panel2
        else -> Color.Transparent
    }
    Box(
        modifier.then(if (fill) Modifier.heightIn(min = 44.dp) else Modifier.size(44.dp)).pointed(label).onGloballyPositioned { place = it.boundsInWindow() }.graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(10.dp)).background(bg).drawWithContent {
                drawContent()
                if (!corner) return@drawWithContent
                val r = 1.1.dp.toPx(); val x = size.width - 6.dp.toPx(); val y = size.height - 6.dp.toPx(); val step = 3.4.dp.toPx()
                val dot = if (fill) c.onAccent.copy(alpha = .55f) else c.dim
                for ((dx, dy) in CORNER) drawCircle(dot, r, Offset(x - dx * step, y - dy * step))
            }
            .hoverable(touch).pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(); pressed = true; var gone = false
                    val up = try { withTimeout(HOLD_MS) { waitForUpOrCancellation().also { gone = it == null } } } catch (_: PointerEventTimeoutCancellationException) { null }
                    pressed = false
                    if (gone) return@awaitEachGesture
                    if (up != null) { up.consume(); press(); return@awaitEachGesture }
                    val menu = drop()
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (menu.picker.move(place.topLeft + change.position)) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        if (!change.pressed) { if (menu.picker.drop()) menus.open = null; break }
                    }
                }
            }
            .semantics { role = Role.Button; contentDescription = label; selected = chosen; onClick { press(); true }; onLongClick { drop(); true } },
        contentAlignment = Alignment.Center,
    ) {
        if (content != null) content(hovered) else DotIcon(icon, if (fill) c.onAccent else if (chosen || hovered) c.ink else c.mute)
        if (!fill) Tip(label, touch, false) {}
    }
}
private val CORNER = listOf(0 to 0, 1 to 0, 0 to 1)
/** Зажали — это уже не нажатие. Короче системного: список должен открываться сразу. */
private const val HOLD_MS = 280L

/** Слой, где показывается выпавший список: класть последним, поверх всего. */
@Composable
fun BoxScope.MenuLayer(menus: Menus) = Keep(menus.open) { menu ->
    BackHandler(menus.open != null) { menus.open = null }
    Near(menu.anchor, below = true) { FloatingPanel {
        if (menu.columns == 1) Column(Modifier.width(320.dp).padding(4.dp)) { menu.options.forEachIndexed { i, one -> Line(menu, i, one) { menus.open = null } } }
        else Column(Modifier.padding(8.dp), Arrangement.spacedBy(4.dp)) {
            for (row in menu.options.withIndex().chunked(menu.columns)) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { for ((i, one) in row) Tile(menu, i, one) { menus.open = null } }
        }
    } }
}

@Composable
private fun Line(menu: Menu, key: Int, one: Option, close: () -> Unit) {
    val c = LocalColors.current; val lit = menu.picker.under == key
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).pointed(one.title).picked(menu.picker, key, one.pick).clip(RoundedCornerShape(10.dp)).background(if (lit) c.panel2 else Color.Transparent)
            .clickable(role = Role.RadioButton) { one.pick(); close() }.semantics { selected = one.on }.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Art(one, if (lit || one.on) c.ink else c.mute)
        Column(Modifier.weight(1f)) { QText(one.title, QText.ui, c.ink, maxLines = 1); if (one.hint != null) QText(one.hint, QText.small, c.mute) }
        if (one.on) DotIcon(DotIcons.Check, c.orange, 14.dp)
    }
}

@Composable
private fun Tile(menu: Menu, key: Int, one: Option, close: () -> Unit) {
    val c = LocalColors.current; val lit = menu.picker.under == key
    Column(
        Modifier.width(76.dp).pointed(one.title).picked(menu.picker, key, one.pick).clip(RoundedCornerShape(10.dp)).background(if (lit || one.on) c.panel2 else Color.Transparent)
            .clickable(role = Role.RadioButton) { one.pick(); close() }.semantics { contentDescription = one.title; selected = one.on }.padding(4.dp, 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { Art(one, if (one.on) c.orange else c.ink); QText(one.hint ?: one.title, QText.micro, if (lit) c.ink else c.mute, maxLines = 1) }
}

@Composable
private fun Art(one: Option, color: Color) { val art = one.art; if (art != null) art(color) else if (one.icon != null) DotIcon(one.icon, color) else Spacer(Modifier.size(20.dp)) }
