package online.qubiteapp.app.ui

import android.graphics.Canvas as Board
import android.graphics.Paint
import android.graphics.Path
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random
import kotlinx.coroutines.delay

/** Настроение помощника — как в `packages/ui/src/dots/engine.ts`. */
enum class Mood { Idle, Happy, Sad, Shut, Listen, Think, Talk, Angry }

/** Помощники «Атома Qubite» (D-131): тело — клетки, низ — ноль; глаза, рот и клюв — в тех же клетках от низа середины. */
enum class Atom(val cells: List<Pair<Float, Float>>, val high: Float, val eyes: List<Pair<Float, Float>>, val mouth: Float? = null, val glasses: Float = 0f, val beak: Float? = null, val mass: Float, val lean: Float) {
    /** Дела и проекты. */
    Proto(rounded(8, 22, 3f), 22f, listOf(-1.6f to 18.6f, 1.6f to 18.6f), mouth = 15.4f, mass = 2.1f, lean = 8f),
    /** Учёба: он живёт в тетради. */
    Neit(rounded(10, 16, 4f), 16f, listOf(-2.1f to 10.8f, 2.1f to 10.8f), mouth = 6.8f, glasses = 1.75f, mass = 1.9f, lean = 8f),
    /** Мысли и заметки. */
    Elik(rounded(7, 12, 3.5f), 12f, listOf(-1.1f to 8.4f, 1.3f to 8.4f), beak = 6.2f, mass = 1.3f, lean = 12f),
    /** Личное. */
    Foti(disc(9), 9.5f, listOf(-2.2f to 5.2f, 2.2f to 5.2f), mouth = 3f, mass = 2.4f, lean = 5f);

    val wide get() = cells.maxOf { it.first } - cells.minOf { it.first } + 1 + if (beak != null) 7 else 0
    fun color(c: QColors) = when (this) { Proto -> c.ink; Neit -> c.sky; Elik -> c.yellow; Foti -> c.orange }
}

private fun rounded(w: Int, h: Int, top: Float): List<Pair<Float, Float>> = buildList {
    for (j in 0 until h) for (i in 0 until w) {
        if ((i == 0 || i == w - 1) && j == 0) continue
        if (j >= h - top) {
            val cx = if (i < top) top - .5f else if (i > w - 1 - top) w - top - .5f else i.toFloat()
            if (hypot(i - cx, j - (h - top - .5f)) > top - .05f) continue
        }
        add(i - (w - 1) / 2f to j.toFloat())
    }
}
private fun disc(r: Int): List<Pair<Float, Float>> = buildList {
    for (j in 0..r) for (i in -r..r) if (i * i + (j + .5f) * (j + .5f) <= (r + .35f) * (r + .35f) && !(j == 0 && abs(i) == r)) add(i.toFloat() to j.toFloat())
}

/**
 * Живое тело из точек, перенос `DotEngine` с сайта: каждая точка — пружина к своему месту, тело гнётся от основания, глаза
 * следят за [aim]. Единицы — пиксели, начало — низ середины тела.
 */
class AtomBody(val kind: Atom, private val p: Float, seed: Int = 0) {
    private class Spring(var x: Float) { var v = 0f; var to = x }
    private val random = Random(seed)
    private val lean = Spring(0f); private val squash = Spring(1f); private val lift = Spring(0f); private val lx = Spring(0f); private val ly = Spring(0f)
    private val home = kind.cells.map { (u, h) -> Offset(u * p, (h + .5f) * p) }
    private val at = FloatArray(home.size * 2); private val speed = FloatArray(home.size * 2); private val weight = FloatArray(home.size) { .75f + random.nextFloat() * .5f }
    private val phase = random.nextFloat() * 6
    private var breath = 0f; private var blink = 0f; private var nextBlink = 1 + random.nextFloat() * 3
    private val tall = kind.high * p
    var mood = Mood.Idle
    /** Куда смотрит, от своих глаз; null — прямо. */
    var aim: Offset? = null
    /** Без движения: меняется только лицо. */
    var still = false
    /** Мелкий: дыхания всё равно не видно, и в покое он замирает. */
    var calm = false
    /** Ещё движется или вот-вот моргнёт: такому нужны кадры. Замершему — нет, и батарея цела. */
    fun restless(t: Float) = !still && (!calm || mood != Mood.Idle && mood != Mood.Happy && mood != Mood.Sad && mood != Mood.Shut || t >= nextBlink || t < blink + .1f || swing() > .02f)
    private fun swing() = listOf(lean, squash, lift, lx, ly).maxOf { abs(it.v) + abs(it.x - it.to) } + speed.maxOf { abs(it) } / p

