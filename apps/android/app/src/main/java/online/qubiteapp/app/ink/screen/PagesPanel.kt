package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Said
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.sideways

/** Готовые миниатюры: лист не менялся — рисовать заново незачем. */
private val thumbs = object : LruCache<String, Bitmap>(24 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount / 1024 }
private const val PIXELS = 300

/**
 * Все листы миниатюрами: открыть, переставить (задержать и перетащить), скопировать, удалить и вернуть удалённое.
 * [picked] — лист открыли: большому окну пора закрыться. [say] — сказать, что лист в корзине, и дать вернуть.
 */
@Composable
fun ColumnScope.PagesTab(doc: InkDocument, view: InkView, store: InkStore, current: Int, picked: () -> Unit, say: (Said) -> Unit, more: (() -> Unit)?) {
    val c = LocalColors.current
    val books by store.notebooks.collectAsState()
    val trash = books[doc.id]?.trash.orEmpty()
    var bin by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    doc.pagesVersion // листов стало больше или меньше
    if (trash.isEmpty()) bin = false
    if (trash.isNotEmpty()) Segmented(listOf(false to "${doc.pages.size} в тетради", true to "Корзина: ${trash.size}"), bin, { bin = it; picking = false; moving = false; selected = emptySet() }, Modifier.widthIn(max = 480.dp).fillMaxWidth())
    if (bin) { Bin(doc, store, trash, Modifier.weight(1f)); return }
    val validSel = selected.filter { id -> doc.pages.any { it.info.id == id } }.toSet()
    if (validSel.size != selected.size) selected = validSel
    val targets = remember(books, doc.id) { books.values.filter { it.id != doc.id && it.shown && it.mine && !it.canvas && !it.service }.sortedByDescending { it.updated } }
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        QButton(if (picking) "Готово (${selected.size})" else "Выбрать", { picking = !picking; moving = false; selected = emptySet(); chosen = null }, kind = if (picking) ButtonKind.Fill else ButtonKind.Quiet)
        if (!picking && !doc.canvas) {
            QButton("+ Обложка", { val cover = doc.addCover(); chosen = cover.info.id; view.showPage(0); picked(); say(Said("Обложка добавлена первой")) }, kind = ButtonKind.Quiet)
        }
        if (picking && selected.isNotEmpty()) {
            QButton("Копии", {
                doc.pages.filter { it.info.id in selected }.forEach { doc.copyPage(it) }
                picking = false; moving = false; selected = emptySet()
            }, kind = ButtonKind.Quiet)
            if (targets.isNotEmpty()) QButton("В тетрадь", { moving = !moving }, kind = if (moving) ButtonKind.Fill else ButtonKind.Quiet)
            QButton("В корзину", {
                val keepOne = doc.pages.size - selected.size >= 1
                val drop = doc.pages.filter { it.info.id in selected }.let { if (keepOne) it else it.dropLast(1) }
                drop.forEach { doc.removePage(it) }
                if (drop.isNotEmpty()) say(Said("В корзине листов: ${drop.size}"))
                picking = false; moving = false; selected = emptySet()
            }, kind = ButtonKind.Quiet)
        }
    }
    if (picking && moving && targets.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).sideways(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (target in targets) Chip(target.title.ifBlank { "Без названия" }, false) {
                val count = doc.copyPagesTo(target.id, selected)
                if (count > 0) say(Said("Скопировано в «${target.title}»: $count"))
                picking = false; moving = false; selected = emptySet()
            }
        }
    }
    Sheets(doc, view, current, chosen, picking, if (picking) selected else emptySet(), { id ->
        if (picking) selected = if (id in selected) selected - id else selected + id
        else chosen = if (chosen == id) null else id
    }, picked, Modifier.weight(1f))
    val at = doc.pages.indexOfFirst { it.info.id == chosen }
    if (picking) {
        QText("Отметьте несколько листов, чтобы сделать копии или убрать в корзину.", QText.small, c.mute)
    } else if (at < 0) {
        QText("Нажмите, чтобы открыть. Задержите и перетащите, чтобы переставить.", QText.small, c.mute)
        if (more != null) QButton("Все листы крупно", more, Modifier.fillMaxWidth(), ButtonKind.Quiet)
    } else FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        val page = doc.pages[at]
        QText("Лист ${at + 1}", QText.ui, c.ink)
        if (at > 0 && !doc.canvas) QButton("Сделать обложкой", { doc.movePage(page.info.id, 0); view.showPage(0) }, kind = ButtonKind.Quiet)
        QButton("Раньше", { doc.movePage(page.info.id, at - 1) }, kind = ButtonKind.Quiet, enabled = at > 0)
        QButton("Позже", { doc.movePage(page.info.id, at + 1) }, kind = ButtonKind.Quiet, enabled = at < doc.pages.lastIndex)
        // Открываем его сразу: иначе кажется, что ничего не случилось, и листы копятся.
        QButton("Новый после", { val made = doc.addPage(at); chosen = made.info.id; view.showPage(doc.pages.indexOf(made)) }, kind = ButtonKind.Quiet)
        QButton("Копия", { doc.copyPage(page) }, kind = ButtonKind.Quiet)
        QButton("В корзину", {
            view.select(null); chosen = null; doc.removePage(page)
            say(Said("Лист ${at + 1} в корзине", label = "Вернуть") { store[doc.id]?.trash?.firstOrNull { it.page.id == page.info.id }?.let(doc::restorePage) })
        }, enabled = doc.pages.size > 1)
    }
}

