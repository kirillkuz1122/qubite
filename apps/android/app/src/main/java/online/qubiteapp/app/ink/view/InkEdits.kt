package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.relined
import online.qubiteapp.app.ink.engine.steadied
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Pages
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.math.Span
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.box

/* Правки листа по кнопкам: вставить, перекрасить, скопировать, закрепить, отметить проверку. */

// ------------------------------------------------------------ вставить

/** Готовый текст (ответ агента, прочитанная рукопись) — под местом [near]. Сразу выделен: его двигают куда надо. */
fun InkView.insertText(page: DocPage, near: Box, text: String, replace: Set<UUID> = emptySet()) {
    val size = settings.textSize
    val left = if (doc.canvas) near.left else near.left.coerceIn(20f, page.info.width - 320f)
    val most = if (doc.canvas) 760f else page.info.width - left - 20f
    val width = RichText.width(text, size, maxOf(near.width, 460f).coerceAtMost(most))
    val top = if (replace.isEmpty()) near.bottom + 22f else near.top
    val height = RichText.height(text, size, width)
    val item = TextBox(text, size, InkStroke.INK_COLOR, Frame(left + width / 2, top + height / 2, width, height), place = place(page))
    select(null)
    doc.edit(page, page.items.filterNot { it.id in replace } + item)
    grasp(page, listOf(item))
}

/** Вставленное сразу в руке: его двигают и растягивают. */
private fun InkView.grasp(page: DocPage, items: List<InkItem>) {
    selection = Selection(page, items); settings.tool = Tool.Lasso
    postInvalidateOnAnimation()
}

/** Новое — в середину экрана. [make] получает место и сколько там помещается по ширине и высоте. */
private fun InkView.insert(make: (page: DocPage, x: Float, y: Float, wide: Float, high: Float) -> List<InkItem>) {
    finish()
    val x = width / 2f; val y = (height + topInset) / 2f
    val page = pageAt(x, y)?.takeIf { it.content != null } ?: doc.pages.firstOrNull { it.content != null } ?: return
    if (!writable(page)) return
    var wide = width / scale * .7f; val high = (height - topInset) / scale * .7f
    var px = ux(page, x); var py = uy(page, y)
    if (!doc.canvas) { wide = minOf(wide, page.info.width - 80f); px = px.coerceIn(0f, page.info.width); py = py.coerceIn(0f, page.info.height) }
    val items = make(page, px, py, wide, high)
    select(null)
    add(page, items)
    grasp(page, items)
}

/** Готовый текст — в середину экрана. */
fun InkView.insertNote(text: String) = insert { page, x, y, wide, _ ->
    val size = settings.textSize; val width = RichText.width(text, size, minOf(wide, 640f)); val height = RichText.height(text, size, width)
    listOf(TextBox(text, size, InkStroke.INK_COLOR, Frame(x, y, width, height), place = place(page)))
}

/** Картинка из файла тетради: [w] × [h] — её размер в точках. */
fun InkView.insertPicture(file: String, w: Int, h: Int) = insert { page, x, y, wide, high ->
    val k = minOf(wide / w, high / h, 620f / w)
    listOf(Picture(file, Frame(x, y, w * k, h * k), place = place(page)))
}

/** Наклейка своего размера, [w] × [h] единиц листа; сильно приблизили — чтобы поместилась на экран. */
fun InkView.insertSticker(file: String, w: Float, h: Float) = insert { page, x, y, wide, high ->
    val k = minOf(1f, wide * .8f / w, high * .8f / h)
    listOf(Picture(file, Frame(x, y, w * k, h * k), place = place(page)))
}

fun InkView.insertTable(rows: Int, columns: Int) = insert { page, x, y, wide, _ ->
    val width = minOf(wide, maxOf(300f, columns * 150f)); val table = Tables.empty(rows, columns, settings.textSize, InkStroke.INK_COLOR, Frame(x, y, width, 10f))
    listOf(table.copy(frame = Frame(x, y, width, table.frame.height), place = place(page)))
}

