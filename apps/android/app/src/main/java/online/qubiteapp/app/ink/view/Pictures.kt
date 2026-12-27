package online.qubiteapp.app.ink.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.util.UUID

/** Картинки тетради: каждая хранится файлом и раскрывается ровно до нужного размера. */
object Pictures {
    /** Фото крупнее на листе не нужно: это 300 точек на дюйм во всю ширину A4. */
    private const val SIDE = 2_480
    private const val MEMORY_KB = 96 * 1024
    private val shown = object : LruCache<String, Bitmap>(MEMORY_KB) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount / 1024 }

    /** Картинка шириной не меньше [pixels] (или вся, если мельче). null — файла ещё нет или он не читается. [version] — у файла, который переписывают: обложка. */
    fun get(file: File, pixels: Int, version: Long = 0): Bitmap? {
        var sample = 1; val name = "${file.path}:$version"
        val size = sizes[name] ?: size(file)?.also { sizes.put(name, it) } ?: return null
        while (size.first / (sample * 2) >= pixels) sample *= 2
        val key = "$name:$sample"
        return shown[key] ?: BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.also { shown.put(key, it) }
    }

    private val sizes = LruCache<String, Pair<Int, Int>>(2_000)
    fun size(file: File): Pair<Int, Int>? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        return if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }

    /** Принять фото: повернуть как снято, уменьшить и записать. Прозрачное остаётся PNG. Возвращает имя файла и размеры. */
    fun import(context: Context, uri: Uri, folder: File): Triple<String, Int, Int> {
        val picture = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val k = SIDE.toFloat() / maxOf(info.size.width, info.size.height)
                if (k < 1) decoder.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
            }
        } catch (error: Exception) { throw IOException("Картинка не открывается", error) }
        return save(picture, folder).also { picture.recycle() }
    }

    fun save(picture: Bitmap, folder: File): Triple<String, Int, Int> {
        folder.mkdirs()
        val clear = picture.hasAlpha()
        val name = "${UUID.randomUUID()}.${if (clear) "png" else "jpg"}"
        val temp = File(folder, "$name.tmp")
        temp.outputStream().use { picture.compress(if (clear) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 88, it) }
        if (!temp.renameTo(File(folder, name))) throw IOException("Картинка не сохранилась")
        return Triple(name, picture.width, picture.height)
    }
}
