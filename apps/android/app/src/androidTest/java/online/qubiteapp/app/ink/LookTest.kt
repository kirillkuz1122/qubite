package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.PI
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.InkShapes
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.view.PagePainter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Как линии выглядят на листе, когда перо уже подняли: то же самое, что было под пером. */
@RunWith(AndroidJUnit4::class)
class LookTest {
    private fun stroke(pen: PenKind, size: Float, n: Int, press: (Float) -> Float) =
        InkStroke(pen, 0xFF000000.toInt(), size, FloatArray(n * 4) { val i = it / 4; when (it % 4) { 0 -> 20f + i * 5f; 1 -> 50f; 2 -> press(i / (n - 1f).coerceAtLeast(1f)); else -> i * 8f } })
    private fun draw(s: InkStroke, painter: PagePainter = PagePainter()): Bitmap = painter.cutout(listOf(s), Box(0f, 0f, 340f, 100f), 2f, dark = false)
    /** Самая плотная точка линии в этом месте. */
    private fun Bitmap.dense(x: Float) = (0 until height).maxOf { getPixel((x * 2).toInt(), it) ushr 24 }

    /** Нажали сильнее — темнее: и у начала, и у конца той же линии, без ступенек и без следов вокруг. */
    @Test fun pencilDarkensWithPressure() {
        val line = stroke(PenKind.Pencil, 12f, 60) { .1f + .85f * it }; val picture = draw(line)
        val soft = picture.dense(50f); val middle = picture.dense(165f); val hard = picture.dense(290f)
        assertTrue("слабо $soft, средне $middle, сильно $hard", soft * 1.3 < middle && middle * 1.2 < hard)
        for ((x, y) in listOf(165f to 4f, 165f to 96f, 5f to 50f, 335f to 50f)) assertEquals("вокруг чисто: $x, $y", 0, picture.getPixel((x * 2).toInt(), (y * 2).toInt()) ushr 24)
        // Издалека линия рисуется проще, но не чернее.
        val far = PagePainter().cutout(listOf(stroke(PenKind.Pencil, 3f, 60) { .5f }), Box(0f, 0f, 340f, 100f), .5f, dark = false)
        assertTrue((0 until far.height).maxOf { far.getPixel(80, it) ushr 24 } <= Brushes.pale(stroke(PenKind.Pencil, 3f, 60) { .5f }) * 255 + 3)
        // В PDF плавной плотности нет — одна, средняя, но линия на месте.
        val flat = draw(line, PagePainter().apply { vector = true }); assertEquals(flat.dense(60f).toDouble(), flat.dense(280f).toDouble(), 6.0); assertTrue(flat.dense(165f) > 40)
        assertTrue("карандаш, которым заливают, — стена", PagePainter().walls(Content(listOf(stroke(PenKind.Pencil, 12f, 60) { .02f })), Box(0f, 0f, 340f, 100f), 1f).mask.any { it })
    }

    /** Повернули точку, поставленную «Пером», — повернулся и её вытянутый контур. */
    @Test fun nibTurnsWithTheStroke() {
        fun size(s: InkStroke) = RectF().also { r -> InkShapes[s].coats[0].path.computeBounds(r, true) }
        val dot = InkStroke(PenKind.Fountain, 0xFF000000.toInt(), 40f, floatArrayOf(100f, 100f, .5f, 0f)); val was = size(dot)
        val now = size(dot.turned(Turn.around(100f, 100f, 1f, PI.toFloat() / 2)))
        assertTrue("кончик вытянут: $was", was.height() > was.width() * 1.15f); assertEquals("лёг набок: $now", was.height(), now.width(), 1.5f); assertEquals(was.width(), now.height(), 1.5f)
        // Линию тоже: ширина поперёк остаётся той же, что была.
        val line = stroke(PenKind.Fountain, 20f, 40) { .5f }; val a = size(line); val b = size(line.turned(Turn.around(a.centerX(), a.centerY(), 1f, PI.toFloat() / 2)))
        assertEquals("толщина линии прежняя", a.height(), b.width(), 1.5f); assertEquals(a.width(), b.height(), 1.5f)
    }
}
