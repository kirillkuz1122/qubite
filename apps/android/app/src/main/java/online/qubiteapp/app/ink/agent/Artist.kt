package online.qubiteapp.app.ink.agent

import android.content.Context
import android.util.Log
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.agent.Order.Kind
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.math.ExprError
import online.qubiteapp.app.ink.math.Plot
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Flow
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.Graphs
import online.qubiteapp.app.ink.stage.Easel
import online.qubiteapp.app.ink.stage.Shape
import online.qubiteapp.app.ink.stage.Sketch
import online.qubiteapp.app.ink.sync.Reading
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

/**
 * Руки Нейта. Схемы, таблицы и графики он раскладывает сам по готовой записи; рисунок — программа, которая приходит строка за строкой и
 * выполняется на мольберте ([Easel]), а линии сразу ведёт стилус ([online.qubiteapp.app.ink.stage.Stage]). Дела идут по очереди и
 * ложатся друг под другом, дальше — на следующих листах.
 */
class Artist(private val context: Context, private val view: InkView, private val settings: InkSettings) {
    /** Кусок программы рисунка; [end] — рисунок кончился, [error] — почему его не будет. */
    class Code(val text: String, val end: Boolean = false, val error: String = "")
    /** Что вышло: [told] — словами для него самого; [again] — ему есть что продолжить. */
    class Got(val told: String, val again: Boolean)

    private val stage get() = view.stage
    private var hand: Hand? = null
    private var seed = 1
    /** Лист, на котором он сейчас работает. */
    var home: DocPage? = null; private set
    /** Обведённое, под которым просили; занимает его первый рисунок. */
    private var near: Cut? = null
    /** Докуда листы заняты тем, что ещё только рисуется. */
    private val low = HashMap<DocPage, Float>()
    /** Время линий идёт только вперёд: по нему видно, что из какого дела. */
    private var clock = 0L
    private fun tick(): Long { clock = maxOf(clock + 1_000, System.currentTimeMillis()); return clock }

    /** Новый ответ: начинать с листа, о котором говорили. */
    suspend fun begin(cut: Cut?) {
        hand = withContext(MyHand.shade) { MyHand.hand(context) }.takeIf { it.size >= HAND }; seed = (System.nanoTime() % 100_000).toInt()
        near = cut; low.clear(); home = cut?.page ?: view.doc.pages.getOrNull(if (view.doc.canvas) 0 else view.openSheet)?.takeIf { it.content != null }
    }

    /** Сделать всё по порядку. Программы рисунков приходят в [code], [past] — что он делал раньше: своё можно и стереть. */
    suspend fun work(orders: List<Order>, code: ReceiveChannel<Code>, past: List<Done>, begun: (Order) -> Unit, done: (Done) -> Unit): Got = coroutineScope {
        // Песочница просыпается полсекунды: будим её заранее.
        if (orders.any { it.kind == Kind.Picture || it.kind == Kind.Code }) launch { Easel.wake(context) }
        val all = ArrayList<Done>()
        for (order in orders) {
            if (stage.unwanted) break
            begun(order)
            val one = if (home == null) Done(order, problem = "лист ещё не открылся") else when (order.kind) {
                Kind.Write -> write(order); Kind.Scheme -> scheme(order); Kind.Table -> table(order); Kind.Graph -> graph(order); Kind.Picture -> picture(order, code)
                Kind.Mark -> mark(order); Kind.Sheet -> fresh(order); Kind.Erase -> erase(order, past + all); Kind.Code -> calc(order); Kind.Look -> { settle(); Done(order) }
                Kind.Color -> recolor(order, past + all)
                Kind.Tape, Kind.Sticker, Kind.Tool -> Done(order, problem = "пока не умею делать это сам — выбери на панели")
            }
            all += one; done(one)
        }
        Got(all.joinToString("\n", transform = ::told), all.any { it.order.kind == Kind.Code || it.order.kind == Kind.Look || !it.ok && it.order.kind in RETRY })
    }

