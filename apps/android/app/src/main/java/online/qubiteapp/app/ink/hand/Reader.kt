package online.qubiteapp.app.ink.hand

import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.tight

/**
 * Читает строку по буквам самого человека: каждую группу штрихов сверяет с его пробами ([Hand]), а какая буква за какой обычно
 * идёт, помнит из русских текстов. Слов не знает и поэтому иногда ошибается, зато не путает его «д» с «з». Точное чтение — за
 * моделью: она видит картинку и этот черновик.
 */
class Reader(hand: Hand) {
    private val samples: List<Pair<Char, Shape>> = hand.forms.filterKeys { it in LETTERS || it in SIGNS || it.isDigit() }.flatMap { (sign, all) -> all.map { sign to it } }
    private val enough = hand.pieces.size >= 60
    private class Way(val cost: Float, val text: String, val strokes: Int)

    /** null — образцов мало или написанное на них не похоже: такой черновик только собьёт. */
    fun read(strokes: List<InkStroke>): String? = best(strokes)?.takeIf { it.second < POOR }?.first

    /** Самое похожее прочтение и чего оно стоит в пересчёте на штрих. */
    fun best(strokes: List<InkStroke>): Pair<String, Float>? {
        if (!enough || strokes.isEmpty() || strokes.size > 220) return null
        val (x, base) = Hand.scale(strokes); val boxes = strokes.map { it.tight }; val m = strokes.size
        val ways = Array(m + 1) { ArrayList<Way>() }; ways[0] += Way(0f, "", 0)
        for (from in 0 until m) {
            if (ways[from].size > BEAM) { val best = ways[from].sortedBy { it.cost }.take(BEAM); ways[from].clear(); ways[from] += best }
            if (ways[from].isEmpty()) continue
            for (count in 1..minOf(Hand.MOST, m - from)) {
                if (Hand.hollow(boxes, from, count, x)) break
                val shape = Shape.of(strokes.subList(from, from + count), x, base)
                val like = HashMap<Char, Float>()
                for ((sign, form) in samples) { val cost = shape.cost(form); if (cost < (like[sign] ?: LIMIT)) like[sign] = cost }
                val near = like.entries.sortedBy { it.value }.take(9)
                val gap = if (from == 0) 0f else ((from until from + count).minOf { boxes[it].left } - (maxOf(0, from - 3) until from).maxOf { boxes[it].right }) / x
                for (way in ways[from]) for ((sign, cost) in near) {
                    val worth = (cost - .1f) * count + (if (gap < -.5f) .6f else 0f)
                    val last = way.text.lastOrNull() ?: ' '
                    ways[from + count] += Way(way.cost + worth + (if (gap < .9f) 0f else .8f) + pair(last, sign) * RULE + capital(sign, last), way.text + sign, way.strokes + count)
                    if (from > 0 && gap > .45f) ways[from + count] += Way(way.cost + worth + (if (gap > .8f) 0f else .4f) + (pair(last, ' ') + pair(' ', sign)) * RULE + capital(sign, ' '), way.text + ' ' + sign, way.strokes + count)
                }
            }
        }
        val best = ways[m].minByOrNull { it.cost } ?: return null
        return best.text to best.cost / m
    }

    /** Прописная — только в начале слова. */
    private fun capital(sign: Char, last: Char) = if (sign.isUpperCase() && last != ' ') .35f else 0f

    private fun pair(a: Char, b: Char): Float {
        val i = AFTER.indexOf(plain(a)); val j = AFTER.indexOf(plain(b))
        return when {
            i >= 0 && j >= 0 -> LEVELS.indexOf(PAIRS[i * AFTER.length + j]) / 6f
            a.isDigit() && b.isDigit() -> 2.5f
            a.isDigit() && b == ' ' || a == ' ' && b.isDigit() -> 4f
            a.isDigit() && j >= 0 || i >= 0 && b.isDigit() -> 16f
            b in MARKS -> if (a == ' ') 12f else 4f
            a in MARKS -> if (b == ' ') 1f else if (b.isDigit()) 5f else 14f
            else -> 6f
        }
    }
    private fun plain(c: Char) = c.lowercaseChar().let { if (it == 'ё') 'е' else it }

