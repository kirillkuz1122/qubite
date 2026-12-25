package online.qubiteapp.app.ink.screen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import androidx.ink.strokes.Stroke
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ink.view.PdfPages

/** Поделиться рисунком: PDF всей тетради или картинка листа. */
object Export {
    suspend fun pdf(context: Context, store: InkStore, id: String): File = withContext(Dispatchers.IO) {
        val book = store[id] ?: throw IOException("Рисунок не найден")
        val painter = PagePainter(); val document = PdfDocument()
        val source = if (book.pdf && store.pdf(id).exists()) PdfPages(store.pdf(id)) else null
        try {
            source.use {
                book.pages.forEachIndexed { i, page ->
                    val strokes = store.strokes(id, page.id) ?: return@forEachIndexed
                    val area = if (book.canvas) (strokes.box() ?: Box(0f, 0f, page.width, page.height)).grown(40f) else Box(0f, 0f, page.width, page.height)
                    // A4 в точках PDF — 595: столько же занимает лист шириной 1000.
                    val scale = .595f
                    val sheet = document.startPage(PdfDocument.PageInfo.Builder((area.width * scale).toInt().coerceAtLeast(1), (area.height * scale).toInt().coerceAtLeast(1), i + 1).create())
                    val meshes = HashMap<UUID, Stroke>()
                    painter.page(sheet.canvas, page.paper, page.width, page.height, page.pdfPage?.let { source?.picture(it, 1_800) }, strokes,
                        { meshes.getOrPut(it.id) { Brushes.mesh(it, false) } }, scale, -area.left * scale, -area.top * scale, area, dark = false, edges = !book.canvas)
                    document.finishPage(sheet)
                }
            }
            file(context, book.title, "pdf").also { out -> out.outputStream().use { document.writeTo(it) } }
        } finally { document.close() }
    }

    suspend fun picture(context: Context, store: InkStore, id: String, pageId: String): File = withContext(Dispatchers.IO) {
        val book = store[id] ?: throw IOException("Рисунок не найден")
        val page = book.pages.first { it.id == pageId }
        val strokes = store.strokes(id, pageId) ?: throw IOException("Лист не читается")
        val background = page.pdfPage?.let { index -> PdfPages(store.pdf(id)).use { it.picture(index, 2_000) } }
        val picture = PagePainter().picture(page, strokes, background, book.canvas, 2_400)
        file(context, book.title, "png").also { out -> out.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    private fun file(context: Context, title: String, kind: String): File {
        val folder = File(context.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        return File(folder, title.replace(Regex("[\\\\/:*?\"<>|\\n]"), " ").trim().take(80).ifEmpty { "Рисунок" } + ".$kind")
    }

    fun send(context: Context, file: File, type: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = android.content.ClipData.newRawUri(file.name, uri)
        context.startActivity(Intent.createChooser(intent, file.name))
    }
}