    private fun told(one: Done): String {
        val name = one.order.kind.sign + if (one.order.kind.drawn) " ${one.order.name}" else ""
        return when {
            !one.ok -> "$name — не вышло: ${one.problem}" + if (one.note.isEmpty()) "" else "\nДо этого напечатано:\n${one.note}"
            one.order.kind == Kind.Code -> "Программа напечатала:\n${one.note.ifEmpty { "(ничего)" }}"
            one.order.kind == Kind.Look -> "На картинке — лист, каким он стал."
            else -> "$name — сделано" + (if (one.page.isEmpty() || view.doc.canvas) "" else ", лист ${view.doc.pages.indexOfFirst { it.info.id == one.page } + 1}") + if (one.note.isEmpty()) "" else "; ${one.note}"
        }
    }
    /** Дождаться, пока всё ляжет на лист. Экран спрятан, и кадров нет — кладём сразу. */
    private suspend fun settle() { var left = 200; while (!stage.still) { if (left-- == 0) stage.rush(); delay(60) } }

    // ------------------------------------------------------------ место

    private fun used(page: DocPage) = listOfNotNull(page.items.box()?.bottom, low[page]).maxOrNull()
    private fun wide(): Float = view.band(checkNotNull(home)).let { (a, b) -> b - a }
    private fun high() = view.tall(checkNotNull(home))
    private fun place(wide: Float, high: Float): Pair<DocPage, Box> =
        checkNotNull(view.spot(checkNotNull(home), wide, high, near, low) { stage.sheet(it, settings.paper) }).also { (page, area) -> low[page] = area.bottom; home = page; near = null; stage.aim(page, area) }

    /** Положить на лист и запомнить, где и когда: [make] получает место, слой и время. */
    private fun put(order: Order, wide: Float, high: Float, make: (Box, Place) -> List<InkItem>): Done {
        val head = head(order); val (page, area) = place(wide, high + head); val at = Sketch.place(page.layer, born = tick())
        val items = title(order, area, at) + make(Box(area.left, area.top + head, area.right, area.bottom), at)
        stage.add(page, items); clock = maxOf(clock, items.maxOf { it.place.born })
        return Done(order, page.info.id, area, from = at.born, to = clock)
    }

    private fun fresh(order: Order): Done {
        val page = checkNotNull(home)
        if (view.doc.canvas) { low[page] = (used(page) ?: 0f) + 160f; return Done(order) }
        // Чистый лист уже под рукой — новый не нужен.
        val next = view.doc.pages.getOrNull(view.doc.pages.indexOf(page) + 1)?.takeIf { it.content != null && used(it) == null && it.info.pdfPage == null }
        if (used(page) != null || page.info.pdfPage != null) home = next ?: stage.sheet(page, settings.paper)
        near = null
        return Done(order, checkNotNull(home).info.id)
    }

    // ------------------------------------------------------------ письмо и маркер

    private fun write(order: Order): Done {
        val page = checkNotNull(home); val from = tick(); val hand = hand
        // Поверх страницы учебника не пишем: там нет свободного места.
        val first = if (page.info.pdfPage != null) stage.sheet(page, settings.paper) else page
        val last = if (hand == null) print(order.body) else view.handwritten(first, used(first), Note.parse(order.body), hand, settings.scribe, seed++, from)?.let { clock = maxOf(clock, it.until); it.page to it.area }
        val (end, area) = last ?: return Done(order, problem = "писать нечего")
        low[end] = area.bottom; home = end; near = null
        return Done(order, end.info.id, area, from = from, to = clock)
    }

    /** Прописей ещё нет — печатными буквами, по листу за раз. */
    private fun print(text: String): Pair<DocPage, Box>? {
        var rest = readable(text).lines(); val size = settings.textSize; var last: Pair<DocPage, Box>? = null
        while (rest.any { it.isNotBlank() }) {
            var n = rest.size; while (n > 1 && RichText.height(rest.take(n).joinToString("\n"), size, wide()) > high()) n--
            val part = rest.take(n).joinToString("\n"); rest = rest.drop(n)
            val wide = RichText.width(part, size, wide()); val high = RichText.height(part, size, wide)
            // Абзац начинается у поля, а не посередине листа.
            val (page, area) = place(wide(), high); val left = area.left
            stage.add(page, listOf(TextBox(part, size, InkStroke.INK_COLOR, Frame(left + wide / 2, area.top + high / 2, wide, high), place = Place(page.layer, born = clock, by = By.Machine)))); last = page to area
        }
        return last
    }

