package online.qubiteapp.app.ink.screen

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.sync.Reading
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.Face
import online.qubiteapp.app.ink.view.Faces
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.RichText
import online.qubiteapp.app.ink.view.Typing
import online.qubiteapp.app.ink.view.insertText
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Chip
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.sideways

/** Печать прямо на листе: поле лежит там, где будет текст, того же размера, цвета и шрифта. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TextEditor(typing: Typing, view: InkView, settings: InkSettings, done: () -> Unit) {
    val c = LocalColors.current
    val density = LocalDensity.current
    val item = typing.item
    var text by remember(typing) { mutableStateOf(TextFieldValue(item?.text.orEmpty(), TextRange(item?.text?.length ?: 0))) }
    var size by remember(typing) { mutableFloatStateOf(item?.size ?: settings.textSize) }
    var color by remember(typing) { mutableIntStateOf(item?.color ?: settings.color()) }
    var center by remember(typing) { mutableStateOf(item?.center == true) }
    var look by remember(typing) { mutableStateOf(if (item != null) RichText.Look(item.font, item.hollow) else RichText.Look(settings.textFont, settings.textHollow)) }; var fonts by remember { mutableStateOf(false) }
    fun dress(next: RichText.Look) { look = next; settings.textFont = next.font; settings.textHollow = next.hollow }
    val focus = remember { FocusRequester() }
    val finish by rememberUpdatedState { view.typed(typing, text.text, size, color, center, look) }
    LaunchedEffect(typing) { focus.requestFocus() }
    // Закрыли любым способом — напечатанное остаётся; ушли из приложения — сохраняем сразу: оттуда могут и не вернуться.
    DisposableEffect(typing) { onDispose { finish() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { finish(); done() }
    // Клавиатура закрыла место — лист подъезжает.
    val keys = WindowInsets.ime.getBottom(density); var moved by remember { mutableIntStateOf(0) }
    LaunchedEffect(keys, typing) { if (keys > 0) { view.keepVisible(typing.page, typing.frame.box, keys + with(density) { 72.dp.roundToPx() }); moved++ } }
    val (x, y, scale) = remember(moved, typing) { view.spot(typing.page, typing.frame) }
    Box(Modifier.fillMaxSize()) {
        BasicTextField(
            text, { text = it },
            Modifier.offset { IntOffset(x.roundToInt() - 6, y.roundToInt() - 6) }.width(with(density) { (typing.frame.width * scale).toDp() } + 12.dp)
                .border(1.dp, c.sky, RoundedCornerShape(4.dp)).padding(4.dp).focusRequester(focus).semantics { contentDescription = "Текст на листе" },
            textStyle = TextStyle(
                Color(Brushes.visible(color, settings.darkPaper)), (size * scale / density.density / density.fontScale).sp, fontFamily = remember(look.font) { FontFamily(Typeface(Faces.type(Face.of(look.font)))) },
                drawStyle = if (look.hollow) Stroke(size * scale * RichText.HOLLOW, join = StrokeJoin.Round) else null,
                lineHeight = (size * 1.38f * scale / density.density / density.fontScale).sp, textAlign = if (center) TextAlign.Center else TextAlign.Start,
            ),
            cursorBrush = SolidColor(c.orange),
        )
        Column(Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding().padding(8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            if (fonts) FloatingPanel { FlowRow(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
                for (face in Face.entries) Chip(face.title, look.font == face.key, Role.RadioButton) { dress(look.copy(font = face.key)) }
                Chip("Контур", look.hollow, Role.Checkbox) { dress(look.copy(hollow = !look.hollow)) }
            } }
            FloatingPanel { Row(Modifier.sideways().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(DotIcons.Text, "Шрифт", { fonts = !fonts }, chosen = fonts || look != RichText.Look())
                IconButton(DotIcons.Minus, "Мельче", { size = (size / 1.12f).coerceAtLeast(8f); settings.textSize = size })
                QText("${(size / 1.68f).roundToInt()}", QText.ui, c.ink, Modifier.width(32.dp))
                IconButton(DotIcons.Plus, "Крупнее", { size = (size * 1.12f).coerceAtMost(160f); settings.textSize = size })
                IconButton(DotIcons.Center, "По центру", { center = !center }, chosen = center)
                for (one in InkSettings.PALETTE.take(5)) Swatch(one, color == one, settings.darkPaper, 32) { color = one }
                QButton("Готово", done, kind = ButtonKind.Fill)
            } }
        }
    }
}

/** Рукопись — печатным текстом: прочитать, поправить глазами и положить на лист или скопировать. */
@Composable
fun ToText(cut: Cut, view: InkView, wide: Boolean, close: () -> Unit) {
    val c = LocalColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember(cut) { mutableStateOf<String?>(null) }
    // Прочитано ещё пока писали: показать сразу, а модель тем временем оформит — заголовки, формулы, таблицы.
    // Только для чисто рукописного выделения: иначе при замене кэш штрихов потерял бы печатный текст и таблицы.
    val early by produceState<String?>(null, cut) {
        value = if (cut.strokes.isNotEmpty() && cut.strokes.size == cut.ids.size) {
            withContext(Dispatchers.IO) { Reading.known(context, listOf(cut.strokes)).first().takeIf { rows -> rows.isNotEmpty() && rows.all { it.second != null } }?.joinToString("\n") { it.second.orEmpty() } }
        } else null
    }
    var error by remember(cut) { mutableStateOf<String?>(null) }
    fun read() { error = null; scope.launch { try { text = Think.ask(context, "markdown", listOf(cut.picture), draft = cut.strokes).text } catch (problem: IOException) { error = problem.message ?: "Нет связи с Qubite" } } }
    LaunchedEffect(cut) { read() }
    Sheet("Печатным текстом", close, wide) {
        // Человек читает 2·x², а LaTeX нужен только в скопированном Markdown.
        val ready = (text ?: early)?.let(::readable)
        when {
            error != null && ready == null -> { QText(error.orEmpty(), QText.small, c.redInk); Spacer(Modifier.height(12.dp)); QButton("Повторить", ::read) }
            ready == null -> { QText("Читаю почерк…", QText.small, c.mute); Thinking() }
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) { SelectionContainer { QText(ready, QText.body, c.ink) } }
                if (text == null && error == null) QText("Оформляю: заголовки, формулы, таблицы…", QText.small, c.mute)
                QButton("Вставить под рукописью", { view.insertText(cut.page, cut.area, ready); close() }, Modifier.fillMaxWidth(), ButtonKind.Fill)
                QButton("Заменить рукопись", { view.insertText(cut.page, cut.area, ready, cut.ids); close() }, Modifier.fillMaxWidth())
                QButton("Скопировать Markdown", {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Рукопись", text ?: ready)); close()
                }, Modifier.fillMaxWidth())
            }
        }
    }
}
