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
}