    /** Провести маркером по словам: где они на листах, ищет [Seek]. */
    private suspend fun mark(order: Order): Done {
        settle()
        val home = checkNotNull(home); val pages = view.doc.pages; val sheets = pages.filter { it.content != null }.sortedBy { abs(pages.indexOf(it) - pages.indexOf(home)) }
        val read = withContext(Dispatchers.IO) { Reading.known(context, sheets.map { page -> page.items.filterIsInstance<InkStroke>() }) }
        val lines = sheets.mapIndexed { n, page ->
            page to (read[n].mapNotNull { (box, text) -> text?.let { Said(it, box) } } + page.items.filterIsInstance<TextBox>().flatMap { RichText.rows(it) }.map { (text, box) -> Said(text, box) }).sortedBy { it.box.top }
        }
        val lost = ArrayList<String>(); val from = tick(); var first: Pair<DocPage, Box>? = null; var count = 0; val color = MARKERS.firstOrNull { (word) -> word in order.title.lowercase() }?.second ?: InkSettings.YELLOW
        for (phrase in order.phrases.take(MARKS)) {
            val (page, places) = lines.firstNotNullOfOrNull { (page, said) -> Seek.find(phrase, said).takeIf { it.isNotEmpty() }?.let { page to it } } ?: run { lost += phrase; null } ?: continue
            val area = places.reduce(Box::union).grown(8f); if (first == null) first = page to area
            stage.aim(page, area); stage.add(page, places.map { marker(it, color, page.layer) }); count++
        }
        val note = if (lost.isEmpty()) "" else "на листах нет слов: ${lost.joinToString("; ") { "«$it»" }}"
        val (page, area) = first ?: return Done(order, problem = note.ifEmpty { "выделять нечего" })
        return Done(order, page.info.id, area, note, from = from, to = clock)
    }
    /** Одна линия маркером, как от руки: чуть наискось, с разгоном и торможением. */
    private fun marker(b: Box, color: Int, layer: Int): InkStroke {
        val wide = b.width + 12; val ms = (wide / 1.3f).coerceIn(180f, 900f); val lean = (seed++ % 5 - 2) * .6f; clock += ms.toLong() + 60
        return InkStroke(PenKind.Highlighter, color, (b.height * .78f).coerceIn(16f, 46f), FloatArray(19 * InkStroke.STRIDE) { at ->
            val t = at / InkStroke.STRIDE / 18f
            when (at % InkStroke.STRIDE) { 0 -> b.left - 6 + wide * t; 1 -> b.cy + lean * (t - .5f) * 2 + sin(t * PI.toFloat()) * 1.2f; 2 -> .5f; else -> ms * acos((1 - 2 * t).coerceIn(-1f, 1f)) / PI.toFloat() }
        }, place = Place(layer, born = clock, by = By.Machine))
    }

    /** Убрать нарисованное им раньше: ищем по названию, а без него — последнее. Написанное человеком не трогаем никогда. */
    private suspend fun erase(order: Order, past: List<Done>): Done {
        settle()
        fun mine(one: Done) = view.doc.pages.associateWith { page -> page.items.filter { it.place.by == By.Machine && it.place.born in one.from..one.to } }.filterValues { it.isNotEmpty() }
        val found = past.asReversed().firstNotNullOfOrNull { one -> if (one.to == 0L || order.title.isNotEmpty() && !one.order.name.contains(order.title, ignoreCase = true)) null else mine(one).ifEmpty { null } } ?: return Done(order, problem = "такого рисунка нет")
        for ((page, items) in found) stage.take(page, items)
        // На освободившееся место можно рисовать снова.
        val page = found.keys.first(); low.clear(); home = page
        return Done(order, page.info.id)
    }

    /** Перекрасить последнее своё на листе (или найденное по названию). Написанное человеком не трогаем. */
    private suspend fun recolor(order: Order, past: List<Done>): Done {
        settle()
        val asked = listOf(order.title, order.body).joinToString(" ").lowercase()
        val color = PAINT_COLORS.firstOrNull { (word) -> word in asked }?.second
            ?: return Done(order, problem = "не понял, в какой цвет перекрасить")
        fun mine(one: Done) = view.doc.pages.associateWith { page -> page.items.filter { it.place.by == By.Machine && it.place.born in one.from..one.to } }.filterValues { it.isNotEmpty() }
        val (target, found) = past.asReversed().firstNotNullOfOrNull { one ->
            if (one.to == 0L || one.order.kind == Kind.Color || one.order.kind == Kind.Erase) null
            else mine(one).ifEmpty { null }?.let { one to it }
        } ?: return Done(order, problem = "нечего перекрашивать")
        for ((page, items) in found) {
            val next = items.map { item ->
                when (item) {
                    is InkStroke -> item.painted(color)
                    is Area -> item.painted(color)
                    is TextBox -> item.with(color = color)
                    else -> item
                }
            }
            stage.paint(page, items, next)
        }
        return Done(order, found.keys.first().info.id, target.box, from = target.from, to = target.to)
    }

