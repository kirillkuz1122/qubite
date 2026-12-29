package online.qubiteapp.app.ink.agent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Plot
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Flow
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.Graphs
import online.qubiteapp.app.ink.stage.Easel
import online.qubiteapp.app.ink.stage.Shape
import online.qubiteapp.app.ink.stage.Sketch
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.RichText
import online.qubiteapp.app.ink.view.Schemes
import online.qubiteapp.app.ink.view.Tables
import online.qubiteapp.app.ink.view.band
import online.qubiteapp.app.ink.view.handwritten
import online.qubiteapp.app.ink.view.spot
import online.qubiteapp.app.ink.view.tall
import org.json.JSONArray
import org.json.JSONObject

/** Что нарисовать, как это прислал сервер (`InkDraw`): схема, таблица, график или рисунок. */
data class Order(val kind: String, val title: String, val body: String) {
    /** Как назвать его человеку. */
    val name get() = title.ifEmpty { if (kind == GRAPH) "График ${body.lineSequence().first()}" else "Рисунок" }
    /** Служебной строкой — такой же, какой он его просил: в прошлых репликах видно, что уже нарисовано. */
    fun told() = if (kind == GRAPH) "@график $body" else "@${when (kind) { SCHEME -> "схема"; TABLE -> "таблица"; else -> "рисунок" }} $title\n$body"
    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("title", title).put("body", body)

    companion object {
        const val SCHEME = "scheme"
        const val TABLE = "table"
        const val GRAPH = "graph"
        const val PICTURE = "picture"
        fun of(o: JSONObject) = Order(o.getString("kind"), o.optString("title").trim(), o.optString("body").trim())
    }
}

/** Нарисованное: лист и место на нём; [problem] — почему не вышло. */
data class Drawn(val order: Order, val page: String = "", val box: Box? = null, val problem: String = "") {
    fun toJson(): JSONObject = order.toJson().put("page", page).put("problem", problem).apply { box?.let { put("box", JSONArray(listOf(it.left, it.top, it.right, it.bottom))) } }
    companion object {
        fun of(o: JSONObject) = Drawn(Order.of(o), o.optString("page"), o.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { b -> Box(b.getDouble(0).toFloat(), b.getDouble(1).toFloat(), b.getDouble(2).toFloat(), b.getDouble(3).toFloat()) }, o.optString("problem"))
    }
}

/**
 * Рука Нейта. Схемы, таблицы и графики он раскладывает сам по готовой записи; рисунок — программа, которая приходит строка за строкой и
 * выполняется на мольберте ([Easel]), а линии сразу ведёт стилус ([online.qubiteapp.app.ink.stage.Stage]). Всё вместе — один шаг отмены.
 */
class Artist(private val context: Context, private val view: InkView, private val settings: InkSettings) {
    /** Кусок программы рисунка; [end] — рисунок кончился, [error] — почему его не будет. */
    class Code(val text: String, val end: Boolean = false, val error: String = "")

    private val stage get() = view.stage
    private var hand: Hand? = null
    private var seed = 1
    /** Докуда листы заняты тем, что ещё только рисуется. */
    private val low = HashMap<DocPage, Float>()

    /**
     * Сделать всё по порядку: написать [note], потом нарисовать [orders] — рядом с [near], о чём говорили. Программы рисунков приходят
     * в [code]. Прописей ещё нет — [onNoHand]: писать нечем, а подписи тогда печатные.
     */
    suspend fun work(note: String, orders: List<Order>, near: Cut?, code: ReceiveChannel<Code>, begun: (Order) -> Unit, done: (Drawn) -> Unit, onNoHand: (String) -> Unit) = coroutineScope {
        hand = withContext(MyHand.shade) { MyHand.hand(context) }.takeIf { it.size >= HAND }; seed = (System.nanoTime() % 100_000).toInt(); low.clear()
        if (orders.any { it.kind == Order.PICTURE }) launch { Easel.wake(context) }
        stage.open()
        var whole = false
        try {
            if (note.isNotEmpty()) hand.let { if (it == null) onNoHand(note) else write(note, it, near) }
            for (order in orders) {
                if (stage.unwanted) break
                begun(order)
                done(when (order.kind) {
                    Order.SCHEME -> scheme(order, near); Order.TABLE -> table(order, near); Order.GRAPH -> graph(order, near)
                    else -> Easel.open(context).let { if (it == null) Drawn(order, problem = "на этом устройстве рисовать нечем: обнови «Android System WebView»") else picture(order, near, code, it) }
                })
            }
            whole = true
        } finally { if (whole) stage.end() else stage.drop() }
    }

