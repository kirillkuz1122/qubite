package online.qubiteapp.app.ink.sync

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.screen.EditorActivity
import org.json.JSONArray
import org.json.JSONObject

/** Полка тетрадей: одни и те же действия для раздела на сайте и для списка без сети. */
object Shelf {
    /** `InkShelf` из apps/web/src/app/android.ts. */
    fun json(context: Context): String {
        val store = InkStore.of(context)
        val state = when (InkSync.state.value) {
            InkSync.State.Idle -> "idle"; InkSync.State.Busy -> "busy"; InkSync.State.Offline -> "offline"
            InkSync.State.SignedOut -> "signed_out"; InkSync.State.Error -> "error"
        }
        return JSONObject().put("state", state).put("paper", InkSettings.of(context).paper.key).put("items", JSONArray(
            store.notebooks.value.values.filter { !it.deleted }.map { book ->
                val cover = store.cover(book.id)
                JSONObject().put("id", book.id).put("title", book.title).put("kind", if (book.canvas) "canvas" else "pages").put("pages", book.pages.size)
                    .put("folder", book.folder).put("access", book.access.key).put("trashed_at", if (book.trashed > 0) Instant.ofEpochMilli(book.trashed).toString() else JSONObject.NULL)
                    .put("updated_at", Instant.ofEpochMilli(book.updated).toString())
                    .put("cover", if (cover.exists()) "/__ink/cover/${book.id}?v=${cover.lastModified()}" else JSONObject.NULL)
            },
        )).toString()
    }

    fun create(context: Context, canvas: Boolean, paper: Paper) {
        InkSettings.of(context).paper = paper
        val day = LocalDate.now().format(DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru")))
        EditorActivity.open(context, InkStore.of(context).create(if (canvas) "Черновик, $day" else "Тетрадь, $day", canvas, paper).id)
    }

    private fun clean(text: String) = text.trim().replace(Regex("\\s+"), " ").take(200)

    fun rename(context: Context, id: String, name: String) {
        val title = clean(name)
        if (title.isEmpty() || title == InkStore.of(context)[id]?.title) return
        InkStore.of(context).update(id, touch = false) { it.copy(title = title, placeWaiting = true) }
        send(context)
    }

    /** Переложить в папку; пусто — достать из папки. */
    fun move(context: Context, id: String, folder: String) {
        InkStore.of(context).update(id, touch = false) { it.copy(folder = clean(folder), placeWaiting = true) }
        send(context)
    }

    /** В корзину, а из корзины — насовсем. Чужую — убрать у себя. */
    fun delete(context: Context, id: String) {
        InkStore.of(context).update(id, touch = false) { if (it.trashed > 0 || !it.mine) it.copy(deleted = true) else it.copy(trashed = System.currentTimeMillis(), placeWaiting = true) }
        send(context)
    }

    fun restore(context: Context, id: String) {
        InkStore.of(context).update(id, touch = false) { it.copy(trashed = 0, placeWaiting = true) }
        send(context)
    }

    private fun send(context: Context) = InkSync.poke(context, (context.applicationContext as QubiteApp).scope, 300)
}
