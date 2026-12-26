/*
 * Кисти: формы пера и отклик на нажим взяты из Folio (https://github.com/allient/folio, JetpackInkEngine.kt),
 * Copyright Allient, Apache License 2.0. Изменено: свои единицы листа, набор из четырёх кистей, цвет «чернила».
 */
package online.qubiteapp.app.ink.engine

import android.annotation.SuppressLint
import android.util.LruCache
import androidx.ink.brush.Brush
import androidx.ink.brush.BrushBehavior
import androidx.ink.brush.BrushCoat
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.BrushPaint
import androidx.ink.brush.BrushTip
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.brush.behavior.SourceNode
import androidx.ink.brush.behavior.TargetNode
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind

object Brushes {
    const val LIGHT_PAPER = 0xFFFFFCF6.toInt()
    const val DARK_PAPER = 0xFF1B1916.toInt()
    private const val DARK_INK = 0xFF1F1A17.toInt()
    private const val LIGHT_INK = 0xFFF3EDE3.toInt()

    /** «Чернила» — под цвет бумаги; остальные цвета как есть. */
    fun visible(color: Int, darkPaper: Boolean) = if (color != InkStroke.INK_COLOR) color else if (darkPaper) LIGHT_INK else DARK_INK

    /** Маркер просвечивает: под ним должно быть видно текст. */
    fun ink(pen: PenKind, color: Int, darkPaper: Boolean, opacity: Float = 1f): Int =
        faded(visible(color, darkPaper), if (pen == PenKind.Highlighter) .4f * opacity else opacity)
    fun faded(color: Int, opacity: Float) = if (opacity >= 1f) color else color and 0xFFFFFF or ((opacity.coerceIn(0f, 1f) * (color ushr 24)).toInt() shl 24)

    /** Два слоя карандаша: насколько просвечивает каждый. */
    val PENCIL_COATS = listOf(.55f, .42f)

    private data class Key(val pen: PenKind, val color: Int, val size: Float)
    private val brushes = object : LruCache<Key, Brush>(64) {}

    fun of(pen: PenKind, color: Int, size: Float, darkPaper: Boolean, opacity: Float = 1f): Brush {
        val key = Key(pen, ink(pen, color, darkPaper, opacity), size)
        return brushes[key] ?: Brush.createWithColorIntArgb(
            family = if (pen == PenKind.Highlighter) StockBrushes.highlighter(version = StockBrushes.HighlighterVersion.V1) else families.getValue(pen),
            colorIntArgb = key.color, size = size.coerceAtLeast(.1f), epsilon = .1f,
        ).also { brushes.put(key, it) }
    }

    private fun pressure(target: TargetNode.Target, low: Float, high: Float) = BrushBehavior(listOf(TargetNode(
        target = target, targetModifierRangeStart = low, targetModifierRangeEnd = high,
        input = SourceNode(SourceNode.Source.NORMALIZED_PRESSURE, 0f, 1f),
    )))

    private val families: Map<PenKind, BrushFamily> by lazy {
        val model = StockBrushes.pressurePen(StockBrushes.PressurePenVersion.V1).inputModel
        mapOf(
            PenKind.Pen to BrushFamily(
                tip = BrushTip(behaviors = listOf(pressure(TargetNode.Target.SIZE_MULTIPLIER, .45f, 1.35f))),
                inputModel = model, developerComment = "Qubite: ручка"),
            PenKind.Fountain to BrushFamily(
                tip = BrushTip(scaleX = .55f, scaleY = 1.35f, rotationDegrees = -35f,
                    behaviors = listOf(pressure(TargetNode.Target.SIZE_MULTIPLIER, .3f, 1.65f))),
                inputModel = model, developerComment = "Qubite: перо"),
            PenKind.Pencil to BrushFamily(
                coats = listOf(
                    BrushCoat(
                        tip = BrushTip(scaleX = 1.1f, scaleY = .72f, rotationDegrees = -22f, behaviors = listOf(
                            pressure(TargetNode.Target.SIZE_MULTIPLIER, .24f, 1.25f), pressure(TargetNode.Target.OPACITY_MULTIPLIER, .35f, .9f))),
                        paint = BrushPaint(colorFunctions = listOf(BrushPaint.ColorFunction.OpacityMultiplier(PENCIL_COATS[0])))),
                    BrushCoat(
                        tip = BrushTip(scaleX = .53f, scaleY = .42f, rotationDegrees = -22f, particleGapDistanceScale = .42f, behaviors = listOf(
                            pressure(TargetNode.Target.SIZE_MULTIPLIER, .32f, 1.45f), pressure(TargetNode.Target.OPACITY_MULTIPLIER, .3f, 1f))),
                        paint = BrushPaint(colorFunctions = listOf(BrushPaint.ColorFunction.OpacityMultiplier(PENCIL_COATS[1])))),
                ), inputModel = model, developerComment = "Qubite: карандаш"),
        )
    }

    /**
     * Рисует живой штрих там, где нет быстрого слоя. Контуром, а не android.graphics.Mesh: на ранних сборках Android 14 сетка
     * роняет приложение внутри hwui (нашли в Folio на MNP1095).
     */
    @SuppressLint("RestrictedApi")
    fun renderer(): CanvasStrokeRenderer = CanvasStrokeRenderer.create(forcePathRendering = true)

    fun MutableStrokeInputBatch.point(x: Float, y: Float, pressure: Float, millis: Long) =
        add(InputToolType.STYLUS, x, y, millis, pressure = pressure)

    /** Геометрия штриха: ~0,4 мс. Цвет здесь не важен: из неё берут только контур ([InkShapes]). */
    fun mesh(stroke: InkStroke): Stroke {
        val inputs = MutableStrokeInputBatch()
        var time = -1L
        for (i in 0 until stroke.count) {
            // Два одинаковых подряд замера движок не принимает.
            time = maxOf(time + 1, stroke.time(i).toLong())
            inputs.point(stroke.x(i), stroke.y(i), stroke.pressure(i), time)
        }
        return Stroke(of(stroke.pen, stroke.color, stroke.size, darkPaper = false), inputs)
    }
}
