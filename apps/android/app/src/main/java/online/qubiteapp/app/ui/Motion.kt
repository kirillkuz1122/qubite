package online.qubiteapp.app.ui

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Одна физика Qubite, те же числа, что в `@qubite/motion`: жёсткость у всех 220, у каждого элемента своя масса и вязкость
 * (DESIGN_SYSTEM §3). «Удалить анимации» в системе Compose учитывает сам: движение становится мгновенным.
 */
object Motion {
    private const val STIFFNESS = 220f
    private fun of(mass: Float, damping: Float = 20f): SpringSpec<Float> = spring(damping / (2 * sqrt(STIFFNESS * mass)), STIFFNESS / mass, .001f)

    val button = of(.7f, 11f)
    /** Подложка выбранного. */
    val flow = of(.9f, 13f)
    val switch = of(.8f, 12f)
    val row = of(1f)
    /** Окна, панели, сообщения. */
    val sheet = of(1.2f)

    /** Сколько ещё прокатится брошенное: [velocity] — скорость пальца, единиц в секунду. */
    fun roll(velocity: Float) = velocity * .099f
    /** За краем тянется резинкой, но не дальше [most]. */
    fun rubber(over: Float, most: Float) = if (over < 0) -stretch(-over, most) else stretch(over, most)
    private fun stretch(over: Float, most: Float) = (1 - 1 / (over * .55f / most + 1)) * most
}

/**
 * Окно, панель или сообщение в пути: [at] 1 — на месте, 0 — ушло. Палец держит, пружина доводит с той же точки
 * и скорости (D-142). [size] — длина пути, px: размер самого окна.
 */
@Stable
class Glide(private val scope: CoroutineScope, start: Float = 0f) {
    var at by mutableFloatStateOf(start); private set
    /** Куда движется или где стоит. */
    var goal by mutableFloatStateOf(start); private set
    /** Окно тянут или тянули пальцем: оно едет за ним, а не просто гаснет. */
    var held by mutableStateOf(false); private set
    var size = 1f
    private var job: Job? = null
    private var from = 0f

    val seen get() = goal > 0f || at > GONE

    fun to(next: Float, velocity: Float = 0f) {
        goal = next; job?.cancel()
        job = scope.launch { animate(at, next, velocity / size, Motion.sheet) { x, _ -> at = x }; if (next == 1f) held = false }
    }
    fun grab() { job?.cancel(); from = at; held = true }
    /** [distance] — сколько px от начала жеста, к открытию — плюс. */
    fun hold(distance: Float) { at = (from + distance / size).coerceIn(0f, 1f) }
    fun nudge(by: Float) { at = (at + by / size).coerceIn(0f, 1f) }

    /** Отпустили открытое: ушло на [part] пути или бросили — true, пора закрывать; иначе возвращается. */
    fun away(velocity: Float, part: Float = .3f): Boolean {
        val gone = 1 - at; val leaves = gone > part || gone * size > 10 && gone - Motion.roll(velocity) / size > part
        to(if (leaves) 0f else 1f, velocity)
        return leaves
    }
    /** Отпустили то, что вытягивали: дальше [part] пути или бросок — открылось. */
    fun drop(velocity: Float, fast: Float, part: Float = .4f) = to(if (velocity > fast || velocity > -fast && at > part) 1f else 0f, velocity)

    companion object { const val GONE = .02f }
}

/** Кто сейчас на экране: [open] — показывать, иначе доиграть уход и позвать [gone]. */
class Presence(val open: Boolean, val gone: () -> Unit)
val LocalPresence = compositionLocalOf { Presence(true) {} }

/** Показать [value]; когда его убрали — дать уйти: окна и панели внутри сами доигрывают движение (DESIGN_SYSTEM §0.4). */
@Composable
fun <T : Any> Keep(value: T?, content: @Composable (T) -> Unit) {
    var last by remember { mutableStateOf<T?>(null) }
    SideEffect { if (value != null) last = value }
    val now = value ?: last ?: return
    key(now) { CompositionLocalProvider(LocalPresence provides Presence(value != null) { last = null }) { content(now) } }
}

@Composable
fun Keep(open: Boolean, content: @Composable () -> Unit) = Keep(if (open) Unit else null) { content() }
