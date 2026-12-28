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
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.tight
import org.junit.Assert.assertEquals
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
        fun page(top: Layer, vararg extra: InkItem) = Content(listOf(line.at(Place(1)), line.at(Place(2)), Area(5, .5f, listOf(floatArrayOf(0f, 0f, 9f, 0f, 9f, 9f)), place = Place(2))) + extra, listOf(low, top))
        val one = page(top).merged(top, low)!!
        assertEquals(listOf(low), one.layers); assertEquals(setOf(1), one.items.map { it.place.layer }.toSet())
        assertEquals(listOf(1f, .2f, .1f), one.items.map { if (it is Area) it.opacity else (it as InkStroke).opacity })
        val text = TextBox("слово", 20f, 0, Frame(0f, 0f, 90f, 30f), place = Place(2))
        assertNull("у текста своей прозрачности нет", page(top, text).merged(top, low))
        assertNotNull("слои одинаковые — можно", page(top.copy(opacity = 1f), text).merged(top.copy(opacity = 1f), low))
        assertNull("скрытое не показываем", page(top.copy(visible = false)).merged(top.copy(visible = false), low))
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
