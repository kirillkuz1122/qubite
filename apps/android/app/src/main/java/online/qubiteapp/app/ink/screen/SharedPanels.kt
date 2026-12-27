package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.model.Box as Place
import online.qubiteapp.app.ink.sync.Comment
import online.qubiteapp.app.ink.sync.Comments
import online.qubiteapp.app.ink.sync.History
import online.qubiteapp.app.ink.sync.Live
import online.qubiteapp.app.ink.sync.Past
import online.qubiteapp.app.ink.sync.said
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Pin
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Sheet

private val HOUR = DateTimeFormatter.ofPattern("H:mm")
private val DAY = DateTimeFormatter.ofPattern("d MMMM, H:mm", Locale.forLanguageTag("ru"))

/** «Сегодня в 14:20», «вчера в 9:05», «12 декабря, 18:40». */
fun whenWas(time: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochMilli(time).atZone(zone)
    return when (at.toLocalDate()) { today -> "сегодня в ${at.format(HOUR)}"; today.minusDays(1) -> "вчера в ${at.format(HOUR)}"; else -> at.format(DAY) }
}

/** Комментарий и ответы на него. */
class Talk(val head: Comment, val replies: List<Comment>)
fun talks(all: List<Comment>) = all.filter { it.parent == null }.map { head -> Talk(head, all.filter { it.parent == head.id }) }

/** Комментарии к местам на листах. [may] — можно писать; [mine] — своя тетрадь: можно убрать и чужой. [open] — какой раскрыт. */
@Composable
fun CommentsPanel(comments: Comments, live: Live, doc: InkDocument, view: InkView, may: Boolean, mine: Boolean, open: String?, onOpen: (String?) -> Unit, modifier: Modifier, close: () -> Unit) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    val all by comments.all.collectAsState()
    var placing by remember { mutableStateOf(false) }
    var spot by remember { mutableStateOf<Triple<DocPage, Float, Float>?>(null) }
    var solved by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val talks = talks(all); val shown = talks.filter { solved || !it.head.done || it.head.id == open }
    val talked by live.talked.collectAsState()
    fun run(what: suspend () -> String?) { scope.launch { problem = what(); if (problem == null) live.talk() } }
    LaunchedEffect(comments, talked) { while (true) { problem = comments.load(); delay(REFRESH_MS) } }
    LaunchedEffect(all, open, solved, spot) {
        view.onPin = { onOpen(it.takeIf { id -> id != open }) }
        view.pins = shown.map { Pin(it.head.id, it.head.page, it.head.x, it.head.y, it.replies.size + 1, it.head.id == open) } + listOfNotNull(spot?.let { (page, x, y) -> Pin("", page.info.id, x, y, 1, true) })
    }
    DisposableEffect(placing) {
        if (placing) view.onTouched = { page, x, y -> spot = Triple(page, x, y); placing = false; onOpen(null) }
        onDispose { view.onTouched = null }
    }
    DisposableEffect(view) { onDispose { view.pins = emptyList(); view.onPin = {} } }

    FloatingPanel(modifier.imePadding()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { QText("Комментарии", QText.window, c.ink, Modifier.weight(1f)); IconButton(DotIcons.Close, "Закрыть комментарии", close) }
            val here = spot
            if (here != null) Write("Что сказать про это место", { text -> val (page, x, y) = here; comments.add(page.info.id, x, y, text).also { if (it == null) { spot = null; live.talk() } } }, { spot = null })
            else if (may) QButton(if (placing) "Нажмите на место на листе" else "Новый комментарий", { placing = !placing }, Modifier.fillMaxWidth(), if (placing) ButtonKind.Plain else ButtonKind.Fill)
            problem?.let { QText(it, QText.small, c.redInk) }
            if (shown.isEmpty() && here == null) QText(if (may) "Комментариев пока нет: нажмите кнопку и выберите место." else "Комментариев пока нет.", QText.small, c.mute)
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(shown, key = { it.head.id }) { talk ->
                    val on = talk.head.id == open; val shape = RoundedCornerShape(10.dp); val at = doc.page(talk.head.page)
                    Column(Modifier.fillMaxWidth().clip(shape).background(if (on) c.panel2 else c.panel).border(1.dp, c.line, shape).clickable(role = Role.Button) {
                        onOpen(if (on) null else talk.head.id)
                        if (!on && at != null) view.reveal(at.info.id, Place(talk.head.x - 40, talk.head.y - 40, talk.head.x + 40, talk.head.y + 40))
                    }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!doc.canvas) QText(at?.let { "Лист ${doc.pages.indexOf(it) + 1}" } ?: "Удалённый лист", QText.micro, c.orangeInk)
                        for (one in listOf(talk.head) + talk.replies) Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                QText(one.author, QText.small, c.ink, Modifier.weight(1f, fill = false), maxLines = 1)
                                QText("  ${whenWas(one.time)}", QText.micro, c.mute, maxLines = 1)
                            }
                            QText(one.text, QText.body, if (talk.head.done) c.mute else c.ink)
                            if (on && (one.mine || mine)) QButton("Удалить", { run { comments.remove(one.id) } }, kind = ButtonKind.Quiet)
                        }
                        if (on && may) {
                            Write("Ответ", { text -> comments.add(talk.head.page, talk.head.x, talk.head.y, text, talk.head.id).also { if (it == null) live.talk() } })
                            QButton(if (talk.head.done) "Открыть снова" else "Решено", { run { comments.done(talk.head.id, !talk.head.done) } })
                        }
                    }
                }
            }
            val done = talks.count { it.head.done }
            if (done > 0) QButton(if (solved) "Скрыть решённые" else "Решённые: $done", { solved = !solved }, kind = ButtonKind.Quiet)
        }
    }
}

