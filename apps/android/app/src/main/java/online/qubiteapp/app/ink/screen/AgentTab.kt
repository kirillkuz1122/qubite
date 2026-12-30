package online.qubiteapp.app.ink.screen

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.agent.Agent
import online.qubiteapp.app.ink.agent.Done
import online.qubiteapp.app.ink.agent.Order.Kind
import online.qubiteapp.app.ink.agent.Pace
import online.qubiteapp.app.ink.agent.Want
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ink.lesson.TinyAsrEngine
import online.qubiteapp.app.ink.lesson.TinyAsrModels
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.Companion
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Loader
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Mood
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.sideways

/**
 * Нейт справа от листа: пишешь слева, обсуждаешь здесь. [first] — первое решение, с которым сравнят обведённое; [look] — где
 * сейчас перо: туда он и смотрит, а пока оно пишет ([touches]), замирает.
 */
@Composable
fun ColumnScope.AgentTab(agent: Agent, first: Cut?, onFirst: (Cut?) -> Unit, sheet: Int, touches: () -> Boolean, look: () -> Offset?, cutSheet: Int = 0, canUndo: Boolean = false, onUndo: () -> Unit = {}) {
    val c = LocalColors.current; val scope = rememberCoroutineScope(); val context = LocalContext.current
    var question by remember { mutableStateOf("") }
    val voice = remember(context, scope) { VoiceInput(context, scope) { heard -> question = VoiceText.insert(question, heard).take(2_000) } }
    var voiceSetup by remember { mutableStateOf(false) }
    fun startVoice() { voiceSetup = false; if (!voice.recording) voice.start() }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { if (TinyAsrEngine.available && TinyAsrModels.ready(context)) startVoice() else voiceSetup = true }
        else voice.refuse("Нужен доступ к микрофону, чтобы записать голос")
    }
    fun toggleVoice() {
        if (voice.recording) { voice.stop(); return }
        voice.clearProblem()
        if (!TinyAsrEngine.available) { voice.refuse("Распознавание речи недоступно в этой сборке"); return }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { mic.launch(Manifest.permission.RECORD_AUDIO); return }
        if (!TinyAsrModels.ready(context)) { voiceSetup = true; return }
        startVoice()
    }
    var hand by remember { mutableStateOf<HandWriting?>(null) }; var cleared by remember { mutableIntStateOf(0) }
    val busy = agent.asked != null; val works = busy || agent.working != null; val blank = agent.turns.isEmpty() && !busy && agent.problem == null
    // Панель на виду — ответ уже не новость.
    LaunchedEffect(agent.fresh) { agent.fresh = false }
    LaunchedEffect(question.isNotEmpty() || hand != null) { agent.heard = question.isNotEmpty() || hand != null }
    DisposableEffect(Unit) { onDispose { voice.stop(); agent.heard = false } }
    fun send() { if (voice.recording) voice.stop(); scope.launch { hand?.settle(); val text = question.trim(); if (text.isEmpty()) return@launch; agent.ask(text); question = ""; hand?.reset(); cleared++ } }

    if (blank) Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Companion(Atom.Neit, agent.mood, 6.dp, busy = touches, look = look)
        QText("Я Нейт", QText.window, c.ink)
        QText(if (agent.cut == null) "Знаю всю эту тетрадь. Спроси о ней — или обведи задачу: решу, проверю, подскажу." else "Вижу, что ты обвёл. Что сделать?", QText.body.copy(textAlign = TextAlign.Center), c.mute, Modifier.widthIn(max = 320.dp))
        FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Arrangement.spacedBy(8.dp)) { Asks(agent, first, onFirst, fresh = true) }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Companion(Atom.Neit, agent.mood, 2.6.dp, busy = touches, look = look)
            Column(Modifier.weight(1f)) {
                QText("Нейт", QText.window, c.ink)
                QText(status(agent, sheet, cutSheet), QText.small, c.mute, maxLines = 2)
            }
            if (!busy) IconButton(DotIcons.Trash, "Начать разговор заново", agent::forget, tint = c.dim)
        }
        Talk(agent, canUndo, onUndo, Modifier.weight(1f))
        if (!busy) Row(Modifier.sideways(), Arrangement.spacedBy(8.dp)) { Asks(agent, first, onFirst, fresh = false) }
    }

    agent.cut?.let { cut ->
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            val frame = RoundedCornerShape(8.dp)
            Image(cut.picture.asImageBitmap(), "Обведённое", Modifier.heightIn(max = 56.dp).widthIn(max = 160.dp).clip(frame).border(1.dp, c.line2, frame), contentScale = ContentScale.Fit)
            QText(if (cutSheet > 0) "Говорим про обведённое · лист $cutSheet" else "Говорим про обведённое", QText.small, c.mute, Modifier.weight(1f))
            IconButton(DotIcons.Close, "Говорить про всю тетрадь", { agent.cut = null }, tint = c.dim)
        }
    }
    val writing = hand
    if (writing != null) HandPanel(writing, { hand = null }, ::send, { hand = null }, Modifier.clip(RoundedCornerShape(12.dp)), cleared, narrow = true, text = question)
    else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (voiceSetup) VoiceSetupCard(ready = { voiceSetup = false; startVoice() }, close = { voiceSetup = false })
        else VoiceStatus(voice)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val open = { hand = HandWriting(context, scope) { question = it } }
            QField(
                question, { question = it.take(2_000) }, "Спроси Нейта",
                // Коснулись поля пером — писать и дальше пером, а не искать буквы на клавиатуре.
                Modifier.weight(1f).pointerInput(Unit) { awaitEachGesture { val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); if (down.type == PointerType.Stylus) { down.consume(); open() } } },
                singleLine = false, action = ImeAction.Send, onAction = ::send,
            )
            IconButton(DotIcons.Ink, "Написать пером", open)
            IconButton(DotIcons.Mic, if (voice.recording) "Закончить голос" else "Сказать голосом", ::toggleVoice, chosen = voice.recording, tint = if (voice.recording) c.red else null)
            if (works && question.isBlank()) IconButton(DotIcons.Pause, "Остановить", agent::stop, tint = c.orangeInk)
            else IconButton(DotIcons.Send, "Спросить", ::send, tint = if (question.isBlank()) null else c.orangeInk, enabled = question.isNotBlank())
        }
    }
}

