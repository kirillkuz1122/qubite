package online.qubiteapp.app.ink.sync

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.strings
import online.qubiteapp.app.ink.view.InkDocument
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Правка листа для тех, кто рисует рядом: новое, стёртое и чья она. */
class LiveNote(val page: String, val added: List<InkItem>, val gone: Set<UUID>, val who: String) {
    /** null — слишком большая для пересылки: придёт обычным обменом через несколько секунд. */
    fun encode(): String? {
        val data = if (added.isEmpty()) "" else Base64.getEncoder().encodeToString(InkCodec.encode(Content(added)))
        if (data.length + gone.size * 40 > MOST) return null
        return JSONObject().put("type", TYPE).put("page", page).put("add", data).put("gone", JSONArray(gone.map { it.toString() })).put("who", who).toString()
    }

    companion object {
        const val TYPE = "ink"
        /** Сервер принимает до 512 КБ. */
        private const val MOST = 400_000

        /** null — сообщение не разобрать: пришло из другой версии или испорчено. */
        fun decode(o: JSONObject): LiveNote? = try {
            val data = o.optString("add")
            LiveNote(o.getString("page"), if (data.isEmpty()) emptyList() else InkCodec.decode(Base64.getDecoder().decode(data)).items,
                o.optJSONArray("gone")?.strings().orEmpty().mapTo(HashSet(), UUID::fromString), o.optString("who").take(40))
        } catch (_: JSONException) { null } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
    }
}

/**
 * Рисовать вдвоём: своё сразу уходит тем, у кого открыта эта же тетрадь, чужое сразу видно здесь. Это только скорость:
 * хранит и сливает всё по-прежнему [InkSync], поэтому потерянное сообщение ничего не портит ([online.qubiteapp.app.ink.model.Sheet]).
 * [show] — рядом что-то нарисовали: где и кто.
 */
class Live(context: Context, private val doc: InkDocument, private val scope: CoroutineScope, private val show: (page: String, place: Box, who: String) -> Unit) {
    private val app = context.applicationContext as QubiteApp
    private val api = Api(app)
    private val count = MutableStateFlow(1)
    /** Сколько человек сейчас в тетради вместе с этим. */
    val people: StateFlow<Int> = count
    private var work: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var who = ""
    /** Растёт, когда кто-то из соседей написал или закрыл комментарий. */
    val talked = MutableStateFlow(0)

    /** Сказать соседям, что комментарии поменялись. */
    fun talk() { if (count.value > 1) socket?.send("{\"type\":\"$TALK\"}") }

    fun start() {
        if (work?.isActive == true || !api.signedIn) return
        val outbox = Channel<LiveNote>(Channel.UNLIMITED)
        doc.onEdit = { page, added, gone -> if (count.value > 1) outbox.trySend(LiveNote(page, added, gone, who)) }
        work = scope.launch {
            launch(Dispatchers.IO) { who = try { api.get("/api/auth/me").optString("display_name") } catch (_: IOException) { "" } }
            // Свои правки уходят по одной и по порядку.
            launch(Dispatchers.Default) { for (note in outbox) note.encode()?.let { socket?.send(it) } }
            // Сервер принял мои листы — остальным пора забрать их насовсем.
            launch { InkSync.pushed.collect { if (it == doc.id && count.value > 1) socket?.send("{\"type\":\"$SAVED\"}") } }
            var wait = FIRST_WAIT
            while (true) {
                val over = Channel<Boolean>(1)
                socket = api.socket("/api/v1/ink/${doc.id}/live", listener(over))
                // Соединение держалось — следующее пробуем сразу, иначе всё реже: сети может не быть долго.
                if (over.receive()) wait = FIRST_WAIT
                socket = null; count.value = 1; doc.parted()
                delay(wait)
                wait = (wait * 2).coerceAtMost(LAST_WAIT)
            }
        }
    }

    fun stop() {
        doc.onEdit = null
        work?.cancel(); work = null
        socket?.close(1000, null); socket = null
        count.value = 1; doc.parted()
    }

    /** [over] получит true, если соединение успело открыться. */
    private fun listener(over: Channel<Boolean>) = object : WebSocketListener() {
        private var opened = false
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened = true
            // Пока связи не было, могли что-то нарисовать.
            InkSync.poke(app, app.scope, SOON)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val o = try { JSONObject(text) } catch (_: JSONException) { return }
            when (o.optString("type")) {
                "people" -> count.value = o.optInt("count", 1).coerceAtLeast(1)
                SAVED, "reload" -> InkSync.poke(app, app.scope, SOON)
                TALK -> talked.value++
                LiveNote.TYPE -> LiveNote.decode(o)?.let { note ->
                    scope.launch(Dispatchers.Main) {
                        doc.live(note.page, note.added, note.gone)
                        note.added.box()?.let { show(note.page, it, note.who) }
                    }
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { over.trySend(opened) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { Log.i("QubiteLive", "вдвоём: ${response?.code ?: t.message}"); over.trySend(opened) }
    }

    private companion object {
        const val SAVED = "saved"
        const val TALK = "talk"
        const val SOON = 300L
        const val FIRST_WAIT = 2_000L
        const val LAST_WAIT = 60_000L
    }
}
