package online.qubiteapp.app.ink.model

import java.util.UUID

/**
 * Слияние страницы, которую правили в двух местах. [base] — какие предметы были общими после прошлого обмена.
 * Стёртое с любой стороны остаётся стёртым, нарисованное — нарисованным; ничего нового не пропадает.
 */
object InkMerge {
    fun merge(base: Set<UUID>, local: Content, server: Content): Content {
        val here = local.items.mapTo(HashSet()) { it.id }
        val there = server.items.mapTo(HashSet()) { it.id }
        val items = local.items.filter { it.id !in base || it.id in there } + server.items.filter { it.id !in here && it.id !in base }
        // Слои — как здесь; незнакомые, на которых что-то лежит, — сверху.
        val mine = local.layers.mapTo(HashSet()) { it.id }
        val used = items.mapTo(HashSet()) { it.place.layer }
        return Content(items, local.layers + server.layers.filter { it.id !in mine && it.id in used }, local.style)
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

    /** Чужая правка, которая пришла сразу, без сервера: [added] — новое, [gone] — стёртое. */
    fun live(now: Content, added: List<InkItem>, gone: Set<UUID>): Content {
        val fresh = added.mapTo(HashSet()) { it.id }
        val kept = now.items.filter { it.id !in gone && it.id !in fresh }
        return if (added.isEmpty() && kept.size == now.items.size) now else now.with(kept + added)
    }
}