    private fun write(note: String, hand: Hand, near: Cut?) {
        val page = near?.page ?: view.doc.pages.getOrNull(if (view.doc.canvas) 0 else view.openSheet)?.takeIf { it.content != null } ?: return
        view.handwritten(page, page.items.box()?.bottom, Note.parse(note), hand, settings.scribe, seed++)?.let { (last, area) -> low[last] = area.bottom }
    }

    /** Готовый предмет с названием — на место: [high] вместе с названием. */
    private fun put(order: Order, near: Cut?, wide: Float, high: Float, make: (Box, Place) -> InkItem): Drawn {
        val head = head(order)
        val (page, area) = place(wide, high + head, near) ?: return Drawn(order, problem = "лист ещё не открылся")
        val at = Sketch.place(page.layer)
        stage.add(page, title(order, area, at) + make(Box(area.left, area.top + head, area.right, area.bottom), at))
        return Drawn(order, page.info.id, area)
    }
    private fun place(wide: Float, high: Float, near: Cut?): Pair<DocPage, Box>? =
        view.spot(wide, high, near, low) { stage.sheet(it, settings.paper) }?.also { (page, area) -> low[page] = area.bottom; stage.aim(page, area) }

    // ------------------------------------------------------------ схема, таблица, график

    /** Ширина строки там, где будем рисовать. */
    private fun wide(near: Cut?): Float = (near?.page ?: view.doc.pages.getOrNull(if (view.doc.canvas) 0 else view.openSheet) ?: view.doc.pages.first()).let { val (a, b) = view.band(it); b - a }
    private fun high(near: Cut?) = view.tall(near?.page ?: view.doc.pages.first())

    private fun scheme(order: Order, near: Cut?): Drawn {
        val flow = Flow.read(order.body) ?: return Drawn(order, problem = "схема пришла непонятной")
        val wide = wide(near); val high = high(near) - head(order)
        // Большая схема — буквами помельче.
        val made = SIZES.firstNotNullOfOrNull { k ->
            val size = settings.textSize * k; val spots = flow.lay(flow.blocks.map { Schemes.room(it.text, it.shape, size) }, wide) ?: return@firstNotNullOfOrNull null
            Schemes.lay(flow.blocks.zip(spots) { b, at -> Schemes.Block(b.id, b.text, b.shape, at.x, at.y) }, flow.links, size, InkStroke.INK_COLOR, neat = false).takeIf { it.frame.height <= high || k == SIZES.last() }
        } ?: return Drawn(order, problem = "схема не поместилась на лист")
        return put(order, near, made.frame.width, made.frame.height) { area, at -> made.copy(made.frame.moved(area), at) }
    }

    private fun table(order: Order, near: Cut?): Drawn {
        val rows = order.body.lines().map { it.trim() }.filter { it.startsWith("|") }.map { row -> row.trim('|').split('|').map { readable(it.trim()).replace("**", "") } }.filterNot { row -> row.all { cell -> cell.all { it in "-: " } } }
        val columns = rows.maxOfOrNull { it.size } ?: return Drawn(order, problem = "таблица пришла пустой")
        val cells = rows.map { row -> List(columns) { row.getOrElse(it) { "" } } }; val size = settings.textSize; val most = wide(near)
        val widths = List(columns) { c -> cells.maxOf { RichText.width(it[c].ifEmpty { " " }, size, most * .6f) } + 2 * Tables.PAD + 4 }
        val made = Tables.fit(cells, widths, size, InkStroke.INK_COLOR, true, Frame(0f, 0f, widths.sum().coerceIn(minOf(300f, most), most), 10f))
        return put(order, near, made.frame.width, made.frame.height) { area, at -> made.copy(made.frame.moved(area), at) }
    }

    private fun graph(order: Order, near: Cut?): Drawn {
        val curves = order.body.split(';', '\n').map { readable(it.trim().trim('$', '`')).trim() }.filter { one -> one.isNotEmpty() && try { Plot.of(one); true } catch (_: ExprError) { false } }.mapIndexed { i, one -> Graph.Curve(one, Graphs.COLORS[i % Graphs.COLORS.size]) }
        if (curves.isEmpty()) return Drawn(order, problem = "не разобрал формулу «${order.body}»")
        val draft = Graphs.make(curves); val wide = minOf(wide(near), GRAPH_WIDE); val made = Graph(draft.curves, draft.params, draft.span, Frame(0f, 0f, wide, wide * .66f)); val all = made.bounds
        // Числа осей и формулы стоят за рамкой графика: место нужно и им.
        return put(order, near, all.width, all.height) { area, at -> made.copy(made.frame.copy(cx = area.left - all.left, cy = area.top - all.top), at) }
    }
    private fun Frame.moved(to: Box) = copy(cx = to.cx, cy = to.top + height / 2)

