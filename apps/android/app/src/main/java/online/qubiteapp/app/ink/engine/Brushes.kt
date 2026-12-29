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
import androidx.ink.strokes.StrokeInput
import kotlin.math.PI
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

    /** Слой карандаша: [ink] — насколько он плотен, [light]…[heavy] — какую долю этого оставляет нажим, от лёгкого до сильного. */
    class PencilCoat(val ink: Float, val light: Float, val heavy: Float)
    val PENCIL = listOf(PencilCoat(.75f, .35f, .9f), PencilCoat(.55f, .3f, 1f))

    private data class Key(val pen: PenKind, val color: Int, val size: Float)
    private val brushes = object : LruCache<Key, Brush>(64) {}

    fun of(pen: PenKind, color: Int, size: Float, darkPaper: Boolean, opacity: Float = 1f): Brush {
        val key = Key(pen, ink(pen, color, darkPaper, opacity), size)
        return brushes[key] ?: Brush.createWithColorIntArgb(
            family = if (pen == PenKind.Highlighter) StockBrushes.highlighter(version = StockBrushes.HighlighterVersion.V1) else families.getValue(pen),
            colorIntArgb = key.color, size = size.coerceAtLeast(.1f), epsilon = .1f,
        ).also { brushes.put(key, it) }
    }

    /** Карандаш наклонили — он штрихует боком грифеля: шире и светлее. До [UPRIGHT] пишут как обычно, с [FLAT] он лежит. */
    private fun lean(target: TargetNode.Target, flat: Float) = BrushBehavior(listOf(TargetNode(
        target = target, targetModifierRangeStart = 1f, targetModifierRangeEnd = flat,
        input = SourceNode(SourceNode.Source.TILT_IN_RADIANS, UPRIGHT, FLAT),
    )))
    private const val UPRIGHT = .82f
    private const val FLAT = 1.2f
    /** Наклонённый шире во столько раз. Движок не даёт кончику вырасти больше чем вдвое, поэтому сам кончик крупнее в [GROWN], а отклик на нажим мельче. */
    private const val WIDER = 4.5f
    private const val GROWN = 2.5f
    private const val LIGHTER = .5f

    /** Насколько карандаш лежит в точке [i]: 0 — пишут как обычно, 1 — боком грифеля. */
    private fun flat(s: InkStroke, i: Int) = s.lean?.let { ((leanAt(it, s.time(i)) * (PI.toFloat() / 2) - UPRIGHT) / (FLAT - UPRIGHT)).coerceIn(0f, 1f) } ?: 0f
    /** Плотность слоя карандаша [coat] в точке [i], 0…1: считается так же, как её считает движок, пока линию ведут. */
    fun density(s: InkStroke, coat: PencilCoat, i: Int) = (coat.ink * (coat.light + (coat.heavy - coat.light) * s.pressure(i)) * (1 - (1 - LIGHTER) * flat(s, i))).coerceIn(0f, 1f)
    /** Половина ширины следа карандаша в точке [i], с небольшим запасом. */
    fun reach(s: InkStroke, i: Int) = s.size * (.18f + .72f * s.pressure(i)) * (1 + (WIDER * 1.2f - 1) * flat(s, i)) + .6f
    /** Плотность карандаша вся разом: оба слоя, в среднем по линии. */
    fun pale(s: InkStroke): Float {
        if (s.count == 0) return 1f
        return 1 - PENCIL.fold(1f) { rest, coat -> rest * (1 - (0 until s.count).sumOf { density(s, coat, it).toDouble() }.toFloat() / s.count) }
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
                        tip = BrushTip(scaleX = 1.1f * GROWN, scaleY = .72f * GROWN, rotationDegrees = -22f, behaviors = listOf(
                            pressure(TargetNode.Target.SIZE_MULTIPLIER, .24f / GROWN, 1.25f / GROWN), pressure(TargetNode.Target.OPACITY_MULTIPLIER, PENCIL[0].light, PENCIL[0].heavy),
                            lean(TargetNode.Target.SIZE_MULTIPLIER, WIDER), lean(TargetNode.Target.OPACITY_MULTIPLIER, LIGHTER))),
                        paint = BrushPaint(colorFunctions = listOf(BrushPaint.ColorFunction.OpacityMultiplier(PENCIL[0].ink)))),
                    BrushCoat(
                        tip = BrushTip(scaleX = .53f * GROWN, scaleY = .42f * GROWN, rotationDegrees = -22f, particleGapDistanceScale = .42f, behaviors = listOf(
                            pressure(TargetNode.Target.SIZE_MULTIPLIER, .32f / GROWN, 1.45f / GROWN), pressure(TargetNode.Target.OPACITY_MULTIPLIER, PENCIL[1].light, PENCIL[1].heavy),
                            lean(TargetNode.Target.SIZE_MULTIPLIER, WIDER * 1.2f), lean(TargetNode.Target.OPACITY_MULTIPLIER, LIGHTER))),
                        paint = BrushPaint(colorFunctions = listOf(BrushPaint.ColorFunction.OpacityMultiplier(PENCIL[1].ink)))),
                ), inputModel = model, developerComment = "Qubite: карандаш"),
        )
    }

    /**
     * Рисует живой штрих там, где нет быстрого слоя. Контуром, а не android.graphics.Mesh: на ранних сборках Android 14 сетка
     * роняет приложение внутри hwui (нашли в Folio на MNP1095).
     */
    @SuppressLint("RestrictedApi")
    fun renderer(): CanvasStrokeRenderer = CanvasStrokeRenderer.create(forcePathRendering = true)

    /** [lean] — наклон 0…1; меньше нуля — его не записывали. В одной линии он есть либо у всех точек, либо ни у одной. */
    fun MutableStrokeInputBatch.point(x: Float, y: Float, pressure: Float, millis: Long, lean: Float = -1f) =
        add(InputToolType.STYLUS, x, y, millis, pressure = pressure, tiltRadians = tilt(lean))
    fun tilt(lean: Float) = if (lean < 0) StrokeInput.NO_TILT else lean * (PI.toFloat() / 2)

    /** Геометрия штриха: ~0,4 мс. Цвет здесь не важен: из неё берут только контур ([InkShapes]). */
    fun mesh(stroke: InkStroke): Stroke {
        val inputs = MutableStrokeInputBatch()
        var time = -1L
        for (i in 0 until stroke.count) {
            // Два одинаковых подряд замера движок не принимает.
            time = maxOf(time + 1, stroke.time(i).toLong())
            inputs.point(stroke.x(i), stroke.y(i), stroke.pressure(i), time, stroke.lean?.let { leanAt(it, stroke.time(i)) } ?: -1f)
        }
        return Stroke(of(stroke.pen, stroke.color, stroke.size, darkPaper = false), inputs)
    }
}
