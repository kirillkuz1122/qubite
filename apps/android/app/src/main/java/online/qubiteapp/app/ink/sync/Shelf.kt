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

    fun rename(context: Context, id: String, name: String) {
        val title = name.trim().replace(Regex("\\s+"), " ").take(200)
        if (title.isEmpty() || title == InkStore.of(context)[id]?.title) return
        InkStore.of(context).update(id) { it.copy(title = title, titleWaiting = true) }
        send(context)
    }

    fun delete(context: Context, id: String) {
        InkStore.of(context).update(id) { it.copy(deleted = true) }
        send(context)
    }

    private fun send(context: Context) = InkSync.poke(context, (context.applicationContext as QubiteApp).scope, 300)
}
