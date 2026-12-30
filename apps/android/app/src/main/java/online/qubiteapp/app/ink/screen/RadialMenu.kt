package online.qubiteapp.app.ink.screen

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import online.qubiteapp.app.ink.engine.Brushes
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

/** Один сектор кругового меню (8 парящих иконок вокруг кончика пера). */
private class RadialSlot(
    val id: String,
    val icon: FloatArray,
    val label: String,
    val active: Boolean = false,
    val action: () -> Unit,
)

/**
 * Круговое меню из 8 иконок-капель вокруг точки удержания стилуса [center].
 * Без тяжёлой подложки и без блокирующего слоя — касание вне капель сразу рисует на листе и закрывает меню.
 * Каждая капля вылетает из центра по очереди с пружинной инерцией и лёгким доворотом.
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
    var colorsOpen by remember(center) { mutableStateOf(false) }
    var paletteFlipped by remember(center) { mutableStateOf(false) }

    fun nextPalette() {
        val all = settings.palettes.filter { it.colors.isNotEmpty() }
        if (all.size < 2) return
        val idx = all.indexOfFirst { it.name == settings.palette.name }
        settings.palette = all[(idx + 1).mod(all.size)]
        host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    LaunchedEffect(picker.under) {
        val under = picker.under
        if (under == "color" || under == "next_palette" || under == "all_colors" || (under is String && under.startsWith("swatch_"))) {
            colorsOpen = true
        }
        if (under == "next_palette") {
            if (!paletteFlipped) {
                paletteFlipped = true
                nextPalette()
            }
        } else {
            paletteFlipped = false
        }
    }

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
            RadialSlot("color", DotIcons.Palette, "Цвет", colorsOpen) {
                onOpenColors(); done()
            },
            RadialSlot("sym", DotIcons.Mirror, "Зеркало", settings.symmetry != Symmetry.None) {
                settings.symmetry = if (settings.symmetry == Symmetry.None) Symmetry.Sides else Symmetry.None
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
            RadialSlot("color", DotIcons.Palette, "Цвет", colorsOpen) {
                onOpenColors(); done()
            },
            RadialSlot("nate", DotIcons.Agent, "Нейт") {
                onOpenNate(); done()
            },
        )
    }

    val radiusPx = with(density) { 82.dp.toPx() }
    val colorArcPx = with(density) { 148.dp.toPx() }
    val slotPx = with(density) { 52.dp.toPx() }
    val swatchPx = with(density) { 42.dp.toPx() }
    val hubPx = with(density) { 42.dp.toPx() }
    val marginPx = with(density) { 16.dp.toPx() }
    val maxX = with(density) { screenWidth.toPx() }
    val maxY = with(density) { screenHeight.toPx() }
    val reach = radiusPx + slotPx / 2f + marginPx
    val cx = center.x.coerceIn(reach, (maxX - reach).coerceAtLeast(reach))
    val cy = center.y.coerceIn(reach, (maxY - reach).coerceAtLeast(reach))
    val colorIndex = slots.indexOfFirst { it.id == "color" }.coerceAtLeast(0)
    val colorAngle = -PI / 2.0 + colorIndex * (2.0 * PI / slots.size)
    val paletteColors = settings.palette.colors.ifEmpty { InkSettings.PALETTE }.take(5)
    val hoveredLabel = when (val u = picker.under) {
        "next_palette" -> "Палитра: ${settings.palette.name}"
        "all_colors" -> "Все цвета"
        is String -> if (u.startsWith("swatch_")) {
            paletteColors.getOrNull(u.removePrefix("swatch_").toIntOrNull() ?: -1)?.let(::colorName)
        } else {
            slots.firstOrNull { it.id == u }?.label
        }
        else -> null
    }

    // Без clickable на общем Box: первый штрих за пределами кружков сразу рисуется на листе.
    Box(Modifier.fillMaxSize()) {
        slots.forEachIndexed { index, slot ->
            val angle = -PI / 2.0 + index * (2.0 * PI / slots.size)
            val sx = cx + cos(angle).toFloat() * radiusPx
            val sy = cy + sin(angle).toFloat() * radiusPx
            val reveal = remember(center, index) { Animatable(0f) }
            LaunchedEffect(center, index) {
                delay(index * 22L)
                reveal.animateTo(1f, spring(dampingRatio = 0.56f, stiffness = 430f))
            }
            val t = reveal.value
            val drawX = cx + (sx - cx) * t
            val drawY = cy + (sy - cy) * t
            val hovered = picker.under == slot.id
            val hoverScale by animateFloatAsState(if (hovered) 1.14f else 1f, spring(0.5f, 520f), label = "radialHover")
            val fill = when {
                hovered -> c.orange
                slot.active -> c.panel2
                else -> c.panel.copy(alpha = 0.94f)
            }
            val border = when {
                hovered -> c.orange
                slot.active -> c.orange.copy(alpha = 0.78f)
                else -> c.line2
            }
            val tint = when {
                hovered -> c.onAccent
                slot.active -> c.orangeInk
                else -> c.ink
            }
            Box(
                Modifier.offset { IntOffset((drawX - slotPx / 2f).roundToInt(), (drawY - slotPx / 2f).roundToInt()) }
                    .size(with(density) { slotPx.toDp() })
                    .graphicsLayer {
                        val s = (0.22f + 0.78f * t) * hoverScale
                        scaleX = s; scaleY = s
                        rotationZ = -28f * (1f - t)
                        alpha = t.coerceIn(0f, 1f)
                    }
                    .picked(picker, slot.id, slot.action)
                    .shadow(if (hovered) 10.dp else 6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(fill)
                    .border(if (hovered || slot.active) 2.dp else 1.dp, border, CircleShape)
                    .clickable(role = Role.Button) {
                        host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        if (slot.id == "color") colorsOpen = !colorsOpen else slot.action()
                    }
                    .semantics {
                        contentDescription = slot.label
                        selected = slot.active
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (slot.id == "color") {
                    Box(
                        Modifier.size(22.dp)
                            .clip(CircleShape)
                            .background(Color(Brushes.visible(settings.color(), settings.darkPaper)))
                            .border(2.dp, if (hovered) c.onAccent else c.line2, CircleShape),
                    )
                } else {
                    DotIcon(slot.icon, tint)
                }
            }
        }

        // Внешняя дуга цветов: 5 оттенков текущей палитры + «Следующая палитра» + «Все цвета».
        if (colorsOpen) {
            val originX = cx + cos(colorAngle).toFloat() * radiusPx
            val originY = cy + sin(colorAngle).toFloat() * radiusPx
            val total = paletteColors.size + 2
            val stepRad = 26.0 * PI / 180.0
            val startAngle = colorAngle - stepRad * (total - 1) / 2.0
            val half = swatchPx / 2f

            for (i in 0 until total) {
                val a = startAngle + i * stepRad
                val tx = (cx + cos(a).toFloat() * colorArcPx).coerceIn(half + marginPx, (maxX - half - marginPx).coerceAtLeast(half + marginPx))
                val ty = (cy + sin(a).toFloat() * colorArcPx).coerceIn(half + marginPx, (maxY - half - marginPx).coerceAtLeast(half + marginPx))
                val pop = remember(center, i) { Animatable(0f) }
                LaunchedEffect(center, i) {
                    delay(i * 18L)
                    pop.animateTo(1f, spring(dampingRatio = 0.56f, stiffness = 430f))
                }
                val p = pop.value
                val dx = originX + (tx - originX) * p
                val dy = originY + (ty - originY) * p

                if (i < paletteColors.size) {
                    val col = paletteColors[i]
                    val key = "swatch_$i"
                    val on = settings.shade == col
                    val over = picker.under == key
                    val hScale by animateFloatAsState(if (over) 1.18f else 1f, spring(0.5f, 520f), label = "swatchHover")
                    val act = { settings.dip(col); done() }
                    val showColor = Color(Brushes.visible(col, settings.darkPaper))
                    Box(
                        Modifier.offset { IntOffset((dx - half).roundToInt(), (dy - half).roundToInt()) }
                            .size(with(density) { swatchPx.toDp() })
                            .graphicsLayer {
                                val s = (0.25f + 0.75f * p) * hScale
                                scaleX = s; scaleY = s
                                alpha = p.coerceIn(0f, 1f)
                            }
                            .picked(picker, key, act)
                            .shadow(if (over) 9.dp else 5.dp, CircleShape)
                            .clip(CircleShape)
                            .background(showColor)
                            .border(if (over || on) 2.5.dp else 2.dp, if (over) c.orange else c.panel, CircleShape)
                            .clickable(role = Role.Button) {
                                host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                act()
                            }
                            .semantics {
                                contentDescription = colorName(col)
                                selected = on
                            },
                    )
                } else if (i == paletteColors.size) {
                    val over = picker.under == "next_palette"
                    val hScale by animateFloatAsState(if (over) 1.14f else 1f, spring(0.5f, 520f), label = "nextPalHover")
                    Box(
                        Modifier.offset { IntOffset((dx - half).roundToInt(), (dy - half).roundToInt()) }
                            .size(with(density) { swatchPx.toDp() })
                            .graphicsLayer {
                                val s = (0.25f + 0.75f * p) * hScale
                                scaleX = s; scaleY = s
                                alpha = p.coerceIn(0f, 1f)
                            }
                            .picked(picker, "next_palette") { /* переключено при наведении, меню остаётся открытым */ }
                            .shadow(6.dp, CircleShape)
                            .clip(CircleShape)
                            .background(if (over) c.orange else c.panel.copy(alpha = 0.95f))
                            .border(1.5.dp, if (over) c.orange else c.line2, CircleShape)
                            .clickable(role = Role.Button, onClick = ::nextPalette)
                            .semantics { contentDescription = "Следующая палитра" },
                        contentAlignment = Alignment.Center,
                    ) {
                        DotIcon(DotIcons.Redo, if (over) c.onAccent else c.ink)
                    }
                } else {
                    val over = picker.under == "all_colors"
                    val hScale by animateFloatAsState(if (over) 1.14f else 1f, spring(0.5f, 520f), label = "allColHover")
                    val act = { onOpenColors(); done() }
                    Box(
                        Modifier.offset { IntOffset((dx - half).roundToInt(), (dy - half).roundToInt()) }
                            .size(with(density) { swatchPx.toDp() })
                            .graphicsLayer {
                                val s = (0.25f + 0.75f * p) * hScale
                                scaleX = s; scaleY = s
                                alpha = p.coerceIn(0f, 1f)
                            }
                            .picked(picker, "all_colors", act)
                            .shadow(6.dp, CircleShape)
                            .clip(CircleShape)
                            .background(if (over) c.orange else c.panel.copy(alpha = 0.95f))
                            .border(1.5.dp, if (over) c.orange else c.line2, CircleShape)
                            .clickable(role = Role.Button) {
                                host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                act()
                            }
                            .semantics { contentDescription = "Все цвета" },
                        contentAlignment = Alignment.Center,
                    ) {
                        DotIcon(DotIcons.Palette, if (over) c.onAccent else c.ink)
                    }
                }
            }
        }

        // Центр: название наведённой иконки либо кнопка закрытия.
        if (hoveredLabel != null) {
            val pillW = with(density) { 128.dp.toPx() }
            val pillH = with(density) { 30.dp.toPx() }
            Box(
                Modifier.offset { IntOffset((cx - pillW / 2f).roundToInt(), (cy - pillH / 2f).roundToInt()) }
                    .size(with(density) { pillW.toDp() }, with(density) { pillH.toDp() })
                    .shadow(6.dp, RoundedCornerShape(999.dp))
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.panel.copy(alpha = 0.96f))
                    .border(1.dp, c.orange.copy(alpha = 0.6f), RoundedCornerShape(999.dp))
                    .semantics { contentDescription = "Закрыть круговое меню" },
                contentAlignment = Alignment.Center,
            ) {
                QText(hoveredLabel, QText.micro, c.ink, maxLines = 1)
            }
        } else {
            Box(
                Modifier.offset { IntOffset((cx - hubPx / 2f).roundToInt(), (cy - hubPx / 2f).roundToInt()) }
                    .size(with(density) { hubPx.toDp() })
                    .shadow(6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(c.panel.copy(alpha = 0.92f))
                    .border(1.dp, c.line2, CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "Закрыть колесо", onClick = done)
                    .semantics { contentDescription = "Закрыть круговое меню" },
                contentAlignment = Alignment.Center,
            ) {
                DotIcon(DotIcons.Close, c.mute)
            }
        }

        // Компактная кнопка снизу: вернуть плоскую палитру в одно касание.
        val tagTop = (cy + radiusPx + slotPx / 2f + with(density) { 10.dp.toPx() }).coerceAtMost(maxY - with(density) { 52.dp.toPx() })
        val tagW = with(density) { 96.dp.toPx() }
        Box(
            Modifier.offset { IntOffset((cx - tagW / 2f).coerceIn(marginPx, (maxX - tagW - marginPx).coerceAtLeast(marginPx)).roundToInt(), tagTop.roundToInt()) }
                .shadow(4.dp, RoundedCornerShape(999.dp))
                .clip(RoundedCornerShape(999.dp))
                .background(c.panel.copy(alpha = 0.92f))
                .border(1.dp, c.line2, RoundedCornerShape(999.dp))
                .clickable(role = Role.Button, onClick = onSwitchFlat)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            QText("Палитра", QText.micro, c.mute, maxLines = 1)
        }
    }
}
