package online.qubiteapp.app.ui

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import online.qubiteapp.app.R

/**
 * Заголовок раздела точками, как `DotText` на сайте: буквы Tiny5 раскладываются на клетки, клетка — квадратик со
 * скруглением. [pitch] — шаг точки: 5,6 на планшете, 4,4 на телефоне (DESIGN_SYSTEM §1.2).
 */
@Composable
fun DotTitle(text: String, color: Color, pitch: Dp, modifier: Modifier = Modifier) {
    val resources = LocalContext.current.resources
    val cells = remember(text) {
        // Пиксель шрифта — 4×4 точки холста: смотрим в середину каждого.
        val paint = Paint().apply { typeface = resources.getFont(R.font.tiny5); textSize = 8f * CELL }
        val columns = (paint.measureText(text) / CELL).toInt() + 2
        val picture = Bitmap.createBitmap(columns * CELL, 12 * CELL, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(picture).drawText(text, 0f, 9f * CELL, paint)
        val found = ArrayList<Pair<Int, Int>>()
        for (y in 0 until 12) for (x in 0 until columns) if (picture.getPixel(x * CELL + 2, y * CELL + 2) ushr 24 > 140) found += x to y
        val top = found.minOfOrNull { it.second } ?: 0
        found.map { it.first to it.second - top }
    }
    val wide = (cells.maxOfOrNull { it.first } ?: 0) + 1; val high = (cells.maxOfOrNull { it.second } ?: 0) + 1
    Canvas(modifier.size(pitch * wide, pitch * high).semantics { contentDescription = text; heading() }) {
        val step = pitch.toPx(); val side = step * .92f
        for ((x, y) in cells) drawRoundRect(color, Offset(x * step, y * step), Size(side, side), CornerRadius(side / 4))
    }
}

private const val CELL = 4
val WidePitch = 5.6.dp
val NarrowPitch = 4.4.dp
