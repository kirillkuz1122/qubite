package online.qubiteapp.app.ink.model

import java.util.UUID

/**
 * Слияние страницы, которую правили в двух местах. [base] — какие штрихи были общими после прошлого обмена.
 * Стёртое с любой стороны остаётся стёртым, нарисованное — нарисованным; ничего нового не пропадает.
 */
object InkMerge {
    fun merge(base: Set<UUID>, local: List<InkStroke>, server: List<InkStroke>): List<InkStroke> {
        val here = local.mapTo(HashSet()) { it.id }
        val there = server.mapTo(HashSet()) { it.id }
        return local.filter { it.id !in base || it.id in there } + server.filter { it.id !in here && it.id !in base }
    }
}
