package online.qubiteapp.app.ink.view

import android.content.Context
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Typeface
import java.util.EnumMap
import online.qubiteapp.app.R
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind

/** Шрифт листа. [key] лежит в файле тетради, поэтому не меняется. */
enum class Face(val key: String, val title: String) {
    Plain("", "Обычный"), Soft("rubik", "Плотный"), Script("caveat", "Рукописный"), Brush("pacifico", "Кисть"), Machine("mono", "Машинка"), Dots("dots", "Точки");

    companion object { fun of(key: String) = entries.firstOrNull { it.key == key } ?: Plain }
}

/** Шрифты для печатного текста на листе — и для письма пером: программа обводит буквы по краю, и внутри они пустые. */
object Faces {
    private lateinit var app: Context
    private val types = EnumMap<Face, Typeface>(Face::class.java)
    private val outlines = EnumMap<Face, Hand>(Face::class.java)
    fun start(context: Context) { app = context.applicationContext }

    @Synchronized fun type(face: Face): Typeface = types.getOrPut(face) {
        when (face) {
            Face.Plain -> Typeface.SANS_SERIF
            Face.Soft, Face.Script, Face.Brush -> Typeface.createFromAsset(app.assets, "fonts/${face.key}.ttf")
            Face.Machine -> app.resources.getFont(R.font.fira_code)
            Face.Dots -> app.resources.getFont(R.font.tiny5)
        }
    }

    /** Буквы шрифта штрихами по контуру — «почерк», которым пишет [online.qubiteapp.app.ink.hand.Scribe]. Не с главного потока. */
    @Synchronized fun outline(face: Face): Hand = outlines.getOrPut(face) {
        // Обычному шрифту внутри тесно: контуром он пишется полужирным.
        val paint = Paint().apply { textSize = SIZE; typeface = if (face == Face.Plain) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else type(face) }
        Hand(Hand(SIGNS.filter { it == '.' || paint.hasGlyph(it.toString()) }.map { it to strokes(paint, it) }.filter { it.second.isNotEmpty() }, emptyList()).pieces, drawn = true)
    }

    private fun strokes(paint: Paint, sign: Char): List<InkStroke> {
        val path = Path().also { paint.getTextPath(sign.toString(), 0, 1, 0f, 0f, it) }; val measure = PathMeasure(path, false); val out = ArrayList<InkStroke>()
        do {
            val length = measure.length
            if (length < 1) continue
            val n = (length / STEP).toInt().coerceIn(6, 400); val at = FloatArray(2)
            out += InkStroke(PenKind.Pen, 0, 2f, FloatArray(n * InkStroke.STRIDE) { val i = it / 4; when (it % 4) { 0 -> { measure.getPosTan(length * i / (n - 1), at, null); at[0] }; 1 -> at[1]; 2 -> .5f; else -> i * 5f } })
        } while (measure.nextContour())
        return out
    }

    private const val SIZE = 80f
    private const val STEP = 2.5f
    private const val SIGNS = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяАБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯabcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.,:;!?()«»\"%№"
}
