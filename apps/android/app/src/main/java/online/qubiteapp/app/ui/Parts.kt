package online.qubiteapp.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Одна физика нажатия, как в `@qubite/motion`: масса 0,7, вязкость 11, жёсткость 220. */
private val press = spring<Float>(dampingRatio = .44f, stiffness = 314f)

@Composable
fun QText(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    BasicText(text, modifier, style.copy(color = color), overflow = TextOverflow.Ellipsis, maxLines = maxLines)

@Composable
fun DotIcon(dots: FloatArray, color: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) =
    Canvas(modifier.size(size)) {
        val k = this.size.width / 20f
        for (i in dots.indices step 3) drawCircle(color, dots[i + 2] * k, Offset(dots[i] * k, dots[i + 1] * k))
    }

/** Кнопка-значок: зона 44×44, под пальцем сжимается. */
@Composable
fun IconButton(
    icon: FloatArray, label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, chosen: Boolean = false, fill: Boolean = false, tint: Color? = null,
) {
    val c = LocalColors.current
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .86f else 1f, press, label = "press")
    Box(
        modifier.size(44.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else .45f }
            .clip(RoundedCornerShape(10.dp))
            .background(if (fill) c.orange else if (chosen) c.panel2 else Color.Transparent)
            .clickable(touch, null, enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) { DotIcon(icon, tint ?: if (fill) c.onAccent else if (chosen) c.ink else c.mute) }
}

enum class ButtonKind { Fill, Plain, Quiet }

/** Кнопка действия: точка есть у главной и обычной, у тихой — никогда (DESIGN_SYSTEM §0.1). */
@Composable
fun QButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, kind: ButtonKind = ButtonKind.Plain, enabled: Boolean = true) {
    val c = LocalColors.current
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, press, label = "press")
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier.heightIn(min = 44.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else .45f }
            .clip(shape)
            .background(if (kind == ButtonKind.Fill) c.orange else Color.Transparent)
            .then(if (kind == ButtonKind.Plain) Modifier.border(1.dp, c.line2, shape) else Modifier)
            .clickable(touch, null, enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (kind != ButtonKind.Quiet) Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (kind == ButtonKind.Fill) c.onAccent else c.orange))
        QText(text, QText.ui, when (kind) { ButtonKind.Fill -> c.onAccent; ButtonKind.Plain -> c.ink; ButtonKind.Quiet -> c.mute }, maxLines = 1)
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

@Composable
fun QField(
    value: String, onValue: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    singleLine: Boolean = true, action: ImeAction = ImeAction.Done, onAction: () -> Unit = {},
) {
    val c = LocalColors.current
    val shape = RoundedCornerShape(12.dp)
    BasicTextField(
        value, onValue,
        modifier.heightIn(min = 44.dp).clip(shape).background(c.bg2).border(1.dp, c.line2, shape)
            .semantics { contentDescription = label },
        textStyle = QText.body.copy(color = c.ink), singleLine = singleLine, maxLines = if (singleLine) 1 else 5,
        cursorBrush = SolidColor(c.orange),
        keyboardOptions = KeyboardOptions(imeAction = action),
        keyboardActions = KeyboardActions(onAny = { onAction() }),
        decorationBox = { field ->
            Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) QText(label, QText.body, c.dim, maxLines = 1)
                field()
            }
        },
    )
}

/** Выбор одного из нескольких, как `Segmented`. */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, value: T, onPick: (T) -> Unit, modifier: Modifier = Modifier) {
    val c = LocalColors.current
    Row(modifier.clip(RoundedCornerShape(12.dp)).background(c.bg2).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEach { (option, text) ->
            val on = option == value
            Box(
                Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp)).background(if (on) c.panel2 else Color.Transparent)
                    .clickable(role = Role.Tab) { onPick(option) }.semantics { selected = on }.padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) { QText(text, QText.small, if (on) c.ink else c.mute, maxLines = 1) }
        }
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
    val place by animateFloatAsState(if (on) 1f else 0f, press, label = "switch")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Switch) { onChange(!on) }.padding(vertical = 6.dp),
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

/** Окно: на планшете по центру, на телефоне снизу. Нажатие мимо закрывает. */
@Composable
fun Sheet(title: String, onClose: () -> Unit, wide: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalColors.current
    val close by rememberUpdatedState(onClose)
    Box(
        Modifier.fillMaxSize().background(c.veil).pointerInput(Unit) { detectTapGestures { close() } }.imePadding(),
        contentAlignment = if (wide) Alignment.Center else Alignment.BottomCenter,
    ) {
        FloatingPanel(Modifier.padding(16.dp).widthIn(max = 460.dp).fillMaxWidth()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    QText(title, QText.window, c.ink, Modifier.weight(1f))
                    IconButton(DotIcons.Close, "Закрыть", onClose)
                }
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

/** Строка выбора в окне: значок, название, пояснение. */
@Composable
fun SheetRow(icon: FloatArray, title: String, hint: String?, onClick: () -> Unit, tint: Color? = null) {
    val c = LocalColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        DotIcon(icon, tint ?: c.mute)
        Column(Modifier.weight(1f)) {
            QText(title, QText.ui, tint ?: c.ink)
            if (hint != null) QText(hint, QText.small, c.mute)
        }
    }
}
