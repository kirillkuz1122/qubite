package online.qubiteapp.app.ink.screen

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.lesson.Transcript
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.insertNote
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.SheetRow

fun clock(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60) }

/** «Урок»: записать, послушать прошлые, посмотреть, как писался конспект. */
@Composable
fun LessonsPane(activity: EditorActivity, doc: InkDocument, lessons: List<Lesson>, play: (Lesson?) -> Unit, close: () -> Unit) = Pane("Урок", close) {
    val c = LocalColors.current
    val recording by LessonService.recording.collectAsState(); val problem by LessonService.problem.collectAsState()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { ok -> if (ok[Manifest.permission.RECORD_AUDIO] != false) { LessonService.start(activity, doc.id); close() } }
    fun start() {
        val need = listOfNotNull(Manifest.permission.RECORD_AUDIO, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null).filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) { LessonService.start(activity, doc.id); close() } else ask.launch(need.toTypedArray())
    }
    when (recording?.notebook) {
        null -> QButton("Записать урок", ::start, Modifier.fillMaxWidth(), ButtonKind.Fill)
        doc.id -> QText("Запись идёт. Пишите как обычно: потом каждая строка помнит, что в этот момент говорили.", QText.small, c.mute)
        else -> QText("Сейчас записывается урок в другой тетради.", QText.small, c.mute)
    }
    problem?.let { QText(it, QText.small, c.redInk, Modifier.padding(top = 8.dp)) }
    if (recording == null) QText("Запись идёт и с погашенным экраном. Потом звук расшифруется сам. Предупредите тех, кого записываете.", QText.small, c.mute, Modifier.padding(vertical = 10.dp))
    for (lesson in lessons) SheetRow(DotIcons.Play, lesson.title, "${clock(lesson.length)}" + (if (lesson.marks.isEmpty()) "" else " · важных мест: ${lesson.marks.size}") + (if (lesson.said.isEmpty()) "" else " · есть текст"), { play(lesson); close() })
    SheetRow(DotIcons.Turn, "Повтор без звука", "Как писался конспект, паузы пропущены", { play(null); close() })
}

/** Пока идёт запись: время, «Важно» и «Закончить» — всегда под рукой. */
@Composable
fun RecordingBar(activity: EditorActivity, modifier: Modifier) {
    val c = LocalColors.current; val now by LessonService.recording.collectAsState()
    val recording = now ?: return
    var time by remember { mutableLongStateOf(0L) }
    LaunchedEffect(recording.start) { while (true) { time = System.currentTimeMillis() - recording.start; delay(500) } }
    FloatingPanel(modifier) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (time / 1000 % 2 == 0L) c.red else c.red.copy(alpha = .35f)))
            QText(clock(time), QText.ui, c.ink)
            QButton(if (recording.marks.isEmpty()) "Важно" else "Важно: ${recording.marks.size}", { LessonService.mark(activity) }, kind = ButtonKind.Quiet)
            QButton("Закончить", { LessonService.stop(activity) })
        }
    }
}

/** Проигрыватель: звук урока или повтор без звука — одинаковые часы для листа. */
class LessonPlayer(val lesson: Lesson?, sound: File?, val timeline: Timeline) {
    private val media: MediaPlayer? = if (lesson == null || sound == null) null else try { MediaPlayer().apply { setDataSource(sound.path); prepare() } } catch (_: IOException) { null }
    val broken = lesson != null && media == null
    val length = if (lesson != null) lesson.length else timeline.length
    var position by mutableLongStateOf(0L); private set
    var playing by mutableStateOf(false); private set
    var speed by mutableFloatStateOf(1f); private set
    private var last = 0L

    /** Время листа: по часам урока или по сжатой шкале повтора. */
    val moment get() = if (lesson != null) lesson.start + position else position

