package online.qubiteapp.app.ink

import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import online.qubiteapp.app.ink.engine.Rail
import online.qubiteapp.app.ink.engine.Rule
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.RuleOnScreen
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Snapper
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.engine.curveNodes
import online.qubiteapp.app.ink.engine.levelled
import online.qubiteapp.app.ink.engine.lines
import online.qubiteapp.app.ink.engine.spline
import online.qubiteapp.app.ink.engine.squared
import online.qubiteapp.app.ink.engine.twins
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.sync.WebPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Фигуры, прилипание, линейка и симметрия — без экрана. */
class DraftingTest {
    private fun figure(vararg xy: Float) = InkStroke.figure(PenKind.Pen, 0, 3f, xy, Place())

    @Test fun everyShapeFitsItsBoxAndIsClosed() {
        val at = floatArrayOf(100f, 50f, 300f, 170f)
        for (kind in ShapeKind.entries) {
            val lines = kind.lines(at, 3f)
            assertTrue("$kind", lines.isNotEmpty() && lines.all { it.size >= 4 && it.size % 2 == 0 && it.all(Float::isFinite) })
            val box = lines.map { Box.of(it)!! }.reduce(Box::union)
            assertTrue("$kind в рамке: $box", box.left >= 99f && box.right <= 301f && box.top >= 49f && box.bottom <= 171f)
            if (!kind.straight && kind != ShapeKind.Axes && kind != ShapeKind.Curve) lines.single().let { assertEquals("$kind замкнута", 0f, hypot(it[0] - it[it.size - 2], it[1] - it[it.size - 1]), .01f) }
        }
        // Тянули справа налево и вверх — та же рамка, а стрелка смотрит, куда тянули.
        assertEquals(Box.of(ShapeKind.Rect.lines(at, 3f)[0]), Box.of(ShapeKind.Rect.lines(floatArrayOf(300f, 170f, 100f, 50f), 3f)[0]))
        assertEquals(300f, ShapeKind.Arrow.lines(at, 3f)[1][2], .01f)
        assertTrue("пунктир из штрихов", ShapeKind.Dash.lines(at, 3f).size > 5)
        assertTrue("длинный пунктир не распадается на сотни", ShapeKind.Dash.lines(floatArrayOf(0f, 0f, 50_000f, 0f), 3f).size < 110)
        assertTrue(ShapeKind.Arrow.lines(floatArrayOf(5f, 5f, 5f, 5f), 3f).isEmpty())
    }

    @Test fun curveGoesThroughItsNodesSmoothly() {
        val nodes = floatArrayOf(0f, 0f, 100f, 80f, 200f, 0f, 300f, 90f)
        val curve = spline(nodes)
        for (i in 0 until 4) assertTrue("через узел $i", (0 until curve.size / 2).any { hypot(curve[it * 2] - nodes[i * 2], curve[it * 2 + 1] - nodes[i * 2 + 1]) < .5f })
        for (i in 2 until curve.size / 2) {
            val ax = curve[i * 2 - 2] - curve[i * 2 - 4]; val ay = curve[i * 2 - 1] - curve[i * 2 - 3]; val bx = curve[i * 2] - curve[i * 2 - 2]; val by = curve[i * 2 + 1] - curve[i * 2 - 1]
            assertTrue("без изломов в $i", (ax * bx + ay * by) / (hypot(ax, ay) * hypot(bx, by)) > .6f)
        }
    }

    @Test fun shakyCurveKeepsFewNodes() {
        val drawn = FloatArray(400) { val i = it / 2; if (it % 2 == 0) i * 3f else 100 * kotlin.math.sin(i / 30f) + 2 * kotlin.math.sin(i * 1.7f) }
        val nodes = curveNodes(drawn)
        assertTrue("узлов ${nodes.size / 2}", nodes.size / 2 in 4..14)
        assertEquals(drawn[0], nodes[0], .01f); assertEquals(drawn[398], nodes[nodes.size - 2], .01f)
        val curve = spline(nodes)
        val worst = (0 until 200).maxOf { i -> (0 until curve.size / 2).minOf { hypot(curve[it * 2] - drawn[i * 2], curve[it * 2 + 1] - drawn[i * 2 + 1]) } }
        assertTrue("форма прежняя, отклонение $worst", worst < 22f)
        // Почти замкнутая — замкнутая.
        val ring = FloatArray(202) { val a = it / 2 * 2 * PI.toFloat() / 101; if (it % 2 == 0) 100 * kotlin.math.cos(a) else 60 * kotlin.math.sin(a) }
        curveNodes(ring).let { assertEquals(it[0], it[it.size - 2], .01f); assertEquals(it[1], it[it.size - 1], .01f) }
    }

