package online.qubiteapp.app.ink.screen

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Box as Area
import online.qubiteapp.app.ink.math.Solve
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Mark
import online.qubiteapp.app.ink.view.Schemes
import online.qubiteapp.app.ink.view.insertGraph
import online.qubiteapp.app.ink.view.insertScheme
import online.qubiteapp.app.ink.view.insertText
import online.qubiteapp.app.ink.view.mark
import online.qubiteapp.app.ink.view.number
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import org.json.JSONArray
import org.json.JSONObject

/** Разговор про один обведённый кусок. */
class AskState(val cut: Cut) {
    class Turn(val question: String, val answer: String)
    val turns = mutableStateListOf<Turn>()
    var waiting by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)

    private suspend fun turn(question: String, work: suspend () -> String) {
        if (waiting != null) return
        waiting = question; error = null
        try { turns += Turn(question, work().ifBlank { "Агент промолчал. Спросите иначе." }) }
        catch (problem: ApiException) { error = if (problem.status == 401) "Войдите в Qubite, чтобы спросить агента." else problem.message }
        catch (_: IOException) { error = "Нет связи с Qubite. Рисунок сохранён, спросите, когда появится сеть." }
        finally { waiting = null }
    }

    /** Вычисление из поля считает сама программа, сразу и без сети. */
    fun count(question: String): Boolean = Solve.line(question)?.let { turns += Turn(question, it) } != null

    suspend fun send(api: Api, question: String) = turn(question) {
        val body = withContext(Dispatchers.Default) {
            JSONObject().put("request_id", UUID.randomUUID().toString()).put("image", InkSync.base64(InkSync.png(cut.picture))).put("question", question)
                .put("history", JSONArray(turns.takeLast(8).map { JSONObject().put("question", it.question).put("answer", it.answer.take(7_900)) }))
        }
        withContext(Dispatchers.IO) { api.send("POST", "/api/v1/ink/ask", body, slow = true).getString("answer") }
    }

    /** Одна подсказка: думать остаётся человеку. Прошлые подсказки модель видит и не повторяется. */
    suspend fun hint(context: Context) = turn("Подсказка") {
        val said = turns.filter { it.question == "Подсказка" }.joinToString("\n") { it.answer }
        Think.ask(context, "hint", listOf(cut.picture), if (said.isEmpty()) "" else "Уже подсказали:\n$said\nПодскажи следующее.").text
    }

    /** Модель читает условие и составляет план, считает программа — с единицами. */
    suspend fun calc(context: Context) = turn("Посчитай") {
        val reply = Think.ask(context, "calc", listOf(cut.picture))
        reply.data?.let { Solve.plan(it).text } ?: reply.text
    }

    /** График обведённой формулы — рядом с ней. true — построен. */
    suspend fun graph(context: Context, view: InkView): Boolean {
        var done = false
        turn("Построй график") {
            val draft = Think.ask(context, "formula", listOf(cut.picture)).data?.let(Graphs::read) ?: return@turn "Не нашёл здесь формулу, которую можно построить. Обведите её отдельно, без лишнего."
            view.insertGraph(draft.curves, draft.params, draft.span, cut.area, cut.page); done = true
            "График построен рядом. Числа в нём можно двигать."
        }
        return done
    }

    /** Нарисованная схема — ровными блоками вместо себя; старую вернёт «Отменить». */
    suspend fun scheme(context: Context, view: InkView, size: Float): Boolean {
        var done = false
        turn("Сделай схему начисто") {
            val scheme = Think.ask(context, "diagram", listOf(cut.picture)).data?.let { Schemes.read(it, cut.area, size, InkStroke.INK_COLOR) } ?: return@turn "Не увидел здесь блоков и стрелок. Обведите схему целиком."
            view.insertScheme(scheme, cut.page, cut.ids); done = true
            "Схема начисто. Блоки можно двигать и править."
        }
        return done
    }

    /** Чем это решение отличается от [first]: места — номерами на листе, здесь — что и почему. */
    suspend fun compare(context: Context, view: InkView, first: Cut) = turn("Сравни с первым решением") {
        val reply = Think.ask(context, "compare", listOf(first.picture, cut.picture))
        val data = reply.data ?: return@turn reply.text
        val changes = data.optJSONArray("changes")?.objects().orEmpty()
        fun place(one: JSONObject, key: String, on: Cut) = one.optJSONArray(key)?.takeIf { it.length() == 4 }?.let { b -> on.area.let { a -> val x = b.getDouble(0).toFloat(); val y = b.getDouble(1).toFloat()
            Area(a.left + x * a.width, a.top + y * a.height, a.left + (x + b.getDouble(2).toFloat()) * a.width, a.top + (y + b.getDouble(3).toFloat()) * a.height) } }
        view.number(first.page, changes.mapIndexedNotNull { i, one -> place(one, "boxA", first)?.let { Triple(it, i + 1, one.optString("kind")) } }, cut.page, changes.mapIndexedNotNull { i, one -> place(one, "boxB", cut)?.let { Triple(it, i + 1, one.optString("kind")) } })
        val rows = changes.mapIndexed { i, one ->
            val word = when (one.optString("kind")) { "better" -> "лучше"; "worse" -> "хуже"; else -> "иначе" }
            "${i + 1}. ${one.optString("was").ifBlank { "не было" }} → ${one.optString("now").ifBlank { "убрано" }} — **$word**" + one.optString("why").let { if (it.isBlank()) "" else ": $it" }
        }
        listOf(rows.joinToString("\n"), data.optString("verdict"), if (rows.isEmpty()) "Различий не нашёл." else "Номера — на листе, слой «Сравнение».").filter { it.isNotBlank() }.joinToString("\n\n")
    }

    /** Проверить по шагам: пометки ложатся на лист, здесь — итог. */
    suspend fun check(context: Context, view: InkView) = turn("Проверь") {
        val reply = Think.ask(context, "check", listOf(cut.picture))
        val data = reply.data ?: return@turn reply.text
        val marks = data.optJSONArray("steps")?.objects().orEmpty().mapNotNull { step ->
            val b = step.optJSONArray("box")?.takeIf { it.length() == 4 } ?: return@mapNotNull null
            val a = cut.area; val x = b.getDouble(0).toFloat(); val y = b.getDouble(1).toFloat()
            Mark(Area(a.left + x * a.width, a.top + y * a.height, a.left + (x + b.getDouble(2).toFloat()) * a.width, a.top + (y + b.getDouble(3).toFloat()) * a.height),
                step.optBoolean("ok", true), step.optString("note"))
        }
        if (marks.isNotEmpty()) view.mark(cut.page, marks)
        val wrong = marks.count { !it.ok }
        listOf(data.optString("summary"), if (marks.isEmpty()) "" else if (wrong == 0) "Пометки на листе — слой «Проверка»." else "Ошибок: $wrong. Они обведены на листе, слой «Проверка».").filter { it.isNotBlank() }.joinToString("\n\n")
    }
}

