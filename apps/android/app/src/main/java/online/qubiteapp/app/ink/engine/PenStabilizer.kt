package online.qubiteapp.app.ink.engine

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Адаптивная стабилизация пера: фильтр «One Euro» (Casiez, Roussel, Vogel, 2012).
 *
 * Медленно ведёшь — сильнее убирает дрожь; быстро — почти не вмешивается, поэтому линия не отстаёт от пера.
 * Отставание на скорости ограничено: не больше [lagDp] при любой быстроте. В углу перо само замедляется,
 * линия его догоняет, и угол остаётся углом.
 *
 * Координаты — в dp экрана (с учётом масштаба), время — в миллисекундах. Один экземпляр на холст, [reset] перед штрихом.
 */
class PenStabilizer {
    var x = 0f; private set
    var y = 0f; private set
    private var rawX = 0f
    private var rawY = 0f
    private var speed = 0f
    private var time = 0L
    private var started = false
    private var minCutoff = 0f
    private var beta = 0f

    /** [strength] 0 — выключено, 1 — самая плавная линия. */
    fun reset(strength: Float) {
        started = false; speed = 0f
        val s = strength.coerceIn(0f, 1f)
        minCutoff = MAX_CUTOFF * (MIN_CUTOFF / MAX_CUTOFF).pow(s)
        beta = 1f / (2f * PI.toFloat() * lagDp(s))
    }

    fun add(nextX: Float, nextY: Float, millis: Long) {
        if (!started) {
            started = true; x = nextX; y = nextY; rawX = nextX; rawY = nextY; time = millis
            return
        }
        // Планшет иногда присылает две точки с одним временем; 1 мс не даёт делить на ноль.
        val seconds = (millis - time).coerceAtLeast(1L) / 1000f
        val current = hypot(nextX - rawX, nextY - rawY) / seconds
        speed += (current - speed) * weight(SPEED_CUTOFF, seconds)
        val weight = weight(minCutoff + beta * speed, seconds)
        x += (nextX - x) * weight; y += (nextY - y) * weight
        rawX = nextX; rawY = nextY; time = millis
    }

    private fun weight(cutoff: Float, seconds: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / seconds)
    }

    companion object {
        const val DEFAULT_STRENGTH = .45f
        private const val MAX_CUTOFF = 14f
        private const val MIN_CUTOFF = .7f
        private const val SPEED_CUTOFF = 6f
        /** На сколько dp линия может отстать от быстрого пера: 0,6 при слабой силе и 14 при полной. */
        fun lagDp(strength: Float): Float = .6f * (14f / .6f).pow(strength.coerceIn(0f, 1f))
    }
}
