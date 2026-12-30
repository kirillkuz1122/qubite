package online.qubiteapp.app.ink.engine

import kotlin.math.PI
import kotlin.math.abs

/**
 * Наклон пера по ходу линии: мс и наклон подряд, 0 — перо стоит прямо, 1 — лежит. Точки линии сглаживаются, режутся ластиком и
 * считаются заново, а время у них своё, — поэтому наклон лежит отдельно, по времени, и ничего из этого его не касается.
 */
class LeanLog {
    private var data = FloatArray(64); private var size = 0
    fun clear() { size = 0 }
    fun add(ms: Float, lean: Float) {
        // Держат перо обычно ровно: пока наклон почти тот же, хватает начала и конца.
        val same = size >= 4 && abs(data[size - 1] - lean) < SAME && abs(data[size - 3] - lean) < SAME
        if (!same) { if (size == data.size) data = data.copyOf(size * 2); size += 2 }
        data[size - 2] = ms; data[size - 1] = lean
    }
    fun at(ms: Float) = leanAt(data, ms, size)
    fun samples(): FloatArray = data.copyOf(size)
    private companion object { const val SAME = .02f }
}

/** Карандаш наклонили — он штрихует боком грифеля: шире и светлее. До [UPRIGHT] радиан (~24°) пишут кончиком, к [FLAT] (~55°) — боком. */
object PencilSide {
    const val UPRIGHT = .42f
    const val FLAT = .96f
    /** Лежащий шире во столько раз, а его рыхлый слой — ещё в [LOOSE]. */
    const val WIDER = 4.0f
    const val LOOSE = 1.35f
    /** Насколько карандаш лежит в мгновение [ms]: 0 — кончиком, 1 — боком грифеля. */
    fun at(lean: FloatArray?, ms: Float) = if (lean == null) 0f else ((leanAt(lean, ms) * (PI.toFloat() / 2) - UPRIGHT) / (FLAT - UPRIGHT)).coerceIn(0f, 1f)
}

/** Наклон в мгновение [ms]; между замерами — по прямой. */
fun leanAt(samples: FloatArray, ms: Float, size: Int = samples.size): Float {
    if (size == 0) return 0f
    var low = 0; var high = size / 2 - 1
    while (low < high) { val middle = (low + high) / 2; if (samples[middle * 2] < ms) low = middle + 1 else high = middle }
    if (low == 0 || samples[low * 2] <= ms) return samples[low * 2 + 1]
    val a = low - 1; val k = (ms - samples[a * 2]) / (samples[low * 2] - samples[a * 2]).coerceAtLeast(1e-3f)
    return samples[a * 2 + 1] + (samples[low * 2 + 1] - samples[a * 2 + 1]) * k.coerceIn(0f, 1f)
}
