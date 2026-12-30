package online.qubiteapp.app.ink.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ink.math.Expr
import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Plot
import online.qubiteapp.app.ink.math.Units
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.insertGraph
import online.qubiteapp.app.ink.view.regraph
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QText
import org.json.JSONObject

/** Собирает график из формул: сам находит буквы-параметры и удобное окно. */
object Graphs {
    /** Цвета кривых по порядку. */
    val COLORS = listOf(2, 1, 3, 4, 5).map { InkSettings.PALETTE[it] }

    class Draft(val curves: List<Graph.Curve>, val params: List<Graph.Param>, val span: online.qubiteapp.app.ink.math.Span)

    /** Параметры кривых: у прежних — прежние числа, новые начинают с единицы. */
    fun params(curves: List<Graph.Curve>, old: List<Graph.Param>, given: Map<String, Double> = emptyMap()): List<Graph.Param> =
        curves.flatMap { try { Plot.of(it.text, it.x).params } catch (_: ExprError) { emptyList() } }.distinct().map { name ->
            old.firstOrNull { it.name == name } ?: (given[name] ?: 1.0).let { v -> val reach = maxOf(5.0, abs(v) * 2); Graph.Param(name, v, if (v >= 0 && abs(v) > 10) 0.0 else -reach, reach) }
        }

    fun make(curves: List<Graph.Curve>, given: Map<String, Double> = emptyMap(), from: Double = -10.0, to: Double = 10.0): Draft {
        val params = params(curves, emptyList(), given)
        val plots = curves.map { Plot.of(it.text, it.x) }
        return Draft(curves, params, Plot.fit(plots, params.associate { it.name to it.value }, from, to))
    }

    /** Ответ модели на «прочитай формулу» (`InkTask::Formula`). null — формулы не нашлось. */
    fun read(data: JSONObject): Draft? {
        val all = data.optJSONArray("all")?.objects()?.takeIf { it.isNotEmpty() } ?: listOf(data)
        val given = HashMap<String, Double>(); var from = Double.NaN; var to = Double.NaN
        val curves = all.mapIndexedNotNull { i, one ->
            val calc = one.optString("calc").trim(); val x = one.optString("x").trim().ifEmpty { "x" }
            try { Plot.of(calc, x) } catch (_: ExprError) { return@mapIndexedNotNull null }
            for (p in one.optJSONArray("params")?.objects().orEmpty()) given[p.optString("name")] = p.optDouble("value", 1.0)
            if (from.isNaN()) { from = one.optDouble("from"); to = one.optDouble("to") }
            Graph.Curve(calc, COLORS[i % COLORS.size], x)
        }
        if (curves.isEmpty()) return null
        return make(curves, given, if (from.isFinite()) from else -10.0, if (to.isFinite()) to else 10.0)
    }
}

/** Новый график: формулу можно напечатать или написать стилусом прямо в окошке. */
@Composable
fun NewGraph(view: InkView, close: () -> Unit) {
    val c = LocalColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var hand by remember { mutableStateOf<HandWriting?>(null) }
    fun openHand() {
        if (hand == null) hand = HandWriting(context, scope, math = true) { text = it; problem = null }
    }
    fun build() {
        try {
            val curves = text.split(';', '\n').filter { it.isNotBlank() }.mapIndexed { i, one -> Graph.Curve(one.trim(), Graphs.COLORS[i % Graphs.COLORS.size]) }
            if (curves.isEmpty()) return
            val draft = Graphs.make(curves); close(); view.insertGraph(draft.curves, draft.params, draft.span)
        } catch (error: ExprError) { problem = error.message }
    }
    fun add() {
        scope.launch {
            hand?.settle()
            build()
        }
    }
    val writing = hand
    if (writing != null) {
        HandPanel(
            writing = writing,
            onKeyboard = { hand = null },
            onSend = ::add,
            onClose = { hand = null },
            modifier = Modifier.clip(RoundedCornerShape(12.dp)),
            narrow = true,
            text = text,
            sendLabel = "Построить",
        )
        if (problem != null) QText(problem!!, QText.small, c.redInk, Modifier.padding(top = 8.dp))
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QField(
                text,
                { text = it; problem = null },
                "y = a·x² + b",
                // Коснулись поля стилусом — сразу открывается поле для письма от руки, без клавиатуры.
                Modifier.weight(1f).pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (down.type == PointerType.Stylus) { down.consume(); openHand() }
                    }
                },
                action = ImeAction.Done,
                onAction = ::add,
            )
            IconButton(DotIcons.Ink, "Написать формулу стилусом", ::openHand)
        }
        QText(problem ?: "Напишите формулу стилусом или с клавиатуры: ^2 или ², корень — sqrt(x), несколько — через «;». Буквы a, b, k станут ползунками.", QText.small, if (problem != null) c.redInk else c.mute, Modifier.padding(vertical = 12.dp))
        QButton("Построить", ::add, Modifier.fillMaxWidth(), ButtonKind.Fill, enabled = text.isNotBlank())
    }
}

