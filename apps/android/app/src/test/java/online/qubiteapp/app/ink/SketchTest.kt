package online.qubiteapp.app.ink

import kotlin.math.hypot
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.tight
import online.qubiteapp.app.ink.stage.Shape
import online.qubiteapp.app.ink.stage.Sketch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Рисунок Нейта: фигуры с мольберта становятся настоящими линиями листа. */
class SketchTest {
    private val sketch = Sketch(100f, 200f, .8f, Sketch.place(0, born = 1_000), null) { text, size -> text.length * size * .5f to size * 1.2f }
    private fun shape(json: String) = Shape.of(JSONObject(json))!!

    @Test fun linesBecomeStrokes() {
        val line = sketch.items(shape("""{"k":"path","p":[0,0,100,0,200,0,300,0,400,0],"w":5,"c":"blue"}""")).single() as InkStroke
        assertEquals(100f, line.x(0), .01f); assertEquals(420f, line.x(line.count - 1), .01f); assertEquals(200f, line.y(2), .01f); assertEquals(0xFF2E93D1.toInt(), line.color); assertEquals(By.Machine, line.place.by)
        // Рука разгоняется и тормозит: середину пути проходит быстрее, чем края.
        val step = (1 until line.count).map { line.time(it) - line.time(it - 1) }; assertTrue("$step", step.first() > step[1] && step.last() > step[step.size - 2]); assertEquals(0f, line.time(0), 0f)
        assertTrue("длинную линию ведут не дольше секунды", line.time(line.count - 1) in 60f..800f)
        assertNull(Shape.of(JSONObject("""{"k":"spiral"}"""))); assertEquals("незнакомый цвет — чернила", InkStroke.INK_COLOR, Shape.color("бирюзовый")); assertEquals(0xFFAA5500.toInt(), Shape.color("#aa5500"))
    }

    @Test fun closedShapeIsFilledAfterItsLine() {
        val items = sketch.items(shape("""{"k":"path","p":[0,0,100,0,100,100,0,100,0,0],"z":true,"f":"yellow"}"""))
        assertTrue(items[0] is InkStroke && items[1] is Area); val fill = items[1] as Area; assertEquals(80f, fill.bounds.width, .01f); assertTrue(fill.opacity < .3f); assertTrue(items[0].place.born < fill.place.born); assertEquals(items[0].place.group, fill.place.group)
        assertTrue("открытую линию не заливают", sketch.items(shape("""{"k":"path","p":[0,0,100,0,100,100],"f":"red"}""")).single() is InkStroke)
    }

    @Test fun dashesAreSeparateStrokes() {
        val items = sketch.items(shape("""{"k":"path","p":[0,0,120,0,240,0],"d":true}""")).filterIsInstance<InkStroke>()
        assertEquals(10, items.size); for (s in items) assertTrue(hypot(s.x(s.count - 1) - s.x(0), s.y(s.count - 1) - s.y(0)) <= 13 * .8f + .1f)
        assertEquals(192f, items.box()!!.grown(-4 * .8f * 1.1f).width, 9f)
    }

    /** Подпись стоит, где просили, и за край рисунка не уходит. */
    @Test fun wordsStayOnTheSheet() {
        fun words(x: Int, anchor: String, side: String = "") = sketch.items(shape("""{"k":"text","x":$x,"y":100,"s":"сила тяжести","z":40,"a":"$anchor","v":"$side"}""")).single() as TextBox
        val middle = words(500, "middle"); assertEquals(100 + 500 * .8f, middle.tight.cx, .1f); assertEquals(200 + 80f, middle.tight.cy, .1f); assertEquals(32f, middle.size, .01f)
        assertTrue("слева от точки", words(500, "end", "left").tight.right < 500f); assertTrue("под точкой", words(500, "middle", "down").tight.cy > middle.tight.cy)
        assertTrue(words(980, "start", "right").tight.right <= 100 + 992 * .8f + .1f); assertTrue(words(10, "end", "left").tight.left >= 100 + 8 * .8f - .1f)
    }
}
