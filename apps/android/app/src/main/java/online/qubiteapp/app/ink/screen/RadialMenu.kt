package online.qubiteapp.app.ink.screen

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Picker
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.picked

/** Один сектор кругового меню (8 слотов вокруг кончика пера). */
private class RadialSlot(
    val id: String,
    val icon: FloatArray,
    val label: String,
    val active: Boolean = false,
    val action: () -> Unit,
)

/**
 * Круговое меню из 8 слотов вокруг точки удержания стилуса [center]. Работает в обоих режимах:
 * конспектах (тетрадь) и черновике/холсте. Поддерживает ведение пером без отрыва через [picker]
 * и обычное касание, а в центре есть кнопка переключения на плоскую палитру.
 */
@Composable
fun RadialMenu(
    center: Offset,
    screenWidth: Dp,
    screenHeight: Dp,
    settings: InkSettings,
    canvas: Boolean,
    picker: Picker,
    onAddPage: () -> Unit,
    onOpenColors: () -> Unit,
    onOpenNate: () -> Unit,
    onSwitchFlat: () -> Unit,
    done: () -> Unit,
) {
    val c = LocalColors.current
    val density = LocalDensity.current
    val host = LocalView.current

    val slots = if (canvas) {
        listOf(
            RadialSlot("brush", DotIcons.Pen, "Кисть", settings.tool == Tool.Write && settings.pen != PenKind.Highlighter) {
                settings.tool = Tool.Write
                if (settings.pen == PenKind.Highlighter) settings.pen = PenKind.Pen
                done()
            },
            RadialSlot("fill", DotIcons.Fill, "Заливка", settings.tool == Tool.Fill) {
                settings.tool = Tool.Fill; done()
            },
            RadialSlot("eraser", DotIcons.Eraser, "Ластик", settings.tool == Tool.Erase) {
                settings.tool = Tool.Erase; done()
            },
            RadialSlot("lasso", DotIcons.Lasso, "Лассо", settings.tool == Tool.Lasso) {
                settings.tool = Tool.Lasso; done()
            },
            RadialSlot("shape", DotIcons.Shapes, "Фигура", settings.tool == Tool.Shape) {
                settings.tool = Tool.Shape; done()
            },
            RadialSlot("color", DotIcons.Palette, "Цвет") {
                onOpenColors(); done()
            },
            RadialSlot("sym", DotIcons.Mirror, "Зеркало", settings.symmetry != Symmetry.None) {
                settings.symmetry = if (settings.symmetry == Symmetry.None) Symmetry.Vertical else Symmetry.None
                done()
            },
            RadialSlot("nate", DotIcons.Agent, "Нейт") {
                onOpenNate(); done()
            },
        )
    } else {
        listOf(
            RadialSlot("pen", DotIcons.Pen, "Ручка", settings.tool == Tool.Write && settings.pen == PenKind.Pen) {
                settings.pen = PenKind.Pen; settings.tool = Tool.Write; done()
            },
            RadialSlot("marker", DotIcons.Highlighter, "Маркер", settings.tool == Tool.Write && settings.pen == PenKind.Highlighter) {
                settings.pen = PenKind.Highlighter; settings.tool = Tool.Write; done()
            },
            RadialSlot("eraser", DotIcons.Eraser, "Ластик", settings.tool == Tool.Erase) {
                settings.tool = Tool.Erase; done()
            },
            RadialSlot("lasso", DotIcons.Lasso, "Лассо", settings.tool == Tool.Lasso) {
                settings.tool = Tool.Lasso; done()
            },
            RadialSlot("text", DotIcons.Text, "Текст", settings.tool == Tool.Text) {
                settings.tool = Tool.Text; done()
            },
            RadialSlot("shape", DotIcons.Shapes, "Фигура", settings.tool == Tool.Shape) {
                settings.tool = Tool.Shape; done()
            },
            RadialSlot("page", DotIcons.Plus, "Лист+") {
                onAddPage(); done()
            },
            RadialSlot("nate", DotIcons.Agent, "Нейт") {
                onOpenNate(); done()
            },
        )
    }

    val radiusPx = with(density) { 88.dp.toPx() }
    val slotPx = with(density) { 58.dp.toPx() }
    val hubPx = with(density) { 48.dp.toPx() }
    val marginPx = with(density) { 16.dp.toPx() }
    val maxX = with(density) { screenWidth.toPx() }
    val maxY = with(density) { screenHeight.toPx() }
    val reach = radiusPx + slotPx / 2f + marginPx
    val cx = center.x.coerceIn(reach, (maxX - reach).coerceAtLeast(reach))
    val cy = center.y.coerceIn(reach, (maxY - reach).coerceAtLeast(reach))

    Box(
        Modifier.fillMaxSize().clickable(
            remember { MutableInteractionSource() },
            indication = null,
            onClick = done,
        ),
    ) {
        // Полупрозрачное кольцо-подложка: сразу видно форму колеса вокруг стилуса.
        val ringSize = radiusPx * 2f + slotPx + with(density) { 12.dp.toPx() }
        Box(
            Modifier.offset { IntOffset((cx - ringSize / 2f).roundToInt(), (cy - ringSize / 2f).roundToInt()) }
                .size(with(density) { ringSize.toDp() })
                .shadow(12.dp, CircleShape)
                .clip(CircleShape)
                .background(c.panel.copy(alpha = 0.92f))
                .border(1.dp, c.line2, CircleShape),
        )

        slots.forEachIndexed { index, slot ->
            val angle = -PI / 2.0 + index * (2.0 * PI / slots.size)
            val sx = cx + cos(angle).toFloat() * radiusPx
            val sy = cy + sin(angle).toFloat() * radiusPx
            val hovered = picker.under == slot.id
            val fill = when {
                hovered -> c.orange
                slot.active -> c.panel2
                else -> Color.Transparent
            }
            val border = when {
                hovered -> c.orange
                slot.active -> c.orange.copy(alpha = 0.7f)
                else -> c.line.copy(alpha = 0.6f)
            }
            val tint = when {
                hovered -> c.onAccent
                slot.active -> c.orangeInk
                else -> c.ink
            }
            Box(
                Modifier.offset { IntOffset((sx - slotPx / 2f).roundToInt(), (sy - slotPx / 2f).roundToInt()) }
                    .size(with(density) { slotPx.toDp() })
                    .picked(picker, slot.id, slot.action)
                    .clip(CircleShape)
                    .background(fill)
                    .border(if (hovered || slot.active) 1.5.dp else 1.dp, border, CircleShape)
                    .clickable(role = Role.Button) {
                        host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        slot.action()
                    }
                    .semantics {
                        contentDescription = slot.label
                        selected = slot.active
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    DotIcon(slot.icon, tint)
                    QText(
                        slot.label,
                        QText.micro.copy(textAlign = TextAlign.Center),
                        tint,
                        maxLines = 1,
                    )
                }
            }
        }

        // Центр колеса: переключить вид на плоскую палитру или закрыть.
        Box(
            Modifier.offset { IntOffset((cx - hubPx / 2f).roundToInt(), (cy - hubPx / 2f).roundToInt()) }
                .size(with(density) { hubPx.toDp() })
                .clip(CircleShape)
                .background(c.panel2)
                .border(1.dp, c.line2, CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Закрыть колесо", onClick = done)
                .semantics { contentDescription = "Закрыть круговое меню" },
            contentAlignment = Alignment.Center,
        ) {
            DotIcon(DotIcons.Close, c.mute)
        }

        // Ненавязчивая кнопка снизу: вернуть старую плоскую палитру в одно касание.
        val tagTop = (cy + ringSize / 2f + with(density) { 8.dp.toPx() }).coerceAtMost(maxY - with(density) { 52.dp.toPx() })
        val tagW = with(density) { 132.dp.toPx() }
        Box(
            Modifier.offset { IntOffset((cx - tagW / 2f).coerceIn(marginPx, (maxX - tagW - marginPx).coerceAtLeast(marginPx)).roundToInt(), tagTop.roundToInt()) }
                .clip(RoundedCornerShape(999.dp))
                .background(c.panel.copy(alpha = 0.94f))
                .border(1.dp, c.line2, RoundedCornerShape(999.dp))
                .clickable(role = Role.Button, onClick = onSwitchFlat)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            QText("Палитра", QText.micro, c.mute, maxLines = 1)
        }
    }
}
