package online.qubiteapp.app.ink.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Что написано на странице по ссылке: название, сайт и картинка для карточки на листе. */
class WebPage(val url: String, val title: String, val note: String, val picture: Bitmap?, val film: Boolean) {
    companion object {
        private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
        private const val PAGE = 600_000L
        private const val PICTURE = 6_000_000L
        private val FILMS = listOf("youtube.com", "youtu.be", "rutube.ru", "vkvideo.ru", "vimeo.com", "dzen.ru/video", "vk.com/video", "twitch.tv")

        /** Адрес, как его набрал человек; null — это не ссылка. */
        fun url(text: String): HttpUrl? {
            val clean = text.trim().substringBefore(' ')
            if ('.' !in clean) return null
            return (if ("://" in clean) clean else "https://$clean").toHttpUrlOrNull()?.takeIf { '.' in it.host.trimEnd('.') }
        }

        /** Не с главного потока. Страница не открылась — карточка всё равно будет, с одним адресом. */
        fun read(url: HttpUrl): WebPage {
            val film = FILMS.any { it in url.host + url.encodedPath }
            val html = try { text(url) } catch (_: IOException) { "" }
            fun meta(name: String) = Regex("<meta[^>]+(?:property|name)=[\"']$name[\"'][^>]*>", RegexOption.IGNORE_CASE).find(html)?.value
                ?.let { Regex("content=[\"'](.*?)[\"']\\s*[/>a-z]", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find("$it ")?.groupValues?.get(1) }?.let(::plain)?.takeIf { it.isNotBlank() }
            val title = meta("og:title") ?: Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.get(1)?.let(::plain)
            // YouTube отдаёт обложку по номеру ролика, даже если сама страница просит согласие.
            val clip = if ("youtu" in url.host) url.queryParameter("v") ?: url.pathSegments.lastOrNull()?.takeIf { it.length == 11 } else null
            val image = clip?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" } ?: meta("og:image") ?: meta("twitter:image")
            val picture = image?.let { url.resolve(it) }?.let { try { bitmap(it) } catch (_: IOException) { null } }
            return WebPage(url.toString(), title.orEmpty().take(300), url.host.removePrefix("www."), picture, film)
        }

        private fun request(url: HttpUrl) = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (compatible; link preview)").header("Accept-Language", "ru,en;q=0.7").build()
        private fun text(url: HttpUrl) = client.newCall(request(url)).execute().use { r ->
            if (!r.isSuccessful || r.body.contentType()?.subtype?.contains("html") != true) "" else r.peekBody(PAGE).string()
        }
        private fun bitmap(url: HttpUrl): Bitmap? = client.newCall(request(url)).execute().use { r ->
            if (!r.isSuccessful || r.body.contentLength() > PICTURE) null else r.peekBody(PICTURE).bytes().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
        private fun plain(text: String) = text.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'").replace("&laquo;", "«").replace("&raquo;", "»")
            .replace("&mdash;", "—").replace("&ndash;", "–").replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace(Regex("\\s+"), " ").trim()
    }
}
