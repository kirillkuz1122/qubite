package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.Box as Area
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.Crib
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.PdfPages
import online.qubiteapp.app.ink.view.Pictures
import online.qubiteapp.app.ink.view.RichText
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet

/** Листы, на которых что-то есть, — картинками для модели. */
private suspend fun pictures(store: InkStore, doc: InkDocument, pages: List<Int>, pixels: Int): List<Bitmap> = withContext(Dispatchers.IO) {
    val book = store[doc.id] ?: return@withContext emptyList()
    val source = if (book.pdf && store.pdf(doc.id).exists()) PdfPages(store.pdf(doc.id)) else null
    source.use {
        pages.mapNotNull { i ->
            val page = doc.pages.getOrNull(i) ?: return@mapNotNull null; val content = page.content ?: return@mapNotNull null
            if (content.items.isEmpty() && page.info.pdfPage == null) return@mapNotNull null
            PagePainter(doc::file).picture(page.info, content, page.info.pdfPage?.let { source?.picture(it, pixels) }, doc.canvas, pixels)
        }
    }
}

/** Шпаргалка по листу или всей тетради: модель выбирает главное, человек правит текст, дальше — PDF или лента. */
@Composable
fun CribPanel(activity: EditorActivity, store: InkStore, doc: InkDocument, page: Int, close: () -> Unit) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    var whole by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var form by remember { mutableStateOf(Crib.Form.Sheet) }
    fun make() {
        problem = null; busy = "Читаю конспект…"
        scope.launch {
            try {
                doc.flush().join()
                val pages = if (whole) doc.pages.indices.toList() else listOf(page)
                var all: Crib? = null; val parts = pages.chunked(3)
                parts.forEachIndexed { i, part ->
                    if (parts.size > 1) busy = "Читаю листы ${part.first() + 1}–${part.last() + 1} из ${pages.size}…"
                    val images = pictures(store, doc, part, 1_300)
                    if (images.isEmpty()) return@forEachIndexed
                    Think.ask(activity, "sheet", images).data?.let(Crib::read)?.takeIf { it.blocks.isNotEmpty() }?.let { all = all?.plus(it) ?: it }
                }
                text = all?.text; if (all == null) problem = "Не нашёл, что вынести в шпаргалку: на листе мало текста."
            } catch (error: IOException) { problem = error.message ?: "Нет связи с Qubite" }
            busy = null
        }
    }
    fun share(kind: String, make: (Crib) -> File) = scope.launch {
        try { Export.send(activity, withContext(Dispatchers.IO) { make(Crib.parse(text.orEmpty())) }, kind) } catch (error: Exception) { problem = error.message ?: "Не получилось" }
    }
    val ready = text
    if (ready == null) {
        Sheet("Шпаргалка", close, wide = true) {
            QText("Формулы, определения и правила с листа — коротко, на одной странице или на ленте чекового принтера.", QText.small, c.mute, Modifier.padding(bottom = 12.dp))
            if (!doc.canvas && doc.pages.size > 1) Segmented(listOf(false to "Этот лист", true to "Вся тетрадь (${doc.pages.size})"), whole, { whole = it }, Modifier.fillMaxWidth().padding(bottom = 12.dp))
            problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(bottom = 8.dp)) }
            if (busy != null) { QText(busy.orEmpty(), QText.small, c.mute); Thinking() } else QButton("Сделать шпаргалку", ::make, Modifier.fillMaxWidth(), ButtonKind.Fill)
        }
        return
    }
    Wide("Шпаргалка", close, { QButton("Поделиться PDF", { share("application/pdf") { it.pdf(form, Export.file(activity, it.title, "pdf")) } }, kind = ButtonKind.Fill) }) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QText("Текст можно поправить: # — тема, ## — раздел, строка — пункт.", QText.small, c.mute)
                val shape = RoundedCornerShape(12.dp)
                BasicTextField(ready, { text = it }, Modifier.weight(1f).fillMaxWidth().clip(shape).background(c.bg2).border(1.dp, c.line2, shape).semantics { contentDescription = "Текст шпаргалки" }.verticalScroll(rememberScrollState()).padding(12.dp),
                    textStyle = QText.small.copy(color = c.ink), cursorBrush = SolidColor(c.orange))
            }
            Column(Modifier.weight(1f).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Segmented(Crib.Form.entries.map { it to it.title }, form, { form = it }, Modifier.fillMaxWidth())
                val picture by produceState<Bitmap?>(null, ready, form) { delay(250); value = withContext(Dispatchers.Default) { Crib.parse(ready).picture(form, if (form == Crib.Form.Sheet) 900 else 576) } }
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.bg2).verticalScroll(rememberScrollState()).padding(12.dp), contentAlignment = Alignment.TopCenter) {
                    picture?.let { Image(it.asImageBitmap(), "Как напечатается", Modifier.fillMaxWidth(if (form == Crib.Form.Sheet) 1f else .6f), contentScale = ContentScale.FillWidth) }
                }
                if (form != Crib.Form.Sheet) QButton("Картинкой для чекового принтера", { share("image/png") { crib -> Export.file(activity, crib.title, "png").also { out -> out.outputStream().use { crib.picture(form).compress(Bitmap.CompressFormat.PNG, 100, it) } } } }, Modifier.fillMaxWidth())
                problem?.let { QText(it, QText.small, c.redInk) }
            }
        }
    }
}

