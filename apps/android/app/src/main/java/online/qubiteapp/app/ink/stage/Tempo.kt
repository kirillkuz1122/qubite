package online.qubiteapp.app.ink.stage

import kotlin.math.exp

/**
 * С какой скоростью вести перо. Коротким рисунком можно любоваться, а длинный не должен задерживать: чем больше ещё не нарисовано, тем
 * быстрее рука, и к концу она снова спокойна. Пока модель пишет ([open]), отстаём от неё не больше чем на [LAG] — и линии идут без пауз.
 */
object Tempo {
    private const val LAG = 900f
    private const val CALM = 700f
    /** Длиннее этого не растягиваем: и два листа почерком ложатся секунд за двадцать. */
    private const val LONG = 2_600f
    private const val MOST = 120f

    /** Во сколько раз быстрее живой руки, когда осталось [left] мс её работы. */
    fun speed(left: Float, open: Boolean): Float = (left / ((if (open) LAG else CALM) + minOf(left * .08f, LONG))).coerceIn(1f, MOST)

    /** Рука не меняет скорость рывком: новая скорость через [dt] мс. */
    fun ease(now: Float, goal: Float, dt: Float): Float = now + (goal - now) * (1 - exp(-dt / if (goal > now) 90f else 160f))
}