    @Test fun nearlyLevelBecomesLevel() {
        val (x, y) = levelled(0f, 0f, 100f, 3f); assertEquals(0f, y, .01f); assertEquals(hypot(100f, 3f), x, .01f)
        assertEquals(100f to 20f, levelled(0f, 0f, 100f, 20f))
        assertEquals(100f to 100f, squared(0f, 0f, 100f, 96f)); assertEquals(-100f to 100f, squared(0f, 0f, -97f, 100f)); assertEquals(100f to 60f, squared(0f, 0f, 100f, 60f))
    }

    @Test fun shapesStickToCornersMiddlesAndGrid() {
        val box = figure(100f, 100f, 300f, 100f, 300f, 200f, 100f, 200f, 100f, 100f)
        val hand = InkStroke(PenKind.Pen, 0, 3f, floatArrayOf(500f, 500f, .5f, 0f, 510f, 505f, .5f, 8f))
        val snaps = Snapper(Content(listOf(box, hand)), emptySet(), 0f, null)
        snaps.point(303f, 97f, 10f).let { assertTrue(it.exact); assertEquals(300f to 100f, it.x to it.y) }
        snaps.point(201f, 103f, 10f).let { assertTrue("середина стороны", it.exact); assertEquals(200f to 100f, it.x to it.y) }
        snaps.point(400f, 102f, 10f).let { assertEquals("выровнялась по верхнему краю", 100f, it.lineY); assertNull(it.lineX); assertEquals(400f to 100f, it.x to it.y) }
        snaps.point(500f, 500f, 10f).let { assertTrue("к почерку не прилипает", !it.exact && it.lineX == null) }
        val shift = snaps.box(Box(304f, 300f, 400f, 380f), 6f)
        assertEquals(-4f, shift.dx, .01f); assertEquals(300f, shift.lineX); assertEquals(0f, shift.dy, .01f)
        assertTrue("само себе не магнит", !Snapper(Content(listOf(box)), setOf(box.id), 0f, null).point(300f, 100f, 10f).exact)
        Snapper(Content(), emptySet<UUID>(), 25f, null).point(52f, 73f, 10f).let { assertEquals(50f to 75f, it.x to it.y) }
    }

