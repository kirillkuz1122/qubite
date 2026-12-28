package online.qubiteapp.app.ink.model

import java.util.UUID

/** Слияние листа, который правили в нескольких местах. Стёртое остаётся стёртым, нарисованное — нарисованным. */
object InkMerge {
    /**
     * Лист отсюда и лист с сервера. [base] — какие предметы были общими после прошлого обмена, [erased] — что стёрли здесь:
     * среди них бывает и то, чего общим назвать не успели. [ours] — слои или вид бумаги меняли здесь.
     */
    fun merge(base: Set<UUID>, local: Content, server: Content, erased: Set<UUID> = emptySet(), ours: Boolean = true): Content {
        val here = local.items.mapTo(HashSet()) { it.id }
        val there = server.items.mapTo(HashSet()) { it.id }
        return join(fresher(local.items.filter { it.id !in base || it.id in there }, server) + server.items.filter { it.id !in here && it.id !in base && it.id !in erased }, local, server, ours)
    }

    /** Лист [theirs], каким он стал без нас, и наша правка поверх: [added] — новое, [gone] — стёртое. Порядок — как в [mine]. */
    fun over(mine: Content, theirs: Content, added: Set<UUID>, gone: Set<UUID>, ours: Boolean): Content {
        val here = mine.items.mapTo(HashSet()) { it.id }
        val there = theirs.items.mapTo(HashSet()) { it.id }
        return join(fresher(mine.items.filter { it.id in there || it.id in added }, theirs) + theirs.items.filter { it.id !in here && it.id !in gone }, mine, theirs, ours)
    }

    /** Предмет с прежним ID один и тот же — кроме живых карточек: они узнают новое, оставаясь собой. Берём ту, что узнала позже. */
    private fun fresher(items: List<InkItem>, there: Content): List<InkItem> {
        val cards = there.items.filterIsInstance<Card>().filter { it.mate != null }.associateBy { it.id }
        return if (cards.isEmpty()) items else items.map { item -> cards[item.id]?.takeIf { it.mate!!.at > ((item as? Card)?.mate?.at ?: 0) } ?: item }
    }

    /** Слои и бумага — того, кто их менял; чужие слои, на которых что-то лежит, — сверху. */
    private fun join(items: List<InkItem>, mine: Content, theirs: Content, ours: Boolean): Content {
        val (first, second) = if (ours) mine to theirs else theirs to mine
        val known = first.layers.mapTo(HashSet()) { it.id }
        val used = items.mapTo(HashSet()) { it.place.layer }
        return Content(items, first.layers + second.layers.filter { it.id !in known && it.id in used }, first.style)
    }

    /**
     * Повторить правку [from] → [to] на листе, который с тех пор изменился: сделанное другими остаётся на месте.
     * Поэтому «Отменить» работает и тогда, когда рисуют вдвоём.
     */
    fun replay(now: Content, from: Content, to: Content): Content {
        if (now === from) return to
        val was = from.items.mapTo(HashSet()) { it.id }; val will = to.items.mapTo(HashSet()) { it.id }
        val left = now.items.filter { it.id !in was || it.id in will }
        val place = HashMap<UUID, Int>(left.size * 2); left.forEachIndexed { i, item -> place[item.id] = i }
        // Вернувшееся встаёт туда, где лежало: сразу над прежним соседом снизу.
        val back = HashMap<Int, ArrayList<InkItem>>(); var below = -1
        for (item in to.items) place[item.id]?.let { below = it } ?: if (item.id !in was) back.getOrPut(below) { ArrayList() } += item else Unit
        val items = if (back.isEmpty()) left else buildList(left.size + back.size) {
            back[-1]?.let(::addAll)
            left.forEachIndexed { i, item -> add(item); back[i]?.let(::addAll) }
        }
        val layers = if (from.layers == to.layers) now.layers else to.layers + now.layers.filter { one -> (from.layers + to.layers).none { it.id == one.id } }
        return Content(items, layers, if (from.style == to.style) now.style else to.style)
    }
}
