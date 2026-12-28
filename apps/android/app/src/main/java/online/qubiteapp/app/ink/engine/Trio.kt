package online.qubiteapp.app.ink.engine

import kotlin.math.abs

/**
 * Щипок тремя пальцами или всей рукой: развели — вставить, свели — скопировать. Судим по всему жесту, когда пальцы
 * отрываются, а не по одному мигу: ложатся и отрываются они вразнобой. [least] — самый маленький размах, px: у пальцев,
 * сложенных вместе, он почти нулевой, и щипком показалась бы любая дрожь.
 */
class Trio(private val least: Float) {
    /** Во сколько раз раздвинули (больше единицы) или свели. */
    var ratio = 1f; private set
    /** Где середина пальцев. */
    var x = 0f; private set
    var y = 0f; private set
    /** Рядом держат перо: на экране может лежать и ладонь, поэтому верим только размашистому жесту. */
    var careful = false
    private var fingers = 0
    private var base = 1f
    val on get() = fingers > 0
    /** Куда и насколько: больше нуля — разводят, меньше — сводят; с единицы жест засчитан. */
    val pull get() = (ratio - 1) / if (!careful) .16f else if (ratio > 1) .35f else .3f

    fun start(careful: Boolean) { fingers = 0; ratio = 1f; this.careful = careful }

    /** Лежит [count] пальцев с серединой в [cx], [cy] и средним расстоянием до неё [spread]. */
    fun move(count: Int, cx: Float, cy: Float, spread: Float) {
        val now = maxOf(spread, least)
        // Палец добавился или ушёл: размах скачет, а раздвинуто столько же, сколько было.
        if (count != fingers) { base = now / ratio; fingers = count }
        ratio = now / base; x = cx; y = cy
    }

    /** Один оторвался раньше других, осталось [left]: щипок уже заметен — ведут дальше и двумя. */
    fun holds(left: Int) = left >= 3 || left == 2 && abs(pull) > SEEN

    companion object {
        /** С этого места жест виден на экране и это уже не касание. */
        const val SEEN = .3f
    }
}
