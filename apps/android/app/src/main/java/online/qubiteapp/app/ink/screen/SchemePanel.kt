package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Schemes
import online.qubiteapp.app.ink.view.rescheme
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText

/** Правка схемы: блоки двигают, переименовывают и связывают; стрелки идут за блоками сами. */
@Composable
fun SchemePanel(view: InkView, item: Scheme, close: () -> Unit) {
    val c = LocalColors.current
    var now by remember(item) { mutableStateOf(item) }
    var chosen by remember { mutableStateOf<String?>(null) }
    /** Ведут связь: следующий блок — её конец. */
    var linking by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun rebuild(blocks: List<Schemes.Block>, links: List<Scheme.Link> = now.links) { if (blocks.isNotEmpty()) now = Schemes.lay(blocks, links, item.size, item.color, neat = false) }
    // Вид: схема целиком, но не крупнее, чем удобно читать. Пока тянут блок, вид стоит на месте.
    fun look(s: Scheme): Triple<Float, Float, Float> {
        val k = minOf((size.width - 80f) / s.frame.width, (size.height - 80f) / s.frame.height, 3.2f).coerceAtLeast(.1f)
        return Triple(k, size.width / 2f - s.frame.cx * k, size.height / 2f - s.frame.cy * k)
    }
    var hold by remember { mutableStateOf<Triple<Float, Float, Float>?>(null) }
    fun hit(at: Offset): String? {
        val (k, ox, oy) = hold ?: look(now); val f = now.frame
        val u = ((at.x - ox) / k - f.cx) / f.width + .5f; val v = ((at.y - oy) / k - f.cy) / f.height + .5f
        return now.nodes.lastOrNull { it.box.contains(u, v) }?.id
    }

    Wide("Схема", close, {
        QButton("Ровнее", { now = Schemes.lay(Schemes.blocks(now), now.links, item.size, item.color) }, kind = ButtonKind.Quiet)
        QButton("Готово", { view.rescheme(item, now.copy(place = item.place)); close() }, kind = ButtonKind.Fill)
    }) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val shape = RoundedCornerShape(12.dp)
            Canvas(
                Modifier.weight(1f).fillMaxWidth().clip(shape).background(Color(Brushes.LIGHT_PAPER)).border(1.dp, c.line, shape).onSizeChanged { size = it }.semantics { contentDescription = "Схема" }
                    .pointerInput(item) {
                        detectTapGestures { at ->
                            val id = hit(at); val from = chosen
                            if (linking && id != null && from != null && id != from) {
                                val same = now.links.firstOrNull { it.from == from && it.to == id }
                                now = Scheme(now.nodes, if (same == null) now.links + Scheme.Link(from, id) else now.links - same, now.size, now.color, now.frame)
                                linking = false
                            } else { chosen = id; linking = false }
                        }
                    }
                    .pointerInput(item) {
                        var grip: String? = null
                        detectDragGestures(onDragStart = { at -> hold = look(now); grip = hit(at); chosen = grip ?: chosen }, onDragEnd = { hold = null; grip = null }, onDragCancel = { hold = null; grip = null }) { change, by ->
                            change.consume()
                            val (k) = hold ?: return@detectDragGestures
                            if (grip != null) rebuild(Schemes.blocks(now).map { if (it.id == grip) Schemes.Block(it.id, it.text, it.shape, it.x + by.x / k, it.y + by.y / k) else it })
                        }
                    },
            ) {
                val (k, ox, oy) = hold ?: look(now); val f = now.frame
                drawIntoCanvas { canvas -> canvas.nativeCanvas.apply { save(); translate(ox + (f.cx - f.width / 2) * k, oy + (f.cy - f.height / 2) * k); scale(k, k); Schemes.draw(this, now, k, false, chosen); restore() } }
            }
            val node = now.nodes.firstOrNull { it.id == chosen }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                QButton("Блок", {
                    val id = "${(now.nodes.mapNotNull { it.id.toIntOrNull() }.maxOrNull() ?: 0) + 1}"; val near = Schemes.blocks(now).firstOrNull { it.id == chosen }
                    val x = near?.x ?: now.frame.cx; val y = (near?.y ?: (now.frame.cy + now.frame.height / 2)) + 90
                    rebuild(Schemes.blocks(now) + Schemes.Block(id, "Блок", Scheme.Shape.Rect, x, y), if (near == null) now.links else now.links + Scheme.Link(near.id, id)); chosen = id
                })
                if (node != null) {
                    fun change(text: String = node.text, kind: Scheme.Shape = node.shape) = rebuild(Schemes.blocks(now).map { if (it.id == node.id) Schemes.Block(it.id, text, kind, it.x, it.y) else it })
                    QField(node.text, { change(text = it.take(300)) }, "Текст блока", Modifier.width(260.dp), singleLine = false)
                    for (kind in Scheme.Shape.entries) QButton(kind.title, { change(kind = kind) }, kind = if (node.shape == kind) ButtonKind.Fill else ButtonKind.Quiet)
                    QButton(if (linking) "Нажмите второй блок" else "Связать", { linking = !linking }, kind = if (linking) ButtonKind.Fill else ButtonKind.Plain)
                    IconButton(DotIcons.Trash, "Убрать блок", { val id = node.id; chosen = null; rebuild(Schemes.blocks(now).filter { it.id != id }, now.links.filter { it.from != id && it.to != id }) }, enabled = now.nodes.size > 1)
                } else QText("Нажмите на блок, чтобы править; тяните, чтобы подвинуть.", QText.small, c.mute)
            }
            val mine = now.links.filter { it.from == chosen }
            if (mine.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                QText("Подписи стрелок:", QText.small, c.mute)
                for (link in mine) QField(link.text, { text -> now = Scheme(now.nodes, now.links.map { if (it == link) it.copy(text = text.take(80)) else it }, now.size, now.color, now.frame) }, "к «${now.nodes.firstOrNull { it.id == link.to }?.text?.take(14)}»", Modifier.width(180.dp))
            }
        }
    }
}
