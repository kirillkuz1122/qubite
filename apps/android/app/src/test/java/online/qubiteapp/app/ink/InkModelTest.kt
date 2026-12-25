package online.qubiteapp.app.ink

import java.io.IOException
import kotlin.math.abs
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InkModelTest {
    private fun line(vararg xy: Float, size: Float = 2f) = InkStroke(PenKind.Pen, 0, size, FloatArray(xy.size / 2 * 4) {
        val i = it / 4
        when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 4f }
    })

    @Test fun pageSurvivesSaving() {
        val strokes = listOf(
            line(-12.5f, 3.03f, 900.1f, 1400f, 12f, -7f),
            InkStroke(PenKind.Highlighter, 0x66FFE163, 24f, floatArrayOf(1f, 2f, 1f, 0f), shape = true),
        )
        val back = InkCodec.decode(InkCodec.encode(strokes))
        assertEquals(strokes.map { it.id }, back.map { it.id })
        assertEquals(PenKind.Highlighter, back[1].pen)
        assertEquals(0x66FFE163, back[1].color)
        assertTrue(back[1].shape && !back[0].shape)
        for (i in strokes[0].points.indices) assertTrue(abs(strokes[0].points[i] - back[0].points[i]) < .02f)
        assertEquals(emptyList<InkStroke>(), InkCodec.decode(InkCodec.encode(emptyList())))
    }

    @Test fun damagedPageIsRefused() {
        assertThrows(IOException::class.java) { InkCodec.decode("не страница".toByteArray()) }
        val good = InkCodec.encode(listOf(line(0f, 0f, 10f, 10f)))
        assertThrows(IOException::class.java) { InkCodec.decode(good.copyOf(good.size / 2)) }
        assertThrows(IOException::class.java) { InkCodec.decode(good.also { it[4] = 9 }) }
    }

    @Test fun editsFromTwoTabletsMeet() {
        val common = line(0f, 0f, 1f, 1f); val erasedHere = line(1f, 0f, 1f, 1f); val erasedThere = line(2f, 0f, 1f, 1f)
        val mine = line(3f, 0f, 1f, 1f); val theirs = line(4f, 0f, 1f, 1f)
        val base = setOf(common.id, erasedHere.id, erasedThere.id)
        val merged = InkMerge.merge(base, listOf(common, erasedThere, mine), listOf(common, erasedHere, theirs))
        assertEquals(listOf(common, mine, theirs), merged)
    }

    @Test fun eraserCutsTheMiddle() {
        val pieces = InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 5f)!!
        assertEquals(2, pieces.size)
        assertTrue(pieces[0].bounds.right < 50f && pieces[1].bounds.left > 50f)
        assertNull(InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, 30f, 60f, 30f, 5f))
        assertTrue(InkGeometry.hit(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 1f))
    }

    @Test fun lassoTakesWhatIsMostlyInside() {
        val inside = line(10f, 10f, 40f, 40f); val outside = line(90f, 90f, 200f, 200f); val across = line(30f, 30f, 300f, 30f)
        val loop = floatArrayOf(0f, 0f, 60f, 0f, 60f, 60f, 0f, 60f)
        assertEquals(listOf(inside), InkGeometry.inside(listOf(inside, outside, across), loop))
    }
}
