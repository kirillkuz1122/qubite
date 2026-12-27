package online.qubiteapp.app.ink.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import online.qubiteapp.app.ink.engine.Steady

enum class Tool { Write, Erase, Lasso, Fill, Text }

/** Как человек пишет: одно на все тетради, запоминается. */
class InkSettings private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("ink", Context.MODE_PRIVATE)

    private inner class Saved<T>(private val key: String, start: T, private val put: android.content.SharedPreferences.Editor.(String, T) -> Unit) {
        private var state by mutableStateOf(start)
        operator fun getValue(owner: Any?, property: kotlin.reflect.KProperty<*>) = state
        operator fun setValue(owner: Any?, property: kotlin.reflect.KProperty<*>, value: T) {
            state = value
            val editor = prefs.edit()
            editor.put(key, value)
            editor.apply()
        }
    }
    private fun number(key: String, start: Float) = Saved(key, prefs.getFloat(key, start)) { k, v -> putFloat(k, v) }
    private fun flag(key: String, start: Boolean) = Saved(key, prefs.getBoolean(key, start)) { k, v -> putBoolean(k, v) }

    var tool by mutableStateOf(Tool.Write)
    private var penCode by Saved("pen", prefs.getInt("pen", 0)) { k, v -> putInt(k, v) }
    var pen: PenKind
        get() = PenKind.of(penCode)
        set(value) { penCode = value.code }

    // Стабилизация (Steady): каждый ползунок хранится отдельно.
    private var steadyRope by flag("steady-rope", false)
    private var steadyStrength by number("steady-strength", Steady.CALM.strength)
    private var steadySlow by number("steady-slow", Steady.CALM.slow)
    private var steadyFast by number("steady-fast", Steady.CALM.fast)
    private var steadyCorners by number("steady-corners", Steady.CALM.corners)
    private var steadyPressure by number("steady-pressure", Steady.CALM.pressure)
    private var steadyTaper by number("steady-taper", Steady.CALM.taper)
    var steady: Steady
        get() = Steady(steadyRope, steadyStrength, steadySlow, steadyFast, steadyCorners, steadyPressure, steadyTaper)
        set(value) {
            if (value.rope != steadyRope) steadyRope = value.rope
            if (value.strength != steadyStrength) steadyStrength = value.strength
            if (value.slow != steadySlow) steadySlow = value.slow
            if (value.fast != steadyFast) steadyFast = value.fast
            if (value.corners != steadyCorners) steadyCorners = value.corners
            if (value.pressure != steadyPressure) steadyPressure = value.pressure
            if (value.taper != steadyTaper) steadyTaper = value.taper
        }
    /** Чувствительность к нажиму: 0,5 — как есть, больше — полная толщина легче. */
    var sensitivity by number("sensitivity", .55f)
    /** Включено, пока не заметили стилус: дальше палец только двигает лист. */
    var fingerDraws by flag("fingerDraws", true)
    var penSeen by flag("penSeen", false)
    var holdShapes by flag("holdShapes", true)
    /** Обвёл написанное и задержал перо — оно выделилось. */
    var loopSelects by flag("loopSelects", true)
    var scribbleErases by flag("scribbleErases", true)
    var darkPaper by flag("darkPaper", false)
    /** Ластик убирает штрих целиком (иначе — только под собой). */
    var eraseWhole by flag("eraseWhole", true)
    /** Диаметр ластика, dp. */
    var eraserSize by number("eraserSize", 24f)
    /** Какие щели в контуре заливка считает закрытыми, dp. */
    var fillGap by number("fillGap", 6f)
    /** Кегль печатного текста, единицы листа. */
    var textSize by number("textSize", TextBox.SIZE)
    private var paperKey by Saved("paper", prefs.getString("paper", null) ?: Paper.Grid.key) { k, v -> putString(k, v) }
    /** Бумага для новых листов. */
    var paper: Paper
        get() = Paper.of(paperKey)
        set(value) { paperKey = value.key }

    private val colors = mutableStateMapOf<PenKind, Int>()
    private val sizes = mutableStateMapOf<PenKind, Float>()
    private val opacities = mutableStateMapOf<PenKind, Float>()
    init {
        for (kind in PenKind.entries) {
            colors[kind] = prefs.getInt("color-${kind.code}", if (kind == PenKind.Highlighter) YELLOW else InkStroke.INK_COLOR)
            sizes[kind] = prefs.getFloat("size-${kind.code}", SIZES.getValue(kind)[1])
            opacities[kind] = prefs.getFloat("opacity-${kind.code}", 1f)
        }
    }
    fun color(pen: PenKind = this.pen): Int = colors.getValue(pen)
    fun size(pen: PenKind = this.pen): Float = sizes.getValue(pen)
    fun opacity(pen: PenKind = this.pen): Float = opacities.getValue(pen)
    fun paint(color: Int) { colors[pen] = color; prefs.edit().putInt("color-${pen.code}", color).apply() }
    fun resize(size: Float) { sizes[pen] = size; prefs.edit().putFloat("size-${pen.code}", size).apply() }
    fun fade(opacity: Float) { opacities[pen] = opacity; prefs.edit().putFloat("opacity-${pen.code}", opacity).apply() }

    companion object {
        /** Цвета Qubite (§1.1), светлые варианты: лист — «тёплая бумага». */
        val YELLOW = 0xFFEDB500.toInt()
        val PALETTE = listOf(InkStroke.INK_COLOR, 0xFFE0702A.toInt(), 0xFF2E93D1.toInt(), 0xFF2F9A58.toInt(), 0xFFC33F38.toInt(), YELLOW)
        /** Толщины в единицах листа: 1 мм ≈ 4,76. */
        val SIZES = mapOf(
            PenKind.Pen to listOf(2.2f, 3.2f, 5f, 8f), PenKind.Fountain to listOf(3f, 4.5f, 7f, 12f),
            PenKind.Pencil to listOf(2.5f, 4f, 7f, 14f), PenKind.Highlighter to listOf(14f, 22f, 32f, 48f),
        )
        @Volatile private var one: InkSettings? = null
        fun of(context: Context): InkSettings = one ?: synchronized(this) { one ?: InkSettings(context).also { one = it } }
    }
}