/** Живой график: двигаешь число — кривая меняется прямо на листе. */
@Composable
fun GraphPanel(view: InkView, close: () -> Unit) {
    val item = view.selection?.items?.singleOrNull() as? Graph
    // Выделение сняли — двигать больше нечего.
    if (item == null) { LaunchedEffect(Unit) { close() }; return }
    val c = LocalColors.current
    fun put(next: Graph) = view.regraph(item, next)
    Pane("График", wide = 360) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (p in item.params) key(p.name) {
                fun set(value: Double) = put(item.with(params = item.params.map { if (it.name == p.name) it.copy(value = value) else it }))
                QSlider(Expr.pretty(p.name), ((p.value - p.from) / (p.to - p.from)).toFloat(), { v ->
                    // Ровный шаг: сотая часть диапазона, округлённая до 1, 2 или 5.
                    val step = Plot.tick((p.to - p.from) / 200); set(Math.rint((p.from + v * (p.to - p.from)) / step) * step)
                }, Units.show(p.value))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(DotIcons.Minus, "${p.name}: меньше", { set(p.value - Plot.tick((p.to - p.from) / 100)) })
                    IconButton(DotIcons.Plus, "${p.name}: больше", { set(p.value + Plot.tick((p.to - p.from) / 100)) })
                    QText("от ${Units.show(p.from)} до ${Units.show(p.to)}", QText.micro, c.dim, Modifier.weight(1f).padding(start = 4.dp))
                    QButton("Шире", { put(item.with(params = item.params.map { if (it.name == p.name) it.copy(from = it.from * 2, to = it.to * 2) else it })) }, kind = ButtonKind.Quiet)
                }
            }
            if (item.params.isEmpty()) QText("В формуле нет букв, которые можно двигать. Напишите, например, y = a·x² + b.", QText.small, c.mute)
            item.curves.forEachIndexed { i, curve -> Line(curve, item.curves.size > 1, { next ->
                val curves = item.curves.mapIndexed { k, old -> if (k == i) next else old }
                put(item.with(curves = curves, params = Graphs.params(curves, item.params)))
            }) { val curves = item.curves.filterIndexed { k, _ -> k != i }; put(item.with(curves = curves, params = Graphs.params(curves, item.params))) } }
            if (item.curves.size < 5) QButton("Ещё формула", { put(item.with(curves = item.curves + Graph.Curve("y = x", Graphs.COLORS[item.curves.size % Graphs.COLORS.size]))) }, kind = ButtonKind.Quiet)
            QText("Окно графика", QText.small, c.mute)
            val s = item.span
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                IconButton(DotIcons.Plus, "Ближе", { put(item.with(span = s.zoomed(.7))) }); IconButton(DotIcons.Minus, "Дальше", { put(item.with(span = s.zoomed(1.4))) })
                IconButton(DotIcons.Back, "Левее", { put(item.with(span = s.moved(-s.wide * .2, .0))) }); IconButton(DotIcons.Send, "Правее", { put(item.with(span = s.moved(s.wide * .2, .0))) })
                IconButton(DotIcons.Up, "Выше", { put(item.with(span = s.moved(.0, s.high * .2))) }); IconButton(DotIcons.Down, "Ниже", { put(item.with(span = s.moved(.0, -s.high * .2))) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QButton("Всё видно", { try { put(item.with(span = Plot.fit(item.curves.map { Plot.of(it.text, it.x) }, item.values, s.x0, s.x1))) } catch (_: ExprError) {} }, Modifier.weight(1f), ButtonKind.Quiet)
                QButton("Ровные клетки", { put(item.with(span = s.squared(item.frame.width, item.frame.height))) }, Modifier.weight(1f), ButtonKind.Quiet)
            }
        }
    }
}

@Composable
private fun Line(curve: Graph.Curve, several: Boolean, change: (Graph.Curve) -> Unit, remove: () -> Unit) {
    val c = LocalColors.current
    var text by remember(curve.text) { mutableStateOf(curve.text) }
    val problem = try { Plot.of(text, curve.x); null } catch (error: ExprError) { error.message }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(24.dp).clip(CircleShape).background(Color(Brushes.visible(curve.color, c.dark))).border(1.dp, c.line2, CircleShape)
                .clickable { change(curve.copy(color = Graphs.COLORS[(Graphs.COLORS.indexOf(curve.color) + 1) % Graphs.COLORS.size])) }.semantics { contentDescription = "Цвет кривой" })
            QField(text, { text = it; if (try { Plot.of(it, curve.x); true } catch (_: ExprError) { false }) change(curve.copy(text = it)) }, "Формула", Modifier.weight(1f))
            if (several) IconButton(DotIcons.Trash, "Убрать формулу", remove)
        }
        if (problem != null) QText(problem, QText.micro, c.redInk, Modifier.padding(start = 32.dp, top = 4.dp))
    }
}
