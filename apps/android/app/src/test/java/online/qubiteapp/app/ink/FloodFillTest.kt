package online.qubiteapp.app.ink

import kotlin.math.abs
import online.qubiteapp.app.ink.engine.FloodFill
import online.qubiteapp.app.ink.engine.thin
import online.qubiteapp.app.ink.model.InkGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloodFillTest {
    private val side = 100
    /** Рамка 20…80 толщиной 3 точки, со щелью сверху шириной [hole]. */
    private fun frame(hole: Int) = BooleanArray(side * side) { val x = it % side; val y = it / side
        val edge = x in 20..80 && y in 20..80 && !(x in 23..77 && y in 23..77)
        edge && !(y < 23 && x in 50 until 50 + hole)
    }
    private fun area(rings: List<FloatArray>) = abs(rings.sumOf { r -> (0 until r.size / 2).sumOf { i -> val j = (i + 1) % (r.size / 2); (r[i * 2] * r[j * 2 + 1] - r[j * 2] * r[i * 2 + 1]).toDouble() } } / 2)

    @Test fun fillsUpToTheLines() {
        val rings = FloodFill(side, side, frame(0)).fill(50, 50, 0, open = true).rings!!
        assertEquals(1, rings.size)
        // Внутри 55×55, и заливка на две точки заходит под линию.
        assertTrue("площадь ${area(rings)}", area(rings) in 3_350.0..3_500.0)
        assertTrue(InkGeometry.within(rings, 50f, 50f) && !InkGeometry.within(rings, 10f, 10f))
    }

    @Test fun smallGapsAreClosed() {
        assertEquals(FloodFill.Miss.Open, FloodFill(side, side, frame(6)).fill(50, 50, 0, open = true).miss)
        val rings = FloodFill(side, side, frame(6)).fill(50, 50, 4, open = true).rings!!
        assertTrue("площадь ${area(rings)}", area(rings) in 3_300.0..3_600.0)
        assertEquals(FloodFill.Miss.Open, FloodFill(side, side, frame(30)).fill(50, 50, 4, open = true).miss)
    }

    /** Клетка меньше самой щели: утолщённые стены закрывают её целиком, но красится она, а не всё вокруг. */
    @Test fun tinyCellIsFilledInsideNotOutside() {
        val cell = BooleanArray(side * side) { val x = it % side; val y = it / side; x in 20..30 && y in 20..30 && !(x in 23..27 && y in 23..27) }
        for (open in listOf(true, false)) {
            val rings = FloodFill(side, side, cell).fill(25, 25, 4, open).rings!!
            assertTrue(InkGeometry.within(rings, 25f, 25f) && !InkGeometry.within(rings, 15f, 25f))
        }
    }

    /** Клин с острым углом (снимок владельца 29.12.2026): щели закрываются, но и кончик не остаётся пустым; за щелью и у соседей пусто. */
    @Test fun sharpCornerIsFilledToTheTip() {
        // Стороны клина сходятся в точке (90, 50) под углом около 20°, слева стенка; рядом — отдельная узкая щёлка.
        fun wedge(hole: Boolean) = BooleanArray(side * side) { val x = it % side; val y = it / side; val half = (90 - x) * .18f; val off = abs(y - 50).toFloat()
            x in 10..92 && off in half..half + 3f || x in 8..10 && off <= half + 3 && !(hole && off < 3) || x in 20..60 && (y == 90 || y == 93) || (x == 20 || x == 60) && y in 90..93 }
        for (hole in listOf(false, true)) {
            val rings = FloodFill(side, side, wedge(hole)).fill(30, 50, 5, open = true).rings!!
            for (x in listOf(30f, 60f, 75f, 82f)) assertTrue("щель $hole, x $x", InkGeometry.within(rings, x, 50.5f))
            assertTrue("снаружи пусто", !InkGeometry.within(rings, 97f, 50f) && !InkGeometry.within(rings, 60f, 70f) && !InkGeometry.within(rings, 2f, 50f))
            assertTrue("чужая щёлка пуста", !InkGeometry.within(rings, 40f, 91.5f))
        }
    }

    /** Тонкая диагональная стена толщиной 1 точку: при заливке с допуском щели краска не вылезает наружу. */
    @Test fun thinDiagonalWallDoesNotLeak() {
        val diamond = BooleanArray(side * side) { val x = it % side; val y = it / side; abs(x - 50) + abs(y - 50) == 20 }
        val rings = FloodFill(side, side, diamond).fill(50, 50, 4, open = true).rings!!
        assertTrue(InkGeometry.within(rings, 50f, 50f))
        assertTrue("вылезло за левый верх", !InkGeometry.within(rings, 39f, 39f))
        assertTrue("вылезло за правый низ", !InkGeometry.within(rings, 61f, 61f))
        assertTrue("вылезло за верх", !InkGeometry.within(rings, 50f, 28f))
        assertTrue("вылезло за право", !InkGeometry.within(rings, 72f, 50f))
    }

    @Test fun islandsStayEmptyAndPageEdgeIsAWall() {
        val island = frame(0).also { m -> for (y in 45..55) for (x in 45..55) m[y * side + x] = true }
        val rings = FloodFill(side, side, island).fill(30, 30, 0, open = true).rings!!
        assertEquals(2, rings.size)
        assertTrue(!InkGeometry.within(rings, 50f, 50f) && InkGeometry.within(rings, 30f, 30f))
        // У листа есть край: незамкнутое заливается до него.
        val outside = FloodFill(side, side, frame(0)).fill(5, 5, 0, open = false)
        assertNull(outside.miss)
    }

    @Test fun thinningKeepsTheCurve() {
        val n = 400
        val circle = FloatArray(n * 2) { val a = it / 2 * 2 * Math.PI / n; (if (it % 2 == 0) Math.cos(a) else Math.sin(a)).toFloat() * 20f }
        val copy = circle.copyOf()
        val kept = thin(copy)
        assertTrue("осталось $kept", kept in 20..150)
        // Любая исходная точка — почти на новой линии.
        for (i in 0 until n) assertTrue((1 until kept).minOf { InkGeometry.toSegment(circle[i * 2], circle[i * 2 + 1], copy[it * 2 - 2], copy[it * 2 - 1], copy[it * 2], copy[it * 2 + 1]) } < .05f)
    }
}
