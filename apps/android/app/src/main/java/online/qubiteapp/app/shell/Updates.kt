package online.qubiteapp.app.shell

import android.content.Context
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.BuildConfig
import org.json.JSONArray

/** Новая сборка приложения в релизах GitHub: метка `android-v0.1.N`, где N — номер сборки. */
object Updates {
    class Update(val name: String, val url: String)

    private const val RELEASES = "https://api.github.com/repos/kirillkuz1122/qubite/releases?per_page=20"
    private const val PREFIX = "android-v"
    private const val DAY = 20 * 3_600_000L

    /** Не чаще раза в сутки; нет связи — просто нет новости. */
    suspend fun check(context: Context): Update? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("asked", 0) < DAY) return@withContext null
        try {
            val connection = (URL(RELEASES).openConnection() as HttpURLConnection).apply { connectTimeout = 10_000; readTimeout = 10_000 }
            val list = try { JSONArray(connection.inputStream.bufferedReader().readText()) } finally { connection.disconnect() }
            prefs.edit().putLong("asked", System.currentTimeMillis()).apply()
            for (i in 0 until list.length()) {
                val release = list.getJSONObject(i); val tag = release.getString("tag_name")
                if (!tag.startsWith(PREFIX) || release.getBoolean("draft")) continue
                val number = tag.substringAfterLast('.').toIntOrNull() ?: continue
                if (number <= BuildConfig.VERSION_CODE) return@withContext null
                val files = release.getJSONArray("assets")
                for (k in 0 until files.length()) files.getJSONObject(k).let { if (it.getString("name").endsWith(".apk")) return@withContext Update(tag.removePrefix(PREFIX), it.getString("browser_download_url")) }
            }
        } catch (error: Exception) { Log.i("Qubite", "обновление не проверено: ${error.message}") }
        null
    }
}
