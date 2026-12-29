package online.qubiteapp.app.ink.stage

import android.content.Context
import android.util.Log
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import online.qubiteapp.app.ink.model.objects
import org.json.JSONException
import org.json.JSONObject

/**
 * Мольберт: здесь строка за строкой выполняется программа рисунка, которую пишет модель (функции для неё — `assets/easel.js`). Это
 * песочница Android в отдельном процессе: ни сети, ни файлов, ни моста к приложению. Вернуть программа может только список фигур, а
 * зациклившуюся обрываем по времени.
 */
class Easel private constructor(private val box: JavaScriptIsolate) : AutoCloseable {
    /** Что нарисовала строка; [error] — на чём она споткнулась. */
    class Made(val shapes: List<Shape>, val error: String = "")

    /** Программу пришлось оборвать: дальше она не выполняется. */
    private var broken = false

    /** Следующая строка программы; null — она кончилась. */
    suspend fun feed(line: String?): Made {
        if (broken) return Made(emptyList(), "программа остановлена")
        val answer = try { withTimeoutOrNull(LINE_MS) { box.evaluateJavaScriptAsync("feed(${line?.let(JSONObject::quote)})").await() } } catch (error: JavaScriptException) { Log.w(TAG, "мольберт: ${error.message}"); null }
        if (answer == null) { broken = true; close(); return Made(emptyList(), "программа не ответила") }
        return try { JSONObject(answer).let { Made(it.getJSONArray("made").objects().mapNotNull(Shape::of), it.optString("error")) } } catch (error: JSONException) { Made(emptyList(), error.message.orEmpty()) }
    }
    /** Посчитать программой целиком: что она напечатала и на чём споткнулась. */
    suspend fun calc(code: String): Pair<String, String> {
        val answer = try { withTimeoutOrNull(CALC_MS) { box.evaluateJavaScriptAsync("calc(${JSONObject.quote(code)})").await() } } catch (error: JavaScriptException) { return "" to error.message.orEmpty() }
        return if (answer == null) "" to "программа считала дольше ${CALC_MS / 1000} секунд" else JSONObject(answer).let { it.optString("said") to it.optString("error") }
    }
    override fun close() = box.close()

    companion object {
        private const val TAG = "QubiteEasel"
        private const val LINE_MS = 1_500L
        private const val CALC_MS = 6_000L
        private const val HEAP = 48L * 1024 * 1024
        private val lock = Mutex()
        /** Процесс песочницы у приложения один и живёт дальше: второй рисунок начинается сразу. */
        private var sandbox: JavaScriptSandbox? = null
        private var library: String? = null

        /** Поднять процесс заранее: на это уходит полсекунды. */
        suspend fun wake(context: Context) { if (JavaScriptSandbox.isSupported()) lock.withLock { try { connect(context) } catch (error: CancellationException) { throw error } catch (error: Exception) { Log.w(TAG, "песочница не поднялась", error) } } }
        private suspend fun connect(context: Context) = sandbox ?: JavaScriptSandbox.createConnectedInstanceAsync(context.applicationContext).await().also { sandbox = it }

        /** null — на этом устройстве песочницы нет: старый Android System WebView. */
        suspend fun open(context: Context): Easel? {
            if (!JavaScriptSandbox.isSupported()) return null
            lock.withLock {
                val code = library ?: context.assets.open("easel.js").bufferedReader().use { it.readText() }.also { library = it }
                repeat(2) {
                    try {
                        val home = connect(context); val limits = IsolateStartupParameters()
                        if (home.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) limits.maxHeapSizeBytes = HEAP
                        val box = home.createIsolate(limits); box.evaluateJavaScriptAsync(code).await()
                        return Easel(box)
                    } catch (error: CancellationException) { throw error }
                    // Система закрыла процесс, пока мы не рисовали: соединяемся заново.
                    catch (error: Exception) { Log.w(TAG, "песочница не открылась", error); sandbox?.close(); sandbox = null }
                }
            }
            return null
        }

        private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { go ->
            addListener({ if (!isCancelled) go.resumeWith(try { Result.success(get()) } catch (error: ExecutionException) { Result.failure(error.cause ?: error) }) }, Runnable::run)
            go.invokeOnCancellation { cancel(false) }
        }
    }
}