fun InkView.insertCard(url: String, title: String, note: String, picture: String, film: Boolean) = insert { page, x, y, wide, _ ->
    val width = minOf(wide, if (picture.isEmpty() && !film) 420f else 520f)
    listOf(Card(url, title, note, picture, film, Frame(x, y, width, 130f), place(page)))
}

/** Карточки Qubite: столбиком, а много — в два, по порядку выбора. */
fun InkView.insertMates(cards: List<Card>) = insert { page, x, y, wide, high ->
    val columns = if (cards.size > 3 && wide >= Mates.WIDTH * 2 + BETWEEN) 2 else 1
    val width = minOf(Mates.WIDTH, (wide - BETWEEN * (columns - 1)) / columns)
    val sized = cards.map { it.copy(frame = Frame(0f, 0f, width, it.frame.height * width / it.frame.width), place = place(page)) }
    // Следующая карточка — туда, где столбик короче.
    val low = FloatArray(columns); val spots = sized.map { card -> val c = low.indices.minBy { low[it] }; (c to low[c]).also { low[c] += card.frame.height + BETWEEN } }
    val left = x - (width * columns + BETWEEN * (columns - 1)) / 2; val top = y - minOf(low.max() - BETWEEN, high) / 2
    sized.mapIndexed { i, card -> val (c, at) = spots[i]; card.copy(frame = card.frame.copy(cx = left + c * (width + BETWEEN) + width / 2, cy = top + at + card.frame.height / 2)) }
}
private const val BETWEEN = 20f

/** Предметы из библиотеки или скопированные в другой тетради [from]. */
fun InkView.insertItems(items: List<InkItem>, from: String) {
    val box = items.box() ?: return
    doc.borrow(items, from)
    insert { page, x, y, wide, high ->
        // Крупное уменьшается, чтобы поместиться на экран.
        val k = minOf(1f, wide / box.width.coerceAtLeast(1f), high / box.height.coerceAtLeast(1f))
        val turn = online.qubiteapp.app.ink.model.Turn(k, 0f, x - box.cx * k, y - box.cy * k)
        regrouped(items).map { it.turned(turn).let { m -> m.at(m.place.copy(layer = page.layer, locked = false)) } }
    }
}

/** Вставить скопированное серединой в точку экрана. */
fun InkView.paste(x: Float = width / 2f, y: Float = (height + topInset) / 2f) {
    val box = InkClipboard.box
    if (box == null) { onNote("Скопированного пока нет: обведите и сведите три пальца"); return }
    finish()
    val page = pageAt(x, y)?.takeIf { it.content != null } ?: return
    if (!writable(page)) return
    doc.borrow(InkClipboard.items, InkClipboard.from)
    val items = regrouped(InkClipboard.items).map { it.moved(ux(page, x) - box.cx, uy(page, y) - box.cy).let { m -> m.at(m.place.copy(layer = page.layer, locked = false)) } }
    select(null)
    add(page, items)
    selection = Selection(page, items)
    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
}

/** Запомнить выделенное, чтобы вставить в другом месте или в другой тетради. */
fun InkView.copyOut() {
    val s = selection
    if (s == null) { onNote("Сначала обведите, что скопировать"); return }
    InkClipboard.put(s.items, doc.id)
    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    onCopied()
}

/** У копии группы — своя группа. */
private fun regrouped(items: List<InkItem>): List<InkItem> {
    val groups = HashMap<UUID, UUID>(); val now = System.currentTimeMillis()
    return items.map { it.at(it.place.copy(group = it.place.group?.let { g -> groups.getOrPut(g, UUID::randomUUID) }, born = now)) }
}

// ------------------------------------------------------------ выделенное

private fun InkView.replace(change: (InkItem) -> InkItem) {
    drop(); outline = null
    val s = selection ?: return
    val next = s.items.associate { it.id to change(it) }
    selection = Selection(s.page, s.items.map { next.getValue(it.id) })
    doc.edit(s.page, s.page.items.map { next[it.id] ?: it })
}

