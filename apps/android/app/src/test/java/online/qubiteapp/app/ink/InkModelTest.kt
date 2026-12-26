package online.qubiteapp.app.ink

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Turn
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InkModelTest {
    private fun line(vararg xy: Float, size: Float = 2f, place: Place = Place()) = InkStroke(PenKind.Pen, 0, size, FloatArray(xy.size / 2 * 4) {
        val i = it / 4
        when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 4f }
    }, place = place)
    private val square = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)

    @Test fun pageSurvivesSaving() {
        val top = Layer(7, "Пометки", visible = false, opacity = .5f, locked = true)
        val group = UUID.randomUUID()
        val written = line(-12.5f, 3.03f, 900.1f, 1400f, 12f, -7f, place = Place(7, group, true, 1_798_300_000_123))
        val items = listOf(
            InkStroke(PenKind.Fountain, 0x66FFE163, 24f, written.points, place = written.place, opacity = .4f, raw = floatArrayOf(-12f, 3f, 901f, 1399f, 13f, -8f), zoom = 1.7f),
            InkStroke(PenKind.Highlighter, 0x66FFE163, 24f, floatArrayOf(1f, 2f, 1f, 0f), shape = true),
            Area(0xFF2E93D1.toInt(), .6f, listOf(square, floatArrayOf(20f, 20f, 40f, 20f, 40f, 40f))),
        )
        val back = InkCodec.decode(InkCodec.encode(Content(items, Layer.START + top)))
        assertEquals(items.map { it.id }, back.items.map { it.id })
        assertEquals(Layer.START + top, back.layers)
        val first = back.items[0] as InkStroke
        assertEquals(written.place, first.place)
        assertEquals(PenKind.Fountain, first.pen)
        assertTrue(abs(first.opacity - .4f) < .01f && first.zoom == 1.7f && !first.shape)
        assertArrayEquals(written.points, first.points, .02f)
        assertArrayEquals((items[0] as InkStroke).raw, first.raw, .02f)
        assertTrue((back.items[1] as InkStroke).shape)
        assertArrayEquals(square, (back.items[2] as Area).rings[0], .02f)
        assertTrue(InkCodec.decode(InkCodec.encode(Content())).items.isEmpty())
    }

    /** Лист, сохранённый приложением 0.1: версия 1 без слоёв и вида предметов. */
    @Test fun oldPagesOpen() {
        val id = UUID.randomUUID(); val bytes = ByteArrayOutputStream()
        bytes.write("QINK".toByteArray()); bytes.write(1)
        DataOutputStream(GZIPOutputStream(bytes)).use { out ->
            out.writeByte(1)
            out.writeLong(id.mostSignificantBits); out.writeLong(id.leastSignificantBits)
            out.writeByte(PenKind.Pencil.code); out.writeByte(0); out.writeInt(0); out.writeFloat(4f)
            out.writeByte(2)
            // Две точки: (1, 2) и (3, 2) — разницами в 1/32, зигзагом.
            for ((dx, dy) in listOf(32 to 64, 64 to 0)) { for (v in listOf(dx, dy)) { val z = v * 2; if (z >= 128) { out.writeByte(z and 127 or 128); out.writeByte(z shr 7) } else out.writeByte(z) }; out.writeByte(128); out.writeByte(5) }
        }
        val page = InkCodec.decode(bytes.toByteArray())
        val stroke = page.items.single() as InkStroke
        assertEquals(id, stroke.id); assertEquals(Layer.START, page.layers); assertNull(stroke.raw)
        assertEquals(listOf(1f, 2f, 3f, 2f), listOf(stroke.x(0), stroke.y(0), stroke.x(1), stroke.y(1)))
    }

    /** Предмет из будущей версии не показываем, но и не теряем. */
    @Test fun unknownItemsAreKept() {
        val real = InkCodec.encode(Content(listOf(Area(1, 1f, listOf(square)))))
        val area = InkCodec.decode(real).items.single()
        val body = ByteArrayOutputStream().also { out -> DataOutputStream(out).run { writeLong(area.id.mostSignificantBits); writeLong(area.id.leastSignificantBits); writeByte(0); writeInt(0); writeLong(5); writeByte(77) } }.toByteArray()
        val page = InkCodec.decode(InkCodec.encode(Content(listOf(Foreign(200, body, area.id, Place(born = 5)), line(0f, 0f, 1f, 1f)))))
        val kept = page.items[0] as Foreign
        assertEquals(200, kept.type); assertArrayEquals(body, kept.bytes); assertEquals(area.id, kept.id)
        assertTrue(page.items[1] is InkStroke)
    }

    @Test fun damagedPageIsRefused() {
        assertThrows(IOException::class.java) { InkCodec.decode("не страница".toByteArray()) }
        val good = InkCodec.encode(Content(listOf(line(0f, 0f, 10f, 10f))))
        assertThrows(IOException::class.java) { InkCodec.decode(good.copyOf(good.size / 2)) }
        assertThrows(IOException::class.java) { InkCodec.decode(good.also { it[4] = 9 }) }
    }

    @Test fun editsFromTwoTabletsMeet() {
        val common = line(0f, 0f, 1f, 1f); val erasedHere = line(1f, 0f, 1f, 1f); val erasedThere = line(2f, 0f, 1f, 1f)
        val theirs = Layer(9, "Чужой слой"); val empty = Layer(10, "Пустой")
        val mine = line(3f, 0f, 1f, 1f); val other = line(4f, 0f, 1f, 1f, place = Place(9))
        val base = setOf(common.id, erasedHere.id, erasedThere.id)
        val merged = InkMerge.merge(base, Content(listOf(common, erasedThere, mine)), Content(listOf(common, erasedHere, other), Layer.START + theirs + empty))
        assertEquals(listOf(common, mine, other), merged.items)
        assertEquals(Layer.START + theirs, merged.layers)
    }

    @Test fun layersDecideWhatIsSeenAndFree() {
        val low = Layer.FIRST; val hidden = Layer(1, "Скрытый", visible = false); val stuck = Layer(2, "Закреплён", locked = true)
        val ink = line(0f, 0f, 1f, 1f); val fill = Area(1, 1f, listOf(square)); val marker = InkStroke(PenKind.Highlighter, 1, 20f, ink.points)
        val unseen = line(0f, 0f, 1f, 1f, place = Place(1)); val above = line(0f, 0f, 1f, 1f, place = Place(2)); val lost = line(0f, 0f, 1f, 1f, place = Place(99))
        val page = Content(listOf(ink, marker, fill, unseen, above, lost), Layer.START + hidden + stuck)
        // Заливка под маркером, маркер под чернилами; рисунок с пропавшего слоя — на первом.
        assertEquals(listOf(low to listOf(fill, marker, ink, lost), 2 to listOf(above)), page.order.map { (layer, items) -> layer.id to items })
        assertTrue(page.free(ink) && page.free(lost))
        assertFalse(page.free(unseen) || page.free(above) || page.free(ink.at(Place(locked = true))))
    }

    @Test fun eraserCutsTheMiddle() {
        val pieces = InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 5f)!!
        assertEquals(2, pieces.size)
        assertTrue(pieces[0].bounds.right < 50f && pieces[1].bounds.left > 50f)
        assertNull(InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, 30f, 60f, 30f, 5f))
        assertTrue(InkGeometry.hit(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 1f))
        val ring = Area(1, 1f, listOf(square, floatArrayOf(40f, 40f, 60f, 40f, 60f, 60f, 40f, 60f)))
        assertTrue(InkGeometry.hit(ring, 10f, 10f, 10f, 10f, 1f)); assertFalse(InkGeometry.hit(ring, 50f, 50f, 50f, 50f, 1f))
    }

    @Test fun lassoTakesWhatIsMostlyInside() {
        val inside = line(10f, 10f, 40f, 40f); val outside = line(90f, 90f, 200f, 200f); val across = line(30f, 30f, 300f, 30f)
        val loop = floatArrayOf(0f, 0f, 60f, 0f, 60f, 60f, 0f, 60f)
        assertEquals(listOf(inside), InkGeometry.inside(listOf(inside, outside, across), loop))
        assertEquals(1, InkGeometry.inside(listOf(Area(1, 1f, listOf(floatArrayOf(5f, 5f, 50f, 5f, 50f, 50f)))), loop).size)
    }

    @Test fun turningKeepsShapeAndSmoothing() {
        val turned = InkStroke(PenKind.Pen, 0, 2f, line(10f, 0f, 20f, 0f).points, raw = floatArrayOf(10f, 1f, 20f, 1f), zoom = 1.5f).turned(Turn.around(10f, 0f, 2f, PI.toFloat() / 2))
        assertArrayEquals(floatArrayOf(10f, 0f, 10f, 20f), turned.outline(), .001f)
        assertArrayEquals(floatArrayOf(8f, 0f, 8f, 20f), turned.raw, .001f)
        assertEquals(4f, turned.size, .001f)
        // Рука двигалась на столько же dp, поэтому сглаживание после увеличения не меняется.
        assertEquals(.75f, turned.zoom, .001f)
        val both = Turn.move(5f, 5f) * Turn.around(0f, 0f, 2f)
        assertEquals(25f, both.x(10f, 10f), .001f)
    }
}
