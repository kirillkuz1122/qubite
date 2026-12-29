package online.qubiteapp.app.ink

import kotlin.math.abs
import online.qubiteapp.app.ink.model.Flow
import online.qubiteapp.app.ink.model.Scheme.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Схемы Нейта: запись модели — в блоки и стрелки, а блоки — по местам. */
class FlowTest {
    private val words = """
        ```mermaid
        flowchart TD
        A[Имя прилагательное] --> B{Какой разряд?}
        B -->|чей? чья?| C[Притяжательные]
        B --> D["Качественные (степень)"]; B --> E[Относительные]
        D --> F[красивее, легче] & G(краткая форма)
        C --- H((мамин))
        %% замечание
        ```
    """.trimIndent()

    @Test fun mermaidIsRead() {
        val flow = Flow.read(words)!!; val by = flow.blocks.associateBy { it.id }
        assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H"), flow.blocks.map { it.id })
        assertEquals("Качественные (степень)", by.getValue("D").text); assertEquals(Shape.Diamond, by.getValue("B").shape); assertEquals(Shape.Round, by.getValue("G").shape); assertEquals(Shape.Circle, by.getValue("H").shape)
        assertEquals("чей? чья?", flow.links.single { it.to == "C" }.text); assertEquals("черта без стрелки", false, flow.links.single { it.to == "H" }.arrow); assertEquals(7, flow.links.size)
        assertEquals("подпись внутри стрелки", "делим", Flow.read("F -- делим --> a")!!.links.single().text)
        assertNull(Flow.read("")); assertNull(Flow.read("flowchart TD\n%% пусто"))
    }

    private fun sizes(flow: Flow, wide: Float = 120f) = flow.blocks.map { wide to 44f }
    /** Блоки не налезают друг на друга, а стрелки ведут вперёд. */
    private fun check(flow: Flow, spots: List<Flow.Spot>, sizes: List<Pair<Float, Float>>) {
        for (i in spots.indices) for (j in 0 until i) assertTrue("${flow.blocks[i].text} и ${flow.blocks[j].text}", abs(spots[i].x - spots[j].x) >= (sizes[i].first + sizes[j].first) / 2 || abs(spots[i].y - spots[j].y) >= (sizes[i].second + sizes[j].second) / 2)
    }

    @Test fun treeStandsUnderItsRoot() {
        val flow = Flow.read(words)!!; val sizes = sizes(flow); val spots = flow.lay(sizes, 900f)!!; val at = flow.blocks.map { it.id }.zip(spots).toMap()
        check(flow, spots, sizes)
        assertTrue("сверху вниз", at.getValue("A").y < at.getValue("B").y && at.getValue("B").y < at.getValue("C").y && at.getValue("D").y < at.getValue("F").y)
        assertEquals("братья в ряд", at.getValue("C").y, at.getValue("E").y, .01f); assertEquals("родитель — над детьми", (at.getValue("F").x + at.getValue("G").x) / 2, at.getValue("D").x, .5f)
        assertTrue(spots.zip(sizes).all { (p, s) -> p.x - s.first / 2 > -1 && p.x + s.first / 2 < 901 })
    }

    @Test fun wideTreeTurnsAside() {
        val flow = Flow.read("A[Корень] --> " + (1..9).joinToString(" & ") { "B$it[лист $it]" })!!; val sizes = sizes(flow); val spots = flow.lay(sizes, 900f)!!
        check(flow, spots, sizes); assertTrue("слева направо", spots[0].x < spots[1].x && abs(spots[1].x - spots[9].x) < 1)
        assertNull("никак не помещается", flow.lay(sizes(flow, 500f), 900f)); assertNotNull(flow.lay(sizes(flow, 80f), 900f))
    }

    @Test fun loopsAndMergesAreFine() {
        val flow = Flow.read("A[Читаю] --> B{Понял?}\nB -->|нет| A\nB -->|да| C[Решаю]\nA --> C\nX[Отдельно]")!!; val sizes = sizes(flow); val spots = flow.lay(sizes, 900f)!!
        check(flow, spots, sizes); assertTrue("длинный путь важнее короткого", spots[2].y > spots[1].y); assertEquals(4, flow.blocks.size)
    }
}