/** Выделенное — на [next], предмет за предметом. [more] — продолжение прошлой замены: отменится вместе с ней. */
fun InkView.exchange(next: List<InkItem>, more: Boolean) {
    val s = selection ?: return; val now = s.page.content ?: return
    if (next.size != s.items.size) return
    drop(); outline = null
    val by = s.items.map { it.id }.zip(next).toMap(); val after = now.with(now.items.map { by[it.id] ?: it })
    selection = Selection(s.page, next)
    if (more) doc.extend(s.page, after) else doc.edit(s.page, after)
}
/** Штрихи среди [items] — другой линией, остальное как было. */
fun relined(items: List<InkItem>, thick: Float, smooth: Float, press: Float): List<InkItem> {
    val made = items.filterIsInstance<InkStroke>().relined(thick, smooth, press).iterator()
    return items.map { if (it is InkStroke) made.next() else it }
}
val InkView.lined get() = selection?.items?.any { it is InkStroke } == true

fun InkView.paintSelection(color: Int) = replace { it.dyed(color) }
/** Тот же предмет другого цвета; у картинок и ссылок своего цвета нет. */
internal fun InkItem.dyed(color: Int): InkItem = when (val it = this) { is InkStroke -> it.painted(color); is Area -> it.painted(color); is TextBox -> it.with(color = color); is Table -> it.painted(color); is Tape -> it.painted(color); is Scheme -> it.painted(color); else -> it }

fun InkView.deleteSelection() {
    val s = selection ?: return
    drop(); selection = null; outline = null
    doc.edit(s.page, s.page.items.filterNot { it.id in s.ids }); onChanged(s.page, s.items)
}

/** Ответ калькулятора [key] теперь такой: [items]. Новый — отдельным шагом отмены, пересчитанный отменяется вместе с правкой примера. */
internal fun InkView.answer(page: DocPage, key: UUID, items: List<InkItem>, fresh: Boolean) {
    val now = page.content ?: return; val next = now.with(now.items.filterNot { it.place.group == key } + items)
    if (fresh) doc.edit(page, next) else doc.extend(page, next)
}
/** Поместится ли на листе. */
internal fun InkView.fits(page: DocPage, area: Box) = doc.canvas || area.left > 0 && area.right < page.info.width - 4 && area.top > 0 && area.bottom < page.info.height

/** Копия рядом. */
fun InkView.copySelection() {
    drop()
    val s = selection ?: return
    val copies = regrouped(s.items).map { it.moved(24f, 24f) }
    add(s.page, copies)
    selection = Selection(s.page, copies)
}

fun InkView.group() { val one = UUID.randomUUID(); val apart = selection?.grouped == true; replace { it.at(it.place.copy(group = if (apart) null else one)) } }

/** Закреплённое не выделяется и не стирается, пока его не открепят. */
fun InkView.lock() { replace { it.at(it.place.copy(locked = true)) }; selection = null; onNote("Закреплено: не сдвинется и не сотрётся. Открепить: «Ещё»") }
fun InkView.unlockAll(page: DocPage) = doc.edit(page, page.items.map { if (it.place.locked) it.at(it.place.copy(locked = false)) else it })
fun InkView.toLayer(layer: Int) = replace { it.at(it.place.copy(layer = layer)) }

/** Поставить [new] на место [old] и оставить выделенным. */
private fun InkView.swap(old: InkItem, new: InkItem) {
    drop()
    val s = selection ?: return
    selection = Selection(s.page, s.items.map { if (it.id == old.id) new else it })
    doc.edit(s.page, s.page.items.map { if (it.id == old.id) new else it })
}

/** Показать только часть картинки; на листе она остаётся на своём месте и в том же масштабе. */
fun InkView.crop(old: Picture, crop: Box) {
    val f = old.frame; val w = f.width / old.crop.width; val h = f.height / old.crop.height
    val du = (crop.cx - old.crop.cx) * w; val dv = (crop.cy - old.crop.cy) * h; val c = cos(f.angle); val s = sin(f.angle)
    swap(old, old.cropped(Frame(f.cx + du * c - dv * s, f.cy + du * s + dv * c, crop.width * w, crop.height * h, f.angle), crop))
}

fun InkView.retable(old: Table, cells: List<List<String>>, widths: List<Float>, head: Boolean) =
    swap(old, Tables.fit(cells, widths, old.size, old.color, head, old.frame).copy(place = old.place))

