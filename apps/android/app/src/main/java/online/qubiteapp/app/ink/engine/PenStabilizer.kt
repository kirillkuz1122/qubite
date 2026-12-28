package online.qubiteapp.app.ink.engine

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.tight

/**
 * Как сглаживать перо; всё, кроме [rope], — от 0 до 1.
 *
 * [strength] — общая сила. [slow] и [fast] — какая её доля достаётся медленной и быстрой линии (это и есть адаптивность:
 * на медленной видна дрожь, на быстрой важнее форма букв). [corners] — насколько беречь острые углы. [pressure] — насколько
 * ровнять нажим. [taper] — сужение концов. [rope] — «Верёвка»: линию тянет за пером на длинной верёвке, для спокойных кривых.
 */
data class Steady(
    val rope: Boolean = false, val strength: Float = .55f, val slow: Float = .9f, val fast: Float = .5f,
    val corners: Float = .6f, val pressure: Float = .4f, val taper: Float = 0f,
) {
    companion object {
        /** Плавность готового письма: 0 — чуть-чуть, 1 — без единой дрожи. Сильнее нельзя: у букв пропали бы петли. */
        fun letters(smooth: Float) = Steady(strength = .25f + .65f * smooth, slow = 1f, fast = .6f + .4f * smooth, corners = .6f - .35f * smooth, pressure = .3f + .5f * smooth)
        val CALM = Steady(strength = .55f)
        val PRESETS = listOf(
            "Слабо" to Steady(strength = .25f, slow = .8f, fast = .4f, corners = .7f, pressure = .2f),
            "Адаптивно" to CALM,
            "Сильно" to Steady(strength = .72f, slow = 1f, fast = .75f, corners = .5f, pressure = .6f),
            "Плавно" to Steady(strength = .9f, slow = 1f, fast = 1f, corners = .25f, pressure = .8f, taper = .4f),
        )
    }
}

/**
 * Адаптивная стабилизация пера, без отставания.
 *
 * Обычные фильтры тянут линию позади пера: чем сильнее сглаживание, тем дальше она отстаёт и тем мельче выходят буквы.
 * Здесь линия всегда доходит до пера, а сглаживается то, что уже позади: у каждой точки видно соседей с обеих сторон, поэтому
 * окно симметричное. Последний кусок длиной [reach] ещё меняется, дальше точка застывает ([settled]).
 *
 * Сглаживание — гауссово окно вдоль линии, дважды (2S − S²): так дрожь уходит, а петли букв почти не съёживаются.
 * В острых углах линия закреплена и по разные стороны угла сглаживается отдельно.
 *
 * Координаты — в dp экрана (с учётом масштаба), время — в миллисекундах от начала штриха. Один экземпляр на холст, [reset] перед штрихом.
 */
class PenStabilizer {
    /** Готовая линия: x, y, нажим, мс — подряд, [count] точек. */
    var line = FloatArray(1024 * STRIDE); private set
    var count = 0; private set
    /** Столько первых точек больше не изменится. */
    var settled = 0; private set
    /** Перо и конец верёвки: чтобы показать саму верёвку. */
    var penX = 0f; private set
    var penY = 0f; private set
    val tipX get() = if (count == 0) penX else x[count - 1]
    val tipY get() = if (count == 0) penY else y[count - 1]

    private var steady = Steady()
    private var sigma = 0f
    private var gap = MIN_GAP
    private var arm = 0f
    private var sharp = Float.MAX_VALUE
    private var taper = 0f
    private var rope = 0f
    /** Насколько позади пера линия ещё меняется, dp. */
    var reach = 0f; private set

    // По точкам: куда шла линия (без верёвки — само перо), где было перо, нажим, время, путь от начала, скорость.
    private var x = FloatArray(1024); private var y = FloatArray(1024)
    private var handX = FloatArray(1024); private var handY = FloatArray(1024)
    private var force = FloatArray(1024); private var time = FloatArray(1024)
    private var path = FloatArray(1024); private var speed = FloatArray(1024)
    // После первого прохода.
    private var sx = FloatArray(1024); private var sy = FloatArray(1024); private var sf = FloatArray(1024)
    private var bend = FloatArray(1024)
    private var corner = BooleanArray(1024)
    private var passed = 0
    private var bent = 0
    private var judged = 0
    private var loose = false
    private var done = false