    init { settle() }
    fun settle() { for (i in home.indices) { val (x, y) = point(home[i].x, home[i].y); at[i * 2] = x; at[i * 2 + 1] = y; speed[i * 2] = 0f; speed[i * 2 + 1] = 0f } }
    /** Подпрыгнул: рад или его тронули. */
    fun jump(force: Float = 24f * p) { squash.x = .82f; squash.v = 0f; lift.v += force }
    /** Точки разлетаются от пальца и возвращаются. */
    fun poke(x: Float, y: Float) {
        for (i in home.indices) { val dx = at[i * 2] - x; val dy = at[i * 2 + 1] - y; val d = hypot(dx, dy).coerceAtLeast(1f); val f = (1 - d / (p * 9)).coerceAtLeast(0f) * p * 90; speed[i * 2] += dx / d * f; speed[i * 2 + 1] += dy / d * f }
    }

    private fun point(u: Float, h: Float): Pair<Float, Float> {
        val s = squash.x * (1 + breath)
        return u / sqrt(s) + tan(lean.x * PI.toFloat() / 180) * tall * (h.coerceAtLeast(0f) / tall).pow(1.35f) to -lift.x - h * s
    }
    private fun step(s: Spring, mass: Float, dt: Float) { s.v += (-STIFF * (s.x - s.to) - DAMP * s.v) / mass * dt; s.x += s.v * dt }

    /** Прошло [dt] секунд, сейчас [t]. */
    fun move(t: Float, dt: Float) {
        if (t > nextBlink) { blink = t + .12f; nextBlink = t + 2.2f + random.nextFloat() * 4 }
        if (still) { breath = 0f; lean.x = 0f; lx.x = 0f; ly.x = if (mood == Mood.Think) -.8f else 0f; settle(); return }
        breath = (if (calm) 0f else sin(t * 1.7f + phase) * .014f) + if (mood == Mood.Talk) abs(sin(t * 9)) * .03f else 0f
        val target = aim ?: Offset.Zero; val far = target.getDistance().coerceAtLeast(1f); val k = min(1f, far / (p * 40))
        when (mood) {
            Mood.Listen -> { lx.to = 0f; ly.to = .25f; lean.to = kind.lean * (.45f + sin(t * 2.2f) * .12f) }
            Mood.Think -> { lx.to = .75f; ly.to = -.85f; lean.to = sin(t * 1.6f) * kind.lean * .4f }
            Mood.Angry -> { lx.to = 0f; ly.to = .1f; lean.to = sin(t * 22) * kind.lean * .35f }
            else -> { lx.to = target.x / far * k; ly.to = target.y / far * k; lean.to = (target.x / (p * 90)).coerceIn(-1f, 1f) * kind.lean * .6f }
        }
        var left = min(dt, .05f)
        while (left > 0) {
            val h = min(left, .008f); left -= h
            step(lean, kind.mass, h); step(squash, kind.mass, h); step(lift, kind.mass, h); step(lx, .4f, h); step(ly, .4f, h)
            for (i in home.indices) {
                val (x, y) = point(home[i].x, home[i].y); val a = i * 2
                speed[a] += (-STIFF * (at[a] - x) - DAMP * speed[a]) / weight[i] * h; speed[a + 1] += (-STIFF * (at[a + 1] - y) - DAMP * speed[a + 1]) / weight[i] * h
                at[a] += speed[a] * h; at[a + 1] += speed[a + 1] * h
            }
        }
    }