/** Сгладить написанное заново: по тому, как шла рука. */
fun InkView.steady(steady: Steady) = replace { (it as? InkStroke)?.steadied(steady) ?: it }
val InkView.steadyable get() = selection?.items?.any { it is InkStroke && it.raw != null && !it.shape } == true

/** Что обведено: картинка вместе с тем, что под ней, и какое место листа на ней. */
class Cut(val page: DocPage, val picture: Bitmap, val area: Box, val ids: Set<UUID>, val strokes: List<InkStroke> = emptyList())

fun InkView.selectionPicture(): Cut? {
    val s = selection ?: return null
    val box = s.box.grown(16f)
    val area = if (doc.canvas) box else Box(maxOf(0f, box.left), maxOf(0f, box.top), minOf(s.page.info.width, box.right), minOf(s.page.info.height, box.bottom))
    val content = s.page.content ?: return null
    val shown = if (s.page.info.pdfPage != null) content else content.with(s.items)
    return Cut(s.page, painter.picture(s.page.info, shown, s.page.picture, doc.canvas, 1400, area), area, s.ids, s.items.filterIsInstance<InkStroke>())
}

/** Открытый лист и место под тем, что на нём написано, — у чистого листа сверху. null — лист ещё не открылся. */
fun InkView.free(): Pair<DocPage, Box>? {
    val page = doc.pages.getOrNull(if (doc.canvas) 0 else openSheet)?.takeIf { it.content != null } ?: return null
    val seen = if (doc.canvas) Box(ux(page, 0f), uy(page, topInset.toFloat()), ux(page, width.toFloat()), uy(page, height.toFloat())) else Box(0f, 0f, page.info.width, page.info.height)
    val last = page.items.filter { it.bounds.touches(seen) }.box()
    val left = maxOf(last?.left ?: 0f, seen.left + if (doc.canvas) seen.width * .12f else 46f); val low = last?.bottom?.coerceAtMost(seen.bottom) ?: (seen.top + if (doc.canvas) seen.height * .12f else 46f)
    return page to Box(left, low, left + 460f, low)
}

// ------------------------------------------------------------ проверка решения

/**
 * Открытый лист, когда ничего не обвели: до последней написанной строки, чтобы буквы были крупнее. У черновика — то, что видно
 * на экране. Прошлые пометки агента не попадают: он принял бы их за написанное. null — смотреть не на что.
 */
fun InkView.sheetPicture(): Cut? { finish(); return doc.pages.getOrNull(if (doc.canvas) 0 else openSheet)?.let(::pictured) }

/** То же для листа [page], не прерывая того, кто сейчас пишет. */
internal fun InkView.pictured(page: DocPage): Cut? {
    val content = page.content ?: return null
    val notes = content.layers.filter { it.name == CHECKED || it.name == COMPARED }.mapTo(HashSet()) { it.id }
    val items = content.items.filter { content.layer(it).id !in notes }
    val written = items.box()
    if (written == null && page.info.pdfPage == null) return null
    val area = if (doc.canvas) {
        val seen = Box(ux(page, 0f), uy(page, topInset.toFloat()), ux(page, width.toFloat()), uy(page, height.toFloat()))
        val near = items.filter { it.bounds.touches(seen) }.box() ?: return null
        near.grown(24f).let { Box(maxOf(it.left, seen.left), maxOf(it.top, seen.top), minOf(it.right, seen.right), minOf(it.bottom, seen.bottom)) }
    } else Box(0f, 0f, page.info.width, if (page.info.pdfPage != null) page.info.height else ((written?.bottom ?: 0f) + 48f).coerceIn(page.info.height / 4, page.info.height))
    return Cut(page, painter.picture(page.info, content.with(items), page.picture, doc.canvas, SHEET, area), area, items.mapTo(HashSet()) { it.id }, items.filterIsInstance<InkStroke>())
}
/** Ширина картинки листа для агента. */
private const val SHEET = 1_400