/** Поле и «Отправить»; [send] отвечает текстом ошибки. */
@Composable
private fun Write(label: String, send: suspend (String) -> String?, cancel: (() -> Unit)? = null) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var problem by remember { mutableStateOf<String?>(null) }
    fun go() { if (text.isBlank() || busy) return; busy = true; scope.launch { problem = send(text.trim()); if (problem == null) text = ""; busy = false } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        QField(text, { text = it.take(2_000) }, label, Modifier.fillMaxWidth(), singleLine = false)
        problem?.let { QText(it, QText.small, c.redInk) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QButton("Отправить", ::go, kind = ButtonKind.Fill, enabled = text.isNotBlank() && !busy)
            if (cancel != null) QButton("Отмена", cancel, kind = ButtonKind.Quiet)
        }
    }
}

/** «История листа»: каким он был. Вернуть — обычная правка, её можно отменить. */
@Composable
fun HistoryPanel(activity: EditorActivity, doc: InkDocument, page: DocPage, wide: Boolean, say: (String) -> Unit, close: () -> Unit) = Sheet("История листа", close, wide) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    val history = remember(page) { History(activity, doc.id, page.info.id) }
    var problem by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<Past?>(null) }
    var busy by remember { mutableStateOf(false) }
    val all by produceState<List<Past>?>(null, history) { value = try { history.all() } catch (error: IOException) { problem = said(error); emptyList() } }
    problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(bottom = 8.dp)) }
    val past = chosen
    when {
        all == null -> Thinking()
        past != null -> {
            QText(whenWas(past.time), QText.ui, c.ink, Modifier.padding(bottom = 8.dp))
            Shot(history, past, page, 900, Modifier.fillMaxWidth().heightIn(max = 460.dp))
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!doc.closed) QButton("Вернуть этот вид", {
                    busy = true
                    scope.launch {
                        try { doc.edit(page, history.content(past)); say("Лист как ${whenWas(past.time)}. Передумали — «Отменить»."); close() }
                        catch (error: IOException) { problem = said(error) }
                        busy = false
                    }
                }, kind = ButtonKind.Fill, enabled = !busy)
                QButton("Назад", { chosen = null }, kind = ButtonKind.Quiet)
            }
        }
        all.orEmpty().isEmpty() -> if (problem == null) QText("Прошлых видов пока нет. Они появляются сами, пока вы пишете: не чаще раза в десять минут.", QText.small, c.mute)
        else -> LazyVerticalGrid(GridCells.Adaptive(120.dp), Modifier.heightIn(max = 520.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(all.orEmpty(), key = { it.revision }) { one ->
                Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { chosen = one }.padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Shot(history, one, page, 240, Modifier.fillMaxWidth().aspectRatio(if (doc.canvas) 1.2f else page.info.width / page.info.height))
                    QText(whenWas(one.time), QText.micro, c.mute, maxLines = 2)
                }
            }
        }
    }
}

@Composable
private fun Shot(history: History, past: Past, page: DocPage, pixels: Int, modifier: Modifier) {
    val c = LocalColors.current; val shape = RoundedCornerShape(8.dp)
    val picture by produceState<Bitmap?>(null, past, page) { value = history.picture(past, pixels) }
    Box(modifier.clip(shape).background(c.bg2).border(1.dp, c.line, shape), contentAlignment = Alignment.Center) {
        picture?.let { Image(it.asImageBitmap(), "Лист ${whenWas(past.time)}", contentScale = ContentScale.Fit) }
    }
}

private const val REFRESH_MS = 10_000L
