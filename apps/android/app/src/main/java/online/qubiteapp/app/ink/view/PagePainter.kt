package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.ink.strokes.Stroke
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.box

/** Рисует лист: бумагу, страницу PDF, разлиновку и штрихи. Одинаково для экрана, картинки сайта и PDF. */
class PagePainter {
    private val renderer = Brushes.renderer()
    private val matrix = Matrix()
    private val fill = Paint()
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val neat = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }

    /**
     * [ox], [oy] — где на холсте левый верхний угол листа, [scale] — пикселей в единице листа, [area] — видимая часть
     * в единицах листа. [edges] — у листа есть края (не черновик).
     */
    fun page(
        canvas: Canvas, paper: Paper, width: Float, height: Float, picture: Bitmap?, strokes: List<InkStroke>, mesh: (InkStroke) -> Stroke,
        scale: Float, ox: Float, oy: Float, area: Box, dark: Boolean, edges: Boolean, skip: Set<UUID> = emptySet(),
    ) {
        canvas.save()
        canvas.translate(ox, oy); canvas.scale(scale, scale)
        fill.color = if (dark && picture == null) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER
        if (edges) { canvas.clipRect(0f, 0f, width, height); canvas.drawRect(0f, 0f, width, height, fill) }
        else canvas.drawRect(area.left, area.top, area.right, area.bottom, fill)
        if (picture != null) canvas.drawBitmap(picture, null, RectF(0f, 0f, width, height), photo)
        else rules(canvas, paper, if (edges) Box(maxOf(0f, area.left), maxOf(0f, area.top), minOf(width, area.right), minOf(height, area.bottom)) else area, scale, dark, height, edges)
        canvas.restore()
        // Маркер — под чернилами, как на бумаге.
        for (marker in listOf(true, false)) for (s in strokes)
            if ((s.pen == PenKind.Highlighter) == marker && s.id !in skip && s.bounds.touches(area)) stroke(canvas, s, mesh, scale, ox, oy, dark && picture == null)
    }

    /** Один штрих; [ox], [oy] и [scale] — как у [page]. */
    fun stroke(canvas: Canvas, s: InkStroke, mesh: (InkStroke) -> Stroke, scale: Float, ox: Float, oy: Float, dark: Boolean) {
        canvas.save()
        canvas.translate(ox, oy); canvas.scale(scale, scale)
        if (s.shape) {
            // Ровная фигура: углы должны остаться углами, а перо их скруглило бы.
            neat.color = Brushes.ink(s.pen, s.color, dark); neat.strokeWidth = s.size
            val path = Path()
            for (i in 0 until s.count) if (i == 0) path.moveTo(s.x(i), s.y(i)) else path.lineTo(s.x(i), s.y(i))
            canvas.drawPath(path, neat)
        } else {
            matrix.setScale(scale, scale); matrix.postTranslate(ox, oy)
            renderer.draw(canvas, mesh(s), matrix)
        }
        canvas.restore()
    }

    private fun rules(canvas: Canvas, paper: Paper, area: Box, scale: Float, dark: Boolean, height: Float, edges: Boolean) {
        if (paper == Paper.Blank || area.width <= 0 || area.height <= 0) return
        rule.color = if (dark) 0x24F3EDE3 else 0x2A3A6EA5
        rule.strokeWidth = maxOf(1f, 1f / scale)
        // Клетка 5 мм, строка 8 мм. На мелком масштабе черновика линии реже, иначе сплошная серость.
        var step = if (paper == Paper.Lines) 38.1f else 23.8f
        while (step * scale < 7f) step *= if (paper == Paper.Lines) 2f else 5f
        val rows = floor(area.top / step).toInt()..ceil(area.bottom / step).toInt()
        val columns = floor(area.left / step).toInt()..ceil(area.right / step).toInt()
        when (paper) {
            Paper.Dots -> {
                rule.color = if (dark) 0x4DF3EDE3 else 0x553A6EA5
                for (r in rows) for (c in columns) canvas.drawCircle(c * step, r * step, 1.3f, rule)
            }
            else -> {
                for (r in rows) if (!edges || (r > (if (paper == Paper.Lines) 2 else 0) && r * step < height)) canvas.drawLine(area.left, r * step, area.right, r * step, rule)
                if (paper == Paper.Grid) for (c in columns) canvas.drawLine(c * step, area.top, c * step, area.bottom, rule)
            }
        }
    }

    /** Картинка листа шириной [pixels]; у черновика — всё нарисованное с полями. Всегда на светлой бумаге. */
    fun picture(info: online.qubiteapp.app.ink.model.PageInfo, strokes: List<InkStroke>, background: Bitmap?, canvasKind: Boolean, pixels: Int, only: Box? = null): Bitmap {
        val area = only ?: if (canvasKind) (strokes.box() ?: Box(0f, 0f, 600f, 400f)).grown(40f) else Box(0f, 0f, info.width, info.height)
        val scale = minOf(pixels / area.width, 3f, MAX_SIDE / area.height, MAX_SIDE / area.width)
        val bitmap = Bitmap.createBitmap((area.width * scale).toInt().coerceAtLeast(1), (area.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val meshes = HashMap<UUID, Stroke>()
        page(Canvas(bitmap), info.paper, info.width, info.height, background, strokes, { meshes.getOrPut(it.id) { Brushes.mesh(it, false) } },
            scale, -area.left * scale, -area.top * scale, area, dark = false, edges = !canvasKind)
        return bitmap
    }

    private companion object { const val MAX_SIDE = 4096f }
}
