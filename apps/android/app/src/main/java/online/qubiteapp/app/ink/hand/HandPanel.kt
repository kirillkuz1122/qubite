package online.qubiteapp.app.ink.hand

import android.content.Context
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.LocalGrip
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.sideways

/**
 * Письмо от руки в поле. Сразу — вариант планшета, через пару секунд — точное чтение модели по образцам почерка.
 * Написал фразу, помолчал и начал снова слева — прошлая фраза остаётся в поле (и дочитывается), место освобождается.
 */
class HandWriting(
    private val context: Context,
    private val scope: CoroutineScope,
    private val math: Boolean = false,
    private val out: (String) -> Unit,
) {
    private class Phrase { var text = ""; var strokes: List<InkStroke> = emptyList(); var job: Job? = null; var reading = false; /** Прочитала модель, и человек не поправил. */ var exact = false }
    private val phrases = ArrayList<Phrase>().apply { add(Phrase()) }
    private val now get() = phrases.last()
    /** Другие прочтения последней фразы. */
    var variants by mutableStateOf<List<String>>(emptyList()); private set
    /** Модель перечитывает. */
    var reading by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null); private set
    private var reader: Handwriting? = null
    private var lastPen = 0L

    val text get() = phrases.map { it.text }.filter { it.isNotEmpty() }.joinToString(" ")
    private fun tell() { reading = phrases.any { it.reading }; out(text) }

    /**
     * Перо коснулось. true — началась новая фраза, место надо очистить: после паузы пишут снова поверх прежнего начала.
     * Правее или строкой ниже — это всё та же фраза, как бы долго ни думали.
     */
    fun touched(x: Float, y: Float): Boolean {
        val time = System.currentTimeMillis(); val old = now.strokes.box()
        val fresh = old != null && time - lastPen > PAUSE_MS && x < old.left + old.width * .15f && y > old.top - old.height * .3f && y < old.bottom
        lastPen = time
        if (fresh) { phrases += Phrase(); variants = emptyList() }
        return fresh
    }

    fun changed(next: List<InkStroke>) {
        lastPen = System.currentTimeMillis()
        val phrase = now
        // Место очистили под новую фразу — это не правка.
        if (next.isEmpty() && phrase.strokes.isEmpty()) return
        phrase.strokes = next; phrase.job?.cancel(); phrase.reading = false; phrase.exact = false
        if (next.isEmpty()) { phrase.text = ""; variants = emptyList(); tell(); return }
        phrase.job = scope.launch {
            delay(260)
            val before = phrases.takeWhile { it !== phrase }.joinToString(" ") { it.text }
            val quick = try { guess(next, before) } catch (error: CancellationException) { throw error } catch (error: Exception) { Log.i("QubiteHand", "планшет не прочитал", error); emptyList() }
            if (quick.isNotEmpty()) { phrase.text = quick.first(); if (phrase === now) variants = quick.drop(1).take(4); tell() }
            delay(250)
            phrase.reading = true; tell()
            try {
                val picture = withContext(Dispatchers.Default) { MyHand.picture(next) } ?: return@launch
                val prefix = if (math) "Это формула графика (например y = x² или y = a·x² + b). Верни только формулу, несколько раздели «;».\n" else ""
                val hints = prefix + (if (quick.isEmpty()) "" else "Варианты планшета: " + quick.joinToString(" | ")) + (if (before.isEmpty()) "" else "\nДо этого написано: ${before.takeLast(200)}")
                val exact = Think.ask(context, "read", listOf(picture), hints.trim(), next).text.trim()
                if (exact.isNotEmpty()) {
                    if (phrase === now) variants = (listOf(phrase.text) + variants).filter { it.isNotEmpty() && it != exact }.distinct().take(4)
                    phrase.text = exact; phrase.exact = true
                }
                problem = null
            } catch (error: CancellationException) { throw error }
            catch (error: IOException) { if (quick.isEmpty()) problem = "Нет связи: точно прочитать не получилось" }
            finally { phrase.reading = false; tell() }
        }
    }

    private suspend fun guess(next: List<InkStroke>, before: String): List<String> {
        if (math) {
            val sumGuess = withContext(MyHand.swift) {
                val sums = MyHand.sumsNow(context)
                val out = sums.inspect(next, MATH_VARS, whole = true) { candidate ->
                    try { online.qubiteapp.app.ink.math.Plot.of(candidate); candidate } catch (_: online.qubiteapp.app.ink.math.ExprError) { null }
                }
                (listOfNotNull(out.read?.text) + out.guesses).distinct().take(4)
            }
            if (sumGuess.isNotEmpty()) return sumGuess
        }
        val ready = reader?.takeIf { it.able } ?: withContext(Dispatchers.IO) { Handwriting.open() }.also { reader = it }
        val lines = ready.lines(next, before)
        if (lines.isEmpty()) return emptyList()
        // Варианты предлагаем для последней строки: она и правится.
        val head = lines.dropLast(1).mapNotNull { it.variants.firstOrNull() }
        return lines.last().variants.map { (head + it).joinToString(" ") }
    }

    /** Человек выбрал другой вариант: запомнить, что он пишет это именно так. */
    fun choose(variant: String) {
        val phrase = now
        phrase.job?.cancel(); phrase.reading = false
        variants = (variants - variant + phrase.text).filter { it.isNotEmpty() }.distinct()
        // Поправленное запоминается отдельно, целой строкой: второй раз тем же не учимся.
        phrase.text = variant; phrase.exact = false
        val mine = phrase.strokes
        scope.launch(Dispatchers.IO) { MyHand.learn(context, mine, variant) }
        tell()
    }

    /** Перед отправкой: дочитать всё написанное, и последние штрихи тоже, — но недолго. */
    suspend fun settle() { withTimeoutOrNull(SETTLE_MS) { phrases.mapNotNull { it.job }.joinAll() } }
    /** Начать с чистого места. */
    fun reset() {
        // Отправил, не поправив, — прочитано верно: это ещё и урок почерка.
        val sure = phrases.filter { it.exact }.map { it.text to it.strokes }
        if (sure.isNotEmpty()) (context.applicationContext as QubiteApp).scope.launch { MyHand.study(context.applicationContext, sure) }
        phrases.forEach { it.job?.cancel() }; phrases.clear(); phrases += Phrase(); variants = emptyList(); reading = false
    }
    fun close() { reset(); reader?.close(); reader = null }

    private companion object {
        const val PAUSE_MS = 1_300L
        const val SETTLE_MS = 3_000L
        val MATH_VARS = setOf('x', 'y', 'a', 'b', 'k', 'r', 't', 'f', 'n')
    }
}

