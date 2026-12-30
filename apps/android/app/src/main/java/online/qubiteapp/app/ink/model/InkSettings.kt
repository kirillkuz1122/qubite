package online.qubiteapp.app.ink.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import online.qubiteapp.app.ink.agent.Pace
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Scribe

enum class Tool { Write, Erase, Lasso, Fill, Text, Shape, Tape, Laser, Pick;
    /** Рисует выбранным цветом. */
    val colored get() = this == Write || this == Fill || this == Text || this == Shape || this == Tape
    /** Оставляет след под остриём: его видно ещё до касания. */
    val traces get() = this == Write || this == Shape || this == Tape || this == Erase
}

/** Что делает кнопка пера или жест пальцев. [tool] — на время взять этот инструмент. */
enum class Deed(val title: String, val tool: Tool? = null) {
    Nothing("Ничего"), Eraser("Ластик", Tool.Erase), Straight("Ровная линия", Tool.Write), Lasso("Лассо", Tool.Lasso), Marker("Маркер", Tool.Write), Laser("Лазерная указка", Tool.Laser),
    Pick("Пипетка", Tool.Pick), Last("Прошлый инструмент"), Undo("Отменить"), Redo("Вернуть"), Whole("Весь лист"), Bare("Спрятать панели"), Rule("Линейка"), Near("Палитра у пера"),
}

/** Чем писать: перо, цвет и толщина. */
data class Nib(val pen: PenKind, val color: Int, val size: Float)

/** Набор цветов. */
class Palette(val name: String, val colors: List<Int>)

/** Как человек пишет: одно на все тетради, запоминается. */
class InkSettings private constructor(context: Context, file: String = FILE) {
    private val prefs = context.applicationContext.getSharedPreferences(file, Context.MODE_PRIVATE)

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
    private fun whole(key: String, start: Int) = Saved(key, prefs.getInt(key, start)) { k, v -> putInt(k, v) }
    private fun word(key: String, start: String = "") = Saved(key, prefs.getString(key, null) ?: start) { k, v -> putString(k, v) }
    private fun flag(key: String, start: Boolean) = Saved(key, prefs.getBoolean(key, start)) { k, v -> putBoolean(k, v) }
    private inline fun <reified T : Enum<T>> choice(key: String, start: T) =
        Saved(key, enumValues<T>().firstOrNull { it.name == prefs.getString(key, null) } ?: start) { k, v -> putString(k, v.name) }
    private fun several(key: String) = Saved(key, prefs.getString(key, null).orEmpty().split(',').mapNotNull { it.toIntOrNull() }) { k, v -> putString(k, v.joinToString(",")) }

    private fun names(key: String) = Saved(key, prefs.getString(key, null).orEmpty().split(',').filter { it.isNotEmpty() }) { k, v -> putString(k, v.joinToString(",")) }

    /** Инструмент на время, пока его держат; ни в настройках, ни в [lastTool] следа не остаётся. */
    private class Loan(val tool: Tool, val pen: PenKind?, val straight: Boolean)
    private var loan by mutableStateOf<Loan?>(null)
    /** Дать на время то, что назначено жесту; false — это не инструмент. */
    fun lend(deed: Deed): Boolean {
        val tool = (if (deed == Deed.Last) lastTool else deed.tool) ?: return false
        val marker = deed == Deed.Marker
        // Он и так в руке — значит, просят прежний: с ластиком держат палец, чтобы дописать.
        val same = current == tool && deed != Deed.Straight && (!marker || pen == PenKind.Highlighter)
        loan = Loan(if (same) (if (marker) Tool.Write else lastTool) else tool, if (marker) (if (same) PenKind.Pen else PenKind.Highlighter) else null, deed == Deed.Straight)
        return true
    }
    fun giveBack() { loan = null }
    val lent get() = loan != null
    /** Перо ведёт ровную линию. */
    val straight get() = loan?.straight == true