private const val CHECKED = "Проверка"
private const val COMPARED = "Сравнение"
private const val RED = 0xFFC33F38.toInt()
private const val GREEN = 0xFF2F9A58.toInt()
private const val BLUE = 0xFF2E93D1.toInt()

/** Пометка проверки: место на листе, верно ли, что сказать. */
class Mark(val box: Box, val ok: Boolean, val note: String)

/** То же содержимое, но слой с этим именем — новый: прошлые пометки больше не нужны. */
private fun Content.marked(name: String, items: (Place) -> List<InkItem>): Content {
    val old = layers.firstOrNull { it.name == name }; val layer = Layer.new(name)
    val kept = if (old == null) this.items else this.items.filterNot { layer(it).id == old.id }
    return with(kept + items(Place(layer.id, born = System.currentTimeMillis(), by = By.Machine)), layers.filter { it !== old } + layer)
}

/** Места сравнения двух решений — рамками с номерами: зелёная — стало лучше, красная — хуже. */
fun InkView.number(first: DocPage, a: List<Triple<Box, Int, String>>, second: DocPage, b: List<Triple<Box, Int, String>>) {
    fun items(all: List<Triple<Box, Int, String>>, place: Place) = all.flatMap { (box, n, kind) ->
        val g = box.grown(5f); val color = when (kind) { "better" -> GREEN; "worse" -> RED; else -> BLUE }; val size = settings.textSize * .9f
        listOf(InkStroke.figure(PenKind.Pen, color, 2.4f, floatArrayOf(g.left, g.top, g.right, g.top, g.right, g.bottom, g.left, g.bottom, g.left, g.top), place),
            TextBox("**$n**", size, color, Frame(g.left - size * .7f, g.top + size * .5f, size * 1.4f, size * 1.4f), place = place))
    }
    select(null)
    if (first === second) first.content?.let { doc.edit(first, it.marked(COMPARED) { place -> items(a + b, place) }) }
    else doc.edit(listOf(first to a, second to b).mapNotNull { (page, all) -> page.content?.let { page to it.marked(COMPARED) { place -> items(all, place) } } })
}

/** Проверка решения — отдельным слоем поверх: посмотрел и скрыл или удалил одним нажатием. */
fun InkView.mark(page: DocPage, marks: List<Mark>) {
    val content = page.content ?: return
    select(null)
    doc.edit(page, content.marked(CHECKED) { place -> marks.flatMap { mark(page, it, place) } })
}

private fun InkView.mark(page: DocPage, m: Mark, place: Place): List<InkItem> {
    fun line(vararg xy: Float, color: Int) = InkStroke.figure(PenKind.Pen, color, 2.6f, xy, place)
    val b = m.box.grown(7f)
    if (m.ok) return listOf(line(b.right + 6, b.cy, b.right + 13, b.cy + 8, b.right + 27, b.cy - 11, color = GREEN))
    // Замечание — справа от ошибки, а если там край листа — под ней.
    val size = settings.textSize * .86f
    val beside = doc.canvas || page.info.width - b.right > 190f
    val width = RichText.width(m.note, size, if (beside && !doc.canvas) minOf(320f, page.info.width - b.right - 24f) else 360f)
    val height = RichText.height(m.note, size, width)
    val left = if (beside) b.right + 14 else b.left.coerceAtMost(page.info.width - width - 16f); val top = if (beside) b.cy - height / 2 else b.bottom + 6
    return listOfNotNull(line(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom, b.left, b.top, color = RED),
        if (m.note.isBlank()) null else TextBox(m.note, size, RED, Frame(left + width / 2, top + height / 2, width, height), place = place))
}

// ------------------------------------------------------------ график

fun InkView.insertGraph(curves: List<Graph.Curve>, params: List<Graph.Param>, span: Span, near: Box? = null, on: DocPage? = null) {
    val size = if (near == null) null else 460f to 320f
    if (size != null && on != null && on.content != null) {
        // Рядом с обведённой формулой: справа, а не поместился — под ней.
        select(null)
        val (w, h) = size; val x = if (doc.canvas || near!!.right + w + 40 < on.info.width) near!!.right + 30 + w / 2 else near.left.coerceAtMost(on.info.width - w - 20f).coerceAtLeast(20f) + w / 2
        val y = if (x - w / 2 > near.right) near.cy.coerceAtLeast(h / 2 + 20) else near.bottom + 30 + h / 2
        val item = Graph(curves, params, span, Frame(x, y, w, h), place(on))
        add(on, listOf(item)); grasp(on, listOf(item))
    } else insert { page, x, y, wide, high -> val w = minOf(wide, 520f, high * 1.4f); listOf(Graph(curves, params, span, Frame(x, y, w, w * .7f), place(page))) }
}

