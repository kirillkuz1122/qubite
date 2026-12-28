package online.qubiteapp.app.ink.model

import android.content.Context
import java.util.UUID

/**
 * Библиотека своих рисунков. Это обычная тетрадь: каждый рисунок — отдельный лист по его размеру. Поэтому она сама попадает
 * на другие планшеты и на компьютер, а рисунок можно открыть и поправить.
 */
object Stamps {
    const val TITLE = "Библиотека рисунков"
    private const val MARGIN = 24f

    fun id(context: Context) = UUID.nameUUIDFromBytes("qubite-stamps:${InkStore.account(context) ?: "local"}".toByteArray()).toString()
    fun book(context: Context): Notebook? = InkStore.of(context)[id(context)]?.takeIf { !it.deleted }

    /**
     * Имя рисунка и полка, где он лежит. Живут в названии слоя его листа, поэтому уезжают вместе с рисунком на другой планшет и на
     * сайт; без имени — пусто.
     */
    data class Label(val shelf: String = "", val name: String = "") {
        // Полка без имени — с чертой на конце: иначе она прочитается именем.
        val text get() = if (shelf.isEmpty() && MARK !in name) name else shelf + MARK + name
        companion object {
            private const val MARK = " / "
            fun of(content: Content): Label {
                val text = content.layers.first().name.takeIf { it != Layer.START.first().name }.orEmpty()
                return if (MARK in text) Label(text.substringBefore(MARK), text.substringAfter(MARK)) else Label("", text)
            }
        }
    }
    /** Назвать рисунок и положить на полку. Не с главного потока. */
    fun name(context: Context, page: String, label: Label) {
        val store = InkStore.of(context); val content = store.content(id(context), page) ?: return
        val clean = Label(label.shelf.trim().take(40), label.name.trim().take(60)).text.ifEmpty { Layer.START.first().name }
        store.save(id(context), page, content.with(layers = content.layers.mapIndexed { i, one -> if (i == 0) one.copy(name = clean) else one }))
    }

    /** Сохранить предметы из тетради [from]; ответ — лист библиотеки. Не с главного потока. */
    fun save(context: Context, items: List<InkItem>, from: String): String? {
        val box = items.box() ?: return null
        val store = InkStore.of(context); val id = id(context)
        for (name in items.filterIsInstance<Framed>().flatMap { it.files }) store.lend(from, id, name)
        val last = book(context)?.pages?.maxOfOrNull { it.position } ?: 0.0
        val page = PageInfo.blank(last + 1, Paper.Blank, box.width + 2 * MARGIN, box.height + 2 * MARGIN)
        if (book(context) == null) store.adopt(Notebook(id, TITLE, false, System.currentTimeMillis(), listOf(page)))
        // Библиотеку убирали в корзину, а теперь снова сохраняют в неё.
        else store.update(id) { it.copy(pages = it.pages + page, trashed = 0, placeWaiting = it.placeWaiting || it.trashed > 0) }
        val names = items.filterIsInstance<Framed>().flatMap { it.files }.filter { store.file(id, it)?.exists() == true }
        store.update(id) { it.copy(newFiles = (it.newFiles + names).distinct()) }
        store.save(id, page.id, Content(items.map { it.moved(MARGIN - box.left, MARGIN - box.top).let { m -> m.at(m.place.copy(layer = Layer.FIRST, locked = false)) } }))
        return page.id
    }

    fun items(context: Context, page: String): List<InkItem> = InkStore.of(context).content(id(context), page)?.items.orEmpty()

    fun remove(context: Context, page: String) {
        InkStore.of(context).update(id(context)) { book ->
            if (book.pages.size <= 1) book.copy(deleted = true) else book.copy(pages = book.pages.filterNot { it.id == page }, gone = book.gone + page)
        }
    }
}
