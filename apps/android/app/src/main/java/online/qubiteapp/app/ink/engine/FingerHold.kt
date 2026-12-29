package online.qubiteapp.app.ink.engine

/**
 * Палец прижат к листу — в руке другой инструмент, палец убрали — снова прежний. Загвоздка в том, что многие планшеты отбирают
 * палец, как только рядом перо: касание отменяется или «отрывается» само, хотя палец лежит, где лежал. Поэтому, если палец пропал и
 * тут же появилось перо, считаем, что его держат, пока перо не уйдёт от экрана. Время — мс по часам событий.
 */
class FingerHold {
    private enum class Finger { Off, Down, Gone, Taken }
    private var finger = Finger.Off
    private var gone = 0L
    private var penCame = NEVER
    private var penLast = NEVER

    val on get() = finger != Finger.Off
    /** Перо уже показалось, пока держат палец. */
    var penSeen = false; private set
    /** Палец не виден: решает время — звать [check]. */
    val doubtful get() = finger == Finger.Gone || finger == Finger.Taken

    /** Палец прижали и держат. */
    fun begin() { finger = Finger.Down; penSeen = false }
    fun stop() { finger = Finger.Off }

    /** Перо у экрана: висит или касается. */
    fun pen(time: Long) {
        if (time - penLast > LEFT_MS) penCame = time
        penLast = time; penSeen = true
        if (finger == Finger.Gone) finger = Finger.Taken
    }

    /** Палец пропал: оторвался или касание [cancelled] системой. */
    fun lifted(time: Long, cancelled: Boolean) {
        if (finger != Finger.Down) return
        val near = time - penLast < NEAR_MS
        finger = when {
            // Перо давно у экрана, а палец всё это время было видно: планшет отдаёт обоих, и палец подняли на самом деле.
            near && !cancelled && time - penCame > ARRIVES_MS -> Finger.Off
            near -> Finger.Taken
            else -> Finger.Gone.also { gone = time }
        }
    }

    /** Держат ли ещё. [writes] — перо сейчас на листе. */
    fun check(time: Long, writes: Boolean): Boolean {
        if (finger == Finger.Gone && time - gone > WAIT_MS || finger == Finger.Taken && !writes && time - penLast > LEFT_MS) finger = Finger.Off
        return on
    }

    companion object {
        /** Как часто звать [check]. */
        const val CHECK_MS = 100L
        /** Перо только что подошло: если палец пропал за это время, его отобрал планшет. */
        private const val ARRIVES_MS = 150L
        private const val NEAR_MS = 250L
        /** Столько ждём перо после того, как пропал палец. */
        private const val WAIT_MS = 350L
        /** Перо не видно столько — его убрали, а не подняли между движениями. */
        private const val LEFT_MS = 900L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