/** Другие числа или формулы: пока тянут ползунок, это один шаг отмены. */
fun InkView.regraph(old: Graph, new: Graph) {
    val s = selection ?: return; val content = s.page.content ?: return
    selection = Selection(s.page, s.items.map { if (it.id == old.id) new else it })
    doc.edit(s.page, content.with(content.items.map { if (it.id == old.id) new else it }), "graph")
}

// ------------------------------------------------------------ схема

/** Начисто вместо нарисованного от руки (или рядом, если [replace] пусто). */
fun InkView.insertScheme(scheme: Scheme, on: DocPage, replace: Set<UUID> = emptySet()) {
    val item = scheme.copy(place = place(on))
    select(null)
    doc.edit(on, on.items.filterNot { it.id in replace } + item)
    grasp(on, listOf(item))
}
fun InkView.newScheme() = insert { page, x, y, _, _ ->
    listOf(Schemes.lay(listOf(Schemes.Block("1", "Начало", Scheme.Shape.Round, x, y - 90), Schemes.Block("2", "Шаг", Scheme.Shape.Rect, x, y), Schemes.Block("3", "Верно?", Scheme.Shape.Diamond, x, y + 110)),
        listOf(Scheme.Link("1", "2"), Scheme.Link("2", "3")), settings.textSize, InkStroke.INK_COLOR).copy(place = place(page)))
}
fun InkView.rescheme(old: Scheme, new: Scheme) = swap(old, new)

// ------------------------------------------------------------ моим почерком

/** Написать почерком человека: на этом листе — под тем, что уже есть, дальше — на следующих. Буквы выводит стилус ([Stage]). */
fun InkView.writeByHand(notes: List<Note>, hand: Hand, look: Scribe.Look, seed: Int) {
    finish()
    val first = pageAt(width / 2f, (height + topInset) / 2f)?.takeIf { it.content != null } ?: doc.pages.firstOrNull { it.content != null } ?: return
    if (!writable(first)) return
    select(null); stage.open()
    try { handwritten(first, if (doc.canvas) null else first.items.box()?.bottom, notes, hand, look, seed, System.currentTimeMillis()) } finally { stage.end() }
}

/** Где кончилось письмо: лист, место на нём и время последней линии. */
internal class Written(val page: DocPage, val area: Box, val until: Long)