/** Просьба кнопки «Нарисуй»: чем показать лучше — рисунком, схемой, таблицей, — решает он. */
private const val SHOW = "Нарисуй это на листе, чтобы было наглядно"

private fun status(agent: Agent, sheet: Int, cutSheet: Int = 0) = when {
    agent.asked != null -> if (agent.words.isEmpty()) "${agent.doing}…" else "Отвечает"
    agent.mood == Mood.Listen -> "Слушает"
    agent.working != null -> "Работает на листе. Коснись рисунка — появится сразу"
    agent.cut != null -> if (cutSheet > 0) "Смотрит на обведённое · лист $cutSheet" else "Смотрит на обведённое"
    sheet > 0 -> "Знает всю тетрадь, смотрит на лист $sheet"
    else -> "Знает весь черновик"
}

/** Просьбы в одно касание: про обведённое, а без него — про лист и всю тетрадь; пока спрашивает он — ответы ему. [fresh] — разговор ещё не начат. */
@Composable
private fun Asks(agent: Agent, first: Cut?, onFirst: (Cut?) -> Unit, fresh: Boolean) {
    @Composable fun one(text: String, main: Boolean = false, does: () -> Unit) = Chip(text, main, Role.Button, does)
    @Composable fun one(want: Want, main: Boolean = false) = one(want.title, main) { agent.ask(want.title, want) }
    val pace = agent.settings.pace
    when {
        agent.quizzed -> { one("Не знаю") { agent.ask("Не знаю") }; one("Подсказку") { agent.ask("Дай подсказку, но не ответ") }; one("Хватит") { agent.enough() } }
        agent.cut == null -> {
            one(Want.Tell, fresh); one("Нарисуй") { agent.ask(SHOW) }; one(Want.Quiz); one("Проверь лист") { agent.check() }; one("Подскажи") { agent.hint() }; one(Want.Learn); one(Want.Mistakes)
        }
        else -> {
            // Ждут второе решение для сравнения — главная кнопка там.
            if (first != null) one("Сравнить с первым", true) { onFirst(null); agent.compare(first) }
            one(Want.Solve, first == null); one("Проверь") { agent.check() }; one("Подскажи") { agent.hint() }; one(Want.Explain); one("Нарисуй") { agent.ask(SHOW) }
            one("Посчитай") { agent.calc() }; one("График") { agent.graph() }; one("Схему начисто") { agent.scheme() }
            if (first == null) one("Сравнить с…") { onFirst(agent.cut) }
        }
    }
    // Нажали — следующий вариант. «Авто» отвечает сразу, а на трудной задаче берёт время сам.
    one("Думать: ${pace.title}") { agent.settings.pace = Pace.entries[(pace.ordinal + 1) % Pace.entries.size] }
}

