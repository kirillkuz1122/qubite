package online.qubiteapp.app.ink.lesson

import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke

/**
 * Как писался конспект: у каждого предмета есть начало и конец по часам. Для повтора без звука долгие паузы сжаты: час урока
 * смотрится за минуту. [quiet] — сколько оставить от паузы, мс.
 */
class Timeline(items: List<InkItem>, private val quiet: Long = 700) {
    class Entry(val item: InkItem, val start: Long, val end: Long) { /** Начало и конец на сжатой шкале. */ var from = 0L; var to = 0L }

    /** По порядку начала. Без времени (очень старые листы) — сразу. */
    val entries: List<Entry> = items.filter { it !is Foreign }.map { item ->
        val born = item.place.born
        val long = if (item is InkStroke && item.count > 1) item.time(item.count - 1).toLong().coerceIn(0, 60_000) else 0L
        Entry(item, if (born == 0L) 0L else born - long, born)
    }.sortedBy { it.start }
    /** Вся длина сжатой шкалы. */
    val length: Long

    init {
        var at = 0L; var last = entries.firstOrNull { it.start > 0 }?.start ?: 0L; var edge = 0L
        for (one in entries) {
            if (one.start == 0L) continue
            // Пауза считается от конца самого позднего из начатых: линии симметрии идут одновременно.
            at += (one.start - last).coerceIn(-(one.end - one.start), quiet)
            at = maxOf(at, 0L)
            one.from = at; one.to = at + (one.end - one.start)
            at = maxOf(edge, one.to); edge = at; last = maxOf(last, one.end)
        }
        length = edge
    }

    /** Предмет в момент [t] (сжатая шкала; [byClock] — настоящее время): 0 — ещё нет, 1 — готов, между — пишется. */
    fun part(one: Entry, t: Long, byClock: Boolean): Float {
        val a = if (byClock) one.start else one.from; val b = if (byClock) one.end else one.to
        return if (t >= b) 1f else if (t <= a) 0f else (t - a) / (b - a).toFloat()
    }

    companion object {
        /** Начало штриха: столько, сколько успели написать к этому моменту. */
        fun begun(s: InkStroke, part: Float): InkStroke {
            val until = s.time(s.count - 1) * part; var n = 1
            while (n < s.count && s.time(n) <= until) n++
            return s.drawn(s.points.copyOf(n * InkStroke.STRIDE), null)
        }
    }
}
