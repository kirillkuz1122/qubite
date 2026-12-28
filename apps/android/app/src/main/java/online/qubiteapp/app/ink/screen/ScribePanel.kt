package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.Nib
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.Face
import online.qubiteapp.app.ink.view.Faces
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.writeByHand
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.Unfold

/**
 * «Моим почерком»: готовый текст или конспект, который составит агент. [start] — текст, с которого начать (ответ агента,
 * напечатанное). Планшет пишет сам — видно, как появляются буквы.
 */
@Composable
fun ScribePanel(activity: EditorActivity, view: InkView, settings: InkSettings, start: String, lessons: List<Lesson>, wide: Boolean, letters: () -> Unit, close: () -> Unit) {
    val c = LocalColors.current; val scope = rememberCoroutineScope()
    val known by produceState<Hand?>(null) { value = withContext(Dispatchers.IO) { MyHand.hand(activity) } }
    var topic by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(start) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val own = known?.takeIf { it.size >= 15 }; val face = settings.scribeFace; val mine = face == InkSettings.OWN_HAND
    val drawn by produceState<Hand?>(null, face) { value = if (mine) null else withContext(Dispatchers.Default) { Faces.outline(Face.of(face)) } }
    val hand = if (mine) own else drawn; val look = settings.scribe
    val missing = remember(text, hand) { hand?.let { Scribe(it, look).missing(text) }.orEmpty() }
    fun copybook() { close(); EditorActivity.open(activity, MyHand.openBook(activity)) }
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
    Sheet("Моим почерком", close, wide, if (hand == null || topic) null else ({
        if (missing.isNotEmpty()) QText("${if (mine) "В прописях" else "В этом шрифте"} нет: ${missing.take(20).joinToString(" ")}. На их месте останется пропуск.", QText.small, c.redInk, Modifier.padding(bottom = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QButton("Написать", { close(); view.writeByHand(Note.parse(text), hand, look, (System.nanoTime() % 100_000).toInt()) }, Modifier.weight(1f), ButtonKind.Fill, enabled = text.isNotBlank())
            if (mine) { if (missing.isNotEmpty()) QButton("Дописать прописи", ::copybook) else QButton("Мой почерк", letters, kind = ButtonKind.Quiet) }
        }
    })) {
        if (known == null) { Thinking(); return@Sheet }
        // Почерка ещё нет — но шрифтом писать уже можно, поэтому выбор букв виден сразу.
        if (hand == null) Letters(face) { settings.scribeFace = it }
        if (!mine && hand == null) { Thinking(); return@Sheet }
        if (hand == null) {
            QText("Я ещё не знаю, как вы пишете. Пишите конспекты как обычно — буквы запомню сам. Нужно сейчас — впишите их в прописи: это один раз, минут на пять.", QText.body, c.ink, Modifier.padding(bottom = 16.dp))
            QButton("Открыть прописи", ::copybook, Modifier.fillMaxWidth(), ButtonKind.Fill)
            QButton("Что я уже знаю", letters, Modifier.fillMaxWidth().padding(top = 8.dp), ButtonKind.Quiet)
            return@Sheet
        }
        if (start.isEmpty()) Segmented(listOf(false to "Мой текст", true to "Конспект по теме"), topic, { topic = it }, Modifier.fillMaxWidth().padding(bottom = 12.dp))
        val shape = RoundedCornerShape(12.dp)
        BasicTextField(
            text, { text = it.take(20_000) }, Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 240.dp).clip(shape).background(c.bg2).border(1.dp, c.line2, shape).semantics { contentDescription = if (topic) "Тема конспекта" else "Текст" }.verticalScroll(rememberScrollState()).padding(12.dp),
            textStyle = QText.body.copy(color = c.ink), cursorBrush = SolidColor(c.orange),
        )
        if (topic) {
            QText("Напишите тему или вставьте материал: параграф, свои тезисы. Агент составит конспект, вы его поправите, планшет запишет.", QText.small, c.mute, Modifier.padding(vertical = 8.dp))
            problem?.let { QText(it, QText.small, c.redInk) }
            if (busy) Thinking() else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("Составить конспект", { compose(text) }, Modifier.fillMaxWidth(), ButtonKind.Fill, enabled = text.isNotBlank())
                for (lesson in lessons.filter { it.text.length > 200 }.take(3)) QButton("По уроку «${lesson.title.take(34)}»", { compose("Конспект по расшифровке урока. " + text + "\n\n" + lesson.text.take(50_000)) }, Modifier.fillMaxWidth(), ButtonKind.Quiet)
            }
            return@Sheet
        }
        QText("# в начале строки — заголовок, - — пункт списка.", QText.small, c.mute, Modifier.padding(vertical = 8.dp))
        Trial(text, hand, look, settings.darkPaper)
        Segmented(Manner.entries.map { it to it.title }, settings.scribeManner, { settings.scribeManner = it }, Modifier.fillMaxWidth())
        Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(16.dp)) {
            QSlider("Размер букв", (settings.scribeSize - 8f) / 22f, { settings.scribeSize = 8f + it * 22f }, "%.1f мм".format(settings.scribeSize / 4.76f).replace('.', ','), Modifier.weight(1f))
            ThicknessSlider(look.pen, look.size, Modifier.weight(1f)) { settings.nib(settings.nib.copy(size = it)) }
        }
        Line(settings)
    }
}

