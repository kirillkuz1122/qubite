package online.qubiteapp.app.dev

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Что планшет на самом деле отдаёт приложению, словами: строка на событие и выводы — уживаются ли перо и палец и не забирает ли
 * касания сама система. Время — мс по часам событий.
 */
class TouchLog {
    enum class Who(val title: String) { Finger("палец"), Pen("перо"), Rubber("обратный конец пера"), Mouse("мышь") }
    /** [loud] — то, ради чего журнал и смотрят: отмены. */
    class Line(val time: Long, val text: String, val loud: Boolean = false)
    /** Касание: [press] — нажим 0…1, [spot] — ширина пятна, dp. */
    class Touch(val id: Int, val who: Who, val press: Float = 1f, val spot: Float = 0f)

    private val all = ArrayList<Line>()
    val lines: List<Line> get() = all
    private var began = NEVER
    /** Кто сейчас на экране. */
    private val down = LinkedHashMap<Int, Who>()
    private var penLast = NEVER; private var penCame = NEVER; private var above = false
    private var harder = 0f

    /** Больше всего пальцев сразу. */
    var most = 0; private set
    /** Палец коснулся, когда перо уже было рядом. */
    var together = false; private set
    /** Палец лежал, и подошло перо: через сколько мс его не стало; −1 — остался. */
    var taken: Long? = null; private set
    /** Сколько раз касание забрала система, а не перо. */
    var stolen = 0; private set

    private fun say(time: Long, text: String, loud: Boolean = false) {
        if (began == NEVER) began = time
        all += Line(time, text, loud); if (all.size > MOST) all.removeAt(0)
    }
    /** «12,345» — секунды от первого события. */
    fun clock(line: Line): String = String.format(Locale.ROOT, "%.3f", (line.time - began) / 1000f).replace('.', ',')
    private fun near(time: Long) = time - penLast < NEAR_MS
    private fun fingers() = down.values.count { it == Who.Finger }
    private fun pen(time: Long) {
        if (time - penLast > GAP_MS) penCame = time
        penLast = time
        // Палец лежит рядом с пером уже давно — значит, планшет отдаёт обоих.
        if (fingers() > 0 && time - penCame > STAYS_MS && taken == null) { taken = -1; say(time, "палец и перо видны вместе") }
    }

    fun hover(time: Long, leaves: Boolean) {
        if (leaves) { if (above) say(time, "перо ушло от экрана"); above = false; penLast = time; return }
        pen(time)
        if (!above) { above = true; say(time, "перо над экраном") }
    }

    fun down(time: Long, one: Touch) {
        val known = near(time)
        down[one.id] = one.who
        if (one.who == Who.Finger) {
            most = maxOf(most, fingers()); if (known) together = true
            say(time, "палец ${one.id + 1} лёг: пятно ${one.spot.roundToInt()}, всего ${fingers()}" + if (known) ", перо рядом" else "")
        } else { above = false; harder = one.press; pen(time); say(time, "${one.who.title} на экране") }
    }
    fun move(time: Long, one: Touch) { if (one.who != Who.Finger) { harder = maxOf(harder, one.press); pen(time) } }
    fun up(time: Long, one: Touch) {
        down.remove(one.id)
        if (one.who != Who.Finger) { penLast = time; say(time, "${one.who.title} поднято, нажим был до ${(harder * 100).roundToInt()}%"); return }
        // Перо только что подошло, а палец «оторвался»: его убрал планшет.
        if (near(time) && time - penCame < STAYS_MS) lost(time, "палец ${one.id + 1} пропал") else say(time, "палец ${one.id + 1} поднят")
    }
    fun cancel(time: Long) {
        val had = fingers(); down.clear()
        if (had == 0) { say(time, "касание отменено", true); return }
        if (near(time)) lost(time, "касание отменено") else { stolen++; say(time, "касание забрала система: было пальцев $had", true) }
    }
    private fun lost(time: Long, what: String) {
        val after = (time - penCame).coerceAtLeast(0); taken = after
        say(time, "$what: его отобрало перо" + if (after > 0) ", через $after мс" else "", true)
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE / 2
        private const val MOST = 400
        private const val NEAR_MS = 250L
        /** Перо не видно столько — подошло заново. */
        private const val GAP_MS = 700L
        private const val STAYS_MS = 300L
    }
}