/** Панель вместо клавиатуры: сверху варианты, под ними место для письма. [narrow] — в боковой панели: сверху видно прочитанное ([text]), варианты — своей строкой. */
@Composable
fun HandPanel(
    writing: HandWriting,
    onKeyboard: () -> Unit,
    onSend: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    cleared: Int = 0,
    narrow: Boolean = false,
    text: String = "",
    sendLabel: String = "Отправить",
) {
    val c = LocalColors.current
    val context = LocalContext.current
    var pad by remember { mutableStateOf<HandPad?>(null) }
    val known = remember { MyHand.known(context) }
    DisposableEffect(writing) { onDispose { writing.close() } }
    LaunchedEffect(cleared) { pad?.clear() }
    val guesses = @Composable { place: Modifier ->
        Row(place.sideways().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (writing.reading) QText("читаю…", QText.small, c.orangeInk)
            for (one in writing.variants) Box(
                Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(c.panel2).clickable(role = Role.Button) { writing.choose(one) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { QText(one, QText.ui, c.ink, maxLines = 1) }
            if (writing.variants.isEmpty() && !writing.reading) {
                writing.problem?.let { QText(it, QText.small, c.redInk) }
                if (known < 20) QButton("Научить моему почерку", { EditorActivity.open(context, MyHand.openBook(context)) }, kind = ButtonKind.Quiet)
                else QText("Пишите. Зачеркнули — стёрлось.", QText.small, c.dim)
            }
        }
    }
    Column(modifier.fillMaxWidth().background(if (narrow) c.bg2 else c.panel).padding(8.dp)) {
        if (narrow) {
            if (text.isNotEmpty()) QText(text, QText.body, c.ink, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), maxLines = 3)
            guesses(Modifier.fillMaxWidth().heightIn(min = 44.dp))
        }
        Row((if (narrow) Modifier else LocalGrip.current).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(DotIcons.Close, "Закрыть письмо от руки", onClose)
            if (narrow) Spacer(Modifier.weight(1f)) else guesses(Modifier.weight(1f))
            IconButton(DotIcons.Undo, "Убрать последний штрих", { pad?.undo() })
            IconButton(DotIcons.Trash, "Стереть написанное", { pad?.clear() })
            IconButton(DotIcons.Keyboard, "Клавиатура", onKeyboard)
            QButton(sendLabel, onSend, kind = ButtonKind.Fill)
        }
        AndroidView(
            { ctx -> HandPad(ctx, { c.ink.toArgb() }, { c.line2.toArgb() }).also { view ->
                view.onTouch = { x, y -> if (writing.touched(x, y)) view.clear() }
                view.onChange = writing::changed
                pad = view
            } },
            Modifier.fillMaxWidth().height(192.dp).padding(top = 4.dp).clip(RoundedCornerShape(12.dp)).background(if (narrow) c.panel else c.bg2),
        )
    }
}
