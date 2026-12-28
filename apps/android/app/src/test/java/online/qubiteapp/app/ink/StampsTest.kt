package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.Stamps
import org.junit.Assert.assertEquals
import org.junit.Test

/** Имя и полка рисунка живут в одной строке — названии слоя. */
class StampsTest {
    @Test fun labelSurvivesTheLayerName() {
        for (label in listOf(Stamps.Label("Физика", "Маятник"), Stamps.Label("Физика", ""), Stamps.Label("", "Маятник"), Stamps.Label("", "сила / масса")))
            assertEquals(label, Stamps.Label.of(Content(emptyList(), Layer.START.map { it.copy(name = label.text) })))
        assertEquals("без имени — слой зовётся как обычно", Stamps.Label(), Stamps.Label.of(Content(emptyList())))
    }
}
