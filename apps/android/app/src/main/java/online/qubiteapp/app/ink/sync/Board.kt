package online.qubiteapp.app.ink.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.Stamps
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.Mates
import online.qubiteapp.app.shell.Outbox
import org.json.JSONArray
import org.json.JSONObject

/**
 * Общая доска: на листе рядом с рукописью лежат документы, дела, проекты, события и другие рисунки. Лист помнит, какими они были;
 * здесь — что нового и «Готово» прямо с карточки. Новое узнаёт тот, кто карточку положил ([Mate.by]).
 */
class Board(context: Context, private val doc: InkDocument) {
    private val app = context.applicationContext
    private val api = Api(app)
    private val store = InkStore.of(app)
    private val me get() = api.account.orEmpty()
    private class State(val title: String, val note: String, val mate: Mate, val revision: Long = 0)

    /** Что нашлось; [offline] — до сервера не дошли, видны только рисунки этого планшета. */
    class Found(val cards: List<Card>, val offline: Boolean)

    /** Что положить на лист: по словам из названия и виду; без слов — недавнее. */
    suspend fun find(words: String, kind: Mate.Kind?): Found = withContext(Dispatchers.IO) {
        val drawings = if (kind != null && kind != Mate.Kind.Ink) emptyList() else store.notebooks.value.values
            .filter { it.shown && it.mine && it.id != doc.id && it.id != Stamps.id(app) && it.title.contains(words.trim(), ignoreCase = true) }
            .sortedByDescending { it.updated }.take(if (kind == null) FEW else MANY).map { state(it) }
        fun cards(all: List<State>) = all.map { Mates.card(it.title, it.note, it.mate) }
        if (kind == Mate.Kind.Ink) return@withContext Found(cards(drawings), false)
        try {
            val there = api.get("$PATH?q=${Uri.encode(words.trim())}" + if (kind == null) "" else "&kind=${kind.key}").getJSONArray("cards").objects().mapNotNull(::state)
            Found(cards(there + drawings), false)
        } catch (error: IOException) { Log.i(TAG, "${error.message}"); Found(cards(drawings), true) }
    }

    /** Узнать новое у карточек этой тетради. Нет сети — на листе остаётся то, что было. */
    suspend fun refresh() {
        val mates = doc.pages.flatMap { page -> page.items.mapNotNull { (it as? Card)?.mate } }.filter { it.by == me }.distinctBy { it.id }
        if (mates.isEmpty() || doc.closed) return
        val fresh = try { withContext(Dispatchers.IO) { states(mates) } } catch (error: IOException) { Log.i(TAG, "${error.message}"); return }
        show { fresh[it.id] }
    }

    /** Отметить дело или вернуть. На листе видно сразу; сервер не принял — всё становится как было. Ответ — что сказать человеку. */
    suspend fun tick(card: Card): String? {
        val mate = card.mate ?: return null
        if (mate.by != me) return "Это дело другого человека"
        val done = !mate.done
        fun mark(done: Boolean) = show { old -> if (old.id == mate.id) State(card.title, card.note, old.copy(done = done)) else null }
        mark(done)
        try { withContext(Dispatchers.IO) { push(mate, done) } } catch (error: IOException) { mark(!done); return said(error) }
        refresh()
        return null
    }

    /** Новое — на все листы, где лежит эта карточка. */
    private fun show(fresh: (Mate) -> State?) = doc.pages.forEach { page ->
        doc.know(page, page.items.mapNotNull { item -> val old = item as? Card ?: return@mapNotNull null; old.mate?.takeIf { it.by == me }?.let(fresh)?.let { Mates.fresh(old, it.title, it.note, it.mate) } })
    }

    /** Свежее по ID. Чего сервер не вернул, того больше нет; рисунки знаем сами: на этот планшет он мог просто не приехать. */
    private fun states(mates: List<Mate>): Map<String, State> {
        val (drawings, rest) = mates.partition { it.kind == Mate.Kind.Ink }; val out = HashMap<String, State>()
        for (mate in drawings) store[mate.id]?.let { out[mate.id] = state(it) }
        for (part in rest.chunked(PART)) {
            val there = api.send("POST", PATH, JSONObject().put("ids", JSONArray(part.map { it.id }))).getJSONArray("cards").objects().mapNotNull(::state).associateBy { it.mate.id }
            for (mate in part) there[mate.id]?.let { out[mate.id] = it } ?: known(mate)?.let { out[mate.id] = it }
        }
        return out
    }
    /** Удалённое остаётся с прежним названием: понятно, что здесь было. */
    private fun known(mate: Mate): State? = doc.pages.firstNotNullOfOrNull { page -> page.items.firstNotNullOfOrNull { item -> (item as? Card)?.takeIf { it.mate?.id == mate.id } } }?.let { State(it.title, it.note, mate.copy(gone = true)) }

    private fun state(book: Notebook) = State(book.title, "", Mate(Mate.Kind.Ink, book.id, me, count = if (book.canvas) 0 else book.pages.size, gone = !book.shown))
    private fun state(o: JSONObject): State? {
        fun text(name: String) = if (o.isNull(name)) "" else o.getString(name)
        val kind = Mate.Kind.of(o.getString("kind")) ?: return null
        return State(o.getString("title"), text("note"), Mate(kind, o.getString("id"), me, o.getBoolean("done"), text("date"), text("time"), o.getInt("tasks"), o.getInt("tasks_done")), o.getLong("revision"))
    }

    /** Обычная правка дела: повторяющееся сервер сам продолжит следующим. */
    private fun push(mate: Mate, done: Boolean) {
        var revision = states(listOf(mate)).getValue(mate.id).also { if (it.mate.gone) throw ApiException(404, "not_found", "Этого дела больше нет") }.revision
        repeat(2) {
            val change = JSONObject().put("op_id", Outbox.id().toString()).put("object_id", mate.id).put("kind", "patch").put("base_revision", revision).put("fields", JSONObject().put("status", if (done) "done" else "todo"))
            val result = api.send("POST", "/api/v1/sync/push", JSONObject().put("device_id", Outbox.id().toString()).put("ops", JSONArray().put(change))).getJSONArray("results").getJSONObject(0)
            when (result.getString("status")) {
                "applied" -> return
                // Дело успели поправить в другом месте: отмечаем уже новое.
                "conflict" -> revision = result.getJSONObject("current").getLong("revision")
                else -> throw ApiException(400, result.optString("reason"), result.optString("message").ifEmpty { "Дело не отметилось" })
            }
        }
        throw ApiException(409, "conflict", "Дело сейчас правят в другом месте. Попробуйте ещё раз.")
    }

    private companion object {
        const val TAG = "QubiteBoard"
        const val PATH = "/api/v1/ink/board"
        const val FEW = 8
        const val MANY = 60
        /** Сколько карточек сервер отвечает за раз. */
        const val PART = 200
    }
}
