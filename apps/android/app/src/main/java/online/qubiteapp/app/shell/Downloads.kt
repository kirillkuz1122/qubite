package online.qubiteapp.app.shell

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.os.Parcelable
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URLDecoder
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.SITE
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ink.sync.said

/** Файлы, которые лежат на сервере Qubite: скачать в «Загрузки» и открыть в другой программе. */
object Downloads {
    private val FORBIDDEN = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    private val STAR = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
    private const val LONGEST = 120
    private const val NO_APP = "Нет программы, чтобы открыть этот файл"
    private const val NO_SPACE = "Не удалось сохранить файл на планшете"
    private const val OLD_SHARE = 24 * 60 * 60 * 1000L
    private val WRITE = Regex("ENOSPC|No space left|write failed|Read-only file system|Permission denied|не удалось сохранить файл", RegexOption.IGNORE_CASE)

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
        return try {
            val request = DownloadManager.Request(url.toUri()).setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            if (!type.isNullOrEmpty()) request.setMimeType(type.substringBefore(';'))
            CookieManager.getInstance().getCookie(SITE)?.let { request.addRequestHeader("Cookie", it) }
            context.getSystemService(DownloadManager::class.java).enqueue(request)
            "Качаю «$name» в «Загрузки». Ход — в шторке"
        } catch (_: RuntimeException) { "Не удалось скачать файл" }
    }

    /** Открыть файл сайта в другой программе: PDF и то, чего окно сайта не показывает. null — открылось, иначе что сказать. */
    suspend fun open(context: Context, path: String, name: String, type: String): String? {
        // Каждому открытию — своя папка: двойное нажатие не стирает первое, а корень share нужен камере и экспорту.
        val root = File(context.cacheDir, "share")
        val dir = File(root, UUID.randomUUID().toString())
        val file = File(dir, clean(name))
        val uri = try {
            withContext(Dispatchers.IO) {
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("не удалось сохранить файл")
                clearOld(root)
                Api(context).download(path, file)
                FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            }
        } catch (error: IOException) {
            withContext(Dispatchers.IO) { dir.deleteRecursively() }
            return openError(error)
        }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val handlers = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        // Своё «Рисование» тоже открывает PDF из content://, но документ должен идти в просмотрщик.
        val own = handlers.filter { it.activityInfo.packageName == context.packageName }
        if (own.size == handlers.size) return NO_APP
        val chooser = Intent.createChooser(intent, null)
        if (own.isNotEmpty()) chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, Array<Parcelable>(own.size) { i ->
            ComponentName(own[i].activityInfo.packageName, own[i].activityInfo.name)
        })
        return try { context.startActivity(chooser); null } catch (_: ActivityNotFoundException) { NO_APP }
    }

    /** Ошибка словами: сервер — свой текст, запись на планшет — свой, сеть — общий. */
    fun openError(error: IOException): String = when {
        error is ApiException -> said(error)
        localWrite(error) -> NO_SPACE
        else -> said(error)
    }

    private fun localWrite(error: IOException): Boolean {
        if (error is FileNotFoundException) return true
        val text = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        return WRITE.containsMatchIn(text)
    }

    /** Убирает старые папки прошлых открытий; файлы и свежие папки в корне share не трогает. */
    fun clearOld(root: File, now: Long = System.currentTimeMillis(), stale: Long = OLD_SHARE) {
        root.listFiles()?.forEach { old ->
            if (old.isDirectory && now - old.lastModified() > stale) old.deleteRecursively()
        }
    }
}