@Composable
private fun Talk(agent: Agent, canUndo: Boolean, onUndo: () -> Unit, modifier: Modifier) {
    val c = LocalColors.current; val scroll = rememberScrollState()
    // Конец разговора виден сам, пока человек не отлистал вверх.
    var stick by remember { mutableStateOf(true) }
    LaunchedEffect(agent.asked) { if (agent.asked != null) stick = true }
    LaunchedEffect(scroll) { launch { snapshotFlow { scroll.isScrollInProgress to scroll.value }.collect { (moving, at) -> if (moving) stick = at > scroll.maxValue - 60 } }; snapshotFlow { scroll.maxValue }.collect { if (stick) scroll.scrollTo(it) } }
    Column(modifier.fillMaxWidth().verticalScroll(scroll), Arrangement.spacedBy(12.dp)) {
        agent.turns.forEachIndexed { n, turn ->
            if (turn.question.isNotEmpty()) Asked(turn.question)
            Answer(turn.answer)
            if (turn.errand.isNotEmpty()) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.panel2).padding(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                DotIcon(DotIcons.Agent, c.orangeInk); QText(turn.done.ifEmpty { "Передал агенту Qubite, жду его ответа" }, QText.small, if (turn.done.isEmpty()) c.mute else c.ink, Modifier.weight(1f))
                if (turn.done.isEmpty()) Loader()
            }
            for (one in turn.did) Work(one, agent)
            if (n == agent.turns.lastIndex) agent.working?.takeIf { it.isNotEmpty() }?.let { Work(DotIcons.Ink, it, going = true) }
            if (n == agent.turns.lastIndex && agent.asked == null && agent.working == null && turn.did.any { it.ok } && canUndo) Row {
                QButton("Откатить последнее", onUndo, kind = ButtonKind.Quiet)
            }
            if (n == agent.turns.lastIndex && agent.asked == null && agent.working == null && turn.answer.isNotEmpty() && turn.did.isEmpty()) Row {
                QButton("На лист", { agent.print(turn.answer) }, kind = ButtonKind.Quiet)
                QButton("Почерком", { agent.write(turn.answer) }, kind = ButtonKind.Quiet)
                if (turn.want != null) QButton("Глубже", agent::deeper, kind = ButtonKind.Quiet)
            }
        }
        agent.asked?.let { Asked(it); if (agent.words.isEmpty()) Loader(modifier = Modifier.padding(vertical = 8.dp)) else Answer(agent.words) }
        agent.problem?.let { QText(it, QText.small, c.redInk, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

/** Сделанное на листе; коснулись — покажет где, а не вышло — попробует ещё раз. */
@Composable
private fun Work(one: Done, agent: Agent) {
    val kind = one.order.kind
    when {
        kind == Kind.Look || kind == Kind.Sheet && one.ok -> {}
        kind == Kind.Code -> Work(DotIcons.Graph, if (one.note.isNotEmpty()) "Посчитал: ${one.note.lineSequence().first().take(80)}" else "Программа не вышла: ${one.problem}", bad = !one.ok)
        !one.ok -> Work(DotIcons.Turn, "Не вышло: ${one.order.name}. ${one.problem.replaceFirstChar(Char::uppercase)}", "Попробовать ещё раз", bad = true) { agent.ask("Не вышло «${one.order.name}»: ${one.problem}. Попробуй ещё раз") }
        else -> Work(when (kind) { Kind.Erase -> DotIcons.Eraser; Kind.Mark -> DotIcons.Highlighter; Kind.Write -> DotIcons.Ink; Kind.Color -> DotIcons.Palette; else -> DotIcons.Eye }, when (kind) { Kind.Erase -> "Стёр: "; Kind.Mark -> "Выделил: "; Kind.Write -> "Написал: "; Kind.Color -> "Перекрасил: "; else -> "" } + one.order.name, "Показать на листе") { agent.show(one) }
    }
}

/** Строка о деле: касание — [does]; [going] — делает прямо сейчас. */
@Composable
private fun Work(icon: FloatArray, text: String, label: String = "", bad: Boolean = false, going: Boolean = false, does: (() -> Unit)? = null) {
    val c = LocalColors.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.panel2).then(if (does == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = does)).heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        DotIcon(icon, if (bad) c.redInk else c.orangeInk); QText(text, QText.small, if (going) c.mute else c.ink, Modifier.weight(1f))
        if (going) Loader()
    }
}

@Composable
private fun Asked(text: String) {
    val c = LocalColors.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        QText(text, QText.small, c.ink, Modifier.clip(RoundedCornerShape(10.dp)).background(c.panel2).padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun Answer(text: String) {
    val c = LocalColors.current
    if (text.isNotEmpty()) SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((part, code) in remember(text) { fenced(text) }) if (!code) BasicText(remember(part) { spoken(part) }, style = QText.body.copy(color = c.ink))
            // Столбцы держатся, пока строка не перенесена: широкое листается вбок.
            else Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.panel2).horizontalScroll(rememberScrollState()).padding(12.dp)) { BasicText(part, style = QText.small.copy(color = c.ink), softWrap = false) }
    } }
}

