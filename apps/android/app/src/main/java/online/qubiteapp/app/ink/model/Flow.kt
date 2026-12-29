package online.qubiteapp.app.ink.model

/**
 * Схема словами — так, как её пишет модель (Mermaid): `A[Сила] -->|делим на массу| B{Сколько?}`. Здесь её запись превращается в
 * блоки и стрелки, а блоки получают места: сверху вниз, а если так шире листа — слева направо.
 */
class Flow(val blocks: List<Block>, val links: List<Scheme.Link>) {
    class Block(val id: String, val text: String, val shape: Scheme.Shape)
    /** Середина блока. */
    class Spot(val x: Float, val y: Float)

    /** На каком шаге от начала каждый блок: длиннейший путь до него, петли не в счёт. */
    private val depth: IntArray
    /** Под кем блок стоит в раскладке; −1 — сам по себе. */
    private val above: IntArray

    init {
        val index = blocks.withIndex().associate { it.value.id to it.index }; val n = blocks.size
        val out = List(n) { i -> links.filter { it.from == blocks[i].id }.mapNotNull { index[it.to] }.distinct() }
        // Стрелки назад, к уже пройденному, порядка не меняют.
        val forward = ArrayList<Pair<Int, Int>>(); val state = IntArray(n)
        fun walk(i: Int) { state[i] = 1; for (j in out[i]) if (state[j] != 1) { forward += i to j; if (state[j] == 0) walk(j) }; state[i] = 2 }
        val roots = (0 until n).filter { i -> links.none { it.to == blocks[i].id && it.from != it.to } }
        for (i in roots + (0 until n)) if (state[i] == 0) walk(i)
        depth = IntArray(n); repeat(n) { for ((a, b) in forward) if (depth[b] < depth[a] + 1) depth[b] = depth[a] + 1 }
        above = IntArray(n) { b -> forward.firstOrNull { (a, to) -> to == b && depth[a] == depth[b] - 1 }?.first ?: -1 }
    }
    private fun below(i: Int) = above.indices.filter { above[it] == i }

    /** Места блоков; [sizes] — их ширина и высота. null — в [wide] не помещается, как ни клади. */
    fun lay(sizes: List<Pair<Float, Float>>, wide: Float): List<Spot>? = lay(sizes, wide, down = true) ?: lay(sizes, wide, down = false)

    private fun lay(sizes: List<Pair<Float, Float>>, wide: Float, down: Boolean): List<Spot>? {
        // Поперёк хода блоки стоят рядом, вдоль — шагами.
        fun across(i: Int) = if (down) sizes[i].first else sizes[i].second
        fun along(i: Int) = if (down) sizes[i].second else sizes[i].first
        val gap = if (down) 24f else 18f; val said = links.any { it.text.isNotBlank() }
        fun span(i: Int): Float = maxOf(across(i) + gap, below(i).sumOf { span(it).toDouble() }.toFloat())
        val roots = above.indices.filter { above[it] < 0 }; val whole = roots.sumOf { span(it).toDouble() }.toFloat() - gap
        val steps = FloatArray((depth.maxOrNull() ?: 0) + 1); for (i in blocks.indices) steps[depth[i]] = maxOf(steps[depth[i]], along(i))
        // Подписи у стрелок нужно место: над стрелкой вбок или рядом со стрелкой вниз.
        val between = if (down) (if (said) 62f else 40f) else if (said) minOf(links.maxOf { it.text.length } * 8f + 34f, 170f) else 46f
        if ((if (down) whole else steps.sum() + between * (steps.size - 1)) > wide) return null
        val start = FloatArray(steps.size); for (k in 1 until steps.size) start[k] = start[k - 1] + steps[k - 1] + between
        val spots = arrayOfNulls<Spot>(blocks.size)
        fun put(i: Int, from: Float) {
            val room = span(i); val middle = from + (room - gap) / 2; val step = start[depth[i]] + steps[depth[i]] / 2
            spots[i] = if (down) Spot(middle, step) else Spot(start[depth[i]] + along(i) / 2, middle)
            var at = from + (room - below(i).sumOf { span(it).toDouble() }.toFloat()) / 2
            for (j in below(i)) { put(j, at); at += span(j) }
        }
        var at = 0f; for (i in roots) { put(i, at); at += span(i) }
        return spots.map { checkNotNull(it) }
    }

    companion object {
        private const val MOST = 24
        // Разбор на Android строже обычной Java: скобки } и ] экранируем и там, где Java прощает.
        private val NODE = Regex("""\s*([\p{L}\p{N}_]+)(?:\s*(?:\(\((.+?)\)\)|\(\[(.+?)\]\)|\[\[(.+?)\]\]|\["(.+?)"\]|\[(.+?)\]|\{\{(.+?)\}\}|\{(.+?)\}|\((.+?)\)))?""")
        private val LINK = Regex("""\s*(?:(-->|---|-\.->|==>|--x|--o)\s*(?:\|([^|]*)\|)?|--\s*([^-|>]+?)\s*(-->|---))""")
        private val SKIP = Regex("""^(?:(?:flowchart|graph|subgraph|end|classDef|class|style|linkStyle|direction|click)\b|%%|```).*""")

        /** null — блоков со связями не нашлось. */
        fun read(text: String): Flow? {
            val blocks = LinkedHashMap<String, Block>(); val links = ArrayList<Scheme.Link>()
            fun clean(s: String) = s.trim().trim('"').replace(Regex("<br ?/?>"), "\n").replace("**", "").trim()
            for (raw in text.lines().flatMap { it.split(';') }) {
                val line = raw.trim(); if (line.isEmpty() || SKIP.matches(line)) continue
                var at = 0
                fun nodes(): List<String> {
                    val all = ArrayList<String>()
                    while (true) {
                        val m = NODE.matchAt(line, at) ?: return all
                        at = m.range.last + 1; val id = m.groupValues[1]; val group = (2..9).firstOrNull { m.groupValues[it].isNotEmpty() }
                        val shape = when (group) { 2 -> Scheme.Shape.Circle; 3, 9 -> Scheme.Shape.Round; 7, 8 -> Scheme.Shape.Diamond; else -> Scheme.Shape.Rect }
                        // Текст блока обычно стоит там, где он назван впервые, но бывает и позже.
                        if (group != null || id !in blocks) blocks[id] = Block(id, if (group == null) id else clean(m.groupValues[group]), shape)
                        all += id
                        val more = Regex("""\s*&""").matchAt(line, at) ?: return all; at = more.range.last + 1
                    }
                }
                var from = nodes()
                while (from.isNotEmpty()) {
                    val m = LINK.matchAt(line, at) ?: break; at = m.range.last + 1
                    val to = nodes(); val said = clean(m.groupValues[2] + m.groupValues[3]); val arrow = (m.groupValues[1] + m.groupValues[4]) != "---"
                    for (a in from) for (b in to) links += Scheme.Link(a, b, said, arrow)
                    from = to
                }
            }
            val all = blocks.values.take(MOST); val ids = all.mapTo(HashSet()) { it.id }
            return if (all.isEmpty()) null else Flow(all, links.filter { it.from in ids && it.to in ids && it.from != it.to }.distinct())
        }
    }
}
