package online.qubiteapp.app.shell

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.said

/** Файлы, которые лежат на сервере Qubite: скачать в «Загрузки» и открыть в другой программе. */
object Downloads {
    private val FORBIDDEN = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    private val STAR = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
    private const val LONGEST = 120

    /** Имя из `Content-Disposition`: кириллица лежит в `filename*`, а его Android до 15-го не читает. null — там его нет. */
    fun nameOf(disposition: String?): String? = STAR.find(disposition.orEmpty())?.groupValues?.get(1)?.let { coded ->
        try { clean(URLDecoder.decode(coded.trim().replace("+", "%2B"), "UTF-8")) } catch (_: IllegalArgumentException) { null }
    }

    /** Без знаков, которые нельзя в имени файла; слишком длинное имя короче, расширение цело. */
    fun clean(name: String): String {
        val good = name.replace(FORBIDDEN, " ").trim().ifEmpty { "Файл" }
        if (good.length <= LONGEST) return good
        val end = good.substringAfterLast('.', "").takeIf { it.length in 1..8 }?.let { ".$it" }.orEmpty()
        return good.take(LONGEST - end.length) + end
    }

    /** Качает сам Android: хоть гигабайты, с ходом в шторке, и когда Qubite закрыт. Ответ — что сказать человеку. */
    fun fetch(context: Context, url: String, disposition: String?, type: String?): String {
        val name = nameOf(disposition) ?: clean(URLUtil.guessFileName(url, disposition, type))
        val request = DownloadManager.Request(url.toUri()).setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        if (!type.isNullOrEmpty()) request.setMimeType(type.substringBefore(';'))
        CookieManager.getInstance().getCookie(SITE)?.let { request.addRequestHeader("Cookie", it) }
        return try {
            context.getSystemService(DownloadManager::class.java).enqueue(request)
            "Качаю «$name» в «Загрузки». Ход — в шторке"
        } catch (_: RuntimeException) { "Не удалось скачать файл" }
    }

    /** Открыть файл сайта в другой программе: PDF и то, чего окно сайта не показывает. null — открылось, иначе что сказать. */
    suspend fun open(context: Context, path: String, name: String, type: String): String? {
        val file = File(File(context.cacheDir, "share"), clean(name))
        try { withContext(Dispatchers.IO) { file.parentFile?.apply { deleteRecursively(); mkdirs() }; Api(context).download(path, file) } }
        catch (error: IOException) { return said(error) }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.files", file), type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try { context.startActivity(intent); null } catch (_: ActivityNotFoundException) { "Нет программы, чтобы открыть этот файл" }
    }
}
