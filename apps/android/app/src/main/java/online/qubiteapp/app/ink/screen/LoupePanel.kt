package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.model.Box as Area
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText

/**
 * Окно для мелкого письма: внизу кусок листа крупно, на листе он в рамке. Дописал до правого края и поднял перо — окно само
 * едет дальше по строке, а в конце строки переходит на следующую.
 */
@Composable
fun LoupePanel(main: InkView, doc: InkDocument, settings: InkSettings, first: DocPage, modifier: Modifier, close: () -> Unit) {
    val c = LocalColors.current; val context = LocalContext.current; val scope = rememberCoroutineScope(); val density = LocalDensity.current.density
    val pad = remember { InkView(context, doc, settings, scope, loupe = true) }
    var page by remember { mutableStateOf(first) }
    var x by remember { mutableStateOf(maxOf(24f, (first.content?.style?.margin ?: 0f) + 12f).let { if (doc.canvas) main.ux(first, main.width * .2f) else it }) }
    var y by remember { mutableStateOf(main.uy(first, main.height * .35f).let { if (doc.canvas) it else it.coerceIn(20f, first.info.height - 120f) }) }
    /** Откуда начинать следующую строку. */
    var start by remember { mutableStateOf(x) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val zoom = settings.loupeZoom * density * .8f
    // Функции, а не числа: размер окна становится известен позже, чем заводятся ответы перу.
    fun wide() = size.width / (settings.loupeZoom * density * .8f)
    fun high() = size.height / (settings.loupeZoom * density * .8f)
    var next by remember { mutableStateOf<Job?>(null) }

    fun line() {
        next?.cancel()
        val step = PagePainter.step(page.info.paper, page.content?.style ?: return)
        // В клетку пишут через строку, в линейку — на каждой.
        y += when (page.info.paper) { Paper.Lines -> step; Paper.Blank -> 48f; else -> step * 2 }
        x = start
        if (!doc.canvas && y + high() * .6f > page.info.height) {
            val at = doc.pages.indexOf(page)
            page = doc.pages.getOrNull(at + 1) ?: doc.addPage(at, settings.paper)
            y = 40f
        }
    }
    fun on() { next?.cancel(); x += wide() * .55f; if (!doc.canvas && x > page.info.width - wide() * .3f) line() }

    LaunchedEffect(page, x, y, zoom, size) {
        if (size.width == 0) return@LaunchedEffect
        val seen = pad.frame(page, x, y, zoom)
        main.pane = page to seen
        main.keepVisible(page, seen, size.height + (130 * density).toInt())
    }
    DisposableEffect(pad) {
        pad.onSlide = { pad.corner?.let { (left, top) -> x = left; y = top; start = left } }
        pad.onPen = { box: Area? ->
            next?.cancel()
            // Дописали до правого края и подняли перо: окно едет дальше, начало — сразу за написанным.
            if (box != null && box.right > x + wide() * EDGE) next = scope.launch { delay(PAUSE_MS); x = box.right - wide() * .06f; if (!doc.canvas && x > page.info.width - wide() * .25f) line() }
        }
        onDispose { pad.finish(); main.pane = null }
    }

    Column(modifier.fillMaxWidth().background(c.panel).border(1.dp, c.line).navigationBarsPadding().padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(DotIcons.Close, "Закрыть окно письма", close)
            QText("Пишите крупно — на листе будет мелко", QText.small, c.mute, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1)
            IconButton(DotIcons.Minus, "Мельче", { settings.loupeZoom = (settings.loupeZoom - .5f).coerceAtLeast(1.5f) })
            QText("×${"%.1f".format(settings.loupeZoom).replace('.', ',').removeSuffix(",0")}", QText.small, c.ink)
            IconButton(DotIcons.Plus, "Крупнее", { settings.loupeZoom = (settings.loupeZoom + .5f).coerceAtMost(7f) })
            IconButton(DotIcons.Undo, "Отменить", { pad.finish(); doc.undo() }, enabled = doc.canUndo)
            QButton("Дальше", ::on, kind = ButtonKind.Quiet)
            QButton("Новая строка", ::line)
        }
        Box(Modifier.fillMaxWidth().height(200.dp).padding(top = 4.dp).clip(RoundedCornerShape(12.dp)).onSizeChanged { size = it }) {
            AndroidView({ pad }, Modifier.fillMaxWidth().height(200.dp))
            Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(1 - EDGE).background(c.sky.copy(alpha = .1f)))
        }
    }
}

/** Правее этой доли окна — зона, после которой оно едет дальше. */
private const val EDGE = .8f
private const val PAUSE_MS = 550L