    fun handX(i: Int) = handX[i]
    fun handY(i: Int) = handY[i]
    /** Как давили на самом деле; null — нажим линии такой же. */
    fun hand(): FloatArray? = if (steady.pressure <= 0f && taper <= 0f) null else FloatArray(count) { force[it].coerceIn(0f, 1f) }

    fun reset(steady: Steady) {
        this.steady = steady
        count = 0; settled = 0; passed = 0; bent = 0; judged = 0; loose = false; done = false
        // Верёвка сглаживает сама, окно остаётся небольшим.
        sigma = if (steady.rope) width(.35f) else if (steady.strength <= 0f) 0f else width(steady.strength)
        val widest = REACH * sigma * maxOf(steady.slow, steady.fast)
        rope = if (steady.rope) ropeDp(steady.strength) else 0f
        gap = maxOf(MIN_GAP, widest / 24f)
        arm = (1.2f * sigma).coerceIn(2.5f, 12f)
        sharp = if (steady.corners <= .02f) Float.MAX_VALUE else (130f - 90f * steady.corners) * PI.toFloat() / 180f
        taper = steady.taper * 90f
        reach = if (sigma <= 0f && taper <= 0f) 0f else maxOf(2 * widest + 2 * arm, taper)
    }

    /** Новый замер пера. */
    fun add(nextX: Float, nextY: Float, pressure: Float, millis: Float) {
        penX = nextX; penY = nextY
        if (rope <= 0f || count == 0) { push(nextX, nextY, pressure, millis); smooth(); return }
        val gone = hypot(nextX - tipX, nextY - tipY)
        if (gone <= rope) return
        val k = 1 - rope / gone
        push(tipX + (nextX - tipX) * k, tipY + (nextY - tipY) * k, pressure, millis)
        smooth()
    }

    /** Перо поднято: линия дотянута, все точки застыли. */
    fun finish() {
        if (rope > 0f && count > 0) {
            val fromX = tipX; val fromY = tipY; val far = hypot(penX - fromX, penY - fromY)
            val steps = (far / 2f).toInt(); val force = force[count - 1]; val time = time[count - 1]
            for (i in 1..steps) push(fromX + (penX - fromX) * i / steps, fromY + (penY - fromY) * i / steps, force, time + i)
        }
        done = true
        smooth()
        settled = count
    }

    private fun push(nextX: Float, nextY: Float, pressure: Float, millis: Float) {
        // Последняя точка — всегда само перо; пока она ближе [gap] к прошлой, её заменяет следующая.
        if (loose && count >= 2) { count--; loose = false }
        if (count == x.size) grow()
        val i = count++
        x[i] = nextX; y[i] = nextY; handX[i] = penX; handY[i] = penY; force[i] = pressure
        time[i] = if (i == 0) millis else maxOf(millis, time[i - 1] + 1)
        corner[i] = false
        if (i == 0) { path[0] = 0f; speed[0] = 0f; return }
        val step = hypot(nextX - x[i - 1], nextY - y[i - 1])
        path[i] = path[i - 1] + step
        var j = i - 1
        while (j > 0 && time[i] - time[j] < SPEED_MS) j--
        speed[i] = (path[i] - path[j]) / maxOf(1f, time[i] - time[j]) * 1000f
        loose = step < gap
    }

    private fun grow() {
        val size = x.size * 2
        x = x.copyOf(size); y = y.copyOf(size); handX = handX.copyOf(size); handY = handY.copyOf(size)
        force = force.copyOf(size); time = time.copyOf(size); path = path.copyOf(size); speed = speed.copyOf(size)
        sx = sx.copyOf(size); sy = sy.copyOf(size); sf = sf.copyOf(size); bend = bend.copyOf(size); corner = corner.copyOf(size)
        line = line.copyOf(size * STRIDE)
    }

    private fun width(i: Int): Float {
        val u = ((speed[i] - SLOW) / (FAST - SLOW)).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        return sigma * (steady.slow + (steady.fast - steady.slow) * u)
    }