/** Чьими буквами писать: своими или готовым шрифтом — перо обведёт его буквы по краю, внутри они пустые. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Letters(now: String, pick: (String) -> Unit) = FlowRow(Modifier.fillMaxWidth().padding(bottom = 12.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
    Chip("Мой почерк", now == InkSettings.OWN_HAND, Role.RadioButton) { pick(InkSettings.OWN_HAND) }
    for (face in FACES) Chip(face.second, now == face.first.key, Role.RadioButton) { pick(face.first.key) }
}

private val FACES = listOf(Face.Plain to "Контур", Face.Script to "Рукописный", Face.Brush to "Кисть", Face.Soft to "Плотный")

/** Чем и как вести линию. Буквы хранятся движением руки, поэтому перо, нажим и плавность здесь можно взять любые. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Line(settings: InkSettings) {
    val nib = settings.nib
    var open by remember { mutableStateOf(false) }
    val press = when (settings.scribePress) { 0f -> "без нажима"; 1f -> "как в жизни"; else -> "${(settings.scribePress * 100).roundToInt()}%" }
    val smooth = if (settings.scribeSmooth == 0f) "как в жизни" else "${(settings.scribeSmooth * 100).roundToInt()}%"
    val face = if (settings.scribeFace == InkSettings.OWN_HAND) "" else FACES.first { it.first.key == settings.scribeFace }.second + ", "
    Unfold("Буквы, перо и линия", face + nib.pen.title.let { if (face.isEmpty()) it else it.lowercase() } + if (settings.scribeSmooth == 0f && settings.scribePress == 1f) ", как в жизни" else ", свои", open, { open = it }) {
        Letters(settings.scribeFace) { settings.scribeFace = it }
        val pens = PenKind.entries - PenKind.Highlighter
        Segmented(pens.map { it to it.title }, nib.pen, { settings.nib(Nib(it, nib.color, settings.size(it))) }, Modifier.fillMaxWidth())
        FlowRow(Modifier.padding(vertical = 4.dp)) { for (color in (settings.palette.colors.ifEmpty { InkSettings.PALETTE } + nib.color).distinct()) Swatch(color, color == nib.color, settings.darkPaper, 44) { settings.nib(nib.copy(color = color)) } }
        // К «как в жизни» ползунки прилипают: точно попасть пальцем трудно.
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            QSlider("Плавность", settings.scribeSmooth, { settings.scribeSmooth = if (it < .04f) 0f else it }, smooth, Modifier.weight(1f))
            QSlider("Нажим", settings.scribePress / 2, { settings.scribePress = when { it < .04f -> 0f; abs(it - .5f) < .04f -> 1f; else -> it * 2 } }, press, Modifier.weight(1f))
        }
        if (settings.ownNib) QButton("Взять то перо, что в руке", { settings.nib(null) }, Modifier.fillMaxWidth(), ButtonKind.Quiet)
    }
}

/** Начало текста его почерком и выбранным пером: видно, что выйдет, ещё до «Написать». */
@Composable
private fun Trial(text: String, hand: Hand, look: Scribe.Look, dark: Boolean) {
    val c = LocalColors.current; val dp = LocalDensity.current.density; val shape = RoundedCornerShape(10.dp)
    var room by remember { mutableStateOf(IntSize.Zero) }
    val line = remember(text) { Note.parse(text).firstOrNull()?.text ?: "Так это будет на листе" }
    val picture by produceState<ImageBitmap?>(null, line, hand, look, dark, room) { if (room != IntSize.Zero) value = withContext(Dispatchers.Default) { trial(line, hand, look, dark, room, dp) } }
    Canvas(
        Modifier.padding(bottom = 12.dp).fillMaxWidth().height(104.dp).clip(shape).background(Color(if (dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER)).border(1.dp, c.line, shape)
            .onSizeChanged { room = it }.semantics { contentDescription = "Пример вашим почерком: $line" },
    ) { picture?.let { drawImage(it) } }
}

/** Столько слов [line], сколько поместится в строку. Буквы от движения ползунков не меняются — меняется только линия. */
private fun trial(line: String, hand: Hand, look: Scribe.Look, dark: Boolean, room: IntSize, dp: Float): ImageBitmap {
    val k = 1.3f * dp; val wide = room.width / k - 24
    val scribe = Scribe(hand, look, seed = 7); val words = line.split(' ').filter { it.isNotEmpty() }
    val fit = (1..minOf(words.size, 20)).lastOrNull { scribe.measure(words.take(it).joinToString(" ")) < wide } ?: 1
    val bitmap = Bitmap.createBitmap(room.width, room.height, Bitmap.Config.ARGB_8888); val canvas = android.graphics.Canvas(bitmap)
    canvas.scale(k, k); canvas.translate(12f, room.height / k * .64f)
    val painter = PagePainter()
    for (stroke in scribe.write(words.take(fit).joinToString(" ")).strokes) painter.draw(canvas, stroke, k, dark)
    return bitmap.asImageBitmap()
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