    // ------------------------------------------------------------ рисунок

    private suspend fun picture(order: Order, near: Cut?, code: ReceiveChannel<Code>, easel: Easel): Drawn = easel.use {
        val head = head(order); val wide = minOf(wide(near), PICTURE_WIDE)
        // Программы ещё нет. Где встанет рисунок, решит его высота, а перо уже бродит примерно там.
        waitAt(wide, near)
        var at: Pair<DocPage, Box>? = null; var sketch: Sketch? = null; var lines = 0; var rest = ""; var why = ""
        suspend fun perform(line: String?) {
            val made = easel.feed(line)
            if (made.error.isNotEmpty()) { Log.i("QubiteArtist", "строка не вышла: ${made.error} — $line"); why = made.error }
            for (shape in made.shapes) {
                val now = sketch ?: run {
                    val tall = (shape as? Shape.Size)?.high ?: USUAL; val k = minOf(wide / Sketch.WIDE, (high(near) - head) / tall)
                    val (page, area) = place(Sketch.WIDE * k, tall * k + head, near) ?: return
                    val place = Sketch.place(page.layer); at = page to area; stage.add(page, title(order, area, place))
                    Sketch(area.left, area.top + head, k, place, hand?.let { hand -> { height: Float, color: Int -> scribe(hand, height, color) } }) { text, size -> RichText.width(text, size, area.width).let { it to RichText.height(text, size, it) } }.also { sketch = it }
                }
                val items = now.items(shape); lines += items.size; at?.let { (page) -> stage.add(page, items) }
            }
        }
        for (part in code) {
            if (stage.unwanted) break
            rest += part.text
            while ('\n' in rest) { val line = rest.substringBefore('\n'); rest = rest.substringAfter('\n'); if (!line.trimStart().startsWith("```")) perform(line) }
            if (part.end) { if (!rest.trimStart().startsWith("```")) perform(rest); perform(null); if (part.error.isNotEmpty()) why = part.error; break }
        }
        val (page, area) = at ?: return Drawn(order, problem = if (why.isEmpty()) "рисунок не пришёл, попроси ещё раз" else why)
        if (lines == 0) Drawn(order, problem = "рисунок не получился, попроси ещё раз") else Drawn(order, page.info.id, area)
    }

    /** Примерное место, пока высота неизвестна: на глаз. Не помещается — под последним листом, где будет новый. */
    private fun waitAt(wide: Float, near: Cut?) {
        val high = USUAL * wide / Sketch.WIDE
        view.spot(wide, high, near, low, null)?.let { (page, area) -> stage.aim(page, area); return }
        val page = view.doc.pages.last(); val (a, b) = view.band(page); val top = page.info.height + 60f; val left = (a + b - wide) / 2
        stage.aim(page, Box(left, top, left + wide, top + high * .6f))
    }

    private fun scribe(hand: Hand, height: Float, color: Int) = Scribe(hand, settings.scribe.copy(height = height, color = color, size = (height * .16f).coerceIn(1.6f, 4f)), seed++)

    // ------------------------------------------------------------ название

    private fun head(order: Order) = if (order.title.isEmpty()) 0f else HEAD
    /** Название над рисунком: почерком, а чего в прописях нет — печатными буквами. */
    private fun title(order: Order, area: Box, place: Place): List<InkItem> {
        val text = order.title; if (text.isEmpty()) return emptyList()
        val height = settings.scribeSize * 1.25f; val scribe = hand?.let { scribe(it, height, HEAD_COLOR) }?.takeIf { it.missing(text).isEmpty() }
        if (scribe != null) {
            val row = scribe.write(text); val k = minOf(1f, area.width / row.width); var clock = place.born
            return row.strokes.map { s -> clock += (if (s.count > 1) s.time(s.count - 1).toLong() else 0L) + 45; s.turned(Turn(k, 0f, area.cx - row.width * k / 2, area.top + HEAD * .62f)).at(place.copy(born = clock)) }
        }
        val size = settings.textSize; val bold = "**$text**"; val wide = RichText.width(bold, size, area.width); val high = RichText.height(bold, size, wide)
        return listOf(TextBox(bold, size, HEAD_COLOR, Frame(area.cx, area.top + high / 2, wide, high), place = place))
    }

    private companion object {
        /** Меньше стольких букв — писать его почерком нечем. */
        const val HAND = 15
        const val HEAD = 52f
        const val HEAD_COLOR = 0xFF1F5FBF.toInt()
        const val PICTURE_WIDE = 720f
        const val GRAPH_WIDE = 560f
        /** Высота холста, если программа её не назвала. */
        const val USUAL = 600f
        val SIZES = listOf(1f, .86f, .74f)
    }
}
