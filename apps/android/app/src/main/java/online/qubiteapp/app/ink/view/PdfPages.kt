package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import online.qubiteapp.app.ink.model.Box

/** Страницы исходного PDF картинками. Системный рендерер держит открытой одну страницу, поэтому всё под замком. */
class PdfPages(file: File) : AutoCloseable {
    private val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try { PdfRenderer(descriptor) } catch (error: Exception) { descriptor.close(); throw IOException("PDF не открывается", error) }
    private var closed = false

    @get:Synchronized val count get() = renderer.pageCount

    /** Высота страницы, если её ширина — [width]. */
    @Synchronized fun height(index: Int, width: Float): Float = renderer.openPage(index).use { width * it.height / it.width.coerceAtLeast(1) }

    @Synchronized fun picture(index: Int, pixels: Int): Bitmap? {
        if (closed || index !in 0 until renderer.pageCount) return null
        return renderer.openPage(index).use { page ->
            val height = (pixels.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceIn(1, 6_000)
            Bitmap.createBitmap(pixels, height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
                page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    /**
     * Кусок страницы [area] (единицы листа шириной [width]) в масштабе [scale]: рисуется начисто, поэтому при любом увеличении
     * буквы резкие.
     */
    @Synchronized fun region(index: Int, area: Box, width: Float, scale: Float): Bitmap? {
        if (closed || index !in 0 until renderer.pageCount || area.width <= 0 || area.height <= 0) return null
        return renderer.openPage(index).use { page ->
            val k = width * scale / page.width.coerceAtLeast(1)
            Bitmap.createBitmap(ceil(area.width * scale).toInt().coerceAtLeast(1), ceil(area.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
                page.render(it, null, Matrix().apply { setScale(k, k); postTranslate(-area.left * scale, -area.top * scale) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    @Synchronized override fun close() { if (!closed) { closed = true; renderer.close(); descriptor.close() } }
}
