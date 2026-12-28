package online.qubiteapp.app.ink.screen

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.sync.Shelf
import online.qubiteapp.app.ink.view.Swipes
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.Glide
import online.qubiteapp.app.ui.Head
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.SheetRow

/** Что в правой панели. */
enum class SideTab(val title: String) { Agent("Нейт"), Pages("Листы"), Layers("Слои"), Talk("Комментарии"), Lesson("Урок") }

/**
 * Две боковые панели экрана рисования: слева — свои рисунки, справа — агент, листы, слои, комментарии и урок этого рисунка.
 * Открываются кнопкой или свайпом с листа и им же закрываются (D-1103: «потянуть и вернуть»).
 */
@Stable
class SideMenus(scope: CoroutineScope, width: Float, /** Скорость пальца, с которой это уже бросок, px/с. */ private val fast: Float) : Swipes {
    val left = Glide(scope).apply { size = width }
    val right = Glide(scope).apply { size = width }
    var tab by mutableStateOf(SideTab.Agent)
    /** Правую панель можно показать: на листе нет другой (текст урока, лупа). */
    var free = true
    /** Перед тем как показать: убрать окошки, которые она закроет. */
    var onShow: () -> Unit = {}
    private var moving: Glide? = null

    fun shows(what: SideTab) = right.goal == 1f && tab == what
    fun show(what: SideTab) { if (right.goal == 0f) { onShow(); right.to(1f) }; tab = what }
    fun toggle(what: SideTab) = if (shows(what)) right.to(0f) else show(what)
    fun close() { right.to(0f); left.to(0f) }

    override fun start(right: Boolean): Boolean {
        // Тот же палец сначала задвигает открытое.
        val next = when {
            right && this.right.goal == 1f -> this.right
            !right && left.goal == 1f -> left
            right && left.goal == 0f -> left
            !right && free && this.right.goal == 0f -> this.right
            else -> return false
        }
        if (next.goal == 0f) onShow()
        moving = next; next.grab()
        return true
    }
    override fun move(dx: Float) { moving?.let { it.hold(if (it === left) dx else -dx) } }
    override fun end(velocity: Float) { moving?.let { it.drop(if (it === left) velocity else -velocity, fast) }; moving = null }
}

/** Правая панель: вкладки сверху, содержимое сменяется проявлением. */
@Composable
fun ColumnScope.SideTabs(tabs: List<SideTab>, tab: SideTab, pick: (SideTab) -> Unit, close: () -> Unit, content: @Composable ColumnScope.(SideTab) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Segmented(tabs.map { it to it.title }, tab, pick, Modifier.weight(1f))
        IconButton(DotIcons.Close, "Закрыть панель", close, Modifier.offset(x = 12.dp), tint = LocalColors.current.dim)
    }
    AnimatedContent(tab, Modifier.weight(1f), transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(100)) }, label = "tab") { shown ->
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) { content(shown) }
    }
}

/** Левая панель: перейти на другой рисунок, не выходя в раздел. */
@Composable
fun ColumnScope.Notebooks(activity: EditorActivity, store: InkStore, current: String, close: () -> Unit) {
    val books by store.notebooks.collectAsState()
    fun go(open: () -> Unit) { open(); activity.finish() }
    Head("Рисунки", close, "Закрыть панель")
    SheetRow(DotIcons.Sheets, "Все рисунки", "Папки, поиск, корзина", { activity.finish() })
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(books.values.filter { it.shown }.sortedByDescending { it.updated }, key = { it.id }) { book ->
            BookRow(store, book, book.id == current) { if (book.id == current) close() else go { EditorActivity.open(activity, book.id) } }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        QButton("Тетрадь", { go { Shelf.create(activity, false, Paper.Grid) } }, Modifier.weight(1f).semantics { contentDescription = "Новая тетрадь" })
        QButton("Черновик", { go { Shelf.create(activity, true, Paper.Grid) } }, Modifier.weight(1f).semantics { contentDescription = "Новый черновик" })
    }
}

@Composable
private fun BookRow(store: InkStore, book: Notebook, on: Boolean, open: () -> Unit) {
    val c = LocalColors.current; val covers by store.covers.collectAsState(); val small = RoundedCornerShape(4.dp)
    val picture by produceState<ImageBitmap?>(null, book.id, covers) {
        value = withContext(Dispatchers.IO) { store.cover(book.id).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap() } }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open).semantics { selected = on }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(40.dp, 52.dp).clip(small).background(Color(0xFFFFFCF6)).border(1.dp, c.line2, small), contentAlignment = Alignment.Center) {
            picture?.let { Image(it, null, Modifier.fillMaxSize(), Alignment.TopCenter, if (book.canvas) ContentScale.Fit else ContentScale.Crop) } ?: DotIcon(if (book.canvas) DotIcons.Canvas else DotIcons.Paper, Color(0xFF968D82))
        }
        Column(Modifier.weight(1f)) {
            QText(book.title, QText.ui, c.ink, maxLines = 1)
            QText(whenWas(book.updated) + if (book.folder.isEmpty()) "" else " · ${book.folder}", QText.micro, c.mute, maxLines = 1)
        }
    }
}