    private fun smooth() {
        val end = path[count - 1]
        findCorners(end)
        val even = steady.pressure
        for (i in minOf(passed, count - 1) until count) window(i, x, y, force) { px, py, pf -> sx[i] = px; sy[i] = py; sf[i] = force[i] + (pf - force[i]) * even }
        for (i in minOf(settled, count - 1) until count) window(i, sx, sy, sf) { px, py, _ ->
            val at = i * STRIDE
            line[at] = 2 * sx[i] - px; line[at + 1] = 2 * sy[i] - py
            line[at + 2] = if (taper <= 0f) sf[i] else sf[i] * thin(minOf(path[i], end - path[i]))
            line[at + 3] = time[i]
        }
        val half = reach - (reach - 2 * arm) / 2
        // Последняя точка может быть ещё временной: её не закрепляем никогда.
        while (passed < count - 2 && end - path[passed] >= half) passed++
        while (settled < count - 2 && end - path[settled] >= reach) settled++
    }

    private fun thin(far: Float) = .1f + .9f * sqrt((far / taper).coerceIn(0f, 1f))

    /** Гауссово среднее вокруг точки [i] между двумя ближайшими углами. За краем — отражение, поэтому сам край остаётся на месте. */
    private inline fun window(i: Int, px: FloatArray, py: FloatArray, pf: FloatArray, put: (Float, Float, Float) -> Unit) {
        val width = width(i)
        if (width < .2f || corner[i] || i == 0 || i == count - 1) { put(px[i], py[i], pf[i]); return }
        val far = REACH * width; val here = path[i]
        var ax = 0f; var ay = 0f; var af = 0f; var all = 0f
        var first = i
        while (first > 0 && here - path[first] < far && !(corner[first] && first != i)) first--
        var last = i
        while (last < count - 1 && path[last] - here < far && !(corner[last] && last != i)) last++
        val startEdge = first == 0 || corner[first]; val endEdge = last == count - 1 || corner[last]
        for (j in first..last) {
            val mass = (path[minOf(j + 1, last)] - path[maxOf(j - 1, first)]).coerceAtLeast(.001f)
            var w = bell((path[j] - here) / width) * mass
            ax += w * px[j]; ay += w * py[j]; af += w * pf[j]; all += w
            if (startEdge) {
                w = bell((here + path[j] - 2 * path[first]) / width) * mass
                if (w > 0f) { ax += w * (2 * px[first] - px[j]); ay += w * (2 * py[first] - py[j]); af += w * pf[j]; all += w }
            }
            if (endEdge) {
                w = bell((2 * path[last] - path[j] - here) / width) * mass
                if (w > 0f) { ax += w * (2 * px[last] - px[j]); ay += w * (2 * py[last] - py[j]); af += w * pf[j]; all += w }
            }
        }
        put(ax / all, ay / all, af / all)
    }

    /** Угол — место, где направление на длине [arm] до и после меняется сильнее [sharp] и сильнее, чем у соседей. */
    private fun findCorners(end: Float) {
        if (sigma <= 0f || sharp == Float.MAX_VALUE) return
        while (bent < count - 1 && (done || end - path[bent] >= arm)) { bend[bent] = turn(bent); bent++ }
        while (judged < bent && (done || end - path[judged] >= 2 * arm)) {
            val i = judged++
            if (bend[i] < sharp) continue
            var best = true
            var j = i - 1
            while (best && j >= 0 && path[i] - path[j] <= arm) { if (bend[j] > bend[i] || corner[j]) best = false; j-- }
            j = i + 1
            while (best && j < bent && path[j] - path[i] <= arm) { if (bend[j] > bend[i]) best = false; j++ }
            if (best && i >= settled) corner[i] = true
        }
    }

    private fun turn(i: Int): Float {
        var a = i
        while (a > 0 && path[i] - path[a] < arm) a--
        var b = i
        while (b < count - 1 && path[b] - path[i] < arm) b++
        if (path[i] - path[a] < arm * .5f || path[b] - path[i] < arm * .5f) return 0f
        val ux = x[i] - x[a]; val uy = y[i] - y[a]; val vx = x[b] - x[i]; val vy = y[b] - y[i]
        val length = hypot(ux, uy) * hypot(vx, vy)
        return if (length < .001f) 0f else acos(((ux * vx + uy * vy) / length).coerceIn(-1f, 1f))
    }

