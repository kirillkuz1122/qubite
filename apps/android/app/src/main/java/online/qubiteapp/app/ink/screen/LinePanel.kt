package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.exchange
import online.qubiteapp.app.ink.view.relined
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText

/**
 * «Линия» у выделенного: толщина, плавность и нажим уже написанного — рукой или программой. Меняется сразу на листе, а
 * отменяется одним шагом.
 */
@Composable
fun LinePanel(view: InkView) = Pane("Линия") {
    val c = LocalColors.current
    // Каждый раз считаем от того, как было: иначе сглаженное сглаживалось бы ещё и ещё.
    val first = remember { view.selection?.items.orEmpty() }; val usual = remember { first.filterIsInstance<InkStroke>().map { it.size }.sorted().let { it.getOrElse(it.size / 2) { 1f } } }
    var thick by remember { mutableFloatStateOf(1f) }; var smooth by remember { mutableFloatStateOf(0f) }; var press by remember { mutableFloatStateOf(1f) }
    var touched by remember { mutableStateOf(false) }
    fun show() { view.exchange(relined(first, thick, smooth, press), more = touched); touched = true }
    QSlider("Толщина", ln(thick) / ln(WIDEST) / 2 + .5f, { thick = WIDEST.pow((it - .5f) * 2).let { v -> if (abs(v - 1) < .06f) 1f else v }; show() }, String.format(Locale.ROOT, "%.1f мм", usual * thick / 4.76f).replace('.', ','))
    QSlider("Плавность", smooth, { smooth = if (it < .04f) 0f else it; show() }, if (smooth == 0f) "как есть" else "${(smooth * 100).roundToInt()}%")
    QSlider("Нажим", press / 2, { press = when { it < .04f -> 0f; abs(it - .5f) < .04f -> 1f; else -> it * 2 }; show() }, when (press) { 0f -> "без нажима"; 1f -> "как есть"; else -> "${(press * 100).roundToInt()}%" })
    QText("Меняется сразу на листе. Размер — за синюю точку в углу рамки.", QText.small, c.mute, Modifier.padding(top = 4.dp, bottom = 8.dp))
    QButton("Как было", { thick = 1f; smooth = 0f; press = 1f; show() }, Modifier.fillMaxWidth(), ButtonKind.Quiet, enabled = touched)
}

/** Во сколько раз можно утолстить и утончить. */
private const val WIDEST = 4f