    private companion object {
        const val LETTERS = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяАБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЭЮЯ"
        const val SIGNS = ".,:;!?=+-/()"
        const val MARKS = ".,:;!?"
        const val BEAM = 60
        /** Дальше этого — совсем другая буква. */
        const val LIMIT = 1.6f
        /** Вес правила «какая буква за какой» против сходства. */
        const val RULE = .05f
        const val POOR = .75f
        const val AFTER = " абвгдежзийклмнопрстуфхцчшщъыьэюя"
        const val LEVELS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        /** Редкость пары: строка — первая буква, столбец — вторая; посчитано по русским текстам. */
        const val PAIRS =
            "zMMEQIRUKGzIQKFGCKDILSWXNWxzzzRlZ" +
            "9zOIKIJQJeNJJKEsLKKGRdTONVWzzzzQM" +
            "NHjXzXCmaIzNEZL9tERtIzWqzzJLFqVOO" +
            "ACpazjCjcFzMGVKDbOKNQzNzocctFWzzS" +
            "JHczbIAzzGzTFdW6pEnzPzzpczzzzzzzz" +
            "HBkPcV8RcGzNIaHCRMTSIzcvkgzyNWzzQ" +
            "9ZUTOLTULcMKFKBaTDIDjVUTWPXzzzzmf" +
            "ZHZqlB6zzCzRqX9PzzzzMzzzzzzzzqzqz" +
            "A6QJQJKSzLzOULJHzOzsJzzajzzkKZzsS" +
            "8TTMROGVKMLKJJHXVNGFwXQRPTdzzzzSH" +
            "2zmkzLzzzzzLJQLzanFJzpzzNZzzzzzzz" +
            "C8fZwzKfpDzSIzOAzHLIIzzUzpzzzmbzz" +
            "IBmzazBVgCzRXzQDzzVhPuzzUzrzQAzIH" +
            "9FVdlxAzzDzQUPOAPuWxKzzfqzxzKhxmM" +
            "KBnkWPCgcAzSnzKBzhTFMbZccbtvETzZM" +
            "BvJELFMNQTKHHIKZMIGFhXUcMUZzzzelS" +
            "RHzzzvFzzFzLLzV7d7oVKzzgszzzUazzZ" +
            "J9oLdcBScEzOpRN9llQOJXUunYhzKWzdO" +
            "FJWLkRFezJzHHONGJQL8SjUaWazqNPsfG" +
            "ADhKzSEzbHzKaZQBXGJpMawzWzzzJFzwZ" +
            "AYOTMINILqaNIHKzJHDGzkQwKUNzzzpHi" +
            "RAuuuuGulAuuIuu6lGuOLXuuuuuuYuuuu" +
            "5KyQyyOypKyygyU7pCkmOiyyyyyyyymyy" +
            "BBYLxxAxx6xxxxxWxxoxLxxxxxxxJxxxx" +
            "MAzzzz7zzBzHmnDWqnzDMzzzqYzzzRzzz" +
            "OEhxxx6xx9xJGxJMeMxOQxxxxxxxxIxxx" +
            "lCtttt6tt6ttttGtttttKttttttttYttt" +
            "hhhhhh2hhhhhhhhhhhhhhhhhhhhhhhhhA" +
            "6zMGXRCkSsCLKJgzSVNIozHzQVzzzzzzi" +
            "3zbzZzbzJfzFzUBuuzPMzzzIVLzzzzzMe" +
            "rrrrrrrrrrV7FQbrWri4rbYrrKrrrrrrr" +
            "6ZLfxIXpMxxpglWbxXUAlxxxAxFxxxxYx" +
            "3zZQXMHYLzdiRMNzzcSGvzVXZqMzzzzNV"
    }
}