@Composable
fun AskPanel(state: AskState, view: InkView, size: Float, first: Cut?, onFirst: (Cut?) -> Unit, onGraph: () -> Unit, onHand: (String) -> Unit, modifier: Modifier, close: () -> Unit) {
    val c = LocalColors.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val api = Api(context)
    var question by remember(state) { mutableStateOf("") }
    val scroll = rememberScrollState()
    LaunchedEffect(state.turns.size, state.waiting) { scroll.animateScrollTo(scroll.maxValue) }
    fun send(text: String) { question = ""; if (!state.count(text)) scope.launch { state.send(api, text) } }

    FloatingPanel(modifier.imePadding()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                QText("Вопрос агенту", QText.window, c.ink, Modifier.weight(1f))
                IconButton(DotIcons.Close, "Закрыть", close)
            }
            val frame = RoundedCornerShape(10.dp)
            Image(state.cut.picture.asImageBitmap(), "Обведённое", Modifier.fillMaxWidth().heightIn(max = 140.dp).clip(frame).border(1.dp, c.line, frame), contentScale = ContentScale.Fit)
            Column(Modifier.weight(1f, fill = false).heightIn(max = 460.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (turn in state.turns) {
                    if (turn.question.isNotEmpty()) Asked(turn.question)
                    SelectionContainer { QText(turn.answer, QText.body, c.ink) }
                    Row {
                        QButton("Вставить на лист", { view.insertText(state.cut.page, state.cut.area, turn.answer); close() }, kind = ButtonKind.Quiet)
                        QButton("Моим почерком", { onHand(turn.answer) }, kind = ButtonKind.Quiet)
                    }
                }
                state.waiting?.let { if (it.isNotEmpty()) Asked(it); Thinking() }
                state.error?.let { QText(it, QText.small, c.redInk) }
            }
            if (state.waiting == null) {
                val last = state.turns.lastOrNull()?.question
                if (last == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Подсказка", { scope.launch { state.hint(context) } }, Modifier.weight(1f), ButtonKind.Fill)
                        QButton("Проверь", { scope.launch { state.check(context, view) } }, Modifier.weight(1f), ButtonKind.Plain)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Реши", { send("Реши по шагам.") }, Modifier.weight(1f), ButtonKind.Plain)
                        QButton("Объясни", { send("Объясни, что здесь происходит.") }, Modifier.weight(1f), ButtonKind.Plain)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Посчитай", { scope.launch { state.calc(context) } }, Modifier.weight(1f), ButtonKind.Plain)
                        QButton("График", { scope.launch { if (state.graph(context, view)) onGraph() } }, Modifier.weight(1f), ButtonKind.Plain)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Схему начисто", { scope.launch { if (state.scheme(context, view, size)) close() } }, Modifier.weight(1f), ButtonKind.Quiet)
                        if (first == null) QButton("Сравнить с…", { onFirst(state.cut); close() }, Modifier.weight(1f), ButtonKind.Quiet)
                        else QButton("Сравнить с первым", { onFirst(null); scope.launch { state.compare(context, view, first) } }, Modifier.weight(1f), ButtonKind.Fill)
                    }
                } else if (last == "Подсказка") QButton("Ещё подсказка", { scope.launch { state.hint(context) } }, Modifier.fillMaxWidth(), ButtonKind.Plain)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                QField(question, { question = it.take(2_000) }, "Вопрос или 2,5 кг · 9,8 м/с²", Modifier.weight(1f), action = ImeAction.Send, onAction = { if (question.isNotBlank()) send(question.trim()) })
                IconButton(DotIcons.Send, "Спросить", { send(question.trim()) }, fill = true, enabled = state.waiting == null && question.isNotBlank())
            }
        }
    }
}

@Composable
private fun Asked(text: String) {
    val c = LocalColors.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        QText(text, QText.small, c.ink, Modifier.clip(RoundedCornerShape(10.dp)).background(c.panel2).padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

/** Три точки, как `Loader` на сайте. */
@Composable
fun Thinking() {
    var step by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(260); step = (step + 1) % 3 } }
    val c = LocalColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 6.dp)) {
        for (i in 0..2) Box(Modifier.clip(RoundedCornerShape(2.dp)).background(if (i == step) c.orange else c.faint).padding(4.dp))
    }
}