/** Ответ по частям: обычный текст и то, что стоит между «```» (true): схемы знаками, код, таблицы. */
fun fenced(text: String): List<Pair<String, Boolean>> {
    val out = ArrayList<Pair<String, Boolean>>(); val part = ArrayList<String>(); var code = false
    fun close() { val said = part.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }; if (said.isNotEmpty()) out += said.joinToString("\n") to code; part.clear() }
    for (line in text.lines()) if (line.trimStart().startsWith("```")) { close(); code = !code } else part += line
    close()
    return out
}

/** Ответ агента: жирное, заголовки и списки; остальное — как написал. */
fun spoken(text: String): AnnotatedString = buildAnnotatedString {
    readable(text).lines().forEachIndexed { n, line ->
        if (n > 0) append('\n')
        val head = line.trimStart().startsWith("# "); val clean = line.trimStart()
        val shown = when { head -> clean.trimStart('#', ' '); clean.startsWith("- ") || clean.startsWith("* ") -> "• " + clean.drop(2); else -> line }
        var bold = false
        for (part in shown.split("**")) { if (head || bold) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(part) } else append(part); bold = !bold }
    }
}

/** Три точки на месте будущего текста. */
@Composable
fun Thinking() = Loader(modifier = Modifier.padding(vertical = 8.dp))