    private var current by mutableStateOf(Tool.Write)
    /** Чем пользовались до этого: туда возвращает кнопка пера и пипетка. */
    var lastTool = Tool.Lasso
        private set
    var tool: Tool
        get() = loan?.tool ?: current
        set(value) { loan = null; if (value != current) { if (current != Tool.Pick) lastTool = current; current = value } }
    private var penCode by whole("pen", 0)
    var pen: PenKind
        get() = loan?.pen ?: PenKind.of(penCode)
        set(value) { loan = null; penCode = value.code }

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
    /** На черновике и холсте штриховка не должна стирать рисунок — выключено по умолчанию. */
    var scribbleInCanvas by flag("scribbleInCanvas", false)
    /** Круговое меню из 8 слотов при удержании пера вместо плоской палитры. */
    var radialMenu by flag("radialMenu", true)
    /** Закрывать колесо сразу, как только перо отпустили в стороне (чистый жест «зажал-выбрал-отпустил»). */
    var radialCloseOnLift by flag("radialCloseOnLift", false)
    /** Библиотека рисунков: список вместо сетки и порядок сортировки. */
    var libraryList by flag("library-list", false)
    var librarySort by word("library-sort", "updated")
    var darkPaper by flag("darkPaper", false)
    /** Ластик убирает штрих целиком (иначе — только под собой). */
    var eraseWhole by flag("eraseWhole", true)
    /** Стёр одним движением — снова прежнее перо. */
    var eraseOnce by flag("erase-once", false)
    /** Диаметр ластика, dp. */
    var eraserSize by number("eraserSize", 24f)
    /** Какие щели в контуре заливка считает закрытыми, dp. */
    var fillGap by number("fillGap", 6f)
    /** Кегль печатного текста, единицы листа, его шрифт и пустые ли буквы внутри. */
    var textSize by number("textSize", TextBox.SIZE)
    var textFont by word("text-font")
    var textHollow by flag("text-hollow", false)
    var shape by choice("shape", ShapeKind.Line)
    /** Фигуры и картинки прилипают друг к другу. */
    var snaps by flag("snaps", true)
    /** …и к узлам клетки. */
    var snapsToGrid by flag("snapsToGrid", false)
    /** Ширина ленты, единицы листа. */
    var tapeSize by number("tapeSize", 40f)
    var tapeColor by whole("tapeColor", 0xFFE7B96A.toInt())

    // «Моим почерком»: чьими буквами, как и чем.
    /** Пусто — его собственными, иначе контуром этого шрифта. */
    var scribeFace by word("scribe-face", OWN_HAND)
    var scribeManner by choice("scribe-manner", Manner.Alive)
    /** Высота строчной буквы, единицы листа. */
    var scribeSize by number("scribe-size", 14f)
    /** Калькулятор на листе: после «=» ответ дописывается сам. */
    var counts by flag("sums", true)
    /** Почерк учится, пока человек пишет конспекты. */
    var learns by flag("scribe-learns", true)
    /** Нажим: 0 — линия одной толщины, 1 — как в жизни. */
    var scribePress by number("scribe-press", 1f)
    /** Плавность: 0 — движение руки как есть. */
    var scribeSmooth by number("scribe-smooth", 0f)
    /** Человек выбрал программе своё перо. */
    var ownNib by flag("scribe-own", false)
        private set
    private var nibPen by whole("scribe-pen", 0)
    private var nibColor by whole("scribe-color", InkStroke.INK_COLOR)
    private var nibSize by number("scribe-width", 0f)
    /** Чем пишет программа: пока не выбрали своё — тем же, что в руке; маркером не пишут. */
    val nib: Nib get() = if (ownNib) Nib(PenKind.of(nibPen), nibColor, nibSize) else (if (pen == PenKind.Highlighter) PenKind.Pen else pen).let { Nib(it, color(it), size(it)) }
    /** null — снова тем, что в руке. */
    fun nib(one: Nib?) { if (one != null) { nibPen = one.pen.code; nibColor = one.color; nibSize = one.size }; ownNib = one != null }
    val scribe: Scribe.Look get() = nib.let { Scribe.Look(scribeSize, scribeManner, it.color, it.pen, it.size, scribePress, scribeSmooth) }

