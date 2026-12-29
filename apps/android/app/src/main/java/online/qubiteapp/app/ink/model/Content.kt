package online.qubiteapp.app.ink.model

import kotlin.random.Random

/** Слой. Первый есть всегда; скрытый не рисуется, закреплённый не правится. */
data class Layer(val id: Int, val name: String, val visible: Boolean = true, val opacity: Float = 1f, val locked: Boolean = false) {
    companion object {
        const val FIRST = 0
        val START = listOf(Layer(FIRST, "Слой 1"))
        fun new(name: String) = Layer(Random.nextInt(1, Int.MAX_VALUE), name)
    }
}

/**
 * Вид бумаги сверх вида разлиновки: [step] — шаг клетки, строк или точек в единицах листа (0 — обычный), [margin] — поле слева
 * (0 — нет), [tint] — цвет бумаги (0 — обычный), [template] — печатная основа: `hand:N` — прописи, иначе имя файла тетради.
 */
data class PageStyle(val step: Float = 0f, val margin: Float = 0f, val tint: Int = 0, val template: String = "") {
    companion object { val PLAIN = PageStyle() }
}

/** Всё, что лежит на листе. [layers] — снизу вверх. Неизменяемо, как и предметы. */
class Content(val items: List<InkItem> = emptyList(), val layers: List<Layer> = Layer.START, val style: PageStyle = PageStyle.PLAIN) {
    /** Видимые слои снизу вверх, внутри слоя — в том порядке, в каком рисовать. */
    val order: List<Pair<Layer, List<InkItem>>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val known = layers.mapTo(HashSet()) { it.id }
        // Слой удалили на другом устройстве, а здесь на нём рисовали: рисунок не пропадает, он на первом.
        val all = items.groupBy { if (it.place.layer in known) it.place.layer else layers.first().id }
        layers.filter { it.visible && it.opacity > 0f }.map { layer -> layer to all[layer.id].orEmpty().sortedBy(::rank) }
    }
    /** Всё видимое подряд, снизу вверх: последнее — верхнее. */
    val stack: List<InkItem> by lazy(LazyThreadSafetyMode.PUBLICATION) { order.flatMap { it.second } }
    private val byId by lazy(LazyThreadSafetyMode.PUBLICATION) { layers.associateBy { it.id } }
    fun layer(item: InkItem) = byId[item.place.layer] ?: layers.first()

    /** Можно ли выделить, стереть, подвинуть. */
    fun free(item: InkItem) = !item.place.locked && layer(item).let { it.visible && !it.locked }
    /**
     * Слой [top] лёг на [below], а на листе ничего не поменялось: прозрачность слоёв, если она разная, перешла к самим линиям. null —
     * так не выйдет: слой скрыт, у картинок и текста своей прозрачности нет, а полупрозрачные линии пересекаются — слоем они гаснут
     * разом, а по одной темнели бы на пересечении. Считать это на большом листе небыстро: не на главном потоке.
     */
    fun merged(top: Layer, below: Layer): Content? {
        if (!top.visible || !below.visible) return null
        val low = items.filter { layer(it).id == below.id }; val high = items.filter { layer(it).id == top.id }
        fun clash(asks: (InkItem, InkItem) -> Boolean) = InkGeometry.anyMeet(low + high, asks)
        fun apart(a: InkItem, b: InkItem) = layer(a).id != layer(b).id
        // В одном слое заливка ложится под линии: заливка верхнего слоя ушла бы под то, что сейчас закрывает.
        fun sinks(a: InkItem, b: InkItem) = if (layer(a).id == top.id) rank(a) < rank(b) else rank(b) < rank(a)
        // Верхние — после нижних, когда бы их ни нарисовали.
        fun joined(shown: (InkItem, Layer) -> InkItem) = items.filter { layer(it).id != below.id && layer(it).id != top.id } + low.map { shown(it, below) } + high.map { shown(it, top) }.map { it.at(it.place.copy(layer = below.id)) }
        val rest = layers.filter { it.id != top.id }
        if (top.opacity == below.opacity && !clash { a, b -> apart(a, b) && (top.opacity < 1f || sinks(a, b)) }) return with(joined { item, _ -> item }, rest)
        if ((low + high).any { layer(it).opacity < 1f && it !is InkStroke && it !is Area } || clash { a, b -> if (apart(a, b)) sinks(a, b) else layer(a).opacity < 1f }) return null
        return with(joined { item, mine -> if (mine.opacity == 1f) item else if (item is InkStroke) item.faded(mine.opacity) else (item as Area).faded(mine.opacity) }, rest.map { if (it.id == below.id) it.copy(opacity = 1f) else it })
    }
    fun with(items: List<InkItem> = this.items, layers: List<Layer> = this.layers, style: PageStyle = this.style) = Content(items, layers, style)

    /**
     * Картинки — как вклеенные в тетрадь, на них пишут; заливка — под линиями, маркер — под чернилами, лента — поверх всего.
     * Остальное — в порядке появления.
     */
    private fun rank(item: InkItem) = when {
        item is Picture || item is Card -> 0
        item is Area -> 1
        item is InkStroke && item.pen == PenKind.Highlighter -> 2
        item is Table || item is Graph || item is Scheme -> 3
        item is Tape -> 5
        else -> 4
    }
}
