package online.qubiteapp.app.ink.engine

import kotlin.math.abs
import kotlin.math.hypot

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

/** Палец лёг на экран: когда и где, px. */
class Landing(val time: Long, val x: Float, val y: Float)

/**
 * Щипок, который забрал сам планшет. У Lenovo, если три пальца легли почти разом, касание уходит системе, под её жест тремя пальцами:
 * лист видит два пальца и отмену через миг после них (записи владельца 29.12.2026: так пропадали 35 щипков из 42). Что пальцы делали
 * дальше, уже не узнать, но что это был щипок — видно, а что он значил, подскажет обстановка: см. `InkView.regain`.
 */
object Stolen {
    /** [x], [y] — середина пальцев, [apart] — как далеко они от неё легли: сводят издалека, а разводят сложенные вместе. */
    class Place(val x: Float, val y: Float, val apart: Float)
    /** Дольше стольких мс система не думает; отмена позже — это уже перо, ладонь или край экрана. */
    private const val TAKEN_MS = 60L

    /** [landed] — пальцы по порядку, [cancelled] — когда касание отменили. null — не щипок. */
    fun place(landed: List<Landing>, cancelled: Long): Place? {
        if (landed.size < 2 || cancelled - landed.first().time > TAKEN_MS) return null
        val x = landed.map { it.x }.average().toFloat(); val y = landed.map { it.y }.average().toFloat()
        return Place(x, y, landed.map { hypot(it.x - x, it.y - y) }.average().toFloat())
    }
}
