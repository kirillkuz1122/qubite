package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box

/** Что выделено. Предметы неизменяемые, поэтому после любой правки листа выделение — новое. */
class Selection(val page: DocPage, val items: List<InkItem>) {
    val ids = items.mapTo(LinkedHashSet()) { it.id }
    val box: Box = items.box() ?: Box(0f, 0f, 0f, 0f)
    val grouped get() = items.size > 1 && items.first().place.group.let { g -> g != null && items.all { it.place.group == g } }
}

/**
 * Предметы в руке: картинка [picture] летит за пером, повёрнутая на [turn]; лист при этом не перерисовывается.
 * После того как их опустили, картинка остаётся на месте, пока плитки не покажут новый лист ([landed] — с какой правки).
 */
class Lift(val page: DocPage, val items: List<InkItem>, val box: Box) {
    var turn = Turn.NONE
    /** Рука уже повела, а не просто коснулась. */
    var moved = false
    var picture: Bitmap? = null
    var scale = 1f
    var landed = -1L
    /** Где предметы сейчас, в единицах листа. */
    val area: Box get() {
        val xs = floatArrayOf(box.left, box.right, box.right, box.left); val ys = floatArrayOf(box.top, box.top, box.bottom, box.bottom)
        return checkNotNull(Box.of(FloatArray(8) { val i = it / 2; if (it % 2 == 0) turn.x(xs[i], ys[i]) else turn.y(xs[i], ys[i]) }))
    }

    /** Из точек картинки — на экран: [viewScale], [ox], [oy] — вид листа. */
    fun matrix(viewScale: Float, ox: Float, oy: Float) = Matrix().apply {
        setScale(1 / scale, 1 / scale); postTranslate(box.left, box.top)
        postConcat(Matrix().apply { setValues(floatArrayOf(turn.a, -turn.b, turn.dx, turn.b, turn.a, turn.dy, 0f, 0f, 1f)) })
        postScale(viewScale, viewScale); postTranslate(ox, oy)
    }
}

/** Печатают на листе: [item] — правят готовый текст, null — новый. */
class Typing(val page: DocPage, val item: TextBox?, val frame: Frame) { var closed = false }

/** Скопированное щипком или кнопкой: живёт, пока живо приложение, и годится для любого листа и тетради. */
object InkClipboard {
    var items: List<InkItem> = emptyList()
        private set
    /** Из какой тетради: у картинок там лежат файлы. */
    var from = ""
        private set
    /** Когда копировали или вставляли в последний раз. */
    private var used = 0L
    /** Скопировали только что: щипок сейчас почти наверняка про это. */
    val fresh get() = items.isNotEmpty() && SystemClock.elapsedRealtime() - used < FRESH_MS
    val box get() = items.box()
    fun put(next: List<InkItem>, notebook: String) { items = next; from = notebook; touch() }
    fun touch() { used = SystemClock.elapsedRealtime() }
    /** Именно это уже скопировано. */
    fun holds(some: List<InkItem>) = some.map { it.id } == items.map { it.id }
    private const val FRESH_MS = 180_000L
}
