package online.qubiteapp.app.ink

import java.util.UUID
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.steadied
import online.qubiteapp.app.ink.math.Span
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.tight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правки уже нарисованного не портят его. */
class EditsTest {
    /** Волна с нажимом .8, написанная через [steady]. */
    private fun wave(steady: Steady): InkStroke {
        val pen = PenStabilizer().apply { reset(steady); for (i in 0..80) add(i * 4f, 30 * sin(i * .15f), .8f, i * 8f); finish() }
        return InkStroke(PenKind.Pen, 0, 3f, pen.line.copyOf(pen.count * 4), raw = FloatArray(pen.count * 2) { if (it % 2 == 0) pen.handX(it / 2) else pen.handY(it / 2) }, press = pen.hand())
    }

    @Test fun smoothingAgainRemembersTheRealPressure() {
        val thin = Steady.CALM.copy(taper = .6f); val first = wave(thin); val edge = first.pressure(0)
        var again = first; repeat(5) { again = again.steadied(thin) }
        assertEquals("концы не тают с каждым разом", edge, again.pressure(0), .01f)
        val whole = again.steadied(Steady.CALM.copy(taper = 0f, pressure = 0f))
        for (i in 0 until whole.count) assertEquals("без тонких концов нажим прежний", .8f, whole.pressure(i), .01f)
    }

    @Test fun mergedLayersLookTheSame() {
        val low = Layer(1, "Низ"); val top = Layer(2, "Верх", opacity = .2f); val line = wave(Steady.CALM)
        fun area(x: Float, layer: Int) = Area(5, .5f, listOf(floatArrayOf(x, 0f, x + 9, 0f, x + 9, 9f)), place = Place(layer))
        fun page(top: Layer, vararg extra: InkItem) = Content(listOf(line.at(Place(1)), line.at(Place(2)), area(-900f, 2)) + extra, listOf(low, top))
        val one = page(top).merged(top, low)!!
        assertEquals(listOf(low), one.layers); assertEquals(setOf(1), one.items.map { it.place.layer }.toSet())
        assertEquals(listOf(1f, .2f, .1f), one.items.map { if (it is Area) it.opacity else (it as InkStroke).opacity })
        val text = TextBox("слово", 20f, 0, Frame(0f, -900f, 90f, 30f), place = Place(2))
        assertNull("у текста своей прозрачности нет", page(top, text).merged(top, low))
        assertNotNull("слои одинаковые — можно", page(top.copy(opacity = 1f), text).merged(top.copy(opacity = 1f), low))
        assertNull("скрытое не показываем", page(top.copy(visible = false)).merged(top.copy(visible = false), low))
        // Полупрозрачный слой гаснет разом: пересечённые линии по одной стали бы темнее.
        assertNull("линии пересекаются", page(top, line.moved(3f, 0f).at(Place(2))).merged(top, low))
        val pale = low.copy(opacity = .5f); assertNull("и на нижнем слое тоже", Content(listOf(line.at(Place(1)), line.moved(3f, 0f).at(Place(1)), area(-900f, 2)), listOf(pale, top.copy(opacity = 1f))).merged(top.copy(opacity = 1f), pale))
        val both = Content(listOf(line.at(Place(1)), line.moved(3f, 0f).at(Place(1)), text, area(-900f, 2)), listOf(pale, top.copy(opacity = .5f))).merged(top.copy(opacity = .5f), pale)!!
        assertEquals("одинаковые и врозь — слой гаснет, как гас", listOf(pale), both.layers)
        // Заливка в слое — под линиями: верхняя ушла бы под то, что закрывает.
        val cover = Area(5, 1f, listOf(floatArrayOf(-2_000f, -2_000f, 2_000f, -2_000f, 2_000f, 2_000f, -2_000f, 2_000f)), place = Place(2)); val solid = top.copy(opacity = 1f)
        assertNull("закрытое не вылезает", Content(listOf(line.at(Place(1)), cover), listOf(low, solid)).merged(solid, low))
        // Нижнюю линию нарисовали позже верхней — она всё равно под ней.
        val late = Content(listOf(line.painted(7).at(Place(2)), line.painted(8).at(Place(1))), listOf(low, solid)).merged(solid, low)!!; assertEquals(listOf(8, 7), late.items.map { (it as InkStroke).color })
    }

    /** Карандаш боком в несколько раз шире себя: рамка, ластик и перерисовка знают об этом. */
    @Test fun leanedPencilIsAsWideAsItLooks() {
        val points = FloatArray(20 * 4) { val i = it / 4; when (it % 4) { 0 -> i * 10f; 1 -> 0f; 2 -> 1f; else -> i * 10f } }
        val straight = InkStroke(PenKind.Pencil, 0, 10f, points); val leaned = InkStroke(PenKind.Pencil, 0, 10f, points, lean = floatArrayOf(0f, 1f, 190f, 1f))
        assertEquals(10f, straight.bounds.bottom, .01f); assertTrue("рамка: ${leaned.bounds.bottom}", leaned.bounds.bottom > 45f); assertEquals("сама линия та же", straight.tight, leaned.tight)
        assertTrue("ластик задел край", InkGeometry.hit(leaned, 90f, 40f, 100f, 40f, 2f)); assertFalse(InkGeometry.hit(straight, 90f, 40f, 100f, 40f, 2f))
    }