    companion object {
        const val STRIDE = 4
        /** Точки ближе этого, dp, не нужны: меньше точности стекла. */
        private const val MIN_GAP = .35f
        /** Окно — столько сигм. */
        private const val REACH = 2.5f
        private const val SPEED_MS = 40f
        /** Скорости, dp/с: ниже — «медленная» линия, выше — «быстрая». */
        private const val SLOW = 80f
        private const val FAST = 700f

        /** Полуширина окна (сигма), dp: 0,6 почти не видна, 26 выпрямляет даже волны. */
        fun width(strength: Float): Float = .6f * (26f / .6f).pow(strength.coerceIn(0f, 1f))
        fun ropeDp(strength: Float): Float = 5f * (100f / 5f).pow(strength.coerceIn(0f, 1f))

        private val BELL = FloatArray(251) { exp(-.5f * (it / 100f) * (it / 100f)) }
        private fun bell(t: Float): Float { val i = ((if (t < 0) -t else t) * 100f).toInt(); return if (i > 250) 0f else BELL[i] }

        /** Сгладить готовую линию заново. [raw] — x, y подряд в dp, [points] — её же точки листа: из них время, а нажим — если нет [press]. */
        fun again(raw: FloatArray, points: FloatArray, steady: Steady, press: FloatArray? = null): PenStabilizer = PenStabilizer().apply {
            reset(steady)
            for (i in 0 until raw.size / 2) add(raw[i * 2], raw[i * 2 + 1], press?.get(i) ?: points[i * STRIDE + 2], points[i * STRIDE + 3])
            finish()
        }
    }
}

/**
 * Уже написанные штрихи другой линией: [thick] — во сколько раз толще, [press] — нажим (0 — ровная линия, 1 — как был), [smooth] —
 * плавность. У старых штрихов нет записи движения — тогда сглаживается сама линия.
 */
fun List<InkStroke>.relined(thick: Float, smooth: Float, press: Float): List<InkStroke> {
    val usual = flatMap { s -> (0 until s.count).map(s::pressure) }.let { if (it.isEmpty()) .5f else it.average().toFloat() }
    val high = map { it.tight.height }.sorted().let { it.getOrElse(it.size * 3 / 4) { 1f } }.coerceAtLeast(1e-3f)
    return map { s ->
        if (s.shape) return@map s.thicker(thick)
        fun pressed(was: Float) = (usual + (was - usual) * press).coerceIn(.02f, 1f)
        val points = if (press == 1f) s.points else FloatArray(s.points.size) { if (it % PenStabilizer.STRIDE == 2) pressed(s.points[it]) else s.points[it] }
        val own = s.press?.let { p -> if (press == 1f) p else FloatArray(p.size) { pressed(p[it]) } }
        val hand = s.raw ?: FloatArray(s.count * 2) { s.points[it / 2 * PenStabilizer.STRIDE + it % 2] }
        s.thicker(thick, points, hand, if (s.raw == null) LETTER_DP / high else s.zoom, own).let { if (smooth == 0f) it else it.steadied(Steady.letters(smooth)) }
    }
}
/** Такой высоты для сглаживания строчная буква, какой бы её ни написали на листе. */
const val LETTER_DP = 50f

/** Та же линия, сглаженная заново — по тому, как шла рука. Фигуры и штрихи без этой записи остаются как есть. */
fun InkStroke.steadied(steady: Steady): InkStroke {
    val hand = raw
    if (hand == null || shape || hand.size < 4) return this
    val pen = PenStabilizer.again(FloatArray(hand.size) { hand[it] * zoom }, points, steady, press)
    return drawn(FloatArray(pen.count * PenStabilizer.STRIDE) { if (it % PenStabilizer.STRIDE < 2) pen.line[it] / zoom else pen.line[it] },
        FloatArray(pen.count * 2) { (if (it % 2 == 0) pen.handX(it / 2) else pen.handY(it / 2)) / zoom }, pen.hand())
}