    fun play() { if (position >= length - 200) seek(0); media?.let { it.playbackParams = PlaybackParams().setSpeed(speed); it.start() }; last = System.nanoTime(); playing = true }
    fun pause() { if (media?.isPlaying == true) media.pause(); playing = false }
    fun seek(to: Long) { position = to.coerceIn(0, length); media?.seekTo(position, MediaPlayer.SEEK_CLOSEST) }
    fun rate(next: Float) { speed = next; if (playing) media?.let { it.playbackParams = PlaybackParams().setSpeed(next) } }
    fun tick() {
        if (!playing) return
        val now = System.nanoTime()
        position = if (media != null) media.currentPosition.toLong() else (position + ((now - last) / 1e6 * speed).toLong()).coerceAtMost(length)
        last = now
        if (position >= length || (media != null && !media.isPlaying)) { if (position >= length - 400) position = length; pause() }
    }
    fun release() { playing = false; media?.release() }
}

/** Полоса проигрывателя: играть, перемотка с закладками, скорость, текст урока. */
@Composable
fun PlayerBar(player: LessonPlayer, view: InkView, talk: Boolean, onTalk: () -> Unit, modifier: Modifier, close: () -> Unit) {
    val c = LocalColors.current; var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(player) {
        while (true) {
            player.tick()
            view.rewind(player.timeline, player.moment, byClock = player.lesson != null, follow = player.playing)
            tick++; delay(if (player.playing) 33 else 120)
        }
    }
    DisposableEffect(player) {
        view.onTouched = { page, x, y ->
            // Коснулись написанного — слушаем с того, что говорили за пару секунд до этого.
            val hit = player.timeline.entries.lastOrNull { it.end > 0 && page.items.any { one -> one === it.item } && InkGeometry.hit(it.item, x, y, x, y, 14f) }
            if (hit != null) { player.seek(if (player.lesson != null) hit.start - player.lesson.start - 2_500 else hit.from); player.play() }
        }
        onDispose { view.onTouched = null; view.rewind(null); player.release() }
    }
    FloatingPanel(modifier) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(if (player.playing) DotIcons.Pause else DotIcons.Play, if (player.playing) "Пауза" else "Играть", { if (player.playing) player.pause() else player.play() }, fill = true)
            QText(clock(player.position), QText.small, c.ink, Modifier.width(58.dp).padding(start = 10.dp), maxLines = 1)
            Track(player, Modifier.weight(1f))
            QText(clock(player.length), QText.small, c.mute, Modifier.width(58.dp).padding(start = 10.dp), maxLines = 1)
            val rates = if (player.lesson != null) listOf(1f, 1.5f, 2f) else listOf(1f, 2f, 5f, 10f)
            QButton("×${if (player.speed == 1.5f) "1,5" else player.speed.toInt().toString()}", { player.rate(rates[(rates.indexOf(player.speed) + 1) % rates.size]) }, kind = ButtonKind.Quiet)
            if (player.lesson != null) QButton("Текст", onTalk, kind = if (talk) ButtonKind.Plain else ButtonKind.Quiet)
            IconButton(DotIcons.Close, "Закрыть проигрыватель", close)
        }
    }
}

@Composable
private fun Track(player: LessonPlayer, modifier: Modifier) {
    val c = LocalColors.current
    androidx.compose.foundation.Canvas(
        modifier.height(44.dp).semantics { contentDescription = "Перемотка" }
            .pointerInput(player) { detectTapGestures { player.seek((it.x / size.width * player.length).toLong()) } }
            .pointerInput(player) { detectHorizontalDragGestures { change, _ -> change.consume(); player.seek((change.position.x / size.width * player.length).toLong()) } },
    ) {
        val y = size.height / 2; val h = 4.dp.toPx(); val part = if (player.length == 0L) 0f else player.position / player.length.toFloat()
        drawRoundRect(c.panel2, Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h / 2)); drawRoundRect(c.orange, Offset(0f, y - h / 2), Size(size.width * part, h), CornerRadius(h / 2))
        for (mark in player.lesson?.marks.orEmpty()) drawCircle(c.sky, 5.dp.toPx(), Offset(mark.at / player.length.toFloat() * size.width, y - 11.dp.toPx()))
        drawCircle(c.orange, 9.dp.toPx(), Offset((size.width * part).coerceIn(9.dp.toPx(), size.width - 9.dp.toPx()), y))
    }
}