private fun LazyGridItemInfo.has(at: Offset) = at.x >= offset.x && at.x < offset.x + size.width && at.y >= offset.y && at.y < offset.y + size.height

@Composable
private fun Sheets(doc: InkDocument, view: InkView, current: Int, chosen: String?, picking: Boolean, selected: Set<String>, choose: (String) -> Unit, picked: () -> Unit, modifier: Modifier) {
    val c = LocalColors.current
    val grid = rememberLazyGridState()
    var held by remember { mutableStateOf<String?>(null) }
    var dragAt by remember { mutableStateOf(Offset.Zero) }
    var grabOffset by remember { mutableStateOf(Offset.Zero) }
    var lastSwapId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (current > 5) grid.scrollToItem(current - 3) }
    LazyVerticalGrid(
        GridCells.Adaptive(148.dp),
        modifier.fillMaxWidth().pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { at ->
                    val hit = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.has(at) && it.key is String && it.index < doc.pages.size }
                    held = hit?.key as? String
                    dragAt = at
                    grabOffset = if (hit != null) Offset(at.x - hit.offset.x, at.y - hit.offset.y) else Offset.Zero
                    lastSwapId = null
                },
                onDragEnd = { held = null; lastSwapId = null }, onDragCancel = { held = null; lastSwapId = null },
                onDrag = { change, by ->
                    val key = held ?: return@detectDragGesturesAfterLongPress
                    change.consume()
                    dragAt += by
                    val seen = grid.layoutInfo.visibleItemsInfo
                    val over = seen.firstOrNull { it.key != key && it.key is String && it.index < doc.pages.size && it.has(dragAt) }
                    if (over == null) {
                        lastSwapId = null
                    } else {
                        val overId = over.key as String
                        if (overId != lastSwapId) {
                            lastSwapId = overId
                            doc.movePage(key, over.index)
                        }
                    }
                },
            )
        },
        grid, userScrollEnabled = held == null, contentPadding = PaddingValues(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(doc.pages, key = { _, page -> page.info.id }) { i, page ->
            val up = held == page.info.id
            // Позиция удерживаемого листа всегда считается от абсолютной точки пальца — без накопленной ошибки.
            val itemInfo = if (up) grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == page.info.id } else null
            Column(
                Modifier.zIndex(if (up) 1f else 0f)
                    .then(if (up) Modifier else Modifier.animateItem(placementSpec = spring(.67f, 220f)))
                    .graphicsLayer {
                        if (up && itemInfo != null) {
                            translationX = dragAt.x - grabOffset.x - itemInfo.offset.x
                            translationY = dragAt.y - grabOffset.y - itemInfo.offset.y
                            scaleX = 1.05f
                            scaleY = 1.05f
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Mini(doc, page.info, page.content, page.picture, up || i == current || page.info.id == chosen || page.info.id in selected) {
                    if (picking) choose(page.info.id) else { view.showPage(i); picked() }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Box(
                        Modifier.size(28.dp).pointerInput(page.info.id) {
                            detectDragGestures(
                                onDragStart = {
                                    val info = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == page.info.id } ?: return@detectDragGestures
                                    held = page.info.id
                                    grabOffset = Offset(info.size.width / 2f, info.size.height - 20f)
                                    dragAt = Offset(info.offset.x + grabOffset.x, info.offset.y + grabOffset.y)
                                    lastSwapId = null
                                },
                                onDragEnd = { held = null; lastSwapId = null },
                                onDragCancel = { held = null; lastSwapId = null },
                                onDrag = { change, by ->
                                    change.consume()
                                    dragAt += by
                                    val over = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key != page.info.id && it.key is String && it.index < doc.pages.size && it.has(dragAt) }
                                    if (over == null) {
                                        lastSwapId = null
                                    } else {
                                        val overId = over.key as String
                                        if (overId != lastSwapId) {
                                            lastSwapId = overId
                                            doc.movePage(page.info.id, over.index)
                                        }
                                    }
                                },
                            )
                        }.semantics { contentDescription = "Перетащить лист ${i + 1}" },
                        contentAlignment = Alignment.Center,
                    ) {
                        DotIcon(DotIcons.Center, if (up) c.orangeInk else c.mute, 16.dp)
                    }
                    QText("${i + 1}", QText.small, if (i == current) c.orangeInk else c.mute)
                    IconButton(DotIcons.More, "Действия с листом ${i + 1}", { choose(page.info.id) }, chosen = page.info.id == chosen)
                }
            }
        }
        item(key = -1) {
            val shape = RoundedCornerShape(8.dp)
            Box(Modifier.fillMaxWidth().aspectRatio(.707f).clip(shape).border(1.dp, c.line2, shape).clickable(role = Role.Button) { doc.addPage(doc.pages.lastIndex); view.showPage(doc.pages.lastIndex); picked() }, contentAlignment = Alignment.Center) { QText("Новый лист", QText.small, c.mute) }
        }
    }
}

/** Удалённые листы: ждут 30 дней. */
@Composable
private fun Bin(doc: InkDocument, store: InkStore, trash: List<online.qubiteapp.app.ink.model.Gone>, modifier: Modifier) {
    val c = LocalColors.current
    LazyVerticalGrid(GridCells.Adaptive(148.dp), modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
