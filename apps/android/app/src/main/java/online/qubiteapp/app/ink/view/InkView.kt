/*
 * Холст рисования. Передача штриха с быстрого слоя на лист (готовая копия рисуется сразу, «мокрая» живёт ещё 100 мс)
 * повторяет FrontBufferedInkController из Folio (https://github.com/allient/folio), Copyright Allient, Apache License 2.0.
 */
package online.qubiteapp.app.ink.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowInsetsCompat
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.InProgressStroke
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.dev.GestureTape
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.Brushes.point
import online.qubiteapp.app.ink.engine.FingerHold
import online.qubiteapp.app.ink.engine.FloodFill
import online.qubiteapp.app.ink.engine.LeanLog
import online.qubiteapp.app.ink.engine.LowLatencyInk
import online.qubiteapp.app.ink.engine.PenProximity
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Rail
import online.qubiteapp.app.ink.engine.Rule
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.RuleOnScreen
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Snapper
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.engine.Taps
import online.qubiteapp.app.ink.engine.Trio
import online.qubiteapp.app.ink.engine.Twin
import online.qubiteapp.app.ink.engine.crossesOut
import online.qubiteapp.app.ink.engine.isScribble
import online.qubiteapp.app.ink.engine.levelled
import online.qubiteapp.app.ink.engine.recognizeShape
import online.qubiteapp.app.ink.engine.squared
import online.qubiteapp.app.ink.engine.twins
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Framed
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.stage.Stage
import online.qubiteapp.app.ink.model.tight

/** Метка комментария на листе: [n] — сколько в нём сообщений, [on] — он открыт. */
class Pin(val id: String, val page: String, val x: Float, val y: Float, val n: Int, val on: Boolean)

/**
 * Боковые панели, которые вытягивают пальцем прямо с листа: вправо — левую, влево — правую, а открытую тем же движением
 * задвигают обратно. [start] отвечает, есть ли что двигать.
 */
interface Swipes { fun start(right: Boolean): Boolean; fun move(dx: Float); fun end(velocity: Float) }

