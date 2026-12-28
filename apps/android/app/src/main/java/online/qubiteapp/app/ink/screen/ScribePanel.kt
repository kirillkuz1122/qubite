package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.writeByHand
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet

/**
 * «Моим почерком»: готовый текст или конспект, который составит агент. [start] — текст, с которого начать (ответ агента,
 * напечатанное). Планшет пишет сам — видно, как появляются буквы.
 */
@Composable
fun ScribePanel(activity: EditorActivity, view: InkView, settings: InkSettings, start: String, lessons: List<Lesson>, wide: Boolean, close: () -> Unit) = Sheet("Моим почерком", close, wide) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    val hand by produceState<Hand?>(null) { value = withContext(Dispatchers.IO) { MyHand.hand(activity) } }
    val known = hand ?: run { Thinking(); return@Sheet }
    if (known.size < 15) {
        QText("Сначала покажите, как вы пишете: впишите буквы в прописи. Это один раз, минут на пять.", QText.body, c.ink, Modifier.padding(bottom = 16.dp))
        QButton("Открыть прописи", { close(); EditorActivity.open(activity, MyHand.openBook(activity)) }, Modifier.fillMaxWidth(), ButtonKind.Fill)
        return@Sheet
    }
    var topic by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(start) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val ready = lessons.filter { it.text.length > 200 }
    fun compose(about: String) {
        busy = true; problem = null
        scope.launch {
            try {
                val data = Think.ask(activity, "notes", text = about).data
                val lines = data?.optJSONArray("lines")?.objects().orEmpty()
                if (lines.isEmpty()) problem = "Конспект не получился. Напишите тему подробнее."
                else {
                    text = (listOf("# ${data?.optString("title").orEmpty()}") + lines.map { one -> when (one.optString("kind")) { "head" -> "# "; "list" -> "- "; else -> "" } + one.optString("t").trim() }).joinToString("\n")
                    topic = false
                }
            } catch (error: IOException) { problem = error.message ?: "Нет связи с Qubite" }
            busy = false
        }
    }
    if (start.isEmpty()) Segmented(listOf(false to "Мой текст", true to "Конспект по теме"), topic, { topic = it }, Modifier.fillMaxWidth().padding(bottom = 12.dp))
    val shape = RoundedCornerShape(12.dp)
    BasicTextField(
        text, { text = it.take(20_000) }, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp).clip(shape).background(c.bg2).border(1.dp, c.line2, shape).semantics { contentDescription = if (topic) "Тема конспекта" else "Текст" }.verticalScroll(rememberScrollState()).padding(12.dp),
        textStyle = QText.body.copy(color = c.ink), cursorBrush = SolidColor(c.orange),
    )
    if (topic) {
        QText("Напишите тему или вставьте материал: параграф, свои тезисы. Агент составит конспект, вы его поправите, планшет запишет.", QText.small, c.mute, Modifier.padding(vertical = 8.dp))
        problem?.let { QText(it, QText.small, c.redInk) }
        if (busy) Thinking() else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            QButton("Составить конспект", { compose(text) }, Modifier.fillMaxWidth(), ButtonKind.Fill, enabled = text.isNotBlank())
            for (lesson in ready.take(3)) QButton("По уроку «${lesson.title.take(34)}»", { compose("Конспект по расшифровке урока. " + text + "\n\n" + lesson.text.take(50_000)) }, Modifier.fillMaxWidth(), ButtonKind.Quiet)
        }
        return@Sheet
    }
    QText("# в начале строки — заголовок, - — пункт списка.", QText.small, c.mute, Modifier.padding(vertical = 8.dp))
    Segmented(Manner.entries.map { it to it.title }, settings.scribeManner, { settings.scribeManner = it }, Modifier.fillMaxWidth())
    QSlider("Размер букв", (settings.scribeSize - 8f) / 22f, { settings.scribeSize = 8f + it * 22f }, "%.1f мм".format(settings.scribeSize / 4.76f).replace('.', ','), Modifier.padding(top = 12.dp))
    val look = Scribe.Look(settings.scribeSize, settings.scribeManner, settings.color(), settings.pen, settings.size())
    val missing = remember(text, known) { Scribe(known, look).missing(text) }
    if (missing.isNotEmpty()) QText("В прописях нет: ${missing.take(20).joinToString(" ")}. На их месте останется пропуск.", QText.small, c.redInk, Modifier.padding(bottom = 8.dp))
    problem?.let { QText(it, QText.small, c.redInk) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
        QButton("Написать", { close(); view.writeByHand(Note.parse(text), known, look, (System.nanoTime() % 100_000).toInt()) }, Modifier.weight(1f), ButtonKind.Fill, enabled = text.isNotBlank())
        if (missing.isNotEmpty()) QButton("Дописать прописи", { close(); EditorActivity.open(activity, MyHand.openBook(activity)) })
    }
}

/** Планшет пишет: буквы появляются по одной, как из-под пера. Коснулись листа — всё сразу на месте. */
@Composable
fun Writing(view: InkView, doc: InkDocument, timeline: Timeline, done: () -> Unit) {
    LaunchedEffect(timeline) {
        view.onTouched = { _, _, _ -> done() }
        // Длинный конспект не должен писаться час: всё — не дольше пятнадцати секунд.
        val speed = maxOf(2.5, timeline.length / 15_000.0); val start = System.nanoTime()
        try {
            while (true) {
                val t = ((System.nanoTime() - start) / 1e6 * speed).toLong()
                if (t >= timeline.length) break
                view.rewind(timeline, t, follow = !doc.canvas); delay(16)
            }
        } finally { view.onTouched = null; view.rewind(null) }
        done()
    }
}
