package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented

/** Готовые миниатюры: лист не менялся — рисовать заново незачем. */
private val thumbs = object : LruCache<String, Bitmap>(24 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount / 1024 }
private const val PIXELS = 300

/** Все листы миниатюрами: открыть, переставить (задержать и перетащить), скопировать, удалить и вернуть удалённое. */
@Composable
fun PagesPanel(doc: InkDocument, view: InkView, store: InkStore, current: Int, close: () -> Unit) {
    val c = LocalColors.current
    val books by store.notebooks.collectAsState()
    val trash = books[doc.id]?.trash.orEmpty()
    var bin by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<String?>(null) }
    doc.pagesVersion // листов стало больше или меньше
    if (trash.isEmpty()) bin = false
    Box(Modifier.fillMaxSize().background(c.veil).pointerInput(Unit) { detectTapGestures { close() } }.safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.Center) {
        FloatingPanel(Modifier.widthIn(max = 1_000.dp).fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QText("Листы", QText.window, c.ink, Modifier.weight(1f))
                    if (trash.isNotEmpty()) Segmented(listOf(false to "${doc.pages.size} в тетради", true to "Корзина: ${trash.size}"), bin, { bin = it }, Modifier.widthIn(max = 340.dp))
                    IconButton(DotIcons.Close, "Закрыть", close)
                }
                if (bin) Bin(doc, store, trash, Modifier.weight(1f)) else {
                    Sheets(doc, view, current, chosen, { chosen = if (chosen == it) null else it }, close, Modifier.weight(1f))
                    val at = doc.pages.indexOfFirst { it.info.id == chosen }
                    if (at < 0) QText("Нажмите на лист, чтобы открыть. Задержите и перетащите, чтобы переставить.", QText.small, c.mute, Modifier.padding(top = 8.dp))
                    else Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val page = doc.pages[at]
                        QText("Лист ${at + 1}", QText.ui, c.ink, Modifier.weight(1f))
                        QButton("Раньше", { doc.movePage(page.info.id, at - 1) }, kind = ButtonKind.Quiet, enabled = at > 0)
                        QButton("Позже", { doc.movePage(page.info.id, at + 1) }, kind = ButtonKind.Quiet, enabled = at < doc.pages.lastIndex)
                        QButton("Новый после", { doc.addPage(at) }, kind = ButtonKind.Quiet)
                        QButton("Копия", { doc.copyPage(page) }, kind = ButtonKind.Quiet)
                        QButton("В корзину", { view.select(null); doc.removePage(page); chosen = null }, enabled = doc.pages.size > 1)
                    }
                }
            }
        }
    }
}

private fun LazyGridItemInfo.has(at: Offset) = at.x >= offset.x && at.x < offset.x + size.width && at.y >= offset.y && at.y < offset.y + size.height

@Composable
private fun Sheets(doc: InkDocument, view: InkView, current: Int, chosen: String?, choose: (String) -> Unit, close: () -> Unit, modifier: Modifier) {
    val c = LocalColors.current
    val grid = rememberLazyGridState()
    var held by remember { mutableStateOf<String?>(null) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(Unit) { if (current > 5) grid.scrollToItem(current - 3) }
    LazyVerticalGrid(
        GridCells.Adaptive(148.dp),
        modifier.fillMaxWidth().pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { at -> held = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.has(at) }?.key as? String; shift = Offset.Zero },
                onDragEnd = { held = null }, onDragCancel = { held = null },
                onDrag = { change, by ->
                    change.consume(); shift += by
                    val seen = grid.layoutInfo.visibleItemsInfo; val me = seen.firstOrNull { it.key == held }
                    if (me != null) {
                        val middle = Offset(me.offset.x + me.size.width / 2f + shift.x, me.offset.y + me.size.height / 2f + shift.y)
                        val over = seen.firstOrNull { it.key != held && it.key is String && it.index < doc.pages.size && it.has(middle) }
                        // Лист занял новое место — рука осталась там же.
                        if (over != null) { doc.movePage(me.key as String, over.index); shift += Offset((me.offset.x - over.offset.x).toFloat(), (me.offset.y - over.offset.y).toFloat()) }
                    }
                },
            )
        },
        grid, contentPadding = PaddingValues(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(doc.pages, key = { _, page -> page.info.id }) { i, page ->
            val up = held == page.info.id
            Column(Modifier.zIndex(if (up) 1f else 0f).graphicsLayer { if (up) { translationX = shift.x; translationY = shift.y; scaleX = 1.05f; scaleY = 1.05f } }, horizontalAlignment = Alignment.CenterHorizontally) {
                Mini(doc, page.info, page.content, page.picture, i == current || page.info.id == chosen) { view.showPage(i); close() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    QText("${i + 1}", QText.small, if (i == current) c.orangeInk else c.mute)
                    IconButton(DotIcons.More, "Действия с листом ${i + 1}", { choose(page.info.id) }, chosen = page.info.id == chosen)
                }
            }
        }
        item(key = -1) {
            val shape = RoundedCornerShape(8.dp)
            Box(Modifier.fillMaxWidth().aspectRatio(.707f).clip(shape).border(1.dp, c.line2, shape).clickable(role = Role.Button) { doc.addPage(doc.pages.lastIndex); view.showPage(doc.pages.lastIndex); close() }, contentAlignment = Alignment.Center) { QText("Новый лист", QText.small, c.mute) }
        }
    }
}

/** Удалённые листы: ждут 30 дней. */
@Composable
private fun Bin(doc: InkDocument, store: InkStore, trash: List<online.qubiteapp.app.ink.model.Gone>, modifier: Modifier) {
    val c = LocalColors.current
    LazyVerticalGrid(GridCells.Adaptive(148.dp), modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(trash.sortedByDescending { it.time }, key = { _, gone -> gone.page.id }) { _, gone ->
            val content by produceState<Content?>(null, gone.page.id) { value = withContext(Dispatchers.IO) { store.content(doc.id, gone.page.id) } }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Mini(doc, gone.page, content, null, false) { doc.restorePage(gone) }
                QButton("Вернуть", { doc.restorePage(gone) }, Modifier.fillMaxWidth(), ButtonKind.Quiet)
            }
        }
    }
    QText("Удалённые листы ждут здесь 30 дней.", QText.small, c.mute, Modifier.padding(top = 8.dp))
}

@Composable
private fun Mini(doc: InkDocument, info: PageInfo, content: Content?, backdrop: Bitmap?, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current; val shape = RoundedCornerShape(8.dp)
    // Содержимое неизменяемо: пока это тот же объект, картинка прежняя.
    val key = "${info.id}:${System.identityHashCode(content)}:${info.paper}:${info.width}:${backdrop != null}"
    val picture by produceState(thumbs[key], key) {
        if (value == null && content != null) value = withContext(Dispatchers.Default) { PagePainter(doc::file).picture(info, content, backdrop, false, PIXELS) }.also { thumbs.put(key, it) }
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio((info.width / info.height).coerceIn(.4f, 2.5f)).clip(shape).background(Color(0xFFFFFCF6)).border(if (on) 2.dp else 1.dp, if (on) c.orange else c.line2, shape)
            .clickable(role = Role.Button, onClick = open).semantics { contentDescription = "Лист" },
    ) { picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) } }
}