    /** Ластик и лассо видят заливку так же, как глаз: по всему пути ластика и по внешнему краю, а не по числу точек. */
    @Test fun fillsAreTouchedWhereTheyAre() {
        val strip = Area(1, 1f, listOf(floatArrayOf(20f, 0f, 30f, 0f, 30f, 100f, 20f, 100f)))
        assertTrue("прошли насквозь", InkGeometry.hit(strip, 10f, 50f, 40f, 50f, 2f)); assertTrue("задели краем", InkGeometry.hit(strip, 34f, 10f, 34f, 60f, 5f)); assertTrue("мимо", !InkGeometry.hit(strip, 40f, 10f, 40f, 60f, 5f))
        val hole = FloatArray(120) { val a = it / 2 * 2 * Math.PI / 60; (50 + 15 * if (it % 2 == 0) Math.cos(a) else Math.sin(a)).toFloat() }
        val sheet = Area(1, 1f, listOf(floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f), hole))
        fun loop(r: Float) = FloatArray(80) { val a = it / 2 * 2 * Math.PI / 40; (50 + r * if (it % 2 == 0) Math.cos(a) else Math.sin(a)).toFloat() }
        assertTrue("обвели дырку — фон не при чём", InkGeometry.inside(listOf(sheet), loop(22f)).isEmpty()); assertEquals("обвели всё", listOf(sheet), InkGeometry.inside(listOf(sheet), loop(90f)))
        assertTrue("в дырке заливки нет", !InkGeometry.hit(sheet, 48f, 50f, 52f, 50f, 1f))
        val text = TextBox("слово", 20f, 0, Frame(50f, 50f, 10f, 40f)); assertTrue("быстрое движение через узкий предмет", InkGeometry.hit(text, 0f, 50f, 100f, 50f, 1f)); assertTrue(!InkGeometry.hit(text, 0f, 90f, 100f, 90f, 1f))
    }

    /** Под пальцем — то, что видно сверху: решает порядок слоёв, а не то, что нарисовали позже. */
    @Test fun topmostIsWhatIsSeen() {
        val square = listOf(floatArrayOf(0f, 0f, 9f, 0f, 9f, 9f)); val blue = Area(1, 1f, square, place = Place(2)); val red = Area(2, 1f, square, place = Place(1)); val hidden = Area(3, 1f, square, place = Place(3))
        val page = Content(listOf(blue, red, hidden), listOf(Layer(1, "Низ"), Layer(2, "Верх"), Layer(3, "Скрытый", visible = false)))
        assertEquals(blue, page.stack.last()); assertEquals(listOf(red, blue), page.stack)
    }

    /** Повернули штрих «Пером» — поворачивается и вытянутый кончик, отразили — кончик наклонён в другую сторону; ручка круглая. */
    @Test fun nibTurnsWithTheStroke() {
        val quarter = (Math.PI / 2).toFloat()
        fun dot(pen: PenKind) = InkStroke(pen, 0, 10f, floatArrayOf(50f, 50f, .5f, 0f))
        val turned = dot(PenKind.Fountain).turned(Turn.around(50f, 50f, 1f, quarter / 2)); assertEquals(quarter / 2, turned.nib, 1e-4f)
        assertEquals("пол-оборота — тот же кончик", 0f, dot(PenKind.Fountain).turned(Turn.around(50f, 50f, 1f, quarter * 2)).nib, 1e-4f); assertEquals(0f, dot(PenKind.Fountain).turned(Turn.move(5f, 5f)).nib, 0f)
        assertEquals(0f, dot(PenKind.Pen).turned(Turn.around(50f, 50f, 1f, quarter / 2)).nib, 0f)
        val tip = PenKind.Fountain.tip!!; val mirrored = dot(PenKind.Fountain).mapped({ x, _ -> 100 - x }, { _, y -> y }); val same = mirrored.nib + tip + tip
        assertEquals("в зеркале угол с другим знаком", 0.0, Math.sin(same.toDouble()), 1e-4)
        val back = InkCodec.decode(InkCodec.encode(Content(listOf(turned)))).items.single() as InkStroke; assertEquals("угол сохраняется", turned.nib, back.nib, 0f)
    }

    /** Живая карточка узнаёт новое, оставаясь тем же предметом: из двух верна та, что узнала позже, — на каком бы планшете ни сливали. */
    @Test fun newerCardWinsWhenTwoSheetsMeet() {
        val id = UUID.randomUUID()
        fun sheet(title: String, at: Long) = Content(listOf(Card("u", title, "", "", false, Frame(0f, 0f, 200f, 60f), Place(), id, Mate(Mate.Kind.Task, "t", "a", at = at))))
        val old = sheet("Было", 1); val new = sheet("Стало", 2)
        for ((mine, theirs) in listOf(old to new, new to old)) {
            assertEquals("Стало", (InkMerge.merge(setOf(id), mine, theirs).items.single() as Card).title)
            assertEquals("Стало", (InkMerge.over(mine, theirs, emptySet(), emptySet(), ours = true).items.single() as Card).title)
        }
    }

    /** Подписи графика стоят под рамкой: они — тоже он, но ровняют и двигают его по самой рамке. */
    @Test fun graphIsLargerThanItsFrame() {
        val graph = Graph(listOf(Graph.Curve("y = a·x", 0), Graph.Curve("y = x", 0)), listOf(Graph.Param("a", 1.0, 0.0, 5.0)), Span(-5.0, 5.0, -5.0, 5.0), Frame(300f, 200f, 460f, 320f))
        assertEquals(graph.frame.box, graph.tight)
        val rows = graph.em * 1.1f * 3
        assertTrue("${graph.bounds}", graph.bounds.bottom > graph.frame.box.bottom + rows && graph.bounds.top < graph.frame.box.top)
        // Повёрнутый на четверть — подписи сбоку.
        val turned = Graph(graph.curves, graph.params, graph.span, graph.frame.copy(angle = (Math.PI / 2).toFloat()))
        assertTrue("${turned.bounds}", turned.bounds.left < turned.frame.box.left - rows)
    }
}