    // ------------------------------------------------------------ схема, таблица, график

    private fun scheme(order: Order): Done {
        val flow = Flow.read(order.body) ?: return Done(order, problem = "запись схемы не читается: нужны блоки «A[текст]» и стрелки «A --> B»")
        val wide = wide(); val high = high() - head(order)
        // Большая схема — буквами помельче.
        val made = SIZES.firstNotNullOfOrNull { k ->
            val size = settings.textSize * k; val spots = flow.lay(flow.blocks.map { Schemes.room(it.text, it.shape, size) }, wide) ?: return@firstNotNullOfOrNull null
            Schemes.lay(flow.blocks.zip(spots) { b, at -> Schemes.Block(b.id, b.text, b.shape, at.x, at.y) }, flow.links, size, InkStroke.INK_COLOR, neat = false).takeIf { it.frame.height <= high || k == SIZES.last() }
        } ?: return Done(order, problem = "схема не поместилась на лист: сделай её проще или раздели на две")
        return put(order, made.frame.width, made.frame.height) { area, at -> listOf(made.copy(made.frame.moved(area), at)) }
    }

    private fun table(order: Order): Done {
        val rows = order.body.lines().map { it.trim() }.filter { it.startsWith("|") }.map { row -> row.trim('|').split('|').map { readable(it.trim()).replace("**", "") } }.filterNot { row -> row.all { cell -> cell.all { it in "-: " } } }
        val columns = rows.maxOfOrNull { it.size } ?: return Done(order, problem = "таблица пришла пустой: нужны строки «| … | … |»")
        val cells = rows.map { row -> List(columns) { row.getOrElse(it) { "" } } }; val size = settings.textSize; val most = wide()
        val widths = List(columns) { c -> cells.maxOf { RichText.width(it[c].ifEmpty { " " }, size, most * .6f) } + 2 * Tables.PAD + 4 }
        val made = Tables.fit(cells, widths, size, InkStroke.INK_COLOR, true, Frame(0f, 0f, widths.sum().coerceIn(minOf(300f, most), most), 10f))
        return put(order, made.frame.width, made.frame.height) { area, at -> listOf(made.copy(made.frame.moved(area), at)) }
    }

    private fun graph(order: Order): Done {
        val curves = order.body.split(';', '\n').map { readable(it.trim().trim('$', '`')).trim() }.filter { one -> one.isNotEmpty() && try { Plot.of(one); true } catch (_: ExprError) { false } }.mapIndexed { i, one -> Graph.Curve(one, Graphs.COLORS[i % Graphs.COLORS.size]) }
        if (curves.isEmpty()) return Done(order, problem = "формула «${order.body}» не читается")
        val draft = Graphs.make(curves); val wide = minOf(wide(), GRAPH_WIDE); val made = Graph(draft.curves, draft.params, draft.span, Frame(0f, 0f, wide, wide * .66f)); val all = made.bounds
        // Числа осей и формулы стоят за рамкой графика: место нужно и им.
        return put(order, all.width, all.height) { area, at -> listOf(made.copy(made.frame.copy(cx = area.left - all.left, cy = area.top - all.top), at)) }
    }
    private fun Frame.moved(to: Box) = copy(cx = to.cx, cy = to.top + height / 2)

    // ------------------------------------------------------------ программы

    private suspend fun calc(order: Order): Done {
        val easel = Easel.open(context) ?: return Done(order, problem = NO_EASEL)
        val (said, error) = easel.use { it.calc(order.body) }
        return Done(order, note = said, problem = error)
    }

