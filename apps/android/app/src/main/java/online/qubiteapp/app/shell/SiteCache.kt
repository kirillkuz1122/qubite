package online.qubiteapp.app.shell

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceResponse
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import online.qubiteapp.app.SITE
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Чистая логика проверки путей и подбора файлов для локальной копии сайта (проверяется в ShellTest). */
object SiteCachePlan {
    private val EXTRA = setOf("/", "/index.html", "/theme-init.js", "/sw.js", "/manifest.webmanifest")

    /** Разрешаем только файлы сборки `/assets/…` и фиксированный набор корня; выход из папки невозможен. */
    fun safePath(path: String): String? {
        if (path.isEmpty() || '?' in path || '#' in path || '\\' in path || ".." in path) return null
        if (path.any { it.code < 0x20 }) return null
        if (path in EXTRA) return path
        if (!path.startsWith("/assets/")) return null
        val tail = path.removePrefix("/assets/")
        if (tail.isEmpty() || '/' in tail) return null
        return path
    }

    /** Имя файла на диске: корни кладём в `root/`, а хешированные сборки — в `assets/`. */
    fun relativeFile(path: String): String? {
        val safe = safePath(path) ?: return null
        return when (safe) {
            "/" -> "root/index.html"
            "/index.html" -> "root/index.html"
            else -> if (safe.startsWith("/assets/")) "assets/${safe.removePrefix("/assets/")}" else "root/${safe.removePrefix("/")}"
        }
    }

    /** Что нужно докачать и что можно удалить после переключения на новую сборку (предыдущую сборку держим ещё цикл). */
    fun diffAssets(wanted: List<String>, have: Set<String>, keep: Set<String>): Pair<List<String>, Set<String>> {
        val clean = wanted.mapNotNull(::safePath).filter { it.startsWith("/assets/") }.distinct()
        val download = clean.filter { it !in have }
        val retained = clean.toSet() + keep
        val prune = have.filter { it !in retained }.toSet()
        return download to prune
    }

    fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "js", "mjs" -> "application/javascript"
        "css" -> "text/css"
        "html" -> "text/html"
        "json", "webmanifest" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "ico" -> "image/x-icon"
        else -> "application/octet-stream"
    }

    fun encodingOf(mime: String): String? =
        if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") "utf-8" else null
}

/**
 * Фоновая копия файлов сайта на устройстве: приложение заранее скачивает `/precache.json` и `/assets/…`
 * в свою папку, чтобы после обновления сервера сайт открывался мгновенно, без минутного ожидания через VPN.
 * Файлы в `/assets/…` содержат хеш в имени и не меняются.
 */
object SiteCache {
    private const val TAG = "QubiteSiteCache"
    private const val MANIFEST = "manifest.json"
    private val lock = Mutex()
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    }

    private fun root(context: Context) = File(context.filesDir, "site-cache")
    private fun fileFor(context: Context, path: String): File? = SiteCachePlan.relativeFile(path)?.let { File(root(context), it) }

    /** Обновить локальную копию сайта в фоне. Возвращает `true`, если пришли новые файлы. */
    suspend fun refresh(context: Context): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                val listText = fetchText("$SITE/precache.json") ?: return@withContext false
                val wanted = JSONArray(listText).let { arr -> List(arr.length()) { arr.optString(it) } }
                    .mapNotNull(SiteCachePlan::safePath)
                    .filter { it.startsWith("/assets/") }
                    .distinct()
                if (wanted.isEmpty()) return@withContext false

                val dir = root(context)
                val assetsDir = File(dir, "assets").apply { mkdirs() }
                File(dir, "root").mkdirs()

                val previous = readManifest(dir)
                val have = assetsDir.listFiles().orEmpty()
                    .filter { it.isFile && !it.name.endsWith(".tmp") }
                    .map { "/assets/${it.name}" }
                    .toSet()

                val (toDownload, toPrune) = SiteCachePlan.diffAssets(wanted, have, previous)
                for (asset in toDownload) {
                    val target = fileFor(context, asset) ?: continue
                    if (!downloadTo(SITE + asset, target)) return@withContext false
                }

                // Корневые файлы меняются только после того, как все файлы сборки уже на диске.
                val changed = toDownload.isNotEmpty() || previous != wanted.toSet()
                if (changed || !File(dir, "root/index.html").exists()) {
                    for (path in listOf("/", "/theme-init.js", "/sw.js")) {
                        val target = fileFor(context, path) ?: continue
                        if (!downloadTo(SITE + path, target)) return@withContext false
                    }
                    writeManifest(dir, wanted)
                }

                for (stale in toPrune) {
                    fileFor(context, stale)?.delete()
                }
                changed
            } catch (error: IOException) {
                Log.i(TAG, "копия сайта не обновилась: ${error.message}")
                false
            } catch (error: JSONException) {
                Log.w(TAG, "precache.json не понят", error)
                false
            }
        }
    }

    /**
     * Отдать хешированный файл сборки с диска, не ходя в сеть. Вызывается из `WebViewClient` и
     * `ServiceWorkerClient`: для `/assets/…` копия всегда точна (хеш в имени).
     */
    fun serve(context: Context, uri: Uri): WebResourceResponse? {
        val path = uri.path.orEmpty()
        if (!path.startsWith("/assets/")) return null
        val file = fileFor(context, path)?.takeIf { it.isFile } ?: return null
        val mime = SiteCachePlan.mimeOf(path)
        return try {
            WebResourceResponse(
                mime,
                SiteCachePlan.encodingOf(mime),
                200,
                "OK",
                mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
                file.inputStream(),
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun fetchText(url: String): String? = http.newCall(Request.Builder().url(url).build()).execute().use { response ->
        if (!response.isSuccessful) null else response.body.string()
    }

    private fun downloadTo(url: String, target: File): Boolean {
        target.parentFile?.mkdirs()
        val temp = File(target.path + ".tmp")
        return try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return false
                temp.outputStream().use { response.body.byteStream().copyTo(it) }
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                false
            } else {
                true
            }
        } catch (_: IOException) {
            temp.delete()
            false
        }
    }

    private fun readManifest(dir: File): Set<String> {
        val file = File(dir, MANIFEST)
        if (!file.isFile) return emptySet()
        return try {
            val arr = JSONObject(file.readText()).optJSONArray("assets") ?: return emptySet()
            buildSet { for (i in 0 until arr.length()) add(arr.optString(i)) }
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun writeManifest(dir: File, assets: List<String>) {
        val temp = File(dir, "$MANIFEST.tmp")
        val target = File(dir, MANIFEST)
        temp.writeText(JSONObject().put("assets", JSONArray(assets)).toString())
        if (!temp.renameTo(target)) temp.delete()
    }
}
