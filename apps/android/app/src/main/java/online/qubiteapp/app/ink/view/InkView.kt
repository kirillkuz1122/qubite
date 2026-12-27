/*
 * Холст рисования. Передача штриха с быстрого слоя на лист (готовая копия рисуется сразу, «мокрая» живёт ещё 100 мс)
 * повторяет FrontBufferedInkController из Folio (https://github.com/allient/folio), Copyright Allient, Apache License 2.0.
 */
package online.qubiteapp.app.ink.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.Brushes.point
import online.qubiteapp.app.ink.engine.FloodFill
import online.qubiteapp.app.ink.engine.LowLatencyInk
import online.qubiteapp.app.ink.engine.PenProximity
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.Steady
import online.qubiteapp.app.ink.engine.crossesOut
import online.qubiteapp.app.ink.engine.isScribble
import online.qubiteapp.app.ink.engine.recognizeShape
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Framed
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box

@SuppressLint("ViewConstructor")
class InkView(context: Context, private val doc: InkDocument, private val settings: InkSettings, private val scope: CoroutineScope) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private val painter = PagePainter(doc::file)
    var pdf: PdfPages? = null
        set(value) { field = value; invalidate() }
    /** Сколько места сверху занимают панели, px: первый лист начинается под ними. */
    var topInset = 0
        set(value) { if (field != value) { field = value; fitted = false; invalidate() } }

    // --- что сообщаем панелям ---
    var onSelection: (RectF?) -> Unit = {}
    var onViewport: (page: Int, zoom: Float) -> Unit = { _, _ -> }
    var onAddPage: () -> Unit = {}
    var onNote: (String) -> Unit = {}
    /** Печатать здесь: новый текст или правка готового. */
    var onText: (Typing) -> Unit = {}

    // --- вид: пиксель = единица × scale + сдвиг ---
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var base = 1f
    private var fitted = false
    private val scroller = OverScroller(context)

    // --- полотно плитками ---
    private var tiles: TileScene? = null
    private var version = 0L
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
    private enum class Act { None, Write, Erase, Lasso, Move, Resize, Rotate, Ignore }
    private var act = Act.None
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var byFinger = false
    private var page: DocPage? = null
    private var active: InProgressStrokeId? = null
    private val pen = PenStabilizer()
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
    private val hold = Runnable { held() }

    // --- выделение ---
    var selection: Selection? = null
        private set
    private val loop = ArrayList<Float>()
    private var lift: Lift? = null
    private var landing: Lift? = null
    private var shownSelection: RectF? = null
    /** Обводка, которая стала выделением: её можно вернуть ровной фигурой. */
    var outline: InkStroke? = null
        private set

    /** Последняя написанная линия: на ней видно, что меняют ползунки стабилизации. */
    var lastStroke by mutableStateOf<InkStroke?>(null)
        private set

    // --- пальцы ---
    private var fingersIgnored = false
    private var panning = false
    /** Масштаб сейчас меняют пальцами. */
    private var zooming = false
    private var focusX = 0f
    private var focusY = 0f
    private var span = 0f
    private var tapTime = 0L
    private var tapFingers = 0
    private var tapMoved = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null
    /** Размах трёх пальцев в начале щипка; 0 — щипка нет или он уже сработал. */
    private var pinch = 0f
    private var pinched = false

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = SKY; pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = 0xFF968D82.toInt() }
    private val string = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0xAA968D82.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SKY }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF968D82.toInt(); textSize = dp(14f); textAlign = Paint.Align.CENTER; typeface = resources.getFont(online.qubiteapp.app.R.font.fira_code) }
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Цвет стола вокруг листов. */
    var desk = 0xFFE9E2D6.toInt()
        set(value) { if (field != value) { field = value; publish(null) } }
    private val dark get() = settings.darkPaper
    private fun paperDark(page: DocPage) = dark && page.info.pdfPage == null

    init {
        setWillNotDraw(false)
        isFocusable = true
        contentDescription = "Лист для рисования"
        doc.onChange = { page, boxes ->
            selection?.let { s -> val now = s.page.items.mapTo(HashSet()) { it.id }; if (lift == null && !now.containsAll(s.ids)) selection = null }
            publish(if (page == null || boxes == null) page?.let { if (doc.canvas) null else listOf(it.box) } else boxes.map { it.moved(page.left, page.top) })
        }
    }

    /** Показать содержимое тетради как оно сейчас. [changed] — задетые места полотна; null — всё. */
    private fun publish(changed: List<Box>?) {
        version++
        val hand = lift?.takeIf { it.picture != null }?.items.orEmpty() + listOfNotNull(typing?.item)
        tiles?.show(Scenery(version, doc.pages.map { Placed(PageShot(it.info, it.content ?: EMPTY, it.picture, dark), it.left, it.top) }, desk, !doc.canvas,
            if (hand.isEmpty() && hidden.isEmpty()) emptySet() else hand.mapTo(HashSet(hidden)) { it.id }), changed)
        postInvalidateOnAnimation()
    }

    /** Сменилась бумага: чернила другого цвета. */
    fun repaper() { finish(); publish(null) }

    // ------------------------------------------------------------ жизнь слоя

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tiles = TileScene(doc::file) { postInvalidateOnAnimation() }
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
        if (fitted && oldw > 0) {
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

    private fun firstLook() {
        if (fitted || width == 0) return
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
        } else { tx = width / 2f; ty = topInset + dp(16f) }
        settle()
        aimed?.let { aimed = null; it() }
    }

    private val minScale get() = base * if (doc.canvas) .05f else .3f
    private val maxScale get() = base * 8f

    private fun constrain() {
        if (doc.canvas) return
        val half = doc.widest * scale / 2
        val pad = dp(16f)
        tx = if (half * 2 + pad * 2 <= width) width / 2f else tx.coerceIn(width - half - pad, half + pad)
        val top = topInset + pad
        val low = height - (doc.bottom + InkDocument.GAP + ADD) * scale - dp(24f)
        ty = if (low >= top) top else ty.coerceIn(low, top)
    }

    /** Вид остановился: целые пиксели, чтобы плитки ложились точка в точку. */
    private fun settle() { tx = tx.roundToInt().toFloat(); ty = ty.roundToInt().toFloat() }

    fun showPage(index: Int) {
        val page = doc.pages.getOrNull(index) ?: return
        finish(); scroller.forceFinished(true)
        ty = topInset + dp(16f) - page.top * scale
        constrain(); settle(); invalidate()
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
        finish(); scroller.forceFinished(true)
        if (at == null) { showPage(doc.pages.indexOf(page)); return }
        if (doc.canvas) scale = base
        tx = width / 2f - (page.left + at.cx) * scale; ty = (height + topInset) / 2f - (page.top + at.cy) * scale
        constrain(); settle(); invalidate()
    }

    fun fitWidth() { finish(); scroller.forceFinished(true); fitted = false; invalidate() }

    private fun pageAt(x: Float, y: Float): DocPage? {
        if (doc.canvas) return doc.pages.first()
        val wx = (x - tx) / scale; val wy = (y - ty) / scale
        return doc.pages.firstOrNull { it.box.contains(wx, wy) }
    }
    private fun ox(page: DocPage) = page.left * scale + tx
    private fun oy(page: DocPage) = page.top * scale + ty
    private fun ux(page: DocPage, x: Float) = (x - ox(page)) / scale
    private fun uy(page: DocPage, y: Float) = (y - oy(page)) / scale

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        tx = scroller.currX.toFloat(); ty = scroller.currY.toFloat()
        constrain(); postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ рисование

    override fun onDraw(canvas: Canvas) {
        firstLook()
        val scene = tiles ?: return
        val look = Look(scale, tx, ty, width, height, calm = !zooming)
        if (fitted) scene.draw(canvas, look) else canvas.drawColor(desk)
        prepare()
        overlay(canvas, scene, look)
        slow?.let { live -> page?.let { page -> onPage(canvas, page) {
            canvas.translate(ox(page), oy(page)); canvas.scale(scale, scale)
            slowRenderer.draw(canvas, live, Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) })
        } } }
        if (!doc.canvas) addPlace().let { place ->
            if (place.top < height) {
                canvas.drawRoundRect(place, dp(10f), dp(10f), ring.apply { pathEffect = line.pathEffect })
                canvas.drawText("Новый лист", place.centerX(), place.centerY() + dp(5f), hint)
                ring.pathEffect = null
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
        landing?.let { drawLift(canvas, it) }
        drawSelection(canvas)
        if (act == Act.Erase) canvas.drawCircle(lastX, lastY, dp(settings.eraserSize / 2), ring)
        if (act == Act.Write && settings.steady.rope && pen.count > 0) {
            canvas.drawLine(pen.tipX * density, pen.tipY * density, lastX, lastY, string)
            canvas.drawCircle(lastX, lastY, dp(4f), string)
        }
        report()
    }

    /** Новое, чего ещё нет в плитках: рисуем сами, но только там, где плитка старая. */
    private fun overlay(canvas: Canvas, scene: TileScene, look: Look) {
        landing?.let { l -> if (!scene.gaps(l.area.moved(l.page.left, l.page.top), l.landed, look) {}) { l.picture?.recycle(); landing = null } }
        val left = fresh.iterator()
        while (left.hasNext()) {
            val one = left.next()
            val any = scene.gaps(one.item.bounds.moved(one.page.left, one.page.top), one.version, look) { place ->
                canvas.save(); canvas.clipRect(place)
                onPage(canvas, one.page) { canvas.translate(ox(one.page), oy(one.page)); canvas.scale(scale, scale); painter.draw(canvas, one.item, scale, paperDark(one.page)) }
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

    private var reportedPage = -1
    private var reportedZoom = 0f
    private fun report() {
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    // Замеры пера приходят сразу, а не пачкой к следующему кадру.
                    requestUnbufferedDispatch(e)
                    fingersIgnored = false; tapFingers = 0; tapMoved = false; tapTime = e.eventTime
                    pinch = 0f; pinched = false
                    downX = e.x; downY = e.y
                    velocity?.recycle(); velocity = VelocityTracker.obtain()
                }
                if (isPen(e, i) || isMouse(e, i)) {
                    if (isPen(e, i)) penSeen(e.eventTime)
                    // Рука уже лежала на экране: её движение и случайная линия не считаются.
                    if (byFinger) abort()
                    stopFingers(); fingersIgnored = true
                    if (act == Act.None) begin(e, i, finger = false)
                } else fingerDown(e, i)
            }
            MotionEvent.ACTION_MOVE -> if (act != Act.None) follow(e) else if (panning) pan(e)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (e.getPointerId(i) == pointer) {
                    if (isPen(e, i)) proximity.touched(e.eventTime)
                    finish()
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) fingersUp(e) else if (panning) { aim(e, except = i); if (e.pointerCount - 1 < 2) calm() }
            }
            MotionEvent.ACTION_CANCEL -> { abort(); stopFingers() }
        }
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (isPen(event, 0)) { proximity.hovered(event.eventTime); return true }
        return super.onHoverEvent(event)
    }

    private fun penSeen(time: Long) {
        proximity.touched(time)
        if (settings.penSeen) return
        settings.penSeen = true
        if (settings.fingerDraws) { settings.fingerDraws = false; onNote("Стилус найден: теперь пальцы только двигают лист") }
    }

    private fun fingerDown(e: MotionEvent, i: Int) {
        if (fingersIgnored) return
        if (act != Act.None && !byFinger) return
        if (proximity.near(e.eventTime)) { fingersIgnored = true; return }
        tapFingers = maxOf(tapFingers, e.pointerCount)
        if (e.pointerCount == 1) {
            val x = e.getX(i); val y = e.getY(i)
            val onSelection = selectionBox()?.let { grown(it).contains(x, y) } == true
            if (settings.fingerDraws || onSelection) { begin(e, i, finger = true); if (act != Act.None) return }
        } else if (byFinger && act != Act.None) abort()
        scroller.forceFinished(true)
        panning = true
        aim(e)
        if (e.pointerCount >= 3) { pinch = span; calm() }
    }

    /** Запомнить середину и размах пальцев: от них считается движение. */
    private fun aim(e: MotionEvent, except: Int = -1) {
        var x = 0f; var y = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != except) { x += e.getX(i); y += e.getY(i); n++ }
        if (n == 0) return
        focusX = x / n; focusY = y / n
        var s = 0f
        for (i in 0 until e.pointerCount) if (i != except) s += hypot(e.getX(i) - focusX, e.getY(i) - focusY)
        span = s / n
    }

    private fun pan(e: MotionEvent) {
        velocity?.addMovement(e)
        val oldX = focusX; val oldY = focusY; val oldSpan = span
        aim(e)
        if (!tapMoved && (hypot(focusX - oldX, focusY - oldY) > slop / 2 || hypot(e.x - downX, e.y - downY) > slop)) tapMoved = true
        // Тремя пальцами лист не двигают: сжали — скопировали выделенное, развели — вставили.
        if (e.pointerCount >= 3) { pinching(); return }
        if (pinched) return
        if (e.pointerCount > 1 && oldSpan > dp(12f) && span > dp(12f)) {
            val next = (scale * span / oldSpan).coerceIn(minScale, maxScale)
            val k = next / scale
            tx = focusX - (oldX - tx) * k; ty = focusY - (oldY - ty) * k
            scale = next
            zooming = true
            if (abs(k - 1) > .02f) tapMoved = true
        } else { tx += focusX - oldX; ty += focusY - oldY }
        constrain(); postInvalidateOnAnimation()
    }

    private fun pinching() {
        if (pinched || pinch <= 0f) return
        if (abs(span - pinch) > slop) tapMoved = true
        if (span < pinch * .72f) { pinched = true; copyByPinch() } else if (span > pinch * 1.35f) { pinched = true; paste(focusX, focusY) }
    }

    /** Масштаб больше не меняют: нарисовать начисто. */
    private fun calm() { if (zooming) { zooming = false; settle(); postInvalidateOnAnimation() } }

    private fun fingersUp(e: MotionEvent) {
        if (!panning) return
        panning = false
        calm()
        val quick = e.eventTime - tapTime < TAP_MS && !tapMoved
        when {
            pinched -> {}
            quick && tapFingers == 2 -> { select(null); doc.undo(); buzz() }
            quick && tapFingers == 3 -> { select(null); doc.redo(); buzz() }
            quick && tapFingers == 1 -> {
                if (!doc.canvas && addPlace().contains(e.x, e.y)) onAddPage() else {
                    // Пальцем по картинке или тексту — выделить: лассо для них не нужно.
                    val at = pageAt(e.x, e.y); val content = at?.content
                    val hit = content?.items?.lastOrNull { it is Framed && content.free(it) && it.frame.contains(ux(at, e.x), uy(at, e.y)) }
                    select(if (at != null && content != null && hit != null) Selection(at, together(content, listOf(hit))) else null)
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

    private fun stopFingers() { panning = false; tapMoved = true; scroller.forceFinished(true); calm(); settle() }

    // ------------------------------------------------------------ перо

    private fun grown(box: RectF) = RectF(box).apply { inset(-dp(14f), -dp(14f)) }

    private fun begin(e: MotionEvent, i: Int, finger: Boolean) {
        scroller.forceFinished(true); settle()
        val x = e.getX(i); val y = e.getY(i)
        pointer = e.getPointerId(i); byFinger = finger
        lastX = x; lastY = y; startTime = e.eventTime
        corners()?.let { c ->
            val (kx, ky) = knob(c)
            if (hypot(x - c[4], y - c[5]) < dp(22f)) { act = Act.Resize; take(); return }
            if (hypot(x - kx, y - ky) < dp(22f)) { act = Act.Rotate; take(); return }
            if (grown(checkNotNull(selectionBox())).contains(x, y)) { act = Act.Move; take(); return }
        }
        val rubber = e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER ||
            e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY or MotionEvent.BUTTON_SECONDARY) != 0
        select(null)
        if (!doc.canvas && !finger && addPlace().contains(x, y)) { act = Act.Ignore; onAddPage(); return }
        val at = pageAt(x, y)
        when {
            rubber || settings.tool == Tool.Erase -> { act = Act.Erase; erasedFrom.clear(); erase(x, y) }
            settings.tool == Tool.Lasso -> { act = Act.Lasso; loop.clear(); loop.add(x); loop.add(y) }
            at?.content == null -> { if (finger) { pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false } else act = Act.Ignore }
            settings.tool == Tool.Fill -> { act = Act.Ignore; if (writable(at)) fill(at, x, y) }
            settings.tool == Tool.Text -> { act = Act.Ignore; if (writable(at)) type(at, x, y) }
            !writable(at) -> act = Act.Ignore
            else -> {
                act = Act.Write; page = at; sent = 0
                pen.reset(settings.steady)
                holdX = x; holdY = y
                write(x, y, if (finger) .5f else e.getPressure(i), e.eventTime)
                if (settings.holdShapes || settings.loopSelects) postDelayed(hold, HOLD_MS)
            }
        }
        postInvalidateOnAnimation()
    }

    private fun writable(page: DocPage): Boolean {
        val layer = page.content?.layers?.firstOrNull { it.id == page.layer } ?: return true
        val why = if (!layer.visible) "скрыт" else if (layer.locked) "закреплён" else return true
        onNote("«${layer.name}» $why: выберите другой слой")
        return false
    }

    private fun follow(e: MotionEvent) {
        val i = e.findPointerIndex(pointer)
        if (i < 0) return
        if (!byFinger) proximity.touched(e.eventTime)
        when (act) {
            Act.Write -> {
                for (h in 0 until e.historySize) if (act == Act.Write) write(e.getHistoricalX(i, h), e.getHistoricalY(i, h), if (byFinger) .5f else e.getHistoricalPressure(i, h), e.getHistoricalEventTime(h))
                if (act == Act.Write) write(e.getX(i), e.getY(i), if (byFinger) .5f else e.getPressure(i), e.eventTime)
            }
            Act.Erase -> { for (h in 0 until e.historySize) erase(e.getHistoricalX(i, h), e.getHistoricalY(i, h)); erase(e.getX(i), e.getY(i)) }
            Act.Lasso -> {
                val x = e.getX(i); val y = e.getY(i)
                if (hypot(x - loop[loop.size - 2], y - loop[loop.size - 1]) > dp(2f)) { loop.add(x); loop.add(y) }
            }
            Act.Move, Act.Resize, Act.Rotate -> carry(e.getX(i), e.getY(i))
            Act.None, Act.Ignore -> return
        }
        // Пока пишем, лист под пером не меняется: кадр нужен только без быстрого слоя и для верёвки.
        if (act != Act.Write || wet == null || settings.steady.rope) postInvalidateOnAnimation()
    }

    private fun write(x: Float, y: Float, rawPressure: Float, time: Long) {
        val page = page ?: return
        lastX = x; lastY = y
        // Отклик на нажим из Folio: чувствительность 0,5 — линейно, больше — полная толщина легче.
        val pressure = rawPressure.coerceIn(.02f, 1f).pow(1.8f - settings.sensitivity * 1.6f)
        pen.add(x / density, y / density, pressure, (time - startTime).coerceAtLeast(0).toFloat())
        show(page)
        if ((settings.holdShapes || settings.loopSelects) && hypot(x - holdX, y - holdY) > slop) {
            holdX = x; holdY = y
            removeCallbacks(hold); postDelayed(hold, HOLD_MS)
        }
    }

    /** Отдать линию быстрому слою: застывшие точки — насовсем, живой хвост — временно, до следующего замера. */
    private fun show(page: DocPage) {
        batch.clear(); tail.clear()
        val view = wet; var live = active
        if (view != null && live == null) {
            live = view.startStroke(input(page, 0), brush(page), Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) })
            active = live; sent = 1
        }
        while (sent < pen.settled) batch.put(page, sent++)
        for (i in sent until pen.count) tail.put(page, i)
        if (view != null && live != null) view.addToStroke(batch, live, tail)
        else {
            val stroke = slow ?: InProgressStroke().also { it.start(brush(page)); slow = it }
            stroke.enqueueInputs(batch, tail); stroke.updateShape()
        }
    }

    /** Точка линии в единицах листа. На листе с краями она не выходит за край. */
    private fun lineX(page: DocPage, i: Int) = ux(page, pen.line[i * 4] * density).let { if (doc.canvas) it else it.coerceIn(0f, page.info.width) }
    private fun lineY(page: DocPage, i: Int) = uy(page, pen.line[i * 4 + 1] * density).let { if (doc.canvas) it else it.coerceIn(0f, page.info.height) }
    private fun MutableStrokeInputBatch.put(page: DocPage, i: Int) = point(lineX(page, i), lineY(page, i), pen.line[i * 4 + 2].coerceIn(0f, 1f), pen.line[i * 4 + 3].toLong())
    private fun input(page: DocPage, i: Int) = StrokeInput.create(x = lineX(page, i), y = lineY(page, i), elapsedTimeMillis = pen.line[i * 4 + 3].toLong(),
        toolType = InputToolType.STYLUS, pressure = pen.line[i * 4 + 2].coerceIn(0f, 1f))

    private fun brush(page: DocPage) = Brushes.of(settings.pen, settings.color(), settings.size(), paperDark(page), settings.opacity())
    private fun place(page: DocPage) = Place(page.layer, born = System.currentTimeMillis())

    private fun dropWet() {
        active?.let { wet?.cancelStroke(it) }
        active = null; slow = null
    }

    /** Линия на экране, px: для распознавания фигур и зачёркивания. */
    private fun drawn() = FloatArray(pen.count * 2) { pen.line[it / 2 * 4 + it % 2] * density }

    private fun finishWriting() {
        removeCallbacks(hold)
        val page = page ?: return
        if (pen.count == 0) { dropWet(); return }
        pen.finish()
        val kind = settings.pen
        if (settings.scribbleErases && kind != PenKind.Highlighter && scratch(page)) return
        val n = pen.count
        val points = FloatArray(n * InkStroke.STRIDE) { val i = it / 4; when (it % 4) { 0 -> lineX(page, i); 1 -> lineY(page, i); 2 -> pen.line[it].coerceIn(0f, 1f); else -> pen.line[it] } }
        val hand = FloatArray(n * 2) { val i = it / 2; if (it % 2 == 0) ux(page, pen.handX(i) * density) else uy(page, pen.handY(i) * density) }
        val stroke = InkStroke(kind, settings.color(), settings.size(), points, place = place(page), opacity = settings.opacity(), raw = hand, zoom = scale / density)
        val view = wet; val id = active
        if (view != null && id != null) {
            batch.clear(); tail.clear()
            while (sent < n - 1) batch.put(page, sent++)
            view.addToStroke(batch, id, tail)
            drying[id] = page to stroke
            val end = input(page, n - 1)
            // Просвечивающий штрих два раза не рисуем: на листе он появится, когда уйдёт «мокрый».
            if (Brushes.ink(kind, stroke.color, false, stroke.opacity) ushr 24 < 255) { hidden += stroke.id; view.finishStroke(end, id) }
            else postDelayed({ if (id in drying && view === wet) view.finishStroke(end, id) }, OVERLAP_MS)
        }
        active = null; slow = null
        if (n > 12) lastStroke = stroke
        add(page, stroke)
    }

    private fun add(page: DocPage, item: InkItem) {
        doc.edit(page, page.items + item)
        if (item.id !in hidden) fresh += Fresh(page, item, version)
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
        doc.edit(page, content.items.filterNot { it.id in ids })
        return true
    }

    /** Перо замерло: обведённое выделяется, а похожее на фигуру становится ровной фигурой. */
    private fun held() {
        val page = page ?: return
        if (act != Act.Write) return
        val xy = drawn()
        val shape = recognizeShape(xy, dp(48f))
        val around = if (settings.loopSelects) circled(page, xy) else emptyList()
        if (around.isEmpty() && (shape == null || !settings.holdShapes)) return
        dropWet()
        val neat = shape?.takeIf { settings.holdShapes }?.let { s ->
            val flat = FloatArray(s.size / 2 * 4) { val i = it / 4; when (it % 4) { 0 -> ux(page, s[i * 2]); 1 -> uy(page, s[i * 2 + 1]); 2 -> .5f; else -> i * 4f } }
            InkStroke(settings.pen, settings.color(), settings.size(), flat, shape = true, place = place(page), opacity = settings.opacity())
        }
        act = Act.Ignore; this.page = null
        if (around.isNotEmpty()) { selection = Selection(page, around); outline = neat } else if (neat != null) add(page, neat)
        buzz()
        postInvalidateOnAnimation()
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
    fun keepOutline() { val s = selection ?: return; val neat = outline ?: return; select(null); add(s.page, neat) }

    // ------------------------------------------------------------ ластик и заливка

    private fun erase(x: Float, y: Float) {
        val at = pageAt(x, y)
        val content = at?.content
        if (at != null && content != null) {
            val r = dp(settings.eraserSize / 2) / scale
            val ax = ux(at, lastX); val ay = uy(at, lastY); val bx = ux(at, x); val by = uy(at, y)
            val struck = ArrayList<Box>()
            val left = content.items.flatMap { item ->
                // Картинки и печатный текст ластик не трогает: их убирают выделением.
                if (item is Framed || !content.free(item)) listOf(item)
                else if (settings.eraseWhole || item !is InkStroke) {
                    // Заливку «только под собой» не режем: она стирается целиком в режиме «целиком».
                    if (settings.eraseWhole && InkGeometry.hit(item, ax, ay, bx, by, r)) { struck += item.bounds; emptyList() } else listOf(item)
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

    private fun finishErasing() {
        val before = HashMap(erasedFrom)
        erasedFrom.clear()
        doc.edit(before.keys.mapNotNull { page -> page.content?.let { page to it } }, before = { before[it] })
    }

    /** Залить область под пером. Уже залитая — перекрашивается. */
    private fun fill(page: DocPage, x: Float, y: Float) {
        val content = page.content ?: return
        val px = ux(page, x); val py = uy(page, y)
        val color = settings.color(); val opacity = settings.opacity()
        val old = content.items.lastOrNull { it is Area && content.free(it) && InkGeometry.hit(it, px, py, px, py, 0f) } as Area?
        if (old != null) { if (old.color != color) { doc.edit(page, content.items.map { if (it === old) old.painted(color) else it }); buzz() }; return }
        // Лист — целиком, его край тоже граница. Черновик без края: сначала видимое, а если область шире — ещё столько же вокруг.
        fun around(screens: Float) = Box(ux(page, -width * screens), uy(page, -height * screens), ux(page, width * (1 + screens)), uy(page, height * (1 + screens)))
        val areas = if (doc.canvas) listOf(around(.05f), around(1f)) else listOf(Box(0f, 0f, page.info.width, page.info.height))
        val finest = scale; val gapUnits = dp(settings.fillGap) / 2 / scale
        scope.launch {
            var miss: FloodFill.Miss? = null
            for (area in areas) {
                val k = minOf(finest, FILL_PIXELS / maxOf(area.width, area.height))
                val result = withContext(Dispatchers.Default) {
                    val lines = PagePainter().walls(content, area, k)
                    FloodFill(lines.width, lines.height, lines.mask).fill(((px - area.left) * k).toInt(), ((py - area.top) * k).toInt(), (gapUnits * k).roundToInt().coerceIn(0, 24), open = doc.canvas)
                }
                miss = result.miss
                val rings = result.rings ?: continue
                val now = page.content ?: return@launch
                doc.edit(page, now.items + Area(color, opacity, rings.map { r -> FloatArray(r.size) { if (it % 2 == 0) r[it] / k + area.left else r[it] / k + area.top } }, place = place(page)))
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
        val old = content.items.lastOrNull { it is TextBox && content.free(it) && it.frame.contains(px, py, 6f) } as TextBox?
        write(page, old, Frame(px + NEW_TEXT / 2, py, NEW_TEXT, settings.textSize * 1.4f))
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

    /** Где на экране левый верхний угол рамки и сколько пикселей в единице листа. */
    fun spot(page: DocPage, frame: Frame) = Triple(ox(page) + (frame.cx - frame.width / 2) * scale, oy(page) + (frame.cy - frame.height / 2) * scale, scale)

    /** Напечатанное — на лист; пустое — убрать. */
    fun typed(t: Typing, text: String, size: Float, color: Int, center: Boolean) {
        if (t.closed) return
        t.closed = true
        // Начали печатать в другом месте — прошлый текст всё равно сохраняется.
        if (typing === t) typing = null
        val clean = text.trimEnd()
        val old = t.item
        if (old != null && clean == old.text && size == old.size && color == old.color && center == old.center) { publish(listOf(old.bounds.moved(t.page.left, t.page.top))); return }
        val items = t.page.items
        if (clean.isBlank()) { if (old != null) doc.edit(t.page, items.filter { it !== old }); return }
        val width = if (old != null) t.frame.width else RichText.width(clean, size, t.frame.width).coerceAtLeast(size)
        val frame = t.frame.resized(width, RichText.height(clean, size, width))
        val next = old?.with(text = clean, size = size, color = color, center = center, frame = frame) ?: TextBox(clean, size, color, frame, center, place(t.page))
        doc.edit(t.page, if (old != null) items.map { if (it === old) next else it } else items + next)
        fresh += Fresh(t.page, next, version)
    }

    /** Готовый текст (ответ агента, прочитанная рукопись) — под местом [near]. Сразу выделен: его двигают куда надо. */
    fun insertText(page: DocPage, near: Box, text: String, replace: Set<UUID> = emptySet()) {
        val size = settings.textSize
        val left = if (doc.canvas) near.left else near.left.coerceIn(20f, page.info.width - 320f)
        val most = if (doc.canvas) 760f else page.info.width - left - 20f
        val width = RichText.width(text, size, maxOf(near.width, 460f).coerceAtMost(most))
        val top = if (replace.isEmpty()) near.bottom + 22f else near.top
        val height = RichText.height(text, size, width)
        val item = TextBox(text, size, InkStroke.INK_COLOR, Frame(left + width / 2, top + height / 2, width, height), place = place(page))
        select(null)
        doc.edit(page, page.items.filterNot { it.id in replace } + item)
        selection = Selection(page, listOf(item)); settings.tool = Tool.Lasso
        postInvalidateOnAnimation()
    }

    /** Пометка проверки: место на листе, верно ли, что сказать. */
    class Mark(val box: Box, val ok: Boolean, val note: String)

    /** Проверка решения — отдельным слоем поверх: посмотрел и скрыл или удалил одним нажатием. */
    fun mark(page: DocPage, marks: List<Mark>) {
        val content = page.content ?: return
        val old = content.layers.firstOrNull { it.name == CHECKED }
        val layer = Layer.new(CHECKED); val born = System.currentTimeMillis(); val place = Place(layer.id, born = born)
        val items = marks.flatMap { m ->
            val b = m.box.grown(7f)
            fun line(vararg xy: Float, color: Int) = InkStroke(PenKind.Pen, color, 2.6f, FloatArray(xy.size / 2 * 4) { val i = it / 4; when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 4f } }, shape = true, place = place)
            if (m.ok) listOf(line(b.right + 6, b.cy, b.right + 13, b.cy + 8, b.right + 27, b.cy - 11, color = GREEN))
            else {
                // Замечание — справа от ошибки, а если там край листа — под ней.
                val size = settings.textSize * .86f
                val beside = doc.canvas || page.info.width - b.right > 190f
                val width = RichText.width(m.note, size, if (beside && !doc.canvas) minOf(320f, page.info.width - b.right - 24f) else 360f)
                val height = RichText.height(m.note, size, width)
                val left = if (beside) b.right + 14 else b.left.coerceAtMost(page.info.width - width - 16f); val top = if (beside) b.cy - height / 2 else b.bottom + 6
                listOfNotNull(line(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom, b.left, b.top, color = RED),
                    if (m.note.isBlank()) null else TextBox(m.note, size, RED, Frame(left + width / 2, top + height / 2, width, height), place = place))
            }
        }
        select(null)
        val kept = if (old == null) content.items else content.items.filterNot { content.layer(it).id == old.id }
        doc.edit(page, content.with(kept + items, content.layers.filter { it !== old } + layer))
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
    private fun together(content: Content, items: List<InkItem>): List<InkItem> {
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
            val free = content.items.filter(content::free)
            val chosen = if (far < dp(10f)) listOfNotNull(free.lastOrNull { InkGeometry.hit(it, path[0], path[1], path[0], path[1], r) }) else InkGeometry.inside(free, path)
            if (chosen.isNotEmpty()) selection = Selection(page, together(content, chosen))
        }
        loop.clear()
        postInvalidateOnAnimation()
    }

    /** Взять выделенное в руку: картинка строится в стороне, до неё предметы видны на листе. */
    private fun take() {
        val s = selection ?: return
        val area = s.box.grown(2f)
        val l = Lift(s.page, s.items, area)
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
        val px = ux(s.page, x); val py = uy(s.page, y); val b = s.box
        l.turn = when (act) {
            Act.Move -> Turn.move((x - lastX) / scale, (y - lastY) / scale)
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
    private fun drop() {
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

    private fun replace(change: (InkItem) -> InkItem) {
        drop(); outline = null
        val s = selection ?: return
        val next = s.items.associate { it.id to change(it) }
        selection = Selection(s.page, s.items.map { next.getValue(it.id) })
        doc.edit(s.page, s.page.items.map { next[it.id] ?: it })
    }

    fun paintSelection(color: Int) = replace { when (it) { is InkStroke -> it.painted(color); is Area -> it.painted(color); is TextBox -> it.with(color = color); else -> it } }

    fun deleteSelection() {
        val s = selection ?: return
        lift = null; selection = null; outline = null
        doc.edit(s.page, s.page.items.filterNot { it.id in s.ids })
    }

    /** Копия рядом. */
    fun copySelection() {
        val s = selection ?: return
        val copies = regrouped(s.items).map { it.moved(24f, 24f) }
        selection = Selection(s.page, copies)
        doc.edit(s.page, s.page.items + copies)
    }

    /** У копии группы — своя группа. */
    private fun regrouped(items: List<InkItem>): List<InkItem> {
        val groups = HashMap<UUID, UUID>(); val now = System.currentTimeMillis()
        return items.map { it.at(it.place.copy(group = it.place.group?.let { g -> groups.getOrPut(g, UUID::randomUUID) }, born = now)) }
    }

    private fun copyByPinch() {
        val s = selection
        if (s == null) { onNote("Сначала обведите, что скопировать"); return }
        InkClipboard.put(s.items)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onNote("Скопировано. Разведите три пальца там, куда вставить")
    }

    /** Вставить скопированное серединой в точку экрана. */
    fun paste(x: Float = width / 2f, y: Float = (height + topInset) / 2f) {
        val box = InkClipboard.box
        if (box == null) { onNote("Скопированного пока нет: обведите и сожмите три пальца"); return }
        val page = pageAt(x, y)?.takeIf { it.content != null } ?: return
        if (!writable(page)) return
        val items = regrouped(InkClipboard.items).map { it.moved(ux(page, x) - box.cx, uy(page, y) - box.cy).let { m -> m.at(m.place.copy(layer = page.layer, locked = false)) } }
        select(null)
        selection = Selection(page, items)
        doc.edit(page, page.items + items)
        for (item in items) fresh += Fresh(page, item, version)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    fun group() { val one = UUID.randomUUID(); val apart = selection?.grouped == true; replace { it.at(it.place.copy(group = if (apart) null else one)) } }

    /** Закреплённое не выделяется и не стирается, пока его не открепят. */
    fun lock() { replace { it.at(it.place.copy(locked = true)) }; selection = null; onNote("Закреплено: не сдвинется и не сотрётся. Открепить: «Ещё»") }
    fun unlockAll(page: DocPage) = doc.edit(page, page.items.map { if (it.place.locked) it.at(it.place.copy(locked = false)) else it })
    fun toLayer(layer: Int) = replace { it.at(it.place.copy(layer = layer)) }

    /** Сгладить написанное заново: по тому, как шла рука. */
    fun steady(steady: Steady) = replace { s ->
        val raw = (s as? InkStroke)?.raw ?: return@replace s
        if (s.shape || raw.size < 4) return@replace s
        val pen = PenStabilizer.again(FloatArray(raw.size) { raw[it] * s.zoom }, s.points, steady)
        s.drawn(FloatArray(pen.count * 4) { if (it % 4 < 2) pen.line[it] / s.zoom else pen.line[it] },
            FloatArray(pen.count * 2) { (if (it % 2 == 0) pen.handX(it / 2) else pen.handY(it / 2)) / s.zoom })
    }
    val steadyable get() = selection?.items?.any { it is InkStroke && it.raw != null && !it.shape } == true

    /** Что обведено: картинка вместе с тем, что под ней, и какое место листа на ней. */
    class Cut(val page: DocPage, val picture: Bitmap, val area: Box, val ids: Set<UUID>)

    fun selectionPicture(): Cut? {
        val s = selection ?: return null
        val box = s.box.grown(16f)
        val area = if (doc.canvas) box else Box(maxOf(0f, box.left), maxOf(0f, box.top), minOf(s.page.info.width, box.right), minOf(s.page.info.height, box.bottom))
        val content = s.page.content ?: return null
        val shown = if (s.page.info.pdfPage != null) content else content.with(s.items)
        return Cut(s.page, painter.picture(s.page.info, shown, s.page.picture, doc.canvas, 1400, area), area, s.ids)
    }

    // ------------------------------------------------------------ конец жеста

    /** Закончить начатое и сохранить. */
    fun finish() {
        when (act) {
            Act.Write -> finishWriting()
            Act.Erase -> finishErasing()
            Act.Lasso -> finishLasso()
            Act.Move, Act.Resize, Act.Rotate -> drop()
            Act.None, Act.Ignore -> {}
        }
        reset()
    }

    /** Жест отменён (система или ладонь): ничего не менять. */
    private fun abort() {
        when (act) {
            Act.Write -> dropWet()
            Act.Erase -> { for ((page, before) in erasedFrom) page.content = before; erasedFrom.clear(); publish(null) }
            Act.Lasso -> loop.clear()
            Act.Move, Act.Resize, Act.Rotate -> lift?.let { l -> lift = null; l.picture?.recycle(); publish(listOf(l.box.moved(l.page.left, l.page.top))) }
            Act.None, Act.Ignore -> {}
        }
        reset()
    }

    private fun reset() {
        removeCallbacks(hold)
        act = Act.None; pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false; page = null
        active = null; slow = null
        postInvalidateOnAnimation()
    }

    private companion object {
        val EMPTY = Content()
        const val CHECKED = "Проверка"
        const val RED = 0xFFC33F38.toInt()
        const val GREEN = 0xFF2F9A58.toInt()
        /** Ширина нового текста, единицы листа. */
        const val NEW_TEXT = 520f
        const val SKY = 0xFF3EA9E8.toInt()
        /** Высота места «Новый лист», единицы листа. */
        const val ADD = 120f
        const val PDF_PIXELS = 2_000
        const val FILL_PIXELS = 2_000f
        const val HOLD_MS = 550L
        const val TAP_MS = 280L
        const val OVERLAP_MS = 100L
        const val SPOT_MS = 3_500L
        const val LIMIT = 10_000_000
        const val STRAIGHT = (PI / 12).toFloat()
    }
}