    private val body = Path(); private val fill = Paint(Paint.ANTI_ALIAS_FLAG); private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private fun Path.blob(x: Float, y: Float, rx: Float, ry: Float = rx) { val c = min(rx, ry) * .5f; addRoundRect(x - rx, y - ry, x + rx, y + ry, c, c, Path.Direction.CW) }
    private fun Board.blob(x: Float, y: Float, r: Float, paint: Paint, ry: Float = r) { val c = min(r, ry) * .5f; drawRoundRect(x - r, y - ry, x + r, y + ry, c, c, paint) }

    /** [ground] — «дырки» глаз, [light] — зрачки. */
    fun draw(canvas: Board, t: Float, color: Int, ground: Int, light: Int) {
        body.rewind(); val r = p * .4f * SIZE
        for (i in home.indices) body.blob(at[i * 2], at[i * 2 + 1], r)
        fill.color = color; canvas.drawPath(body, fill)
        val shut = mood == Mood.Shut || mood == Mood.Happy && kind.beak != null; val winks = t < blink
        val open = if (mood == Mood.Talk && !still) abs(sin(t * 11)) * (.6f + .4f * sin(t * 3.1f)) else 0f
        for ((ex, ey) in kind.eyes) {
            val (x, y) = point(ex * p, ey * p)
            if (shut) { thin.color = ground; thin.strokeWidth = p * .42f; canvas.drawArc(x - p * .75f, y + p * .35f - p * .75f, x + p * .75f, y + p * .35f + p * .75f, 207f, 126f, false, thin); continue }
            fill.color = ground; canvas.blob(x, y, p, fill, if (winks) p * .18f else p)
            if (!winks) { fill.color = if (color == light) 0xFFFF9852.toInt() else light; canvas.blob(x + lx.x * p * .42f, y + ly.x * p * .42f, p * .44f, fill) }
        }
        if (mood == Mood.Angry) { fill.color = light; for ((ex, ey) in kind.eyes) for (k in 0..2) { val (x, y) = point((ex + sign(ex) * (k - 1) * .55f) * p, (ey + 1.35f + k * .28f) * p); canvas.blob(x, y, p * .3f * SIZE, fill) } }
        if (mood == Mood.Think) {
            fill.color = color
            for (k in 0..2) {
                val on = if (still) .5f else (t * 1.8f - k * .35f).mod(1.4f); val grown = if (on > 0 && on < 1) sin(on * PI.toFloat()) else 0f
                if (grown <= .05f) continue
                val (x, y) = point((2.6f + k * 1.3f) * p, (kind.high + .4f + k * .9f) * p); canvas.blob(x, y, p * (.25f + k * .12f) * grown * SIZE, fill)
            }
        }
        if (kind.glasses > 0) { thin.color = ground; thin.strokeWidth = p * .34f; for ((ex, ey) in kind.eyes) { val (x, y) = point(ex * p, ey * p); canvas.blob(x, y, kind.glasses * p, thin) } }
        fill.color = ground
        if (kind.mouth != null && mood != Mood.Shut) for ((mx, my) in mouth(open)) { val (x, y) = point(mx * p, (kind.mouth + my) * p); canvas.blob(x, y, p * .4f * SIZE, fill) }
        if (kind.beak != null) {
            val tilt = when (mood) { Mood.Happy -> -.35f; Mood.Sad, Mood.Angry -> .35f; else -> 0f }
            for (k in 0..6) {
                val (x, y) = point((.4f + k) * p, (kind.beak - tilt * k + if (k >= 3) open * .5f * (k - 2) * .35f else 0f) * p)
                fill.color = if (k < 3) ground else light; canvas.blob(x, y, p * (if (k < 3) .42f else .36f) * SIZE, fill)
            }
        }
    }