/** Что говорили: текст по минутам, закладки и пересказ. Нажать на строку — слушать с неё. */
@Composable
fun TalkPanel(activity: EditorActivity, doc: InkDocument, view: InkView, lesson: Lesson, player: LessonPlayer, modifier: Modifier, close: () -> Unit) {
    val c = LocalColors.current
    var tab by remember { mutableStateOf(if (lesson.summary != null) 1 else 0) }
    val progress by Transcript.progress.collectAsState(); val problem by Transcript.problem.collectAsState()
    val mine = progress?.takeIf { it.lesson == lesson.id }
    FloatingPanel(modifier) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { QText(lesson.title, QText.window, c.ink, Modifier.weight(1f), maxLines = 2); IconButton(DotIcons.Close, "Закрыть текст", close) }
            Segmented(listOfNotNull(0 to "Текст", 1 to "Главное", if (lesson.marks.isEmpty()) null else 2 to "Важное"), tab, { tab = it }, Modifier.fillMaxWidth())
            val done = lesson.said.size * 40_000L >= lesson.length
            if (mine != null) { QText(if (mine.part >= 1f) "Составляю пересказ…" else "Расшифровываю: ${(mine.part * 100).toInt()}%", QText.small, c.mute); Thinking() }
            else if (!done || (lesson.summary == null && lesson.text.length > 80)) {
                problem?.let { QText(it, QText.small, c.redInk) }
                QButton(if (lesson.said.isEmpty()) "Расшифровать" else "Продолжить расшифровку", { Transcript.start(activity.application as QubiteApp, doc.id, lesson) }, Modifier.fillMaxWidth(), ButtonKind.Fill)
            }
            when (tab) {
                0 -> {
                    val now = lesson.said.indexOfLast { it.at <= player.position }; val list = rememberLazyListState()
                    LaunchedEffect(now) { if (now > 0 && player.playing) list.animateScrollToItem((now - 1).coerceAtLeast(0)) }
                    LazyColumn(Modifier.heightIn(max = 420.dp), list) {
                        itemsIndexed(lesson.said) { i, one ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (i == now) c.panel2 else Color.Transparent).clickable(role = Role.Button) { player.seek(one.at); player.play() }.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                QText(clock(one.at), QText.micro, c.orangeInk, Modifier.width(40.dp)); QText(one.text.ifBlank { "…" }, QText.small, c.ink, Modifier.weight(1f))
                            }
                        }
                    }
                }
                1 -> lesson.summary?.let { s ->
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (line in s.main) QText("• $line", QText.small, c.ink)
                        if (s.terms.isNotEmpty()) QText("Термины", QText.ui, c.ink)
                        for ((word, about) in s.terms) QText("$word — $about", QText.small, c.ink)
                        if (s.homework.isNotBlank()) { QText("Домашнее задание", QText.ui, c.ink); QText(s.homework, QText.small, c.ink) }
                        if (s.questions.isNotEmpty()) QText("Могут спросить", QText.ui, c.ink)
                        for (one in s.questions) QText("• $one", QText.small, c.ink)
                    }
                    QButton("Вставить пересказ на лист", { player.pause(); close(); view.insertNote(note(lesson)) }, Modifier.fillMaxWidth())
                } ?: QText("Пересказ появится после расшифровки.", QText.small, c.mute)
                else -> for (mark in lesson.marks) SheetRow(DotIcons.Star, clock(mark.at), lesson.said.lastOrNull { it.at <= mark.at }?.text?.take(90), {
                    doc.page(mark.page)?.let { view.showPage(doc.pages.indexOf(it)) }; player.seek(mark.at - 4_000); player.play()
                })
            }
        }
    }
}

private fun note(lesson: Lesson): String { val s = lesson.summary ?: return lesson.text; return "# ${lesson.title}\n" + s.main.joinToString("\n") { "- $it" } + (if (s.terms.isEmpty()) "" else "\n" + s.terms.joinToString("\n") { "**${it.first}** — ${it.second}" }) + (if (s.homework.isBlank()) "" else "\n**Задали:** ${s.homework}") }