    /** Сколько Нейт думает перед ответом. */
    var pace by choice("agent-pace", Pace.Auto)
    /** Недавние наклейки, последняя — первой. */
    var stickers by names("stickers")
    /** Обучение: что уже попробовали и предлагали ли его. */
    var learnt by names("tour-learnt")
    var toured by flag("tour-offered", false)
    /** Записывать касания тремя пальцами: по ним правится распознавание щипков ([online.qubiteapp.app.dev.GestureTape]). */
    var tapes by flag("gesture-tapes", false)
    /** Во сколько раз крупнее пишут в лупе. */
    var loupeZoom by number("loupeZoom", 3f)
    /** Симметрия — на время: забытая с прошлого раза только мешала бы. */
    var symmetry by mutableStateOf(Symmetry.None)

    // Кнопка пера и жесты.
    /** Кнопку держат, пока пишут. */
    var penButton by choice("pen-button", Deed.Eraser)
    /** Щёлкнули кнопкой, не касаясь экрана. */
    var penClick by choice("pen-click", Deed.Last)
    var twoFingers by choice("two-fingers", Deed.Undo)
    var threeFingers by choice("three-fingers", Deed.Redo)
    var fourFingers by choice("four-fingers", Deed.Bare)
    /** Перо поставили и держат, не ведя: кнопка на стилусе есть не у всех, а у кого-то её забирает система. */
    var penHold by choice("pen-hold", Deed.Near)
    /** Все инструменты отдельными кнопками; иначе — главные, остальное за ними. */
    var fullBar by flag("full-bar", false)
    /** Планшет отдаёт касание пальца, пока перо на экране: не все это умеют. */
    var bothHands by flag("both-hands", false)
    /** Палец задержали на месте. */
    var longPress by choice("long-press", Deed.Pick)

    // Цвета.
    private var paletteName by word("palette", PALETTES[0].name)
    /** Собранная человеком палитра. */
    var ownColors by several("own-colors")
    private var recent by several("recent-colors")
    /** Цвета не из палитр, которыми рисовали, последний — первым. */
    val recentColors: List<Int> get() = recent.fold(emptyList()) { all, one -> if (all.any { near(it, one) }) all else all + one }
    /** Нарисовали этим цветом: запомнить. Пока цвет только подбирают, оттенки по дороге не нужны. */
    fun used(color: Int) {
        if (recent.firstOrNull() == color || palettes.any { color in it.colors }) return
        recent = (listOf(color) + recent.filterNot { near(it, color) }).take(RECENT)
    }
    val palettes get() = PALETTES + Palette(OWN, ownColors)
    var palette: Palette
        get() = palettes.firstOrNull { it.name == paletteName } ?: PALETTES[0]
        set(value) { paletteName = value.name }
    /** Соседняя палитра: [step] 1 — следующая, −1 — прошлая, по кругу. Пустую «Мою» пропускаем. */
    fun turnPalette(step: Int) { val all = palettes.filter { it.colors.isNotEmpty() }; val at = all.indexOfFirst { it.name == palette.name }.coerceAtLeast(0); palette = all[(at + step).mod(all.size)] }
    private var paperKey by word("paper", Paper.Grid.key)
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
    fun paint(color: Int) {
        colors[pen] = color; prefs.edit().putInt("color-${pen.code}", color).apply()
    }
    /** Цвет того, чем сейчас рисуют: у ленты он свой. */
    var shade: Int
        get() = if (tool == Tool.Tape) tapeColor else color()
        set(value) { if (tool == Tool.Tape) tapeColor = value else paint(value) }
    /** Снова то, чем рисовали: ластик, лассо и пипетка своё сделали. */
    fun resume() { loan = null; if (!current.colored) tool = lastTool.takeIf { it.colored } ?: Tool.Write }
    /** Взяли цвет — им и рисуют, что бы ни было в руке. */
    fun dip(color: Int) { resume(); shade = color }
    fun resize(size: Float) { sizes[pen] = size; prefs.edit().putFloat("size-${pen.code}", size).apply() }
    fun fade(opacity: Float) { opacities[pen] = opacity; prefs.edit().putFloat("opacity-${pen.code}", opacity).apply() }

