package online.qubiteapp.app.ink.engine

import kotlin.math.abs

/**
 * Коснулись несколькими пальцами и отпустили. Чем пальцев больше, тем дольше они ложатся и отрываются вразнобой, и рука при этом
 * чуть сжимается. Мерка двух пальцев для четырёх слишком строга: касание срабатывало через раз.
 */
object Taps {
    /** Почему это не касание. */
    enum class Slip(val says: String) { Long("держали слишком долго"), Far("пальцы поехали"), Pinch("пальцы сошлись или разошлись") }

    /** Дольше — уже держат. */
    fun time(fingers: Int) = if (fingers >= 3) 460L else 280L
    /** Насколько может уйти первый палец, dp. */
    fun reach(fingers: Int) = if (fingers >= 3) 24f else 8f
    /** С какого места это щипок, а не касание ([Trio.pull]). Щипок всей рукой размашистый, поэтому четырём верим почти до него самого. */
    fun pull(fingers: Int) = if (fingers >= 4) .95f else .6f

    /** null — касание. [ms] — от первого пальца до последнего, [shift] — куда ушёл первый, dp. */
    fun slip(fingers: Int, ms: Long, shift: Float, pull: Float): Slip? = when {
        ms >= time(fingers) -> Slip.Long
        fingers >= 3 && abs(pull) > pull(fingers) -> Slip.Pinch
        shift > reach(fingers) -> Slip.Far
        else -> null
    }
}