    @Test fun rulerProtractorAndSquareGuideThePen() {
        val ruler = RuleOnScreen(Rule(RuleKind.Ruler, 0f, 0f, PI.toFloat() / 6), 100f, 100f, 1f)
        val rail = checkNotNull(ruler.rail(100f, 95f))
        for (i in 0..20) { val (x, y) = rail.put(120f + i * 10, 110f + i * 7); assertEquals("на краю", 0f, ruler.v(x, y), .01f) }
        assertNull("далеко от линейки пишется свободно", ruler.rail(100f, 0f))
        assertTrue(ruler.holds(ruler.x(50f, 30f), ruler.y(50f, 30f)) && !ruler.holds(ruler.x(50f, -30f), ruler.y(50f, -30f)))
        assertEquals(-30, ruler.rule.degrees)
        assertEquals("7,5 см", rail.label(0f, 0f, 75f, 0f, 1f))

        val arc = RuleOnScreen(Rule(RuleKind.Protractor, 0f, 0f), 0f, 0f, 1f)
        val ray = arc.rail(3f, -2f) as Rail.Ray
        val (x, y) = ray.put(100f, -100.9f)
        assertEquals("45°", ray.label(0f, 0f, x, y, 1f)); assertEquals(1f, -y / x, .001f)
        assertEquals("180°", ray.label(0f, 0f, -50f, 0f, 1f))
        val edge = arc.rail(0f, -RuleOnScreen.RADIUS - 5) as Rail.Arc
        edge.put(300f, -300f).let { (px, py) -> assertEquals(RuleOnScreen.RADIUS, hypot(px, py), .01f) }
        edge.put(400f, 60f).let { (px, py) -> assertEquals("за концом — сам конец", RuleOnScreen.RADIUS, px, .01f); assertEquals(0f, py, .01f) }

        for (kind in listOf(RuleKind.Even, RuleKind.Sharp)) {
            val square = RuleOnScreen(Rule(kind, 0f, 0f, .4f), 50f, 50f, 1f)
            val c = square.corners; val cx = (c[0] + c[2] + c[4]) / 3; val cy = (c[1] + c[3] + c[5]) / 3
            assertTrue(square.holds(square.x(cx, cy), square.y(cx, cy)))
            // Снаружи у каждой стороны — своя направляющая, и линия не выходит за угол.
            for (i in 0 until 3) {
                val ax = c[i * 2]; val ay = c[i * 2 + 1]; val bx = c[(i * 2 + 2) % 6]; val by = c[(i * 2 + 3) % 6]
                val along = checkNotNull(square.rail(square.x((ax + bx) / 2, (ay + by) / 2), square.y((ax + bx) / 2, (ay + by) / 2)))
                val (ex, ey) = along.put(square.x(ax + (bx - ax) * 5, ay + (by - ay) * 5), square.y(ax + (bx - ax) * 5, ay + (by - ay) * 5))
                assertEquals("сторона $i", 0f, hypot(ex - square.x(bx, by), ey - square.y(bx, by)), .1f)
            }
        }
        // Повернули вокруг точки: она на месте.
        val turned = Rule(RuleKind.Ruler, 10f, 0f).turned(0f, 0f, PI.toFloat() / 2)
        assertEquals(0f, turned.x, .001f); assertEquals(10f, turned.y, .001f)
    }

    @Test fun symmetryMirrorsAndTurns() {
        Symmetry.Sides.twins(100f, 50f).single().let { assertEquals(70f, it.x(130f, 80f), .001f); assertEquals(80f, it.y(130f, 80f), .001f) }
        Symmetry.Tops.twins(100f, 50f).single().let { assertEquals(130f, it.x(130f, 80f), .001f); assertEquals(20f, it.y(130f, 80f), .001f) }
        assertEquals(3, Symmetry.Four.twins(0f, 0f).map { it.x(10f, 5f) to it.y(10f, 5f) }.map { (x, y) -> Math.round(x) to Math.round(y) }.toSet().size)
        for (kind in listOf(Symmetry.Six to 5, Symmetry.Eight to 7)) kind.first.twins(3f, 4f).let { all -> assertEquals(kind.second, all.size); assertTrue(all.all { abs(hypot(it.x(13f, 4f) - 3, it.y(13f, 4f) - 4) - 10f) < .001f }) }
        val one = InkStroke(PenKind.Pen, 0, 3f, floatArrayOf(130f, 80f, .4f, 0f, 140f, 80f, .5f, 9f), raw = floatArrayOf(131f, 81f, 141f, 81f))
        val twin = Symmetry.Sides.twins(100f, 50f).single(); val two = one.mapped(twin::x, twin::y)
        assertEquals(listOf(70f, 60f, 69f, 81f), listOf(two.x(0), two.x(1), two.raw!![0], two.raw!![1])); assertEquals(.5f, two.pressure(1), 0f); assertTrue(two.id != one.id)
    }

    @Test fun linksAreRecognized() {
        assertEquals("https://youtu.be/dQw4w9WgXcQ", WebPage.url(" youtu.be/dQw4w9WgXcQ ").toString())
        assertNotNull(WebPage.url("https://ru.wikipedia.org/wiki/Закон_Ома"))
        for (bad in listOf("", "закон ома", "просто.", "file:///etc/passwd", "javascript:alert(1)")) assertNull(bad, WebPage.url(bad))
    }
}
