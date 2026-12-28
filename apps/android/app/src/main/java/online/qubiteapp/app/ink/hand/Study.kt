package online.qubiteapp.app.ink.hand

import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.tight

/**
 * Учёба на обычных конспектах. Строку прочитала модель, а здесь проверяется, что прочитала верно: текст раскладывается по
 * штрихам, и каждая буква должна быть похожа на то, как её пишет этот человек, а пока он такой не писал — на то, как её пишут
 * вообще ([Common]). Не сошлась буква — не берём её и соседей, не сошлась строка — не берём ничего: лучше пропустить, чем
 * выучить чужое.
 */
object Study {
    /** Буквы строки, которым можно верить, — готовыми пробами. [common] — как буквы пишут люди. */
    fun learn(text: String, strokes: List<InkStroke>, hand: Hand, common: Map<Char, List<Shape>>): List<Piece> {
        val forms = forms(hand, common); val cuts = Hand.cut(text, strokes, forms)
        val trusted = trusted(cuts, strokes, forms) { (hand.forms[it]?.size ?: 0) >= OWN }
        return if (trusted.isEmpty()) emptyList() else Hand.letters(text, strokes, cuts, forms) { it in trusted }
    }

    /** Свои начертания, а каких букв он ещё не писал — общие. */
    fun forms(hand: Hand, common: Map<Char, List<Shape>>): Map<Char, List<Shape>> =
        if (common.isEmpty()) hand.forms else (common.keys + hand.forms.keys).associateWith { sign -> hand.forms[sign].orEmpty().let { own -> if (own.size >= OWN) own else own + common[sign].orEmpty() } }

    private fun trusted(cuts: List<Hand.Cut>, strokes: List<InkStroke>, forms: Map<Char, List<Shape>>, own: (Char) -> Boolean): Set<Int> {
        if (cuts.size < 3) return emptySet()
        fun fits(one: Hand.Cut) = one.to > one.from && one.cost < if (own(one.sign)) FIT else ROUGH_FIT
        val lost = strokes.size - cuts.last().to; val fit = cuts.count(::fits)
        // Прочитали не то: сходится слишком мало букв или остались лишние штрихи.
        if (lost > 1 || fit < cuts.size * SHARE || cuts.count { it.to == it.from } > cuts.size / 12) return emptySet()
        val (x, base) = Hand.scale(strokes); val boxes = strokes.map { it.tight }
        return cuts.indices.filterTo(HashSet()) { n ->
            val one = cuts[n]
            if (!fits(one) || Hand.hollow(boxes, one.from, one.to - one.from, x)) return@filterTo false
            // Соседи тоже на месте — значит, и границы буквы верны.
            if (listOfNotNull(cuts.getOrNull(n - 1), cuts.getOrNull(n + 1)).any { it.to == it.from || it.cost >= NEAR }) return@filterTo false
            // Ни на какую другую букву это не похоже заметно больше.
            val shape = Shape.of(strokes.subList(one.from, one.to), x, base); val same = one.sign.lowercaseChar()
            val limit = one.cost - if (own(one.sign)) MARGIN else 0f
            forms.none { (sign, all) -> sign.lowercaseChar() != same && !alike(sign, one.sign) && all.any { shape.cost(it) < limit } }
        }
    }

    /** Пишутся одинаково: спорить о них незачем. */
    private fun alike(a: Char, b: Char) = ALIKE.any { a in it && b in it }
    private val ALIKE = listOf("оОoO0", "сСcC", "аАaA", "еЕeEё", "рРpP", "хХxX", "уУyY", "кКkK", "вВB", "нНH", "мМM", "тТT", "иuU", "зЗ3", "бb6", "l1|I")

    /** Со скольких своих начертаний общие уже не нужны. */
    private const val OWN = 2
    private const val FIT = .5f
    /** Чужое начертание похоже меньше своего; зато другой буквы, похожей хоть чуть больше, тогда не прощаем. */
    private const val ROUGH_FIT = .6f
    private const val NEAR = .8f
    private const val SHARE = .72f
    private const val MARGIN = .06f
}