/** То же для дела, которое уже идёт на сцене: с листа [first], ниже [used]; [born] — когда начато. null — писать нечего. */
internal fun InkView.handwritten(first: DocPage, used: Float?, notes: List<Note>, hand: Hand, look: Scribe.Look, seed: Int, born: Long): Written? {
    val free = ArrayList<DocPage>()
    fun place(page: DocPage, top: Float?): Pages.Place {
        val style = page.content?.style ?: PageStyle.PLAIN; val rule = PagePainter.step(page.info.paper, style)
        // По линейке — на каждой строке, по клетке — через клетку; крупному почерку нужно больше.
        var step = when (page.info.paper) { Paper.Lines -> rule; Paper.Blank -> look.height * 2.7f; else -> rule * 2 }
        while (step < look.height * 1.9f) step += rule
        if (doc.canvas) {
            val x = ux(page, width * .12f)
            val y = top?.plus(look.height * 1.5f) ?: uy(page, topInset + (height - topInset) * .2f)
            return Pages.Place(x, x + minOf(width / scale * .76f, 900f), Math.ceil(y / rule.toDouble()).toFloat() * rule, Float.MAX_VALUE, step)
        }
        val (left, right) = band(page); val low = page.info.height - 40f
        val from = maxOf(top ?: 0f, if (page.info.paper == Paper.Lines) rule * 2 else 46f)
        return Pages.Place(left, right, Math.ceil((from + look.height * 1.5f) / rule.toDouble()).toFloat() * rule - rule * .12f, low, step)
    }
    val heads = Scribe(hand, look.copy(height = look.height * 1.25f, color = if (look.color == InkStroke.INK_COLOR) 0xFF1F5FBF.toInt() else look.color), seed + 1)
    val laid = Pages(Scribe(hand, look, seed), heads, look.height).lay(notes) { n ->
        if (n == 0) free += first else {
            // Следующий чистый лист, а нет — новый такой же.
            val next = doc.pages.getOrNull(doc.pages.indexOf(free.last()) + 1)?.takeIf { it.content != null && it.items.isEmpty() && it.info.pdfPage == null }
            free += next ?: stage.sheet(free.last(), settings.paper)
        }
        place(free[n], if (n == 0) used?.plus(12f) else null)
    }
    // Время — как если бы писали подряд: по нему конспект потом и проигрывается.
    var clock = born; var last: Written? = null
    laid.forEachIndexed { i, strokes ->
        val area = strokes.box()?.grown(12f) ?: return@forEachIndexed; val page = free[i]; val layer = page.layer
        stage.aim(page, area)
        stage.add(page, strokes.map { s -> clock += (if (s.count > 1) s.time(s.count - 1).toLong() else 0L) + 45; s.at(Place(layer, born = clock, by = By.Machine)) })
        last = Written(page, area, clock)
    }
    return last
}

// ------------------------------------------------------------ место для рисунка

/** Где на листе пишут: от поля до правого края, а на черновике — от левого края экрана. */
internal fun InkView.band(page: DocPage): Pair<Float, Float> {
    if (doc.canvas) return ux(page, width * .12f).let { it to it + minOf(width / scale * .76f, 900f) }
    val margin = page.content?.style?.margin ?: 0f
    return (if (margin > 0) margin + 16f else 46f) to page.info.width - 36f
}
/** Сколько на чистом листе помещается по высоте. */
internal fun InkView.tall(page: DocPage) = if (doc.canvas) 1_400f else page.info.height - 46f - FOOT

/**
 * Где на листе [first] нарисовать [wide] × [high]: сразу под [near] (о чём говорили), если там пусто, иначе под последним написанным, а не
 * помещается — на следующем чистом листе или на новом ([make]; null — новый пока не нужен). [low] — докуда листы уже обещаны тому, что рисуется.
 */
internal fun InkView.spot(first: DocPage, wide: Float, high: Float, near: Cut?, low: Map<DocPage, Float>, make: ((DocPage) -> DocPage)?): Pair<DocPage, Box>? {
    fun at(page: DocPage, top: Float): Box { val (a, b) = band(page); val left = maxOf(a, (a + b - wide) / 2); return Box(left, top, left + wide, top + high) }
    if (doc.canvas) return first to at(first, low[first]?.plus(APART) ?: free()?.second?.let { it.bottom + if (first.items.isEmpty()) 0f else APART } ?: 0f)
    fun fits(page: DocPage, box: Box) = box.bottom <= page.info.height - FOOT
    if (near != null && near.page === first && first !in low) at(first, near.area.bottom + APART).let { under -> if (fits(first, under) && first.items.none { it.id !in near.ids && it.bounds.touches(under) }) return first to under }
    var last = first
    for (page in doc.pages.drop(doc.pages.indexOf(first))) {
        // Дальше открытого — только чистые листы подряд и те, где уже рисуем: чужое не раздвигаем.
        if (page !== first && (page.info.pdfPage != null || page !in low && (page.content == null || page.items.isNotEmpty()))) break
        last = page
        if (page.info.pdfPage != null) continue
        val used = listOfNotNull(page.items.box()?.bottom, low[page]).maxOrNull(); val box = at(page, used?.plus(APART) ?: 46f)
        if (fits(page, box)) return page to box
    }
    return make?.invoke(last)?.let { it to at(it, 46f) }
}
private const val APART = 34f
private const val FOOT = 36f