/** [loupe] — окно для мелкого письма: тот же лист крупно, двигается только [aimAt], пишут и стирают. */
@SuppressLint("ViewConstructor")
class InkView(context: Context, internal val doc: InkDocument, internal val settings: InkSettings, private val scope: CoroutineScope, private val loupe: Boolean = false) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    internal val painter = PagePainter(doc::file)
    var pdf: PdfPages? = null
        set(value) { field = value; invalidate() }
    private var rawTop = 0
    private var panelTop = 0
    /** Пока человек сам не двигал лист и не выбирал другой — смена панели просто переставляет вид под неё. */
    private var pristine = true
    /** Сколько места сверху занимают панели, px: первый лист начинается под ними. Клавиатура сюда не входит. */
    var topInset: Int
        get() = panelTop
        set(value) {
            rawTop = value
            syncTop()
            // Раскладка и WindowInsets приходят в одном кадре: свериться ещё раз, когда они точно обновлены.
            post { syncTop() }
        }

    /** На сколько клавиатура поднимает нижний отступ верхнего ряда: это не верхняя панель и вид она не двигает. */
    private fun keyboardLift(): Int {
        val insets = rootWindowInsets ?: return 0
        val bars = WindowInsetsCompat.toWindowInsetsCompat(insets)
        val ime = bars.getInsets(WindowInsetsCompat.Type.ime()).bottom
        if (ime <= 0) return 0
        return (ime - bars.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom).coerceAtLeast(0)
    }

    private fun syncTop() {
        val lift = keyboardLift()
        val raw = rawTop
        val next = when {
            // Верхний ряд меряет себя вместе с safeDrawing-отступом под клавиатуру: берём его высоту без клавиатуры.
            lift > 0 -> if (panelTop > 0) panelTop else (raw - lift).coerceAtLeast(0)
            height <= 0 || raw <= height / 2 -> raw
            // Панель не может занимать пол-экрана: похоже на ещё не обновлённые insets, ждём следующий замер.
            else -> panelTop
        }
        if (next == panelTop) return
        panelTop = next
        // После первого действия человека камера остаётся как была: тот же лист, точка и масштаб.
        if (fitted && pristine) fitted = false
        invalidate()
    }

    /** …и снизу: на телефоне инструменты там. */
    var lowInset = 0
    private var ducked = false

    // --- что сообщаем панелям ---
    var onSelection: (RectF?) -> Unit = {}
    var onViewport: (page: Int, zoom: Float) -> Unit = { _, _ -> }
    var onAddPage: () -> Unit = {}
    var onNote: (String) -> Unit = {}
    /** Перо ведут под верхним рядом кнопок или под нижним: им пора уступить. */
    var onUnder: (Boolean) -> Unit = {}
    /** Перо задержали, и под ним что-то открылось: куда его ведут дальше; true — отпустили. */
    var onLead: (x: Float, y: Float, up: Boolean) -> Unit = { _, _, _ -> }
    /** Рука взялась за лист; true — пишет или рисует, а не двигает лист или выделенное. Зовётся до первой точки линии. */
    var onHand: (Boolean) -> Unit = {}
    /** Обвели или выбрали пальцем — а не вставили новое: об этом и могут спросить агента. */
    var onChosen: () -> Unit = {}
    /** Выделенное скопировано. */
    var onCopied: () -> Unit = {}
    /** Печатать здесь: новый текст или правка готового. */
    var onText: (Typing) -> Unit = {}
    /** Кнопка пера или жест просят то, что умеет только экран: спрятать панели. */
    var onDeed: (Deed) -> Unit = {}
    /** Перо коснулось (null) или закончило штрих (его рамка). */
    var onPen: (Box?) -> Unit = {}
    /** Написан штрих; с листа что-то ушло: стёрли, зачеркнули, удалили. */
    var onWrote: (DocPage, InkStroke) -> Unit = { _, _ -> }
    var onChanged: (DocPage, List<InkItem>) -> Unit = { _, _ -> }
    /** Коснулись кольца на карточке дела: отметить его или вернуть. */
    var onRing: (Card) -> Unit = {}
    /** Идёт повтор или звук урока: пальцем или пером коснулись листа, а не рисуют. */
    var onTouched: ((DocPage, Float, Float) -> Unit)? = null
    /** Метки комментариев: видны, пока открыт их список. */
    var pins: List<Pin> = emptyList()
        set(value) { field = value; postInvalidateOnAnimation() }
    var onPin: (String) -> Unit = {}
    var swipes: Swipes? = null
    private enum class Swipe { No, Maybe, Yes }
    private var swipe = Swipe.No
    /** Сколько места справа занимает боковая панель, px: лист отъезжает от неё. */
    var rightInset = 0f
        set(value) {
            if (field == value) return
            if (field == 0f) loose = scale
            field = value
            if (fitted) { beside(); constrain(); settle() }
            if (value == 0f) loose = 0f
            postInvalidateOnAnimation()
        }
    private val room get() = width - rightInset
    /** Каким был масштаб до панели; 0 — её нет или с тех пор масштаб меняли сами. */
    private var loose = 0f
    /** Лист был виден по ширине целиком — таким он и останется рядом с панелью, а уйдёт она — вернётся прежний размер. */
    private fun beside() {
        val pads = dp(16f) * 2
        if (loose == 0f || doc.canvas || loupe || doc.widest * loose + pads > width) return
        val next = minOf(loose, (room - pads) / doc.widest)
        if (next <= 0 || abs(next - scale) < 1e-4f) return
        val k = next / scale; val middle = (height + topInset) / 2f
        ty = middle - (middle - ty) * k; scale = next
        zooming = true; removeCallbacks(rested); postDelayed(rested, REST_MS)
    }
    private val rested = Runnable { calm() }
    /** Лупу сдвинули пальцем. */
    var onSlide: () -> Unit = {}
    /** Место листа, которое сейчас в лупе. */
    var pane: Pair<DocPage, Box>? = null
        set(value) { field = value; postInvalidateOnAnimation() }

    // --- вид: пиксель = единица × scale + сдвиг ---
    internal var scale = 1f
        private set
    private var tx = 0f
    private var ty = 0f
    private var base = 1f
    private var fitted = false
    private val scroller = OverScroller(context)

    // --- полотно плитками ---
    private var tiles: TileScene? = null
    internal var version = 0L
        private set
    /** Предметы, которые ещё не попали в плитки: их пока рисует сам экран поверх. */
    private class Fresh(val page: DocPage, val item: InkItem, val version: Long)
    private val fresh = ArrayList<Fresh>()

    // --- быстрый слой пера ---
    private var wet: InProgressStrokesView? = null
    private val batch = MutableStrokeInputBatch()
    private val tail = MutableStrokeInputBatch()
    /** Маркер просвечивает: вместе с «мокрой» копией он вышел бы темнее, поэтому ждёт её ухода. */
    private val hidden = HashSet<UUID>()
    /** Штрихи, чья «мокрая» копия ещё на экране. */
    private val drying = LinkedHashMap<InProgressStrokeId, Pair<DocPage, InkStroke>>()
    /** Без быстрого слоя (старые Mali) штрих рисует сам холст. */
    private var slow: InProgressStroke? = null

    // --- текущий жест ---
    private enum class Act { None, Write, Erase, Lasso, Move, Resize, Rotate, Draw, Tape, Laser, Pick, Slide, Ignore }
    private var act = Act.None
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var byFinger = false
    private var page: DocPage? = null
    private var active: InProgressStrokeId? = null
    /** Чем пишут эту линию: кнопка пера может на время дать маркер. */
    private var kind = PenKind.Pen
    private val pen = PenStabilizer()
    /** Как наклоняли карандаш, пока вели эту линию. */
    private val leans = LeanLog()
    private var leaning = false
    /** Сколько точек линии уже отдано быстрому слою насовсем. */
    private var sent = 0
    private var startTime = 0L
    private var lastX = 0f
    private var lastY = 0f
    private val proximity = PenProximity()
    private val erasedFrom = LinkedHashMap<DocPage, Content>()
    private var holdX = 0f
    private var holdY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var holdDue = 0L
    private val hold = object : Runnable {
        override fun run() {
            // Планшет на миг замер, и замеры пера ещё в очереди: сначала они, иначе линия «остановилась» бы на ходу.
            val late = holdDue > 0 && SystemClock.uptimeMillis() - holdDue > LATE_MS
            if (late) { holdDue = 0; postDelayed(this, LATE_MS) } else froze()
        }
    }
    private fun waitHold() { removeCallbacks(hold); holdDue = SystemClock.uptimeMillis() + HOLD_MS; postDelayed(hold, HOLD_MS) }

    // --- линейка, фигуры, симметрия ---
    /** Линейка, угольник или транспортир на листе. */
    var rule by mutableStateOf<Rule?>(null)
        private set
    private val ruler = RulePainter(density, resources.getFont(online.qubiteapp.app.R.font.fira_code))
    /** По чему сейчас идёт перо и откуда начало. */
    private var rail: Rail? = null
    private var railX = 0f
    private var railY = 0f
    /** Палец держит линейку, а не лист. */
    private var ruling = false
    private var fingersAngle = 0f
    /** Отражения этой линии и их «мокрые» копии. */
    private var twins: List<Twin> = emptyList()
    private val wetTwins = ArrayList<InProgressStrokeId>()
    /** Центр симметрии черновика: там, где её включили. */
    private var center: Pair<Float, Float>? = null
    /** Фигура, которую ещё правят, и какую её точку тянут. */
    private var draft: Draft? = null
    private var grip = -1
    private var snapper: Snapper? = null
    /** Рамка выделенного без толщины линий: ею и ровняются. */
    private var edges = Box(0f, 0f, 0f, 0f)
    /** Линии, по которым сейчас выровнялось: x, y (единицы листа) и точное попадание. */
    private var lineX: Float? = null
    private var lineY: Float? = null
    private var hitAt: Pair<Float, Float>? = null
    private var tape: Tape? = null
    private val laser = Laser(density)
    /** Цвет под пипеткой. */
    private var sample: Int? = null

    // --- выделение ---
    var selection by mutableStateOf<Selection?>(null)
        internal set
    private val loop = ArrayList<Float>()
    private var lift: Lift? = null
    private var landing: Lift? = null
    private var shownSelection: RectF? = null
    /** Обводка, которая стала выделением: её можно вернуть ровной фигурой. */
    var outline: InkStroke? = null
        internal set

    /** Последняя написанная линия: на ней видно, что меняют ползунки стабилизации. */
    var lastStroke by mutableStateOf<InkStroke?>(null)
        private set

    // --- пальцы ---
    private var fingersIgnored = false
    private var panning = false
    /** Масштаб сейчас меняют пальцами. */
    private var zooming = false
    private var zoomed = false
    private var trioTried = false
    private var focusX = 0f
    private var focusY = 0f
    private var span = 0f
    private var tapTime = 0L
    private var tapFirst = -1
    private var tapFingers = 0
    private var tapMoved = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null
    private val trio = Trio(dp(26f))
    /** Щипок тремя пальцами закончен, остальные ещё лежат: ждём, пока уйдут. */
    private var pinched = false
    /** Где был лист, когда лёг первый палец: масштаб и сдвиг. */
    private var home = floatArrayOf(1f, 0f, 0f)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = SKY; pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = 0xFF968D82.toInt() }
    private val string = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0xAA968D82.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SKY }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF968D82.toInt(); textSize = dp(14f); textAlign = Paint.Align.CENTER; typeface = resources.getFont(online.qubiteapp.app.R.font.fira_code) }
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1B1106.toInt(); textSize = dp(13f); textAlign = Paint.Align.CENTER; typeface = resources.getFont(online.qubiteapp.app.R.font.fira_code) }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0xFFFF7A2F.toInt() }
    private val blot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frameLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2f); color = SKY }

    /** Оранжевый нынешней темы: метки комментариев. */
    var accent = 0xFFFF9852.toInt()
        set(value) { field = value; postInvalidateOnAnimation() }

    /** Цвет стола вокруг листов. */
    var desk = 0xFFE9E2D6.toInt()
        set(value) { if (field != value) { field = value; publish(null) } }
    private val dark get() = settings.darkPaper
    private fun paperDark(page: DocPage) = dark && page.info.pdfPage == null

    init {
        setWillNotDraw(false)
        isFocusable = true
        contentDescription = "Лист для рисования"
    }
    private val watch: (DocPage?, List<Box>?) -> Unit = { page, boxes ->
        selection?.let { s -> if (lift == null) {
            val now = s.page.items.filter { it.id in s.ids }.associateBy { it.id }
            // Предмет стёрли, а его слой закрепили или скрыли — выделять нечего; карточка узнала новое — в выделении тоже новая.
            val content = s.page.content
            if (s.page !in doc.pages || now.size < s.ids.size || content == null || now.values.any { !content.free(it) }) selection = null else if (s.items.any { now[it.id] !== it }) selection = Selection(s.page, s.items.map { now.getValue(it.id) })
        } }
        publish(if (page == null || boxes == null) page?.let { if (doc.canvas) null else listOf(it.box) } else boxes.map { it.moved(page.left, page.top) })
    }

    /** Показать содержимое тетради как оно сейчас. [changed] — задетые места полотна; null — всё. */
    internal fun publish(changed: List<Box>?) {
        version++
        val hand = lift?.takeIf { it.picture != null }?.items.orEmpty() + listOfNotNull(typing?.item)
        val film = film
        tiles?.show(Scenery(version, doc.pages.map { Placed(PageShot(it.info, it.content ?: EMPTY, it.picture, dark, pdf), it.left, it.top) }, desk, !doc.canvas,
            if (hand.isEmpty() && hidden.isEmpty() && film == null) emptySet() else hand.mapTo(HashSet(hidden)) { it.id }.also { if (film != null && !film.pale) it += film.later }, if (film?.pale == true) film.later else emptySet()), changed)
        postInvalidateOnAnimation()
    }

    /** Лист дорисован: в плитках уже всё, что на нём есть. */
    val drawn get() = tiles?.still == true && fresh.isEmpty() && landing == null

    // ------------------------------------------------------------ повтор

    /** Повтор: что ещё не написано и что пишется прямо сейчас. [pale] — будущее бледно, а не спрятано. */
    private class Film(val timeline: Timeline, val pale: Boolean) {
        val pages = HashMap<UUID, DocPage>()
        var later: Set<UUID> = emptySet()
        /** Недописанные линии: рисуются поверх плиток. */
        var live: List<Pair<DocPage, InkStroke>> = emptyList()
        /** Сколько предметов уже начато. */
        var begun = -1
        var going = ""
    }
    private var film: Film? = null
    /** Здесь рисует программа: [Stage]. */
    val stage = Stage(this)

    /** Показать лист таким, каким он был в момент [t]; null — повтор окончен. [byClock] — [t] настоящее время (идёт звук урока). */
    fun rewind(timeline: Timeline?, t: Long = 0, byClock: Boolean = false, follow: Boolean = false) {
        if (timeline == null) { if (film != null) { film = null; publish(null) }; return }
        val now = film?.takeIf { it.timeline === timeline } ?: Film(timeline, byClock).also { made ->
            finish(); select(null)
            for (page in doc.pages) for (item in page.items) made.pages[item.id] = page
            film = made
        }
        val open = timeline.entries.filter { timeline.part(it, t, byClock) in .0001f..<1f }
        val done = timeline.entries.count { timeline.part(it, t, byClock) >= 1f }
        val key = "$done:${open.joinToString { it.item.id.toString() }}"
        // Плитки трогаем, только когда что-то началось или закончилось; растущая линия — поверх них.
        if (key != now.going) {
            val before = now.later
            now.later = timeline.entries.filter { timeline.part(it, t, byClock) < 1f }.mapTo(HashSet()) { it.item.id }
            val moved = timeline.entries.filter { (it.item.id in before) != (it.item.id in now.later) }
            val first = now.begun < 0; now.begun = done; now.going = key
            publish(if (first || moved.size > 60) null else moved.mapNotNull { one -> now.pages[one.item.id]?.let { page -> one.item.bounds.moved(page.left, page.top) } })
        }
        now.live = open.mapNotNull { one -> val s = one.item as? InkStroke ?: return@mapNotNull null; now.pages[s.id]?.let { it to Timeline.begun(s, timeline.part(one, t, byClock)) } }
        if (follow) now.live.lastOrNull()?.let { (page, stroke) -> keepVisible(page, stroke.bounds, dp(150f).toInt()) }
        postInvalidateOnAnimation()
    }

    /** Сменилась бумага: чернила другого цвета. */
    fun repaper() { finish(); publish(null) }

    // ------------------------------------------------------------ жизнь слоя

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tiles = TileScene(doc::file) { postInvalidateOnAnimation() }
        doc.watch(watch)
        publish(null)
        if (LowLatencyInk.safe(context)) wet = InProgressStrokesView(context).also { view ->
            view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            view.addFinishedStrokesListener(finished)
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            view.post { if (view.isAttachedToWindow) view.eagerInit() }
        }
    }

    override fun onDetachedFromWindow() {
        finish()
        wet?.let { it.removeFinishedStrokesListener(finished); removeView(it) }
        wet = null; drying.clear(); hidden.clear(); fresh.clear()
        tiles?.close(); tiles = null
        doc.unwatch(watch)
        super.onDetachedFromWindow()
    }

    private val finished = object : InProgressStrokesFinishedListener {
        override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
            for (id in strokes.keys) drying.remove(id)?.let { (page, stroke) ->
                // Маркер ждал: теперь его место на листе.
                if (hidden.remove(stroke.id)) { publish(listOf(stroke.bounds.moved(page.left, page.top))); fresh += Fresh(page, stroke, version) }
            }
            wet?.removeFinishedStrokes(strokes.keys)
            invalidate()
        }
    }

    // ------------------------------------------------------------ вид

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        finish()
        if (loupe) { framed?.let { (page, x, y) -> frame(page, x, y, scale) } } else if (fitted && oldw > 0) {
            // Поворот и разделение экрана: то же место остаётся в центре.
            val cx = (oldw / 2f - tx) / scale; val cy = (oldh / 2f - ty) / scale
            val near = scale / base
            base = fit(w)
            scale = if (doc.canvas) scale else base * near
            tx = w / 2f - cx * scale; ty = h / 2f - cy * scale
            constrain(); settle()
        } else fitted = false
        invalidate()
    }

    private fun fit(w: Int) = if (doc.canvas) density * .8f else minOf((w - dp(32f)) / doc.widest, dp(900f) / doc.widest)

    /** Что показывает лупа: лист и левый верхний угол. */
    private var framed: Triple<DocPage, Float, Float>? = null

    /** Лупа: показать место листа от точки (x, y), [zoom] пикселей в единице. Возвращает, что видно. */
    fun frame(page: DocPage, x: Float, y: Float, zoom: Float): Box {
        finish(); pristine = false
        framed = Triple(page, x, y); scale = zoom; fitted = true
        tx = -(page.left + x) * zoom; ty = -(page.top + y) * zoom
        settle(); postInvalidateOnAnimation()
        return Box(x, y, x + width / zoom, y + height / zoom)
    }
    /** Где лупа сейчас: её двигают и пальцем. */
    val corner: Pair<Float, Float>? get() = framed?.let { (page) -> ux(page, 0f) to uy(page, 0f) }

    /** Подвинуть лист, если место не видно: снизу [covered] пикселей закрыты лупой. */
    fun keepVisible(page: DocPage, box: Box, covered: Int) {
        pristine = false
        val top = topInset + dp(16f); val bottom = height - covered - dp(24f)
        val y0 = oy(page) + box.top * scale; val y1 = oy(page) + box.bottom * scale
        if (y0 < top || y1 > bottom) ty += (top + bottom) / 2 - (y0 + y1) / 2
        val x0 = ox(page) + box.left * scale; val x1 = ox(page) + box.right * scale
        if (x0 < 0) tx += dp(24f) - x0 else if (x1 > width) tx += width - dp(24f) - x1
        settle(); postInvalidateOnAnimation()
    }

    private fun firstLook() {
        if (fitted || width == 0 || loupe) return
        // Черновик открывается на нарисованном: сначала его надо прочитать.
        if (doc.canvas && doc.pages.first().run { content == null && !broken }) return
        fitted = true
        base = fit(width); scale = base
        if (doc.canvas) {
            val content = doc.pages.first().items.box()
            if (content != null) {
                scale = minOf(base, (width - dp(64f)) / content.width.coerceAtLeast(1f), (height - topInset - dp(64f)) / content.height.coerceAtLeast(1f)).coerceIn(minScale, maxScale)
                tx = width / 2f - content.cx * scale
                ty = (height + topInset) / 2f - content.cy * scale
            } else { tx = dp(24f); ty = topInset + dp(24f) }
        } else { tx = room / 2f; ty = topInset + dp(16f) }
        if (rightInset > 0) { loose = scale; beside(); constrain() }
        settle()
        aimed?.let { aimed = null; it() }
    }

    private val minScale get() = base * if (doc.canvas) .05f else .3f
    private val maxScale get() = base * 8f

    private var pullMore = 0f
    private var pullTicked = false
    private var pourTarget: Pair<DocPage, InkItem>? = null
    private var pourColor = 0

    private fun bottomLimit() = height - (doc.bottom + InkDocument.GAP + ADD) * scale - dp(24f)

    private fun constrain() {
        if (doc.canvas || loupe) return
        val half = doc.widest * scale / 2
        val pad = dp(16f)
        tx = if (half * 2 + pad * 2 <= room) room / 2f else tx.coerceIn(room - half - pad, half + pad)
        val top = topInset + pad
        val low = bottomLimit()
        ty = if (low >= top) top else ty.coerceIn(low, top)
    }

    /** Вид остановился: целые пиксели, чтобы плитки ложились точка в точку. */
    private fun settle() { tx = tx.roundToInt().toFloat(); ty = ty.roundToInt().toFloat() }

    fun showPage(index: Int) {
        val page = doc.pages.getOrNull(index) ?: return
        finish()
        glideTo(tx, topInset + dp(16f) - page.top * scale)
    }

    /** Подвести лист плавно; издалека — сразу поближе, чтобы не листать всю тетрадь. */
    private fun glideTo(x: Float, y: Float) {
        scroller.forceFinished(true); pristine = false
        val fromX = tx; val fromY = ty
        tx = x; ty = y; constrain(); settle()
        val toX = tx; val toY = ty
        tx = fromX; ty = if (abs(fromY - toY) > height * 2) toY + height * if (fromY > toY) 1f else -1f else fromY
        scroller.startScroll(tx.toInt(), ty.toInt(), (toX - tx).toInt(), (toY - ty).toInt(), GLIDE_MS)
        postInvalidateOnAnimation()
    }

    /** Место, которое надо показать, и до какого времени его подсвечивать. */
    private var spotlight: Pair<DocPage, Box>? = null
    private var spotlightEnd = 0L
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55EDB500 }

    /** Найденное в поиске: подвести лист и подсветить место. */
    fun reveal(pageId: String, at: Box?) {
        val page = doc.page(pageId) ?: return
        if (at != null) { spotlight = page to at.grown(10f); spotlightEnd = 0 }
        if (fitted) aimAt(page, at) else aimed = { aimAt(page, at) }
        invalidate()
    }
    private var aimed: (() -> Unit)? = null
    private fun aimAt(page: DocPage, at: Box?) {
        finish()
        if (at == null) { showPage(doc.pages.indexOf(page)); return }
        if (doc.canvas) scale = base
        glideTo(room / 2f - (page.left + at.cx) * scale, (height + topInset) / 2f - (page.top + at.cy) * scale)
    }

    fun fitWidth() { finish(); scroller.forceFinished(true); fitted = false; pristine = false; invalidate() }

    internal fun pageAt(x: Float, y: Float): DocPage? {
        if (doc.canvas) return doc.pages.first()
        val wx = (x - tx) / scale; val wy = (y - ty) / scale
        return doc.pages.firstOrNull { it.box.contains(wx, wy) }
    }
    private fun ox(page: DocPage) = page.left * scale + tx
    private fun oy(page: DocPage) = page.top * scale + ty
    internal fun ux(page: DocPage, x: Float) = (x - ox(page)) / scale
    internal fun uy(page: DocPage, y: Float) = (y - oy(page)) / scale

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        tx = scroller.currX.toFloat(); ty = scroller.currY.toFloat()
        constrain(); postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ рисование

    override fun onDraw(canvas: Canvas) {
        firstLook()
        val scene = tiles ?: return
        val played = !loupe && stage.advance()
        val look = Look(scale, tx, ty, width, height, calm = !zooming)
        if (fitted) scene.draw(canvas, look) else canvas.drawColor(desk)
        prepare()
        overlay(canvas, scene, look)
        slow?.let { live -> page?.let { page -> onPage(canvas, page) {
            canvas.translate(ox(page), oy(page)); canvas.scale(scale, scale)
            slowRenderer.draw(canvas, live, Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) })
        } } }
        if (!doc.canvas && !loupe && !doc.closed) addPlace().let { place ->
            if (place.top < height) {
                canvas.drawRoundRect(place, dp(10f), dp(10f), ring.apply { pathEffect = line.pathEffect })
                canvas.drawText(if (pullMore >= 1f) "Отпустите — новый лист" else "Новый лист", place.centerX(), place.centerY() + dp(5f), hint)
                ring.pathEffect = null
                if (pullMore > 0.04f) {
                    val r = dp(14f)
                    val cx = place.centerX() - dp(92f)
                    val cy = place.centerY()
                    val oldColor = ring.color; val oldWidth = ring.strokeWidth
                    ring.color = if (pullMore >= 1f) accent else hint.color
                    ring.strokeWidth = dp(2.5f)
                    canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -90f, pullMore * 360f, false, ring)
                    ring.color = oldColor; ring.strokeWidth = oldWidth
                }
            }
        }
        pourTarget?.let { (p, item) ->
            onSheet(canvas, p) {
                val b = item.bounds.grown(24f)
                val veil = canvas.saveLayerAlpha(b.left, b.top, b.right, b.bottom, 120)
                painter.draw(canvas, item.dyed(pourColor), scale, paperDark(p))
                canvas.restoreToCount(veil)
            }
        }
        spotlight?.let { (page, box) ->
            val now = System.currentTimeMillis()
            if (spotlightEnd == 0L) spotlightEnd = now + SPOT_MS
            if (now > spotlightEnd) spotlight = null else {
                glow.alpha = (0x66 * minOf(1f, (spotlightEnd - now) / 600f)).toInt()
                canvas.drawRoundRect(ox(page) + box.left * scale, oy(page) + box.top * scale, ox(page) + box.right * scale, oy(page) + box.bottom * scale, dp(6f), dp(6f), glow)
                postInvalidateDelayed(30)
            }
        }
        pane?.let { (page, box) -> canvas.drawRoundRect(ox(page) + box.left * scale, oy(page) + box.top * scale, ox(page) + box.right * scale, oy(page) + box.bottom * scale, dp(6f), dp(6f), frameLine) }
        film?.live?.forEach { (page, stroke) -> onSheet(canvas, page) { painter.draw(canvas, stroke, scale, paperDark(page)) } }
        if (played) stage.draw(canvas)
        landing?.let { drawLift(canvas, it) }
        draft?.let { drawDraft(canvas, it) }
        tape?.let { t -> page?.let { onSheet(canvas, it) { painter.draw(canvas, t, scale, paperDark(it)) } } }
        drawSelection(canvas)
        drawGuides(canvas)
        drawWonders(canvas)
        drawPeople(canvas)
        rule?.let { ruler.draw(canvas, onScreen(it), scale, dark, width, height) }
        if (act == Act.Write) rail?.let { ruler.label(canvas, it.label(railX, railY, lastX, lastY, RuleOnScreen.MM * scale), lastX, lastY) }
        drawPinch(canvas)
        if (fingerHold.on) ruler.label(canvas, if (settings.straight) Deed.Straight.title else if (settings.tool == Tool.Write) settings.pen.title else Deed.entries.firstOrNull { it.tool == settings.tool }?.title ?: Deed.Last.title, restX, restY)
        drawHover(canvas)
        if (laser.draw(canvas)) postInvalidateOnAnimation()
        sample?.let { color ->
            blot.color = Brushes.visible(color, dark)
            canvas.drawCircle(lastX, lastY - dp(74f), dp(30f), blot); canvas.drawCircle(lastX, lastY - dp(74f), dp(30f), ring); canvas.drawCircle(lastX, lastY, dp(5f), ring)
        }
        if (act == Act.Erase) canvas.drawCircle(lastX, lastY, dp(settings.eraserSize / 2), ring)
        if (act == Act.Write && settings.steady.rope && pen.count > 0) {
            canvas.drawLine(pen.tipX * density, pen.tipY * density, lastX, lastY, string)
            canvas.drawCircle(lastX, lastY, dp(4f), string)
        }
        if (played) { stage.drawPen(canvas); postInvalidateOnAnimation() }
        report()
    }

    /** Холст в единицах листа [page] — для сцены. */
    internal fun onPaper(canvas: Canvas, page: DocPage, draw: () -> Unit) = onSheet(canvas, page) { draw() }
    internal fun isDark(page: DocPage) = paperDark(page)
    /** Это программа положила на лист: пока плитка не готова, показываем сами. */
    internal fun laid(page: DocPage, items: List<InkItem>) { for (item in items) fresh += Fresh(page, item, version) }
    /** Плавно подвести лист к месту, где сейчас нарисуют. Человек сам двигает лист или пишет — не мешаем; место и так видно — стоим. */
    internal fun follow(page: DocPage, box: Box) {
        if (touched || !fitted) return
        val top = topInset + dp(16f); val bottom = height - lowInset - dp(72f); val pad = dp(16f)
        // Высокое — по верхнему краю: его начинают сверху.
        val y0 = oy(page) + box.top * scale; val y1 = minOf(oy(page) + box.bottom * scale, y0 + bottom - top)
        val x0 = ox(page) + box.left * scale; val x1 = minOf(ox(page) + box.right * scale, x0 + room - pad * 2)
        val y = if (y0 < top - 1 || y1 > bottom + 1) ty + (top + bottom - y0 - y1) / 2 else ty
        val x = if (x0 < pad - 1) tx + pad - x0 else if (x1 > room - pad + 1) tx + room - pad - x1 else tx
        if (x != tx || y != ty) glideTo(x, y)
    }

    /** Новое, чего ещё нет в плитках: рисуем сами, но только там, где плитка старая. */
    private fun overlay(canvas: Canvas, scene: TileScene, look: Look) {
        landing?.let { l -> if (!scene.gaps(l.area.moved(l.page.left, l.page.top), l.landed, look) {}) { l.picture?.recycle(); landing = null } }
        val left = fresh.iterator()
        while (left.hasNext()) {
            val one = left.next()
            val any = scene.gaps(one.item.bounds.moved(one.page.left, one.page.top), one.version, look) { place ->
                canvas.save(); canvas.clipRect(place)
                onSheet(canvas, one.page) { painter.draw(canvas, one.item, scale, paperDark(one.page)) }
                canvas.restore()
            }
            if (!any) left.remove()
        }
    }

    private val slowRenderer by lazy { Brushes.renderer() }

    private inline fun onPage(canvas: Canvas, page: DocPage, draw: () -> Unit) {
        canvas.save()
        if (!doc.canvas) canvas.clipRect(ox(page), oy(page), ox(page) + page.info.width * scale, oy(page) + page.info.height * scale)
        draw()
        canvas.restore()
    }

    /** То же, но холст уже в единицах листа. */
    private inline fun onSheet(canvas: Canvas, page: DocPage, draw: () -> Unit) = onPage(canvas, page) { canvas.translate(ox(page), oy(page)); canvas.scale(scale, scale); draw() }

    /** Фигура, которую правят, с ручками и размером. */
    private fun drawDraft(canvas: Canvas, d: Draft) {
        onSheet(canvas, d.page) { for (one in d.strokes) painter.draw(canvas, one, scale, paperDark(d.page)) }
        if (d.rough) return
        if (!d.kind.straight) for (i in 0 until d.at.size / 2) {
            val x = d.at[i * 2] * scale + ox(d.page); val y = d.at[i * 2 + 1] * scale + oy(d.page)
            canvas.drawCircle(x, y, dp(if (i == grip) 11f else 8f), dot); blot.color = 0xFFFFFFFF.toInt(); canvas.drawCircle(x, y, dp(if (i == grip) 6f else 5f), blot)
        }
        val ray = rail
        if (act == Act.Draw && ray != null) ruler.label(canvas, "${ray.label(railX, railY, lastX, lastY, 1f)}, ${Rail.centimetres(d.length / RuleOnScreen.MM)}", lastX, lastY)
        else if (act == Act.Draw && d.at.size == 4) {
            val w = abs(d.at[2] - d.at[0]) / RuleOnScreen.MM; val h = abs(d.at[3] - d.at[1]) / RuleOnScreen.MM
            ruler.label(canvas, if (d.kind.straight) Rail.centimetres(hypot(w, h)) else "${Rail.centimetres(w)} × ${Rail.centimetres(h)}", lastX, lastY)
        }
    }

    /** По чему выровнялось и где ось симметрии. */
    private fun drawGuides(canvas: Canvas) {
        val at = lift?.page ?: page
        if (at != null) {
            lineX?.let { val x = it * scale + ox(at); canvas.drawLine(x, 0f, x, height.toFloat(), guide) }
            lineY?.let { val y = it * scale + oy(at); canvas.drawLine(0f, y, width.toFloat(), y, guide) }
            hitAt?.let { (x, y) -> canvas.drawCircle(x * scale + ox(at), y * scale + oy(at), dp(9f), guide) }
        }
        if (settings.symmetry == Symmetry.None) return
        val on = page ?: doc.pages.getOrNull(reportedPage.coerceAtLeast(0)) ?: return
        val (cx, cy) = middle(on); val x = cx * scale + ox(on); val y = cy * scale + oy(on)
        if (settings.symmetry != Symmetry.Tops) canvas.drawLine(x, maxOf(0f, if (doc.canvas) 0f else oy(on)), x, if (doc.canvas) height.toFloat() else oy(on) + on.info.height * scale, line)
        if (settings.symmetry != Symmetry.Sides) canvas.drawLine(if (doc.canvas) 0f else ox(on), y, if (doc.canvas) width.toFloat() else ox(on) + on.info.width * scale, y, line)
        canvas.drawCircle(x, y, dp(5f), dot)
    }

    /** Кто-то рисует рядом: подпись у его последней линии. */
    private class Guest(val page: String, val place: Box, val until: Long)
    private val guests = HashMap<String, Guest>()
    fun near(page: String, place: Box, who: String) { guests[who.ifBlank { "Рядом" }] = Guest(page, place, System.currentTimeMillis() + GUEST_MS); postInvalidateOnAnimation() }

    /** Где ждут ответа модели: справа от этих «=» бегут точки. */
    private val wonders = HashMap<UUID, Pair<DocPage, Box>>()
    /** [page] — считается ответ к знаку [mark]; null — дождались. */
    internal fun wondering(key: UUID, page: DocPage?, mark: List<InkStroke>) {
        val box = mark.box()
        if (page != null && box != null) wonders[key] = page to box else if (wonders.remove(key) == null) return
        postInvalidateOnAnimation()
    }
    private fun drawWonders(canvas: Canvas) {
        val time = SystemClock.uptimeMillis() / 160f; blot.color = accent
        for ((page, box) in wonders.values) for (i in 0..2) {
            val up = maxOf(0f, kotlin.math.sin(time - i * .9f)); val r = box.width * scale * .09f
            blot.alpha = (90 + 165 * up).toInt(); canvas.drawCircle(ox(page) + box.right * scale + r * (5 + i * 4), oy(page) + box.cy * scale - r * 2 * up, r, blot)
        }
        blot.alpha = 255; if (wonders.isNotEmpty()) postInvalidateOnAnimation()
    }

    /** Метки комментариев и подписи тех, кто рисует рядом. */
    private fun drawPeople(canvas: Canvas) {
        for (pin in pins) doc.page(pin.page)?.let { page ->
            val x = ox(page) + pin.x * scale; val y = oy(page) + pin.y * scale; val r = dp(if (pin.on) 16f else 13f)
            blot.color = accent; canvas.drawCircle(x, y, r, blot)
            if (pin.on) canvas.drawCircle(x, y, r + dp(3f), guide)
            canvas.drawText(pin.n.toString(), x, y + dp(4.5f), number)
        }
        if (guests.isEmpty()) return
        val now = System.currentTimeMillis(); guests.values.removeAll { it.until < now }
        for ((who, one) in guests) doc.page(one.page)?.let { ruler.label(canvas, who, ox(it) + one.place.cx * scale, oy(it) + one.place.top * scale + dp(24f)) }
        postInvalidateDelayed(GUEST_MS / 8)
    }
    private fun pinAt(x: Float, y: Float) = pins.lastOrNull { pin -> doc.page(pin.page)?.let { hypot(ox(it) + pin.x * scale - x, oy(it) + pin.y * scale - y) < dp(24f) } == true }

    /** Страницы PDF рядом с экраном — картинками; далёкие отдают память. */
    private fun prepare() {
        val source = pdf ?: return
        for (page in doc.pages) {
            val index = page.info.pdfPage ?: continue
            val top = oy(page); val bottom = top + page.info.height * scale
            if (bottom < -height * 3 || top > height * 4) { if (page.picture != null) { page.picture = null; publish(emptyList()) }; continue }
            if (page.picture != null || page.preparing || bottom < -height || top > height * 2) continue
            page.preparing = true
            scope.launch {
                page.picture = withContext(Dispatchers.IO) { source.picture(index, PDF_PIXELS) }
                page.preparing = false
                publish(listOf(page.box))
            }
        }
    }

    private fun addPlace(): RectF {
        val half = (doc.pages.lastOrNull()?.info?.width ?: 1000f) / 2 * scale
        val top = (doc.bottom + InkDocument.GAP) * scale + ty
        return RectF(tx - half, top, tx + half, top + ADD * scale)
    }

    // ------------------------------------------------------------ выделение на экране

    /** Углы рамки на экране: левый верхний, правый верхний, правый нижний, левый нижний. */
    private fun corners(): FloatArray? {
        val s = selection ?: return null
        val turn = lift?.turn ?: Turn.NONE; val b = s.box
        val xs = floatArrayOf(b.left, b.right, b.right, b.left); val ys = floatArrayOf(b.top, b.top, b.bottom, b.bottom)
        return FloatArray(8) { val i = it / 2; if (it % 2 == 0) turn.x(xs[i], ys[i]) * scale + ox(s.page) else turn.y(xs[i], ys[i]) * scale + oy(s.page) }
    }
    private fun selectionBox(): RectF? = corners()?.let { c -> Box.of(c)?.let { RectF(it.left, it.top, it.right, it.bottom) } }
    /** Ручка поворота — над серединой верхней стороны. */
    private fun knob(c: FloatArray): Pair<Float, Float> {
        val mx = (c[0] + c[2]) / 2; val my = (c[1] + c[3]) / 2
        val dx = mx - (c[4] + c[6]) / 2; val dy = my - (c[5] + c[7]) / 2; val d = hypot(dx, dy).coerceAtLeast(1f)
        return mx + dx / d * dp(26f) to my + dy / d * dp(26f)
    }

    private fun drawLift(canvas: Canvas, l: Lift) { l.picture?.let { canvas.drawBitmap(it, l.matrix(scale, ox(l.page), oy(l.page)), photo) } }

    private fun drawSelection(canvas: Canvas) {
        if (act == Act.Lasso && loop.size >= 4) {
            val path = Path().apply { moveTo(loop[0], loop[1]); for (i in 2 until loop.size step 2) lineTo(loop[i], loop[i + 1]) }
            canvas.drawPath(path, line)
        }
        lift?.let { drawLift(canvas, it) }
        val c = corners() ?: return
        canvas.drawPath(Path().apply { moveTo(c[0], c[1]); for (i in 2 until 8 step 2) lineTo(c[i], c[i + 1]); close() }, line)
        canvas.drawCircle(c[4], c[5], dp(7f), dot)
        val (kx, ky) = knob(c)
        canvas.drawLine((c[0] + c[2]) / 2, (c[1] + c[3]) / 2, kx, ky, line)
        canvas.drawCircle(kx, ky, dp(6f), dot)
    }

    /** Какой лист сейчас на середине экрана. */
    val openSheet get() = reportedPage.coerceAtLeast(0)
    private var gazeX = 0f; private var gazeY = 0f; private var gazeTime = 0L
    /** Где на экране перо или палец: туда смотрит агент. Давно ничего не трогали — null. */
    fun gaze(): Pair<Float, Float>? = if (gazeTime == 0L || SystemClock.uptimeMillis() - gazeTime > GAZE_MS) null else gazeX to gazeY
    /** Перо или палец сейчас ведут по листу. */
    val touched get() = act != Act.None || panning
    private fun gazeAt(e: MotionEvent) { gazeX = e.x; gazeY = e.y; gazeTime = SystemClock.uptimeMillis() }
    private var reportedPage = -1
    private var reportedZoom = 0f
    private fun report() {
        if (loupe) return
        val box = if (lift != null || act == Act.Lasso || zooming) null else selectionBox()
        if (box != shownSelection) { shownSelection = box; onSelection(box) }
        val middle = ((height + topInset) / 2f - ty) / scale
        val index = if (doc.canvas) 0 else doc.pages.indexOfLast { it.top - InkDocument.GAP <= middle }.coerceAtLeast(0)
        val zoom = scale / base
        if (index != reportedPage || abs(zoom - reportedZoom) > .005f) { reportedPage = index; reportedZoom = zoom; onViewport(index, zoom) }
    }

    // ------------------------------------------------------------ касания

    override fun onInterceptTouchEvent(event: MotionEvent) = true

    private fun isPen(e: MotionEvent, i: Int) = e.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }
    private fun isMouse(e: MotionEvent, i: Int) = e.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE

    /** Запись касаний для разработки; null — выключена. */
    var record: GestureTape? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        handle(e)
        record?.touch(e)
        return true
    }

    private fun handle(e: MotionEvent) {
        val i = e.actionIndex
        // Палец мог лежать, пока пишет перо: его уход виден раньше всего остального.
        if (fingerHold.on && !isPen(e, i)) when (e.actionMasked) {
            MotionEvent.ACTION_CANCEL -> fingerGone(e.eventTime, cancelled = true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(i) == heldFinger) fingerGone(e.eventTime, cancelled = false)
            // Второй палец — двигают лист.
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> if (act == Act.None) giveBack()
        }
        // Взялись за сам рисунок — смотреть, как он появляется, больше не хотят.
        if (e.actionMasked == MotionEvent.ACTION_DOWN) pageAt(e.x, e.y).let { stage.touched(it, it?.let { at -> ux(at, e.x) } ?: 0f, it?.let { at -> uy(at, e.y) } ?: 0f) }
        // Перо и палец — разные устройства, и на новых планшетах их касания приходят вперемежку: пока ведёт одно, другое не путаем с ним.
        if (act != Act.None && !byFinger && e.deviceId != device && !isPen(e, i)) { if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) helped(e, i); return }
        gazeAt(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    // Замеры пера приходят сразу, а не пачкой к следующему кадру.
                    requestUnbufferedDispatch(e)
                    tapFirst = e.getPointerId(i)
                    fingersIgnored = false; tapFingers = 0; tapMoved = false; tapTime = e.eventTime
                    pinched = false; zoomed = false; trioTried = false; trio.start(careful = false); home = floatArrayOf(scale, tx, ty)
                    downX = e.x; downY = e.y
                    velocity?.recycle(); velocity = VelocityTracker.obtain()
                    ruling = false
                }
                if (isPen(e, i) || isMouse(e, i)) {
                    if (isPen(e, i)) { penSeen(e.eventTime); penNear(e.eventTime, e.getX(i), e.getY(i)) }
                    // Рука уже лежала на экране: её движение и случайная линия не считаются.
                    if (byFinger) abort()
                    trio.start(careful = true); stopFingers(); fingersIgnored = true
                    if (act == Act.None) begin(e, i, finger = false)
                } else fingerDown(e, i)
            }
            MotionEvent.ACTION_MOVE -> if (act != Act.None) follow(e) else if (panning) pan(e)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (e.getPointerId(i) == pointer) {
                    if (isPen(e, i)) { proximity.touched(e.eventTime); fingerHold.pen(e.eventTime) }
                    release()
                }
                if (trio.on) { if (trio.holds(e.pointerCount - 1)) { aim(e, except = i); trio.move(e.pointerCount - 1, focusX, focusY, span) } else unpinch() }
                if (e.actionMasked == MotionEvent.ACTION_UP) fingersUp(e) else if (panning) { aim(e, except = i); if (e.pointerCount - 1 < 2) calm() }
            }
            // Жест тремя пальцами планшет иногда забирает себе (снимок экрана): что успели, то и сделали. А ладонь под пером он убирает сам.
            MotionEvent.ACTION_CANCEL -> { if (trio.on && !trio.careful) unpinch(); trio.start(careful = false); trioTried = false; zoomed = false; abort(); stopFingers() }
        }
    }

    /** Когда нажали кнопку пера над экраном; 0 — не нажимали или пером уже коснулись. */
    private var clicked = 0L

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (isPen(event, 0)) {
            proximity.hovered(event.eventTime); penNear(event.eventTime, event.x, event.y); gazeAt(event); record?.hover(event)
            hover = if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) null else event.x to event.y
            if (settings.tool.traces) postInvalidateOnAnimation()
            val down = event.buttonState and PEN_BUTTONS != 0
            if (down && clicked == 0L) clicked = event.eventTime
            else if (!down && clicked != 0L) { val quick = event.eventTime - clicked < CLICK_MS; clicked = 0; if (quick && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) perform(settings.penClick) }
            return true
        }
        return super.onHoverEvent(event)
    }

    /** Где висит перо; null — далеко или пишет. */
    private var hover: Pair<Float, Float>? = null
    private var slideX = 0f; private var slideY = 0f

    /** Под висящим пером видно, чем оно сейчас коснётся: точка того же цвета и толщины или круг ластика. */
    private fun drawHover(canvas: Canvas) {
        val (x, y) = hover ?: return
        if (act != Act.None || loupe || doc.closed || selection != null || film != null) return
        if (settings.tool == Tool.Erase) { canvas.drawCircle(x, y, dp(settings.eraserSize / 2), ring); return }
        if (!settings.tool.traces) return
        val color = Brushes.visible(settings.shade, dark); val wide = (if (settings.tool == Tool.Tape) settings.tapeSize else settings.size()) * scale
        blot.color = color and 0xFFFFFF or ((if (settings.tool == Tool.Write && settings.pen == PenKind.Highlighter) 0x55 else 0xB0) shl 24)
        canvas.drawCircle(x, y, (wide / 2).coerceIn(dp(1.5f), dp(40f)), blot)
    }

    /** Сделать то, что назначено кнопке пера или жесту. */
    fun perform(deed: Deed) {
        when (deed) {
            Deed.Nothing -> return
            Deed.Undo -> { finish(); select(null); doc.undo() }
            Deed.Redo -> { finish(); select(null); doc.redo() }
            Deed.Last -> settings.tool = settings.lastTool
            Deed.Whole -> fitWidth()
            Deed.Bare, Deed.Near -> onDeed(deed)
            Deed.Rule -> lay(if (rule == null) RuleKind.Ruler else null)
            Deed.Marker -> { settings.pen = if (settings.tool == Tool.Write && settings.pen == PenKind.Highlighter) PenKind.Pen else PenKind.Highlighter; settings.tool = Tool.Write }
            else -> deed.tool?.let { settings.tool = if (settings.tool == it) settings.lastTool else it }
        }
        buzz()
    }

    private fun penSeen(time: Long) {
        proximity.touched(time)
        if (settings.penSeen) return
        settings.penSeen = true
        if (settings.fingerDraws) { settings.fingerDraws = false; onNote("Стилус найден: теперь пальцы только двигают лист") }
    }

    /** Чьё касание сейчас ведёт линию. */
    private var device = 0

    /**
     * Вторая рука: пером уже ведут, а рядом прижали палец — линия становится прямой и тянется за пером, замкнутая фигура — ровной.
     * Ладонь пишущей руки не в счёт: она большая, лежит справа снизу от пера, а буквы короче, чем [HELPED].
     */
    private fun helped(e: MotionEvent, i: Int) {
        val page = page ?: return
        if (act != Act.Write || byFinger || loupe || rail != null || twins.isNotEmpty() || isPen(e, i)) return
        if (!settings.bothHands) settings.bothHands = true
        val dx = e.getX(i) - lastX; val dy = e.getY(i) - lastY; val xy = drawn()
        if (e.getTouchMajor(i) > dp(PALM) || palmed(dx, dy) || spread(xy) < dp(HELPED)) return
        val shut = hypot(xy[xy.size - 2] - xy[0], xy[xy.size - 1] - xy[1]) < spread(xy) * .3f
        if (shut && recognizeShape(xy, dp(HELPED)) != null) { froze(shape = true); return }
        dropWet(); removeCallbacks(hold); act = Act.Draw; grip = 1
        draft = Draft(page, ShapeKind.Line, floatArrayOf(ux(page, xy[0]), uy(page, xy[1]), ux(page, lastX), uy(page, lastY)), look(page))
        buzz(); postInvalidateOnAnimation()
    }

    private fun fingerDown(e: MotionEvent, i: Int) {
        if (act == Act.Write && !byFinger) { helped(e, i); return }
        if (e.pointerCount >= 3 && !loupe && !pinched && (act == Act.None || byFinger)) {
            // Три пальца почти разом — это не ладонь: их слушаем, даже когда рядом висит перо.
            val together = e.eventTime - tapTime < TOGETHER_MS; val near = proximity.near(e.eventTime)
            if (trio.on || !fingersIgnored && !near || together && (0 until e.pointerCount).none { e.getTouchMajor(it) > dp(PALM) }) {
                if (byFinger && act != Act.None) abort()
                // Первые два пальца могли успеть сдвинуть лист: вернуть.
                if (!trio.on) { trio.start(careful = near); if (together) { scale = home[0]; tx = home[1]; ty = home[2]; tapMoved = false } }
                fingersIgnored = false; panning = true; ruling = false; tapFingers = maxOf(tapFingers, e.pointerCount)
                removeCallbacks(press); dropSwipe(0f); scroller.forceFinished(true)
                aim(e); trio.move(e.pointerCount, focusX, focusY, span); calm()
                return
            }
        }
        if (fingersIgnored) return
        if (act != Act.None && !byFinger) return
        if (proximity.near(e.eventTime)) { fingersIgnored = true; return }
        tapFingers = maxOf(tapFingers, e.pointerCount)
        removeCallbacks(press)
        if (e.pointerCount == 1) {
            val x = e.getX(i); val y = e.getY(i)
            ruling = rule?.let { onScreen(it).holds(x, y) } == true
            val onSelection = selectionBox()?.let { grown(it).contains(x, y) } == true
            val rim = dp(if (settings.fingerDraws) 24f else 48f)
            fromEdge = x < rim || x > width - rim
            // Рисуют пальцем или лист без краёв — панель тянут только от края экрана.
            swipe = if (swipes != null && !ruling && !onSelection && (fromEdge || !settings.fingerDraws && !doc.canvas)) Swipe.Maybe else Swipe.No
            if (swipe == Swipe.No && !ruling && !doc.closed && (settings.fingerDraws || onSelection)) { begin(e, i, finger = true); if (act != Act.None) return }
            postDelayed(press, if (settings.longPress.tool == null || settings.longPress == Deed.Pick) PRESS_MS else LEND_MS)
            heldFinger = e.getPointerId(i)
        } else {
            if (byFinger && act != Act.None) abort()
            dropSwipe(0f)
        }
        scroller.forceFinished(true)
        panning = true
        freeAngle = rule?.angle ?: 0f
        aim(e)
    }

    private var fromEdge = false
    /** Листу ещё есть куда ехать в эту сторону: тогда палец двигает его, а не панель (D-1140). */
    private fun rides(right: Boolean): Boolean {
        val half = doc.widest * scale / 2; val pad = dp(16f)
        return half * 2 + pad * 2 > room && if (right) tx < half + pad - 1 else tx > room - half - pad + 1
    }
    private fun dropSwipe(velocity: Float) { if (swipe == Swipe.Yes) swipes?.end(velocity); swipe = Swipe.No }

    /** Запомнить середину и размах пальцев: от них считается движение. */
    private fun aim(e: MotionEvent, except: Int = -1) {
        var x = 0f; var y = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != except) { x += e.getX(i); y += e.getY(i); n++ }
        if (n == 0) return
        focusX = x / n; focusY = y / n
        var s = 0f
        for (i in 0 until e.pointerCount) if (i != except) s += hypot(e.getX(i) - focusX, e.getY(i) - focusY)
        span = s / n
        val two = (0 until e.pointerCount).filter { it != except }.take(2)
        if (two.size == 2) fingersAngle = atan2(e.getY(two[1]) - e.getY(two[0]), e.getX(two[1]) - e.getX(two[0]))
    }

    private fun pan(e: MotionEvent) {
        velocity?.addMovement(e)
        if (swipe == Swipe.Maybe) {
            val dx = e.x - downX; val dy = e.y - downY
            if (hypot(dx, dy) < dp(10f)) return // ещё не ясно, куда ведут
            tapMoved = true; removeCallbacks(press); onHand(false)
            swipe = if (abs(dy) <= abs(dx) * SLOPE && (fromEdge || !rides(dx > 0)) && swipes?.start(dx > 0) == true) Swipe.Yes else Swipe.No
            aim(e) // лист поедет отсюда, без рывка
        }
        if (swipe == Swipe.Yes) { swipes?.move(e.x - downX); return }
        pristine = false
        val oldX = focusX; val oldY = focusY; val oldSpan = span; val oldAngle = fingersAngle
        aim(e)
        // После подъёма первого пальца индекс 0 достаётся соседу. Сравниваем с началом
        // только тот же контакт, как в пробе жестов. Оставшимися пальцами лист не двигаем.
        val first = e.findPointerIndex(tapFirst)
        val shift = if (first < 0) 0f else hypot(e.getX(first) - downX, e.getY(first) - downY)
        val moved = tapFingers < 3 && hypot(focusX - oldX, focusY - oldY) > slop / 2
        if (!tapMoved && (moved || shift > maxOf(slop, dp(Taps.reach(tapFingers))))) {
            tapMoved = true; removeCallbacks(press); onHand(false)
        }
        if (tapFingers >= 3 && !trio.on && !loupe) return
        if (ruling) { slide(focusX - oldX, focusY - oldY, if (e.pointerCount > 1) fingersAngle - oldAngle else 0f); return }
        // Тремя пальцами лист не двигают: свели — скопировали выделенное, развели — вставили. Пока ведут, видно, что будет.
        if (trio.on) { trio.move(e.pointerCount, focusX, focusY, span); pinching(e.eventTime); return }
        if (pinched || e.pointerCount >= 3 && !loupe) return
        if (loupe) { tx += focusX - oldX; ty += focusY - oldY; framed = framed?.let { (page) -> Triple(page, ux(page, 0f), uy(page, 0f)) }; onSlide(); postInvalidateOnAnimation(); return }
        if (e.pointerCount > 1 && oldSpan > dp(12f) && span > dp(12f)) {
            val next = (scale * span / oldSpan).coerceIn(minScale, maxScale)
            val k = next / scale
            tx = focusX - (oldX - tx) * k; ty = focusY - (oldY - ty) * k
            scale = next; loose = 0f
            zooming = true
            if (abs(k - 1) > .01f) zoomed = true
            if (abs(k - 1) > .02f) tapMoved = true
        } else {
            val dy = focusY - oldY
            val low = bottomLimit()
            val top = topInset + dp(16f)
            if (!doc.canvas && !loupe && !doc.closed && low < top && ty + dy < low) {
                pullMore = ((low - (ty + dy)) / dp(110f)).coerceIn(0f, 1f)
                if (pullMore >= 1f && !pullTicked) { pullTicked = true; buzz() }
                if (pullMore < 0.92f) pullTicked = false
            } else {
                pullMore = 0f; pullTicked = false
            }
            tx += focusX - oldX; ty += dy
        }
        constrain(); postInvalidateOnAnimation()
    }

    /** Что тремя пальцами вставится (разводят) или скопируется (сводят). */
    private fun held(opening: Boolean): List<InkItem> = if (opening) InkClipboard.items else selection?.items.orEmpty()

    private fun pinching(time: Long) {
        if (proximity.near(time)) trio.careful = true
        if (abs(trio.pull) > Trio.SEEN) trioTried = true
        if (abs(trio.pull) > Taps.pull(tapFingers)) tapMoved = true
        // Толчок в пальцы: жест засчитан, можно отпускать.
        val ready = abs(trio.pull) >= 1 && held(trio.pull > 0).isNotEmpty()
        if (ready && !ticked) buzz()
        ticked = ready
        postInvalidateOnAnimation()
    }
    private var ticked = false

    // --- инструмент, пока держат палец ---
    private val fingerHold = FingerHold()
    /** Где прижали палец. */
    private var restX = 0f; private var restY = 0f
    /** Палец пропал: ждём, не перо ли его отобрало, и не ушло ли оно. */
    private val fingerWatch = object : Runnable {
        override fun run() { if (fingerHold.check(SystemClock.uptimeMillis(), writes = act != Act.None && !byFinger)) postDelayed(this, FingerHold.CHECK_MS) else giveBack() }
    }

    private fun lend(deed: Deed): Boolean {
        if (!settings.lend(deed)) return false
        fingerHold.begin(); restX = focusX; restY = focusY; select(null); postInvalidateOnAnimation()
        return true
    }
    private fun giveBack() {
        removeCallbacks(fingerWatch); fingerHold.stop()
        if (settings.lent) { settings.giveBack(); postInvalidateOnAnimation() }
    }
    private fun fingerGone(time: Long, cancelled: Boolean) {
        if (!fingerHold.on) return
        fingerHold.lifted(time, cancelled); removeCallbacks(fingerWatch)
        if (!fingerHold.on) giveBack() else if (fingerHold.doubtful) postDelayed(fingerWatch, FingerHold.CHECK_MS)
    }
    /** Перо у экрана в точке [x], [y]. */
    private fun penNear(time: Long, x: Float, y: Float) {
        if (fingerHold.on && !fingerHold.penSeen && palmed(restX - x, restY - y)) giveBack()
        fingerHold.pen(time)
    }
    /** Касание в стороне [dx], [dy] от острия — ладонь пишущей руки: она справа снизу от пера. */
    private fun palmed(dx: Float, dy: Float) = hypot(dx, dy) < dp(90f) || dx > -dp(20f) && dy > -dp(20f) && hypot(dx, dy) < dp(320f)

    /** Пальцы щипка отрываются: сделать, что вышло. */
    private fun unpinch() {
        val pull = trio.pull; val careful = trio.careful
        trio.start(careful = false); ticked = false; postInvalidateOnAnimation()
        if (abs(pull) < 1) return
        pinched = true; tapMoved = true
        // Рядом перо, а копировать или вставлять нечего — скорее всего, это легла ладонь: молчим.
        if (doc.closed || careful && held(pull > 0).isEmpty()) return
        record?.said(if (pull > 0) "paste" else "copy")
        if (pull > 0) paste(trio.x, trio.y) else copyOut()
    }

    /** Пока тремя пальцами разводят или сводят, под ними видно, что вставится или скопируется. */
    private fun drawPinch(canvas: Canvas) {
        val pull = abs(trio.pull).coerceAtMost(1f); val items = held(trio.pull > 0)
        if (!trio.on || pull < Trio.SEEN || doc.closed) return
        val box = items.box() ?: return; val k = scale * if (trio.pull > 0) .35f + .65f * pull else 1f - .6f * pull
        val layer = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (230 * pull).toInt())
        canvas.translate(trio.x, trio.y); canvas.scale(k, k); canvas.translate(-box.cx, -box.cy)
        // Большое — рамкой: рисовать тысячи штрихов на каждый кадр незачем.
        if (items.size <= GHOST) for (one in items) painter.draw(canvas, one, k, dark) else canvas.drawRect(box.left, box.top, box.right, box.bottom, blot.apply { color = 0x5571CFFF })
        canvas.restoreToCount(layer)
    }

    /** Масштаб больше не меняют: нарисовать начисто. */
    private fun calm() { if (zooming) { zooming = false; settle(); postInvalidateOnAnimation() } }

    /** Палец задержали на месте. */
    private val press = Runnable {
        val deed = settings.longPress
        if (!panning || tapMoved || tapFingers != 1 || ruling || loupe || doc.closed || deed == Deed.Nothing) return@Runnable
        panning = false; tapMoved = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        // Пипетка — под пальцем: ведёшь и видишь цвет, отпустил — взял. Инструмент — пока держат, остальное — сразу.
        if (deed == Deed.Pick) { finish(); act = Act.Pick; byFinger = true; pointer = heldFinger; probe(focusX, focusY) } else if (!lend(deed)) perform(deed)
    }
    private var heldFinger = MotionEvent.INVALID_POINTER_ID

    private fun fingersUp(e: MotionEvent) {
        removeCallbacks(press)
        if (!panning) return
        panning = false
        if (swipe == Swipe.Yes) { velocity?.computeCurrentVelocity(1000); dropSwipe(velocity?.xVelocity ?: 0f); return }
        swipe = Swipe.No
        calm()
        val addPulled = !doc.canvas && !loupe && !doc.closed && pullMore >= 1f
        pullMore = 0f; pullTicked = false
        if (addPulled) { buzz(); onAddPage(); return }
        val quick = e.eventTime - tapTime < Taps.time(tapFingers) && !tapMoved
        if (quick) onHand(false)
        when {
            pinched || loupe -> {}
            ruling -> if (quick && tapFingers == 1) straighten()
            quick && tapFingers == 2 && !zoomed -> perform(settings.twoFingers)
            quick && tapFingers == 3 && !trioTried -> perform(settings.threeFingers)
            quick && tapFingers == 4 -> { record?.said("four"); perform(settings.fourFingers) }
            // Быстро свели два пальца — показать лист целиком.
            tapFingers == 2 && e.eventTime - tapTime < FLICK_MS && scale < home[0] * .8f -> { fitWidth(); buzz() }
            quick && tapFingers == 1 && pinAt(e.x, e.y) != null -> pinAt(e.x, e.y)?.let { onPin(it.id) }
            quick && tapFingers == 1 && onTouched != null -> pageAt(e.x, e.y)?.let { onTouched?.invoke(it, ux(it, e.x), uy(it, e.y)) }
            quick && tapFingers == 1 -> {
                val at = pageAt(e.x, e.y); val content = at?.content; val ring = at?.let { ringAt(it, e.x, e.y) }
                if (doc.closed) {} else if (!doc.canvas && addPlace().contains(e.x, e.y)) onAddPage() else if (ring != null) { buzz(); onRing(ring) } else {
                    if (at == null || !peel(at, ux(at, e.x), uy(at, e.y))) {
                        // Пальцем по картинке или тексту — выделить: лассо для них не нужно.
                        val hit = content?.stack?.lastOrNull { it is Framed && content.free(it) && it.frame.contains(ux(at, e.x), uy(at, e.y)) }
                        select(if (at != null && content != null && hit != null) Selection(at, together(content, listOf(hit))) else null)
                        if (hit != null) onChosen()
                    }
                }
                performClick()
            }
            tapFingers == 1 -> velocity?.let { v ->
                v.computeCurrentVelocity(1000, dp(6000f))
                if (hypot(v.xVelocity, v.yVelocity) > dp(120f)) {
                    scroller.fling(tx.toInt(), ty.toInt(), v.xVelocity.toInt(), v.yVelocity.toInt(), -LIMIT, LIMIT, -LIMIT, LIMIT)
                }
            }
        }
        settle(); postInvalidateOnAnimation()
    }

    override fun performClick(): Boolean { super.performClick(); return true }
    private fun buzz() = performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)

    private fun stopFingers() { removeCallbacks(press); dropSwipe(0f); panning = false; tapMoved = true; scroller.forceFinished(true); calm(); settle() }

    // ------------------------------------------------------------ линейка и симметрия

    private fun onScreen(r: Rule) = RuleOnScreen(r, r.x * scale + tx, r.y * scale + ty, density)

    /** Положить инструмент на середину экрана; null — убрать. */
    fun lay(kind: RuleKind?) {
        rule = kind?.let {
            val (x, y) = when (it) { RuleKind.Even -> width / 2f - dp(120f) to height / 2f + dp(120f); RuleKind.Sharp -> width / 2f - dp(150f) to height / 2f + dp(90f); RuleKind.Protractor -> width / 2f to height / 2f + dp(90f); RuleKind.Ruler -> width / 2f to height / 2f }
            Rule(it, (x - tx) / scale, (y - ty) / scale)
        }
        postInvalidateOnAnimation()
    }

    /** Угол без притяжения: иначе из «ровно» не выйти медленным поворотом. */
    private var freeAngle = 0f
    private fun slide(dx: Float, dy: Float, turn: Float) {
        val now = rule ?: return
        val moved = now.moved(dx / scale, dy / scale)
        if (turn == 0f) { rule = moved; postInvalidateOnAnimation(); return }
        freeAngle += atan2(kotlin.math.sin(turn), kotlin.math.cos(turn))
        val near = (freeAngle / STRAIGHT).roundToInt() * STRAIGHT
        val angle = if (abs(freeAngle - near) < .03f) near else freeAngle
        if (angle == near && now.angle != near) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        rule = moved.turned((focusX - tx) / scale, (focusY - ty) / scale, angle - now.angle)
        postInvalidateOnAnimation()
    }

    /** Коснулись инструмента: косой выровнять, ровный повернуть на четверть. */
    private fun straighten() {
        val now = rule ?: return
        val quarter = PI.toFloat() / 2; val near = (now.angle / quarter).roundToInt() * quarter
        rule = now.copy(angle = if (abs(now.angle - near) > .001f) near else near + quarter)
        buzz(); postInvalidateOnAnimation()
    }

    fun mirror(kind: Symmetry) {
        settings.symmetry = kind
        center = if (doc.canvas) (width / 2f - tx) / scale to ((height + topInset) / 2f - ty) / scale else null
        postInvalidateOnAnimation()
    }
    private fun middle(page: DocPage) = center ?: (page.info.width / 2 to page.info.height / 2)

    // ------------------------------------------------------------ перо

    private fun grown(box: RectF) = RectF(box).apply { inset(-dp(14f), -dp(14f)) }

    private fun begin(e: MotionEvent, i: Int, finger: Boolean) {
        scroller.forceFinished(true); settle()
        val x = e.getX(i); val y = e.getY(i)
        pointer = e.getPointerId(i); byFinger = finger; device = e.deviceId
        lastX = x; lastY = y; startTime = e.eventTime
        corners()?.let { c ->
            val (kx, ky) = knob(c)
            if (hypot(x - c[4], y - c[5]) < dp(22f)) act = Act.Resize
            else if (hypot(x - kx, y - ky) < dp(22f)) act = Act.Rotate
            else if (grown(checkNotNull(selectionBox())).contains(x, y)) act = Act.Move
            if (act != Act.None) { onHand(false); take(); return }
        }
        onHand(true)
        pinAt(x, y)?.let { act = Act.Ignore; onPin(it.id); return }
        // Во время повтора перо показывает место, а не пишет.
        onTouched?.let { tell -> act = Act.Ignore; pageAt(x, y)?.let { tell(it, ux(it, x), uy(it, y)) }; return }
        if (doc.closed) { act = Act.Ignore; onNote("Эту тетрадь вам дали только смотреть"); return }
        clicked = 0; kind = settings.pen
        var tool = settings.tool; var straight = settings.straight
        if (e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER) { tool = Tool.Erase; straight = false }
        else if (e.buttonState and (PEN_BUTTONS or MotionEvent.BUTTON_SECONDARY) != 0) {
            val deed = settings.penButton
            if (deed == Deed.Last) { tool = settings.lastTool; straight = false }
            else if (deed.tool != null) { tool = deed.tool; straight = deed == Deed.Straight; if (deed == Deed.Marker) kind = PenKind.Highlighter }
            else if (deed != Deed.Nothing) { act = Act.Ignore; perform(deed); return }
        }
        if (loupe) { if (tool != Tool.Erase) tool = Tool.Write; onPen(null) }
        // Ровная линия — та же фигура «Линия», только на один раз; по линейке она и так ровная.
        val shape = if (straight && tool == Tool.Write && rule == null) { tool = Tool.Shape; ShapeKind.Line } else settings.shape
        draft?.let { d ->
            // Выбрали другую фигуру — начинается новая, даже если перо попало в точку прошлой.
            grip = if (tool == Tool.Shape && d.kind == shape) d.grip(ux(d.page, x), uy(d.page, y), dp(24f) / scale) else -1
            if (grip >= 0) { act = Act.Draw; page = d.page; snapper = magnets(d.page, emptySet()); return }
            keepDraft()
        }
        select(null)
        if (!doc.canvas && !loupe && !finger && addPlace().contains(x, y)) { act = Act.Ignore; onAddPage(); return }
        val at = pageAt(x, y)
        // Текст и заливка срабатывают сразу, поэтому кольцо дела — до них; письмо и лассо решают в конце.
        if (tool == Tool.Text || tool == Tool.Fill) at?.let { ringAt(it, x, y) }?.let { act = Act.Ignore; buzz(); onRing(it); return }
        when {
            tool == Tool.Erase -> { act = Act.Erase; doc.hold = true; erasedFrom.clear(); erase(x, y) }
            tool == Tool.Lasso -> { act = Act.Lasso; loop.clear(); loop.add(x); loop.add(y) }
            tool == Tool.Laser -> { act = Act.Laser; laser.add(x, y, start = true) }
            tool == Tool.Pick -> { act = Act.Pick; probe(x, y) }
            at?.content == null -> { if (finger) { pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false } else act = Act.Ignore }
            tool == Tool.Fill -> { act = Act.Ignore; if (writable(at)) fill(at, x, y) }
            tool == Tool.Text -> { act = Act.Ignore; if (writable(at)) type(at, x, y) }
            !writable(at) -> act = Act.Ignore
            tool == Tool.Tape -> { act = Act.Tape; page = at; holdX = x; holdY = y }
            tool == Tool.Shape -> {
                act = Act.Draw; page = at; snapper = magnets(at, emptySet())
                val from = snapper?.point(ux(at, x), uy(at, y), dp(SNAP) / scale)
                val px = from?.x ?: ux(at, x); val py = from?.y ?: uy(at, y); grip = 1
                draft = Draft(at, shape, if (shape == ShapeKind.Curve) floatArrayOf(px, py) else floatArrayOf(px, py, px, py), look(at))
            }
            else -> {
                act = Act.Write; page = at; sent = 0
                // По линейке линия и так ровная: сглаживать нечего.
                rail = rule?.let { onScreen(it).rail(x, y) }
                rail?.put(x, y)?.let { (rx, ry) -> railX = rx; railY = ry }
                (rail as? Rail.Ray)?.let { ray ->
                    // Угол меняется, пока ведут, поэтому луч — прямая линия, которую тянут за конец.
                    val cx = ux(at, ray.cx); val cy = uy(at, ray.cy)
                    act = Act.Draw; grip = 1
                    draft = Draft(at, ShapeKind.Line, floatArrayOf(cx, cy, cx, cy), look(at)); bend(x, y); return
                }
                twins = if (settings.symmetry == Symmetry.None) emptyList() else middle(at).let { (cx, cy) -> settings.symmetry.twins(cx, cy) }
                pen.reset(if (rail != null) settings.steady.copy(rope = false, strength = 0f) else settings.steady)
                holdX = x; holdY = y
                leans.clear(); leaning = kind == PenKind.Pencil && !finger
                write(x, y, if (finger) .5f else e.getPressure(i), e.getAxisValue(MotionEvent.AXIS_TILT, i), e.eventTime)
                if (rail == null && (settings.holdShapes || settings.loopSelects || settings.penHold != Deed.Nothing)) waitHold()
            }
        }
        postInvalidateOnAnimation()
    }

    /** Каким пером и цветом рисуется фигура. */
    private fun look(page: DocPage) = InkStroke(kind, settings.color(kind), settings.size(kind), FloatArray(0), place = place(page), opacity = settings.opacity(kind))

    /** К чему прилипать на этом листе; null — не прилипать. */
    private fun magnets(page: DocPage, skip: Set<UUID>): Snapper? {
        val content = page.content ?: return null
        if (!settings.snaps && !settings.snapsToGrid) return null
        val shown = if (settings.snaps) content else content.with(items = emptyList())
        return Snapper(shown, skip, if (settings.snapsToGrid) PagePainter.step(page.info.paper, content.style) else 0f, if (doc.canvas || !settings.snaps) null else Box(0f, 0f, page.info.width, page.info.height))
    }

    internal fun writable(page: DocPage): Boolean {
        val layer = page.content?.layers?.firstOrNull { it.id == page.layer } ?: return true
        val why = if (!layer.visible) "скрыт" else if (layer.locked) "закреплён" else return true
        onNote("«${layer.name}» $why: выберите другой слой")
        return false
    }

    private fun follow(e: MotionEvent) {
        val i = e.findPointerIndex(pointer)
        if (i < 0) return
        if (!byFinger) { proximity.touched(e.eventTime); fingerHold.pen(e.eventTime) }
        when (act) {
            Act.Write -> {
                for (h in 0 until e.historySize) if (act == Act.Write) write(e.getHistoricalX(i, h), e.getHistoricalY(i, h), if (byFinger) .5f else e.getHistoricalPressure(i, h), e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, h), e.getHistoricalEventTime(h))
                if (act == Act.Write) write(e.getX(i), e.getY(i), if (byFinger) .5f else e.getPressure(i), e.getAxisValue(MotionEvent.AXIS_TILT, i), e.eventTime)
            }
            Act.Erase -> { for (h in 0 until e.historySize) erase(e.getHistoricalX(i, h), e.getHistoricalY(i, h)); erase(e.getX(i), e.getY(i)) }
            Act.Lasso -> {
                val x = e.getX(i); val y = e.getY(i)
                if (hypot(x - loop[loop.size - 2], y - loop[loop.size - 1]) > dp(2f)) { loop.add(x); loop.add(y) }
            }
            Act.Move, Act.Resize, Act.Rotate -> carry(e.getX(i), e.getY(i))
            Act.Draw -> { if (draft?.rough == true) for (h in 0 until e.historySize) bend(e.getHistoricalX(i, h), e.getHistoricalY(i, h)); bend(e.getX(i), e.getY(i)) }
            Act.Tape -> stretch(e.getX(i), e.getY(i))
            Act.Laser -> { for (h in 0 until e.historySize) laser.add(e.getHistoricalX(i, h), e.getHistoricalY(i, h), start = false); laser.add(e.getX(i), e.getY(i), start = false) }
            Act.Pick -> probe(e.getX(i), e.getY(i))
            Act.Slide -> { slideX = e.getX(i); slideY = e.getY(i); onLead(slideX, slideY, false); return }
            Act.None, Act.Ignore -> return
        }
        val under = lastY < topInset || lowInset > 0 && lastY > height - lowInset
        if (under != ducked) { ducked = under; onUnder(under) }
        // Пока пишем, лист под пером не меняется: кадр нужен только без быстрого слоя, для верёвки и подписи у линейки.
        if (act != Act.Write || wet == null || settings.steady.rope || rail != null) postInvalidateOnAnimation()
    }

    private fun write(x: Float, y: Float, rawPressure: Float, tilt: Float, time: Long) {
        val page = page ?: return
        val on = rail?.put(x, y)
        lastX = on?.first ?: x; lastY = on?.second ?: y
        // Отклик на нажим из Folio: чувствительность 0,5 — линейно, больше — полная толщина легче.
        val pressure = rawPressure.coerceIn(.02f, 1f).pow(1.8f - settings.sensitivity * 1.6f)
        val at = (time - startTime).coerceAtLeast(0).toFloat()
        if (leaning) leans.add(at, (tilt / (PI.toFloat() / 2)).coerceIn(0f, 1f))
        pen.add(lastX / density, lastY / density, pressure, at)
        show(page)
        if (on == null && (settings.holdShapes || settings.loopSelects) && hypot(x - holdX, y - holdY) > slop) {
            holdX = x; holdY = y; waitHold()
        }
    }

    /** Отдать линию быстрому слою: застывшие точки — насовсем, живой хвост — временно, до следующего замера. */
    private fun show(page: DocPage) {
        val view = wet
        if (view != null && active == null) {
            val place = Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) }
            active = view.startStroke(input(page, 0), brush(page), place)
            for (twin in twins) wetTwins += view.startStroke(input(page, 0, twin), brush(page), place)
            sent = 1
        }
        val from = sent; val live = active
        while (sent < pen.settled) sent++
        fun load(twin: Twin?) {
            batch.clear(); tail.clear()
            for (i in from until sent) batch.put(page, i, twin)
            for (i in sent until pen.count) tail.put(page, i, twin)
        }
        load(null)
        if (view != null && live != null) {
            view.addToStroke(batch, live, tail)
            for ((k, id) in wetTwins.withIndex()) { load(twins[k]); view.addToStroke(batch, id, tail) }
        } else {
            val stroke = slow ?: InProgressStroke().also { it.start(brush(page)); slow = it }
            stroke.enqueueInputs(batch, tail); stroke.updateShape()
        }
    }

    /** Точка линии в единицах листа. На листе с краями она не выходит за край. */
    private fun lineX(page: DocPage, i: Int) = ux(page, pen.line[i * 4] * density).let { if (doc.canvas) it else it.coerceIn(0f, page.info.width) }
    private fun lineY(page: DocPage, i: Int) = uy(page, pen.line[i * 4 + 1] * density).let { if (doc.canvas) it else it.coerceIn(0f, page.info.height) }
    /** Точка отражения [twin]; null — сама линия. */
    private fun x(page: DocPage, i: Int, twin: Twin?) = lineX(page, i).let { x -> twin?.x(x, lineY(page, i)) ?: x }
    private fun y(page: DocPage, i: Int, twin: Twin?) = lineY(page, i).let { y -> twin?.y(lineX(page, i), y) ?: y }
    private fun MutableStrokeInputBatch.put(page: DocPage, i: Int, twin: Twin?) = point(x(page, i, twin), y(page, i, twin), pen.line[i * 4 + 2].coerceIn(0f, 1f), pen.line[i * 4 + 3].toLong(), lean(i))
    private fun lean(i: Int) = if (leaning) leans.at(pen.line[i * 4 + 3]) else -1f
    private fun input(page: DocPage, i: Int, twin: Twin? = null) = StrokeInput.create(x = x(page, i, twin), y = y(page, i, twin), elapsedTimeMillis = pen.line[i * 4 + 3].toLong(),
        toolType = InputToolType.STYLUS, pressure = pen.line[i * 4 + 2].coerceIn(0f, 1f), tiltRadians = Brushes.tilt(lean(i)))

    private fun brush(page: DocPage) = Brushes.of(kind, settings.color(kind), settings.size(kind), paperDark(page), settings.opacity(kind))
    internal fun place(page: DocPage) = Place(page.layer, born = System.currentTimeMillis(), by = if (doc.guest) By.Guest else By.Hand)

    private fun dropWet() {
        for (id in listOfNotNull(active) + wetTwins) wet?.cancelStroke(id)
        active = null; wetTwins.clear(); slow = null
    }

    /** Линия на экране, px: для распознавания фигур и зачёркивания. */
    private fun drawn() = FloatArray(pen.count * 2) { pen.line[it / 2 * 4 + it % 2] * density }

    private fun finishWriting() {
        removeCallbacks(hold)
        val page = page ?: return
        if (pen.count == 0) { dropWet(); return }
        pen.finish()
        if (ticked(page)) return
        val scribbleOk = if (doc.canvas) settings.scribbleInCanvas else settings.scribbleErases
        if (scribbleOk && kind != PenKind.Highlighter && kind != PenKind.Pencil && rail == null && twins.isEmpty() && scratch(page)) return
        val n = pen.count
        val points = FloatArray(n * InkStroke.STRIDE) { val i = it / 4; when (it % 4) { 0 -> lineX(page, i); 1 -> lineY(page, i); 2 -> pen.line[it].coerceIn(0f, 1f); else -> pen.line[it] } }
        val hand = FloatArray(n * 2) { val i = it / 2; if (it % 2 == 0) ux(page, pen.handX(i) * density) else uy(page, pen.handY(i) * density) }
        val stroke = InkStroke(kind, settings.color(kind), settings.size(kind), points, place = place(page), opacity = settings.opacity(kind), raw = hand, zoom = scale / density, lean = if (leaning) leans.samples() else null, press = pen.hand())
        val strokes = listOf(stroke) + twins.map { stroke.mapped(it::x, it::y) }
        val view = wet; val live = active
        if (view != null && live != null) (listOf(live) + wetTwins).forEachIndexed { k, id ->
            val twin = twins.getOrNull(k - 1); val one = strokes[k]
            batch.clear(); tail.clear()
            for (i in sent until n - 1) batch.put(page, i, twin)
            view.addToStroke(batch, id, tail)
            drying[id] = page to one
            val end = input(page, n - 1, twin)
            // Просвечивающий штрих два раза не рисуем: на листе он появится, когда уйдёт «мокрый».
            if (Brushes.ink(kind, one.color, false, one.opacity) ushr 24 < 255) { hidden += one.id; view.finishStroke(end, id) }
            else postDelayed({ if (id in drying && view === wet) view.finishStroke(end, id) }, OVERLAP_MS)
        }
        active = null; wetTwins.clear(); slow = null
        if (n > 12) lastStroke = stroke
        add(page, strokes)
        if (loupe) onPen(stroke.bounds)
        onWrote(page, stroke)
    }

    /** Новое — на лист одним шагом отмены. Пока плитки не перерисованы, его показывает сам экран. */
    internal fun add(page: DocPage, items: List<InkItem>) {
        doc.edit(page, page.items + items)
        for (item in items) if (item.id !in hidden) fresh += Fresh(page, item, version)
        when (val one = items.firstOrNull()) { is InkStroke -> settings.used(one.color); is Area -> settings.used(one.color); else -> {} }
    }

    /** Карточка дела, в кольцо которой попала точка экрана. */
    private fun ringAt(page: DocPage, x: Float, y: Float): Card? {
        val content = page.content ?: return null
        return content.stack.lastOrNull { it is Card && Mates.ring(it, ux(page, x), uy(page, y)) } as Card?
    }

    /** Точка или галочка пером в кольце дела — это «готово», а не рисунок. */
    private fun ticked(page: DocPage): Boolean {
        val b = Box.of(drawn()) ?: return false
        val card = ringAt(page, b.left, b.top) ?: return false
        if (ringAt(page, b.right, b.bottom)?.id != card.id) return false
        dropWet(); buzz(); onRing(card)
        return true
    }

    /** Зачеркнул написанное — оно стёрлось вместе с зачёркиванием. */
    private fun scratch(page: DocPage): Boolean {
        val mine = drawn()
        if (!isScribble(mine, dp(24f))) return false
        val content = page.content ?: return false
        val struck = content.items.filter { s -> s is InkStroke && content.free(s) &&
            crossesOut(mine, s.outline().also { for (i in it.indices) it[i] = it[i] * scale + if (i % 2 == 0) ox(page) else oy(page) }, dp(6f)) }
        if (struck.isEmpty()) return false
        dropWet()
        val ids = struck.mapTo(HashSet()) { it.id }
        doc.edit(page, content.items.filterNot { it.id in ids }); onChanged(page, struck)
        return true
    }

    /** Размах линии: точка это или уже штрих. */
    private fun spread(xy: FloatArray) = Box.of(xy)?.let { maxOf(it.width, it.height) } ?: 0f

    /** Перо поставили и держат: точки не будет, а откроется то, что на это назначено, — обычно палитра под самым пером. */
    private fun rest() {
        val deed = settings.penHold
        if (deed == Deed.Nothing || loupe) return
        dropWet(); page = null; act = if (deed == Deed.Near) Act.Slide else Act.Ignore; slideX = lastX; slideY = lastY
        perform(deed); postInvalidateOnAnimation()
    }

    /** Перо замерло: обведённое выделяется, а похожее на фигуру становится ровной фигурой. [shape] — просят именно фигуру, что бы ни было внутри. */
    private fun froze(shape: Boolean = false) {
        val page = page ?: return
        if (act != Act.Write) return
        val xy = drawn()
        if (spread(xy) < dp(5f)) { rest(); return }
        val found = recognizeShape(xy, dp(if (shape) HELPED else 48f)); val wants = shape || settings.holdShapes
        val around = if (settings.loopSelects && !shape) circled(page, xy) else emptyList()
        if (around.isEmpty() && (found == null || !wants)) return
        dropWet()
        val neat = found?.takeIf { wants }?.let { s ->
            InkStroke.figure(kind, settings.color(kind), settings.size(kind), stuck(page, FloatArray(s.size) { if (it % 2 == 0) ux(page, s[it]) else uy(page, s[it]) }), place(page), settings.opacity(kind))
        }
        act = Act.Ignore; this.page = null
        if (around.isNotEmpty()) { selection = Selection(page, around); outline = neat; onChosen() } else if (neat != null) add(page, listOf(neat) + twins.map { neat.mapped(it::x, it::y) })
        buzz()
        postInvalidateOnAnimation()
    }

    /** Ровная фигура прилипает к соседним: линия — концами, остальные — краем или серединой. */
    private fun stuck(page: DocPage, xy: FloatArray): FloatArray {
        val snaps = magnets(page, emptySet()) ?: return xy; val reach = dp(SNAP) / scale
        if (xy.size == 4) return snaps.point(xy[0], xy[1], reach).let { a -> snaps.point(xy[2], xy[3], reach).let { b -> floatArrayOf(if (a.exact) a.x else xy[0], if (a.exact) a.y else xy[1], if (b.exact) b.x else xy[2], if (b.exact) b.y else xy[3]) } }
        val by = snaps.box(Box.of(xy) ?: return xy, reach * .7f)
        return FloatArray(xy.size) { xy[it] + if (it % 2 == 0) by.dx else by.dy }
    }

    /** Что внутри замкнутой обводки [xy] (px). Незамкнутая линия не обводит ничего. */
    private fun circled(page: DocPage, xy: FloatArray): List<InkItem> {
        val content = page.content ?: return emptyList()
        val box = Box.of(xy) ?: return emptyList()
        val size = hypot(box.width, box.height)
        if (size < dp(48f) || hypot(xy[0] - xy[xy.size - 2], xy[1] - xy[xy.size - 1]) > size * .25f) return emptyList()
        val path = FloatArray(xy.size) { if (it % 2 == 0) ux(page, xy[it]) else uy(page, xy[it]) }
        return together(content, InkGeometry.inside(content.items.filter(content::free), path))
    }

    /** Обводку, которая выделила, всё-таки оставить фигурой. */
    fun keepOutline() { val s = selection ?: return; val neat = outline ?: return; select(null); add(s.page, listOf(neat)) }

    // ------------------------------------------------------------ фигуры, лента, пипетка

    /** Тянут точку фигуры или ведут кривую. */
    private fun bend(x: Float, y: Float) {
        val d = draft ?: return
        val ray = rail?.put(x, y)
        lastX = ray?.first ?: x; lastY = ray?.second ?: y
        var px = ux(d.page, lastX); var py = uy(d.page, lastY)
        if (ray != null) { d.put(grip, px, py); return }
        if (!doc.canvas) { px = px.coerceIn(0f, d.page.info.width); py = py.coerceIn(0f, d.page.info.height) }
        if (d.rough) { if (hypot(px - d.at[d.at.size - 2], py - d.at[d.at.size - 1]) * scale > dp(2f)) d.lead(px, py); return }
        val was = hitAt
        lineX = null; lineY = null; hitAt = null
        val near = snapper?.point(px, py, dp(SNAP) / scale)
        if (near != null && (near.exact || near.lineX != null || near.lineY != null)) {
            px = near.x; py = near.y; lineX = near.lineX; lineY = near.lineY
            if (near.exact) { hitAt = px to py; if (was != hitAt) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        } else if (d.at.size == 4) {
            // Прилипать не к чему: почти ровная линия ровная, почти квадрат — квадрат.
            val ax = d.at[2 - grip * 2]; val ay = d.at[3 - grip * 2]
            val (nx, ny) = if (d.kind.straight) levelled(ax, ay, px, py) else squared(ax, ay, px, py)
            px = nx; py = ny
        }
        d.put(grip, px, py)
    }

    private fun finishDraft() {
        val d = draft ?: return
        d.settle()
        // Линию править незачем: проще провести снова, зато следующую можно начать прямо от её конца.
        if (d.length * scale < dp(10f)) draft = null else if (d.kind.straight) keepDraft()
    }

    /** Взяли другой инструмент: фигура, которую уже не ведут, встаёт на лист. */
    fun settleDraft() { val d = draft ?: return; if (act != Act.Draw && (settings.tool != Tool.Shape || settings.shape != d.kind)) keepDraft() }

    /** Фигура готова — на лист. */
    fun keepDraft() {
        val d = draft ?: return
        draft = null
        val group = if (d.strokes.size > 1) UUID.randomUUID() else null
        add(d.page, d.strokes.map { it.at(it.place.copy(group = group)) })
    }

    private fun stretch(x: Float, y: Float) {
        val page = page ?: return
        val ax = ux(page, holdX); val ay = uy(page, holdY); val (bx, by) = levelled(ax, ay, ux(page, x), uy(page, y), .09f)
        val length = hypot(bx - ax, by - ay)
        tape = if (length * scale < dp(12f)) null else Tape(settings.tapeColor, false, Frame((ax + bx) / 2, (ay + by) / 2, length, settings.tapeSize, atan2(by - ay, bx - ax)), place(page))
    }
    private fun finishTape() {
        val page = page ?: return
        val new = tape
        // Короткое касание — открыть или закрыть ленту под пером.
        if (new != null) add(page, listOf(new)) else peel(page, ux(page, holdX), uy(page, holdY))
    }

    /** Открыть или закрыть ленту в этом месте; false — ленты нет. */
    private fun peel(page: DocPage, x: Float, y: Float): Boolean {
        val content = page.content ?: return false
        val old = content.stack.lastOrNull { it is Tape && it.frame.contains(x, y) } as Tape? ?: return false
        select(null)
        doc.edit(page, content.items.map { if (it === old) old.opened(!old.open) else it })
        buzz()
        return true
    }

    private fun probe(x: Float, y: Float) { lastX = x; lastY = y; sample = colorAt(x, y); postInvalidateOnAnimation() }
    private fun finishPick() {
        val color = sample
        if (color != null) settings.dip(color) else if (settings.tool == Tool.Pick) settings.resume()
    }

    /** Цвет предмета под точкой, а на картинке и PDF — самой точки. */
    private fun colorAt(x: Float, y: Float): Int? {
        val page = pageAt(x, y) ?: return null; val content = page.content ?: return null
        val px = ux(page, x); val py = uy(page, y); val r = dp(3f) / scale
        when (val hit = content.stack.lastOrNull { InkGeometry.hit(it, px, py, px, py, r) }) {
            is InkStroke -> return hit.color
            is Area -> return hit.color
            is TextBox -> return hit.color
            is Tape -> return hit.color
            else -> {}
        }
        val dot = painter.picture(page.info, content, page.picture, doc.canvas, 3, Box(px - r / 2, py - r / 2, px + r / 2, py + r / 2), dark = settings.darkPaper)
        return dot.getPixel(dot.width / 2, dot.height / 2).also { dot.recycle() } or (0xFF shl 24)
    }

    // ------------------------------------------------------------ ластик и заливка

    private fun erase(x: Float, y: Float) {
        val at = pageAt(x, y)
        val content = at?.content
        if (at != null && content != null) {
            val r = dp(settings.eraserSize / 2) / scale
            val ax = ux(at, lastX); val ay = uy(at, lastY); val bx = ux(at, x); val by = uy(at, y)
            val struck = ArrayList<Box>()
            // Закрытая лента защищает то, что под ней: сначала снимается она, а написанное — уже следующим движением.
            val tapes = content.items.filter { it is Tape && !it.open && content.free(it) && InkGeometry.hit(it, ax, ay, bx, by, r) }
            peeled += tapes.map { at to (it as Tape).frame }
            val covered = peeled.any { (page, frame) -> page === at && frame.contains(bx, by, r) }
            val left = if (covered) content.items.filterNot { it in tapes }.also { struck += tapes.map { it.bounds } } else content.items.flatMap { item ->
                // Картинки и печатный текст ластик не трогает: их убирают выделением.
                if (item is Framed && item !is Tape || !content.free(item)) listOf(item)
                else if (settings.eraseWhole || item !is InkStroke) {
                    // Заливку «только под собой» не режем: она стирается целиком в режиме «целиком».
                    if ((settings.eraseWhole || item is Tape) && InkGeometry.hit(item, ax, ay, bx, by, r)) { struck += item.bounds; emptyList() } else listOf(item)
                } else InkGeometry.cut(item, ax, ay, bx, by, r)?.also { struck += item.bounds } ?: listOf(item)
            }
            if (struck.isNotEmpty()) {
                erasedFrom.putIfAbsent(at, content)
                at.content = content.with(left)
                publish(struck.map { it.moved(at.left, at.top) })
            }
        }
        lastX = x; lastY = y
        postInvalidateOnAnimation()
    }

    /** Ленты, снятые этим движением ластика. */
    private val peeled = ArrayList<Pair<DocPage, Frame>>()

    private fun finishErasing() {
        val before = HashMap(erasedFrom)
        erasedFrom.clear()
        doc.edit(before.keys.mapNotNull { page -> page.content?.let { page to it } }, before = { before[it] })
        for ((page, was) in before) { val left = page.items.mapTo(HashSet()) { it.id }; onChanged(page, was.items.filter { it.id !in left }) }
    }

    /** Поверх заливки нарисовали линию или таблицу — значит область могли разделить, нельзя перекрашивать её целиком. */
    private fun divided(content: Content, area: Area): Boolean {
        val at = content.items.indexOfFirst { it === area }
        if (at < 0) return false
        return content.items.drop(at + 1).any { content.layer(it).visible && it.bounds.touches(area.bounds) && (it is InkStroke && it.pen != PenKind.Highlighter || it is Table) }
    }

    /** Что лежит под точкой экрана и бывает другого цвета. */
    private fun dyeable(page: DocPage, x: Float, y: Float): InkItem? {
        val content = page.content ?: return null; val px = ux(page, x); val py = uy(page, y); val r = dp(9f) / scale
        fun hit(item: InkItem) = item !is Picture && item !is Card && item !is Foreign && item !is Graph && content.free(item) && InkGeometry.hit(item, px, py, px, py, if (item is Area) 0f else r)
        return content.stack.lastOrNull { it !is Area && hit(it) } ?: content.stack.lastOrNull { it is Area && hit(it) && !divided(content, it) }
    }

    /** Что сделает цвет, если отпустить его в этой точке экрана; null — здесь не лист. */
    fun pours(x: Float, y: Float): String? {
        val page = pageAt(x, y)?.takeIf { it.content != null } ?: return null
        return if (doc.closed) null else if (dyeable(page, x, y) != null) "Перекрасить" else "Залить"
    }

    /** Предпросмотр перекраски при перетаскивании капли цвета. color == 0 — убрать. */
    fun previewPour(color: Int, x: Float, y: Float) {
        val next = if (color == 0 || x.isNaN() || y.isNaN() || doc.closed) null
        else pageAt(x, y)?.takeIf { it.content != null }?.let { p -> dyeable(p, x, y)?.let { p to it } }
        if (pourTarget?.second !== next?.second || pourColor != color) {
            pourTarget = next; pourColor = color
            postInvalidateOnAnimation()
        }
    }

    /** Цвет принесли на лист и отпустили: линия под ним перекрасится, а внутри контура он разольётся. */
    fun pour(color: Int, x: Float, y: Float) {
        pourTarget = null
        finish(); select(null)
        val page = pageAt(x, y)?.takeIf { it.content != null } ?: return
        if (!writable(page)) return
        val content = page.content ?: return; val hit = dyeable(page, x, y)
        if (hit == null) { fill(page, x, y, color, 1f); return }
        val all = together(content, listOf(hit)).mapTo(HashSet()) { it.id }
        doc.edit(page, content.items.map { if (it.id in all) it.dyed(color) else it }); settings.used(color); buzz()
    }

    /** Залить область под пером. Уже залитая — перекрашивается. */
    private fun fill(page: DocPage, x: Float, y: Float, color: Int = settings.color(), opacity: Float = settings.opacity()) {
        val content = page.content ?: return
        val px = ux(page, x); val py = uy(page, y)
        val old = content.stack.lastOrNull { it is Area && content.free(it) && InkGeometry.hit(it, px, py, px, py, 0f) } as Area?
        if (old != null && !divided(content, old)) { if (old.color != color) { doc.edit(page, content.items.map { if (it === old) old.painted(color) else it }); buzz() }; return }
        // Лист — целиком, его край тоже граница. Черновик без края: сначала видимое, а если область шире — ещё столько же вокруг.
        fun around(screens: Float) = Box(ux(page, -width * screens), uy(page, -height * screens), ux(page, width * (1 + screens)), uy(page, height * (1 + screens)))
        val areas = if (doc.canvas) listOf(around(.05f), around(1f)) else listOf(Box(0f, 0f, page.info.width, page.info.height))
        // Пока область ищется, человек может выбрать другой слой: заливка — на том, где нажали.
        val finest = scale.coerceAtLeast(1e-4f); val gapScreen = dp(settings.fillGap) / 2f; val place = place(page)
        scope.launch {
            var miss: FloodFill.Miss? = null
            for (area in areas) {
                val k = minOf(maxOf(finest, 1f), FILL_PIXELS / maxOf(area.width, area.height))
                val gapPx = (gapScreen * minOf(1f, k / finest)).roundToInt().coerceIn(0, 24)
                val result = withContext(Dispatchers.Default) {
                    val lines = PagePainter().walls(content, area, k)
                    FloodFill(lines.width, lines.height, lines.mask).fill(((px - area.left) * k).toInt(), ((py - area.top) * k).toInt(), gapPx, open = doc.canvas)
                }
                miss = result.miss
                val rings = result.rings ?: continue
                val now = page.content ?: return@launch
                if (now.layers.none { it.id == place.layer && it.visible && !it.locked }) return@launch
                doc.edit(page, now.items + Area(color, opacity, rings.map { r -> FloatArray(r.size) { if (it % 2 == 0) r[it] / k + area.left else r[it] / k + area.top } }, place = place))
                buzz()
                return@launch
            }
            onNote(if (miss == FloodFill.Miss.Open) "Область не замкнута: соедините линии или увеличьте «Щели» в настройке заливки" else "Здесь линия: нажмите внутри области")
        }
    }

    // ------------------------------------------------------------ печатный текст

    private var typing: Typing? = null

    private fun type(page: DocPage, x: Float, y: Float) {
        val content = page.content ?: return
        val px = ux(page, x); val py = uy(page, y)
        val old = content.stack.lastOrNull { it is TextBox && content.free(it) && it.frame.contains(px, py, 6f) } as TextBox?
        write(page, old, old?.frame ?: Frame(px + NEW_TEXT / 2, py, NEW_TEXT, settings.textSize * 1.4f))
    }
    /** Править выделенный текст. */
    fun retype() { val s = selection ?: return; (s.items.singleOrNull() as? TextBox)?.let { select(null); write(s.page, it, it.frame) } }

    private fun write(page: DocPage, item: TextBox?, frame: Frame) {
        // Справа от места может не хватить листа.
        val room = if (doc.canvas || item != null) frame.width else minOf(frame.width, page.info.width - (frame.cx - frame.width / 2) - 20f).coerceAtLeast(120f)
        typing = Typing(page, item, Frame(frame.cx - (frame.width - room) / 2, frame.cy, room, frame.height, frame.angle))
        if (item != null) publish(listOf(item.bounds.moved(page.left, page.top)))
        typing?.let(onText)
    }

    /** Точка листа — на экране. */
    fun toScreen(page: DocPage, x: Float, y: Float) = ox(page) + x * scale to oy(page) + y * scale

    /** Где на экране левый верхний угол рамки и сколько пикселей в единице листа. */
    fun spot(page: DocPage, frame: Frame) = Triple(ox(page) + (frame.cx - frame.width / 2) * scale, oy(page) + (frame.cy - frame.height / 2) * scale, scale)

    /** Напечатанное — на лист; пустое — убрать. */
    fun typed(t: Typing, text: String, size: Float, color: Int, center: Boolean, look: RichText.Look = RichText.Look()) {
        if (t.closed) return
        t.closed = true
        // Начали печатать в другом месте — прошлый текст всё равно сохраняется.
        if (typing === t) typing = null
        val clean = text.trimEnd()
        val old = t.item
        if (old != null && clean == old.text && size == old.size && color == old.color && center == old.center && look == RichText.Look(old.font, old.hollow)) { publish(listOf(old.bounds.moved(t.page.left, t.page.top))); return }
        val items = t.page.items
        if (clean.isBlank()) { if (old != null) { doc.edit(t.page, items.filter { it !== old }); onChanged(t.page, listOf(old)) }; return }
        val width = if (old != null) t.frame.width else RichText.width(clean, size, t.frame.width, look).coerceAtLeast(size)
        val frame = t.frame.resized(width, RichText.height(clean, size, width, look))
        val next = old?.with(clean, size, color, center, frame, look.font, look.hollow) ?: TextBox(clean, size, color, frame, center, place(t.page), font = look.font, hollow = look.hollow)
        doc.edit(t.page, if (old != null) items.map { if (it === old) next else it } else items + next)
        fresh += Fresh(t.page, next, version)
        onChanged(t.page, listOfNotNull(old, next))
    }

    // ------------------------------------------------------------ выделение

    fun select(next: Selection?) {
        outline = null
        if (selection == null && next == null) return
        drop()
        selection = next
        postInvalidateOnAnimation()
    }

    /** Группа берётся целиком. */
    internal fun together(content: Content, items: List<InkItem>): List<InkItem> {
        val groups = items.mapNotNullTo(HashSet()) { it.place.group }
        if (groups.isEmpty()) return items
        val ids = items.mapTo(HashSet()) { it.id }
        return content.items.filter { it.id in ids || (it.place.group in groups && content.free(it)) }
    }

    private fun finishLasso() {
        val page = pageAt(loop[0], loop[1]) ?: doc.pages.firstOrNull { p -> loop.indices.step(2).any { pageAt(loop[it], loop[it + 1]) === p } }
        val content = page?.content
        if (page != null && content != null) {
            val path = FloatArray(loop.size) { if (it % 2 == 0) ux(page, loop[it]) else uy(page, loop[it]) }
            val r = dp(8f) / scale
            val far = loop.indices.step(2).maxOf { hypot(loop[it] - loop[0], loop[it + 1] - loop[1]) }
            if (far < dp(10f)) ringAt(page, loop[0], loop[1])?.let { loop.clear(); buzz(); onRing(it); return }
            val chosen = if (far < dp(10f)) listOfNotNull(content.stack.lastOrNull { content.free(it) && InkGeometry.hit(it, path[0], path[1], path[0], path[1], r) }) else InkGeometry.inside(content.items.filter(content::free), path)
            if (chosen.isNotEmpty()) { selection = Selection(page, together(content, chosen)); onChosen() }
        }
        loop.clear()
        postInvalidateOnAnimation()
    }

    /** Взять выделенное в руку: картинка строится в стороне, до неё предметы видны на листе. */
    private fun take() {
        val s = selection ?: return
        val area = s.box.grown(2f)
        val l = Lift(s.page, s.items, area)
        // Почерк двигают куда угодно, а фигуры и картинки ровняются по соседям.
        snapper = if (s.items.any { it is Framed || it is InkStroke && it.shape }) magnets(s.page, s.ids) else null
        edges = s.items.map { it.tight }.reduce(Box::union)
        l.scale = minOf(scale, PagePainter.MAX_SIDE / 2 / maxOf(area.width, area.height, 1f))
        lift = l
        val night = paperDark(s.page)
        scope.launch {
            val picture = withContext(Dispatchers.Default) { PagePainter(doc::file).cutout(s.items, area, l.scale, night) }
            if (lift !== l) { picture.recycle(); return@launch }
            l.picture = picture
            publish(listOf(area.moved(s.page.left, s.page.top)))
        }
    }

    private fun carry(x: Float, y: Float) {
        val s = selection ?: return; val l = lift ?: return
        // Рука чуть дрогнула — это ещё не перенос.
        if (act == Act.Move && !l.moved && hypot(x - lastX, y - lastY) < dp(3f)) return
        l.moved = true
        val px = ux(s.page, x); val py = uy(s.page, y); val b = s.box
        lineX = null; lineY = null
        l.turn = when (act) {
            Act.Move -> {
                val dx = (x - lastX) / scale; val dy = (y - lastY) / scale
                val by = snapper?.box(edges.moved(dx, dy), dp(SNAP * .6f) / scale)
                lineX = by?.lineX; lineY = by?.lineY
                Turn.move(dx + (by?.dx ?: 0f), dy + (by?.dy ?: 0f))
            }
            Act.Resize -> Turn.around(b.left, b.top, maxOf((px - b.left) / b.width.coerceAtLeast(1f), (py - b.top) / b.height.coerceAtLeast(1f)).coerceIn(.05f, 20f))
            else -> {
                var angle = atan2(py - b.cy, px - b.cx) + PI.toFloat() / 2
                // Ровные углы притягивают.
                val near = (angle / STRAIGHT).roundToInt() * STRAIGHT
                if (abs(angle - near) < .05f) angle = near
                Turn.around(b.cx, b.cy, 1f, angle)
            }
        }
        postInvalidateOnAnimation()
    }

    /** Опустить поднятое на новое место; унесли на другой лист — оно теперь там. */
    internal fun drop() {
        val l = lift ?: return
        lift = null
        val s = selection ?: return
        val still = l.turn.let { abs(it.dx) * scale < 1f && abs(it.dy) * scale < 1f && abs(it.a - 1) < .005f && abs(it.b) < .005f }
        val from = s.page.content
        if (still || from == null) { l.picture?.recycle(); publish(listOf(l.box.moved(s.page.left, s.page.top))); return }
        val cx = l.turn.x(s.box.cx, s.box.cy) * scale + ox(s.page); val cy = l.turn.y(s.box.cx, s.box.cy) * scale + oy(s.page)
        val to = pageAt(cx, cy)?.takeIf { it.content != null } ?: s.page
        // Повёрнутое на месте остаётся в своём слое по порядку, перенесённое ложится сверху.
        if (to === s.page) {
            val turned = s.items.associate { it.id to it.turned(l.turn) }
            selection = Selection(to, s.items.map { turned.getValue(it.id) })
            doc.edit(to, from.items.map { turned[it.id] ?: it })
        } else {
            val turn = Turn.move(s.page.left - to.left, s.page.top - to.top) * l.turn
            val moved = s.items.map { it.turned(turn).let { m -> m.at(m.place.copy(layer = to.layer)) } }
            selection = Selection(to, moved)
            doc.edit(listOf(s.page to from.with(from.items.filterNot { it.id in s.ids }), to to checkNotNull(to.content).with(to.items + moved)))
        }
        landing?.picture?.recycle()
        l.landed = version
        landing = if (l.picture == null) null else l
    }

    // ------------------------------------------------------------ конец жеста

    /** Перо подняли: жест закончен. Фигуру ещё можно поправить. */
    private fun release() {
        when (act) {
            Act.Write -> finishWriting()
            Act.Erase -> { finishErasing(); if (settings.eraseOnce && !settings.lent && settings.tool == Tool.Erase) settings.resume() }
            Act.Lasso -> finishLasso()
            Act.Move -> {
                val held = lift; drop()
                // Выделенную карточку не сдвинули, а коснулись её кольца.
                if (held?.moved == false) ringAt(held.page, downX, downY)?.let { buzz(); onRing(it) }
            }
            Act.Resize, Act.Rotate -> drop()
            Act.Draw -> finishDraft()
            Act.Tape -> finishTape()
            Act.Pick -> finishPick()
            Act.Slide -> onLead(slideX, slideY, true)
            Act.Laser, Act.None, Act.Ignore -> {}
        }
        reset()
    }

    /** Закончить начатое и сохранить. */
    fun finish() { release(); keepDraft() }

    /** Жест отменён (система или ладонь): ничего не менять. */
    private fun abort() {
        when (act) {
            Act.Write -> dropWet()
            Act.Erase -> { for ((page, before) in erasedFrom) page.content = before; erasedFrom.clear(); publish(null) }
            Act.Lasso -> loop.clear()
            Act.Move, Act.Resize, Act.Rotate -> lift?.let { l -> lift = null; l.picture?.recycle(); publish(listOf(l.box.moved(l.page.left, l.page.top))) }
            // Начатую фигуру отменить, у готовой — просто отпустить ручку.
            Act.Draw -> draft?.let { d -> if (d.rough || d.length * scale < dp(10f)) draft = null }
            Act.Tape, Act.Pick, Act.Laser, Act.Slide, Act.None, Act.Ignore -> {}
        }
        reset()
    }

    private fun reset() {
        removeCallbacks(hold)
        act = Act.None; pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false; page = null
        if (ducked) { ducked = false; onUnder(false) }
        active = null; wetTwins.clear(); slow = null
        rail = null; twins = emptyList(); snapper = null; grip = -1
        lineX = null; lineY = null; hitAt = null; tape = null; sample = null; peeled.clear()
        doc.hold = false
        postInvalidateOnAnimation()
    }

    private companion object {
        val EMPTY = Content()
        const val PEN_BUTTONS = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY
        /** Ширина нового текста, единицы листа. */
        const val NEW_TEXT = 520f
        const val SKY = 0xFF3EA9E8.toInt()
        /** Сколько видна подпись того, кто рисует рядом. */
        const val GUEST_MS = 2_400L
        /** Высота места «Новый лист», единицы листа. */
        const val ADD = 120f
        const val PDF_PIXELS = 2_000
        const val FILL_PIXELS = 2_000f
        const val HOLD_MS = 550L
        const val LATE_MS = 60L
        /** Свели пальцы быстрее этого — просят показать всё, а не отдалить. */
        const val FLICK_MS = 300L
        /** Три пальца легли за это время — это жест, а не ладонь. */
        const val TOGETHER_MS = 600L
        /** Панель приехала: через столько лист рисуется начисто в новом размере. */
        const val REST_MS = 150L
        /** Пятно касания больше этого, dp, — ладонь, а не палец. */
        const val PALM = 130f
        /** Короче этого, dp, — буква: вторая рука её не выпрямит. */
        const val HELPED = 46f
        /** Больше предметов под пальцами не рисуем. */
        const val GHOST = 400
        const val GAZE_MS = 5_000L
        /** Палец на месте дольше этого — жест «задержал». */
        const val PRESS_MS = 480L
        /** Инструмент на время нужен быстрее, а ладонь за это время обычно уже сдвинется. */
        const val LEND_MS = 380L
        /** Кнопку пера нажали и отпустили быстрее этого — щелчок. */
        const val CLICK_MS = 600L
        /** С какого расстояния притягивает, dp. */
        const val SNAP = 11f
        const val OVERLAP_MS = 100L
        const val SPOT_MS = 3_500L
        const val GLIDE_MS = 380
        const val LIMIT = 10_000_000
        const val STRAIGHT = (PI / 12).toFloat()
        /** Вбок — это не круче 30° (D-1140). */
        const val SLOPE = .577f
    }
}