    private fun mouth(open: Float): List<Pair<Float, Float>> = when {
        open > .08f -> listOf(-.5f to .45f * open, .5f to .45f * open, -.55f to 0f, .55f to 0f, -.5f to -.45f * open, .5f to -.45f * open)
        mood == Mood.Angry -> listOf(-1.2f to -.45f, -.4f to 0f, .4f to 0f, 1.2f to -.45f)
        mood == Mood.Happy -> listOf(-1.3f to .45f, -.45f to 0f, .45f to 0f, 1.3f to .45f)
        mood == Mood.Sad -> listOf(-1.1f to -.3f, 0f to .1f, 1.1f to -.3f)
        else -> listOf(-.5f to 0f, .5f to 0f)
    }

    private companion object { const val STIFF = 220f; const val DAMP = 20f; const val SIZE = .95f }
}

/**
 * Помощник на экране: дышит, моргает и смотрит туда, где [look] (точка окна: перо, палец); тронули — подпрыгнул. На радость и
 * после ответа подпрыгивает сам. [pitch] — шаг точек. Кадры берёт, только когда движется, а пока [busy] (перо пишет) — вовсе нет.
 */
@Composable
fun Companion(kind: Atom, mood: Mood, pitch: Dp, modifier: Modifier = Modifier, busy: () -> Boolean = { false }, look: () -> Offset? = { null }) {
    val c = LocalColors.current; val density = LocalDensity.current; val context = LocalContext.current; val owner = LocalLifecycleOwner.current
    val p = with(density) { pitch.toPx() }
    val body = remember(kind, p) { AtomBody(kind, p, kind.ordinal + 1).apply { calm = pitch < 4.dp } }
    val seen by rememberUpdatedState(look); val writes by rememberUpdatedState(busy)
    // Часы — не состояние: сами по себе они ничего не перерисовывают, перерисовывает только [frame].
    val clock = remember(body) { FloatArray(1) }; var frame by remember { mutableIntStateOf(0) }; var corner by remember { mutableStateOf(Offset.Zero) }
    val wide = pitch * (kind.wide + 3); val high = pitch * (kind.high + 4)
    LaunchedEffect(mood) { body.mood = mood; if (mood == Mood.Happy && !body.still) body.jump(); body.move(clock[0], 0f); frame++ }
    LaunchedEffect(body) {
        body.still = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        // За экраном и в спящем приложении не считаем ничего.
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = 0L; var odd = false; var watched: Offset? = null
            while (true) {
                val at = with(density) { seen()?.let { it - corner - Offset(wide.toPx() / 2, high.toPx() - p - kind.eyes[0].second * p) } }
                // Перо переехало — перевести взгляд.
                if (at != watched && (at == null || watched == null || (at - checkNotNull(watched)).getDistance() > p)) { watched = at; body.aim = at; body.move(clock[0], 0f) }
                if (body.still || writes() || !body.restless(clock[0])) { delay(NAP_MS); clock[0] += NAP_MS / 1_000f; last = 0L; continue }
                withFrameNanos { now ->
                    odd = !odd
                    // В покое хватает половины кадров: они нужнее перу.
                    if (body.mood == Mood.Idle && odd) return@withFrameNanos
                    val dt = if (last == 0L) .016f else (now - last) / 1e9f; last = now; clock[0] += min(dt, .1f)
                    body.move(clock[0], dt); frame++
                }
            }
        }
    }
    Canvas(modifier.size(wide, high).graphicsLayer().onGloballyPositioned { corner = it.positionInWindow() }.pointerInput(body) {
        awaitPointerEventScope { while (true) { val e = awaitPointerEvent(); e.changes.firstOrNull { it.pressed && !it.previousPressed }?.let { body.poke(it.position.x - size.width / 2, it.position.y - size.height + p); body.jump() } } }
    }) {
        frame
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas; native.save(); native.translate(size.width / 2, size.height - p)
            body.draw(native, clock[0], kind.color(c).toArgb(), c.panel.toArgb(), c.ink.toArgb()); native.restore()
        }
    }
}

/** Как часто замерший помощник проверяет, не случилось ли чего. */
private const val NAP_MS = 100L
