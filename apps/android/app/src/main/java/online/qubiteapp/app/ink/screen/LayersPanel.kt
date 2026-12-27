package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.toLayer
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText

/** Слои листа, верхний — первым. Пишут на выбранном. */
@Composable
fun LayersPanel(doc: InkDocument, view: InkView, page: DocPage, selecting: Boolean, close: () -> Unit) {
    val c = LocalColors.current
    doc.version // перечитать после любой правки
    val content = page.content ?: return
    var chosen by remember(page, doc.version) { mutableStateOf(page.layer) }
    var naming by remember { mutableStateOf<String?>(null) }
    val layers = content.layers
    val layer = layers.firstOrNull { it.id == chosen } ?: layers.last()
    val index = layers.indexOf(layer)
    fun put(next: List<Layer>, key: String? = null) = doc.edit(page, content.with(layers = next), key)
    fun change(next: Layer, key: String? = null) = put(layers.map { if (it.id == next.id) next else it }, key)
    fun pick(id: Int) { page.layer = id; chosen = id; naming = null }

    FloatingPanel(Modifier.padding(8.dp).width(320.dp)) {
        Column(Modifier.heightIn(max = 620.dp).verticalScroll(rememberScrollState()).padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QText("Слои", QText.window, c.ink, Modifier.weight(1f).padding(start = 4.dp))
                IconButton(DotIcons.Plus, "Новый слой", {
                    view.finish()
                    val new = Layer.new("Слой ${layers.size + 1}")
                    page.layer = new.id
                    put(layers.toMutableList().apply { add(index + 1, new) })
                    pick(new.id)
                })
                IconButton(DotIcons.Close, "Закрыть", close)
            }
            for (one in layers.asReversed()) {
                val on = one.id == layer.id
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) c.panel2 else Color.Transparent)
                        .clickable(role = Role.RadioButton) { pick(one.id) }.semantics { selected = on; contentDescription = "Слой «${one.name}»" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(if (one.visible) DotIcons.Eye else DotIcons.EyeOff, if (one.visible) "Скрыть слой" else "Показать слой", { change(one.copy(visible = !one.visible)) }, tint = if (one.visible) c.ink else c.dim)
                    QText(one.name, QText.ui, if (one.visible) c.ink else c.dim, Modifier.weight(1f), maxLines = 1)
                    val count = content.items.count { content.layer(it).id == one.id }
                    if (count > 0) QText("$count", QText.micro, c.dim)
                    IconButton(DotIcons.Lock, if (one.locked) "Открепить слой" else "Закрепить слой", { change(one.copy(locked = !one.locked)) }, tint = if (one.locked) c.orange else c.dim)
                }
            }
            QSlider("Прозрачность слоя", layer.opacity, { change(layer.copy(opacity = (it * 20).roundToInt() / 20f), "layer-${layer.id}") }, "${(layer.opacity * 100).roundToInt()}%", Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
            val name = naming
            if (name != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                fun save() { name.trim().take(60).takeIf { it.isNotEmpty() }?.let { change(layer.copy(name = it)) }; naming = null }
                QField(name, { naming = it }, "Название слоя", Modifier.weight(1f), onAction = ::save)
                QButton("Готово", ::save, kind = ButtonKind.Fill)
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                IconButton(DotIcons.Up, "Слой выше", { put(layers.toMutableList().apply { add(index + 1, removeAt(index)) }) }, enabled = index < layers.lastIndex)
                IconButton(DotIcons.Down, "Слой ниже", { put(layers.toMutableList().apply { add(index - 1, removeAt(index)) }) }, enabled = index > 0)
                IconButton(DotIcons.Edit, "Переименовать слой", { naming = layer.name })
                // Слить с нижним: рисунки переходят на него, а этот слой исчезает.
                IconButton(DotIcons.Download, "Слить с нижним", {
                    val below = layers[index - 1]
                    page.layer = below.id
                    doc.edit(page, content.with(content.items.map { if (content.layer(it).id == layer.id) it.at(it.place.copy(layer = below.id)) else it }, layers - layer))
                    pick(below.id)
                }, enabled = index > 0)
                IconButton(DotIcons.Trash, "Удалить слой", {
                    view.select(null)
                    val rest = layers - layer
                    page.layer = rest[minOf(index, rest.lastIndex)].id
                    doc.edit(page, content.with(content.items.filterNot { content.layer(it).id == layer.id }, rest))
                }, enabled = layers.size > 1, tint = c.redInk)
            }
            if (selecting) QButton("Выделенное — на этот слой", { view.toLayer(layer.id) }, Modifier.fillMaxWidth().padding(top = 4.dp), ButtonKind.Fill)
        }
    }
}