    private suspend fun picture(order: Order, code: ReceiveChannel<Code>): Done {
        val easel = Easel.open(context) ?: return Done(order, problem = NO_EASEL)
        val head = head(order); val wide = minOf(wide(), PICTURE_WIDE); val high = high() - head
        // Программы ещё нет. Где встанет рисунок, решит его высота, а перо уже бродит примерно там.
        waitAt(wide)
        var at: Pair<DocPage, Box>? = null; var from = 0L; var sketch: Sketch? = null; var lines = 0; var rest = ""; var why = ""
        suspend fun perform(line: String?) {
            if (line?.trimStart()?.startsWith("```") == true) return
            val made = easel.feed(line)
            if (made.error.isNotEmpty()) { Log.i("QubiteArtist", "строка не вышла: ${made.error} — $line"); why = made.error }
            for (shape in made.shapes) {
                val now = sketch ?: run {
                    val tall = (shape as? Shape.Size)?.high ?: USUAL; val k = minOf(wide / Sketch.WIDE, high / tall)
                    val (page, area) = place(Sketch.WIDE * k, tall * k + head); val own = Sketch.place(page.layer, born = tick())
                    at = page to area; from = own.born
                    val headItems = title(order, area, own)
                    if (headItems.isNotEmpty()) { stage.add(page, headItems); clock = maxOf(clock, headItems.maxOf { it.place.born }) }
                    val bodyPlace = own.copy(born = tick())
                    Sketch(area.left, area.top + head, k, bodyPlace, hand?.let { hand -> { height: Float, color: Int -> scribe(hand, height, color) } }) { text, size -> RichText.width(text, size, area.width).let { it to RichText.height(text, size, it) } }.also { sketch = it }
                }
                val items = now.items(shape); if (items.isEmpty()) continue
                lines += items.size; clock = maxOf(clock, items.maxOf { it.place.born }); at?.let { (page) -> stage.add(page, items) }
            }
        }
        easel.use {
            for (part in code) {
                if (stage.unwanted) break
                rest += part.text
                while ('\n' in rest) { val line = rest.substringBefore('\n'); rest = rest.substringAfter('\n'); perform(line) }
                if (part.end) { perform(rest); perform(null); if (part.error.isNotEmpty()) why = part.error; break }
            }
        }
        val (page, area) = at ?: return Done(order, problem = why.ifEmpty { "рисунок не пришёл" })
        return if (lines == 0) Done(order, problem = "рисунок не получился") else Done(order, page.info.id, area, from = from, to = clock)
    }

    /** Примерное место, пока высота неизвестна: на глаз. Не помещается — под последним листом, где будет новый. */
    private fun waitAt(wide: Float) {
        val high = USUAL * wide / Sketch.WIDE
        view.spot(checkNotNull(home), wide, high, near, low, null)?.let { (page, area) -> stage.aim(page, area); return }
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
        const val NO_EASEL = "на этом устройстве программы не выполнить: обнови «Android System WebView»"
        /** Что он может переделать сам, узнав, почему не вышло. Рисунок — нет: там занят другой художник. */
        val RETRY = setOf(Kind.Scheme, Kind.Table, Kind.Graph, Kind.Mark, Kind.Erase, Kind.Color)
        val MARKERS = listOf("зел" to 0xFF3FAE69.toInt(), "голуб" to 0xFF2E93D1.toInt(), "син" to 0xFF2E93D1.toInt(), "роз" to 0xFFE0569B.toInt(), "крас" to 0xFFC33F38.toInt(), "оранж" to 0xFFE0702A.toInt())
        val PAINT_COLORS = listOf(
            "бел" to 0xFFFFFFFF.toInt(), "черн" to 0xFF1F1E1C.toInt(), "чёрн" to 0xFF1F1E1C.toInt(),
            "крас" to 0xFFC33F38.toInt(), "син" to 0xFF1F5FBF.toInt(), "голуб" to 0xFF2E93D1.toInt(),
            "зел" to 0xFF3FAE69.toInt(), "желт" to 0xFFE8B931.toInt(), "жёлт" to 0xFFE8B931.toInt(),
            "оранж" to 0xFFE0702A.toInt(), "роз" to 0xFFE0569B.toInt(), "сер" to 0xFF7D7872.toInt(),
            "чернил" to InkStroke.INK_COLOR, "обычн" to InkStroke.INK_COLOR,
        )
        const val MARKS = 24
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