    companion object {
        /** Цвета Qubite (§1.1), светлые варианты: лист — «тёплая бумага». */
        val YELLOW = 0xFFEDB500.toInt()
        val PALETTE = listOf(InkStroke.INK_COLOR, 0xFFE0702A.toInt(), 0xFF2E93D1.toInt(), 0xFF2F9A58.toInt(), 0xFFC33F38.toInt(), YELLOW)
        /** Имя палитры человека. */
        const val OWN = "Моя"
        val PALETTES = listOf(
            Palette("Qubite", PALETTE),
            // Паста и карандаш, как в школьной тетради.
            Palette("Школа", listOf(0xFF1F3F9E, 0xFF1F1A17, 0xFFC8252B, 0xFF1E7F43, 0xFF6B6B6B, 0xFF6A3FA0).map { it.toInt() }),
            Palette("Яркая", listOf(0xFFFFE14D, 0xFFFFB066, 0xFFFF8FB1, 0xFF9BE58A, 0xFF7FD8F5, 0xFFC9A6FF).map { it.toInt() }),
            Palette("Мягкая", listOf(0xFFB56B6F, 0xFFC98F5B, 0xFF8E9B5A, 0xFF5E9A93, 0xFF6C86B5, 0xFF9A78AE).map { it.toInt() }),
        )
        private const val RECENT = 12
        /** Буквы самого человека, а не шрифт. */
        const val OWN_HAND = "own"
        /** На глаз один и тот же цвет. */
        internal fun near(a: Int, b: Int) = a == b || a != 0 && b != 0 && listOf(16, 8, 0).sumOf { abs((a shr it and 255) - (b shr it and 255)) } < 40
        /** Толщины в единицах листа: 1 мм ≈ 4,76. */
        val SIZES = mapOf(
            PenKind.Pen to listOf(2.2f, 3.2f, 5f, 8f), PenKind.Fountain to listOf(3f, 4.5f, 7f, 12f),
            PenKind.Pencil to listOf(2.5f, 4f, 7f, 14f), PenKind.Highlighter to listOf(14f, 22f, 32f, 48f),
        )
        private const val FILE = "ink"
        @Volatile private var one: InkSettings? = null
        /** Такие же настройки на время: на них пробуют в обучении, а свои не сбиваются. */
        fun spare(context: Context): InkSettings {
            val name = "$FILE-spare"; val from = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            with(context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()) {
                for ((key, value) in from.all) when (value) { is Boolean -> putBoolean(key, value); is Int -> putInt(key, value); is Float -> putFloat(key, value); is String -> putString(key, value) }
                commit()
            }
            // Выключенный или переназначенный жест не попробовать: уроки рассказывают про обычные.
            return InkSettings(context, name).apply {
                holdShapes = true; loopSelects = true; scribbleErases = true; counts = true
                twoFingers = Deed.Undo; threeFingers = Deed.Redo; longPress = Deed.Pick; penButton = Deed.Eraser; penHold = Deed.Near; fourFingers = Deed.Bare; bothHands = true; tapes = false
            }
        }
        fun of(context: Context): InkSettings = one ?: synchronized(this) { one ?: InkSettings(context).also { one = it } }
    }
}