/** Учебник → рабочая тетрадь: задания со страниц вырезаются как есть, под каждым — место для решения. */
@Composable
fun WorkbookPanel(activity: EditorActivity, store: InkStore, doc: InkDocument, page: Int, wide: Boolean, close: () -> Unit) = Sheet("Рабочая тетрадь", close, wide) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    val printed = doc.pages.withIndex().filter { it.value.info.pdfPage != null }.map { it.index }
    var from by remember { mutableIntStateOf(printed.indexOf(page).coerceAtLeast(0) + 1) }
    var count by remember { mutableIntStateOf(1) }
    var busy by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    QText("Возьму задания со страниц учебника и разложу их по новой тетради: условие сверху, под ним клетки для решения.", QText.small, c.mute, Modifier.padding(bottom = 8.dp))
    Count("Со страницы", from, 1..printed.size) { from = it; count = count.coerceAtMost(printed.size - it + 1) }
    Count("Сколько страниц", count, 1..minOf(20, printed.size - from + 1)) { count = it }
    problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(vertical = 8.dp)) }
    if (busy != null) { QText(busy.orEmpty(), QText.small, c.mute, Modifier.padding(top = 8.dp)); Thinking() }
    else QButton("Собрать тетрадь", {
        busy = "Ищу задания…"; problem = null
        scope.launch {
            try {
                val made = Workbook.make(activity, store, doc.id, printed.drop(from - 1).take(count).mapNotNull { doc.pages[it].info.pdfPage }) { busy = it }
                if (made == null) problem = "Заданий для письменного решения здесь не нашёл." else { close(); InkSync.poke(activity, (activity.application as QubiteApp).scope); EditorActivity.open(activity, made) }
            } catch (error: IOException) { problem = error.message ?: "Нет связи с Qubite" }
            busy = null
        }
    }, Modifier.fillMaxWidth().padding(top = 8.dp), ButtonKind.Fill)
}

private object Workbook {
    private const val W = PageInfo.WIDTH
    private const val EDGE = 40f

    /** Новая тетрадь из заданий на страницах [pages] PDF; null — заданий нет. */
    suspend fun make(activity: EditorActivity, store: InkStore, source: String, pages: List<Int>, tell: (String) -> Unit): String? = withContext(Dispatchers.IO) {
        val book = store[source] ?: return@withContext null
        val id = UUID.randomUUID().toString(); val folder = File(activity.cacheDir, "workbook-$id")
        val sheets = ArrayList<ArrayList<InkItem>>(); val names = ArrayList<String>(); var y = Float.MAX_VALUE
        try {
            PdfPages(store.pdf(source)).use { pdf ->
                pages.forEachIndexed { n, index ->
                    withContext(Dispatchers.Main) { tell("Страница ${index + 1}: ищу задания (${n + 1} из ${pages.size})…") }
                    val image = pdf.picture(index, 1_600) ?: return@forEachIndexed; val high = W * image.height / image.width
                    val tasks = Think.ask(activity, "workbook", listOf(image), hand = false).data?.optJSONArray("tasks")?.objects().orEmpty()
                    for (task in tasks) {
                        val b = task.optJSONArray("box")?.takeIf { it.length() == 4 } ?: continue
                        // Немного запаса: рамка модели бывает впритык.
                        val area = Area(((b.getDouble(0) - .012) * W).toFloat().coerceIn(0f, W), ((b.getDouble(1) - .006) * high).toFloat().coerceIn(0f, high), ((b.getDouble(0) + b.getDouble(2) + .012) * W).toFloat().coerceIn(0f, W), ((b.getDouble(1) + b.getDouble(3) + .006) * high).toFloat().coerceIn(0f, high))
                        if (area.width < 40 || area.height < 12) continue
                        val cut = pdf.region(index, area, W, 2.2f) ?: continue
                        val (name) = Pictures.save(cut.copy(Bitmap.Config.ARGB_8888, false).apply { setHasAlpha(false) }, folder)
                        names += name
                        val k = minOf(1.25f, (W - 2 * EDGE) / area.width); val w = area.width * k; val h = area.height * k
                        val room = when (task.optString("space")) { "small" -> 230f; "large" -> 1_000f; else -> 460f }
                        // Не помещается с местом для решения — новый лист.
                        if (y + h + room > PageInfo.HEIGHT) { sheets += ArrayList<InkItem>(); y = EDGE }
                        val mark = "стр. ${index + 1}" + task.optString("n").let { if (it.isBlank()) "" else ", № $it" }
                        sheets.last() += TextBox(mark, 13f, 0xFF968D82.toInt(), Frame(W - EDGE - 90f, y - 12f, 180f, RichText.height(mark, 13f, 180f)))
                        sheets.last() += Picture(name, Frame(EDGE + w / 2, y + h / 2 + 4, w, h))
                        y += h + room
                    }
                }
            }
            if (names.isEmpty()) return@withContext null
            val infos = sheets.indices.map { PageInfo.blank(it + 1.0, Paper.Grid) }
            store.adopt(Notebook(id, "Рабочая тетрадь: ${book.title}".take(200), false, System.currentTimeMillis(), infos, newFiles = names, folder = book.folder))
            store.files(id).mkdirs()
            for (name in names) File(folder, name).copyTo(File(store.files(id), name))
            infos.forEachIndexed { i, info -> store.save(id, info.id, Content(sheets[i])) }
            InkSync.cover(store, id)
            id
        } finally { folder.deleteRecursively() }
    }
}
