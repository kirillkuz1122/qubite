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
import android.graphics.RenderNode
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.InProgressStroke
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.engine.Brushes.point
import online.qubiteapp.app.ink.engine.LowLatencyInk
import online.qubiteapp.app.ink.engine.PenProximity
import online.qubiteapp.app.ink.engine.PenStabilizer
import online.qubiteapp.app.ink.engine.crossesOut
import online.qubiteapp.app.ink.engine.isScribble
import online.qubiteapp.app.ink.engine.recognizeShape
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.box

/** Что обведено лассо. */
class Selection(val page: DocPage, val ids: Set<UUID>) {
    fun strokes() = page.strokes.orEmpty().filter { it.id in ids }
}

@SuppressLint("ViewConstructor")
class InkView(context: Context, private val doc: InkDocument, private val settings: InkSettings, private val scope: CoroutineScope) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private val painter = PagePainter()
    var pdf: PdfPages? = null
        set(value) { field = value; dirty() }
    /** Сколько места сверху занимают панели, px: первый лист начинается под ними. */
    var topInset = 0
        set(value) { if (field != value) { field = value; fitted = false; invalidate() } }

    // --- что сообщаем панелям ---
    var onSelection: (RectF?) -> Unit = {}
    var onViewport: (page: Int, zoom: Float) -> Unit = { _, _ -> }
    var onPenSeen: () -> Unit = {}
    var onAddPage: () -> Unit = {}

    // --- вид: пиксель = единица × scale + сдвиг ---
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var base = 1f
    private var fitted = false
    private val scroller = OverScroller(context)

    // --- лист, записанный один раз: при движении он только сдвигается ---
    private val scene = RenderNode("qubite-ink").apply { setUseCompositingLayer(true, null) }
    private var sceneDirty = true
    private var sceneScale = 1f
    private var sceneTx = 0f
    private var sceneTy = 0f
    /** Штрихи, нарисованные после записи листа: рисуются поверх, лист не переписывается. */
    private val fresh = ArrayList<Pair<DocPage, InkStroke>>()
    private val settle: Runnable = Runnable { if (act != Act.None) again() else if (fresh.isNotEmpty()) dirty() }
    /** Пока перо пишет, лист не переписываем: это задержало бы линию. */
    private fun again() { removeCallbacks(settle); postDelayed(settle, SETTLE_MS) }

    // --- быстрый слой пера ---
    private var wet: InProgressStrokesView? = null
    private val batch = MutableStrokeInputBatch()
    private val nothing = MutableStrokeInputBatch()
    /** Маркер просвечивает: вместе с «мокрой» копией он вышел бы темнее, поэтому ждёт её ухода. */
    private val hidden = HashSet<UUID>()
    /** Штрихи, чья «мокрая» копия ещё на экране. */
    private val drying = LinkedHashMap<InProgressStrokeId, UUID>()
    /** Без быстрого слоя (старые Mali) штрих рисует сам холст. */
    private var slow: InProgressStroke? = null

    // --- текущий жест ---
    private enum class Act { None, Write, Erase, Lasso, Move, Resize, Ignore }
    private var act = Act.None
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var byFinger = false
    private var page: DocPage? = null
    private var active: InProgressStrokeId? = null
    private var points = FloatArray(4096)
    private var pointCount = 0
    private var startTime = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var tipX = 0f
    private var tipY = 0f
    private var tipPressure = 0f
    private var stabilizing = false
    private val stabilizer = PenStabilizer()
    private val proximity = PenProximity()
    private val erasedFrom = LinkedHashMap<DocPage, List<InkStroke>>()
    private var holdX = 0f
    private var holdY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val hold = Runnable { straighten() }

    // --- лассо ---
    var selection: Selection? = null
        private set
    private val loop = ArrayList<Float>()
    private var liftX = 0f
    private var liftY = 0f
    private var liftScale = 1f
    private var lifted = false
    private var shownSelection: RectF? = null

    // --- пальцы ---
    private var fingersIgnored = false
    private var panning = false
    private var focusX = 0f
    private var focusY = 0f
    private var span = 0f
    private var tapTime = 0L
    private var tapFingers = 0
    private var tapMoved = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = SKY; pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = 0xFF968D82.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SKY }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF968D82.toInt(); textSize = dp(14f); textAlign = Paint.Align.CENTER; typeface = resources.getFont(online.qubiteapp.app.R.font.fira_code) }

    /** Цвет стола вокруг листов. */
    var desk = 0xFFE9E2D6.toInt()
        set(value) { field = value; dirty() }
    private val dark get() = settings.darkPaper

    init {
        setWillNotDraw(false)
        isFocusable = true
        contentDescription = "Лист для рисования"
        doc.onChange = { selection?.let { s -> if (s.strokes().isEmpty()) select(null) }; dirty() }
    }

    fun dirty() { sceneDirty = true; postInvalidateOnAnimation() }

    /** Сменилась бумага: чернила другого цвета, геометрию построить заново. */
    fun repaper() { finish(); doc.pages.forEach { it.meshes.clear(); it.ready = false }; dirty() }

    // ------------------------------------------------------------ жизнь слоя

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (LowLatencyInk.safe(context)) wet = InProgressStrokesView(context).also { view ->
            view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            view.addFinishedStrokesListener(finished)
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            view.post { if (view.isAttachedToWindow) view.eagerInit() }
        }
    }

    override fun onDetachedFromWindow() {
        finish()
        removeCallbacks(settle)
        wet?.let { it.removeFinishedStrokesListener(finished); removeView(it) }
        wet = null; drying.clear(); hidden.clear()
        scene.discardDisplayList()
        super.onDetachedFromWindow()
    }

    private val finished = object : InProgressStrokesFinishedListener {
        override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
            var reveal = false
            for (id in strokes.keys) drying.remove(id)?.let { if (hidden.remove(it)) reveal = true }
            if (reveal) { sceneDirty = true; invalidate() }
            wet?.removeFinishedStrokes(strokes.keys)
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
            constrain()
        } else fitted = false
        dirty()
    }

    private fun fit(w: Int) = if (doc.canvas) density * .8f else minOf((w - dp(32f)) / doc.widest, dp(900f) / doc.widest)

    private fun firstLook() {
        if (fitted || width == 0) return
        // Черновик открывается на нарисованном: сначала его надо прочитать.
        if (doc.canvas && doc.pages.first().run { strokes == null && !broken }) return
        fitted = true
        base = fit(width); scale = base
        if (doc.canvas) {
            val content = doc.pages.first().strokes.orEmpty().box()
            if (content != null) {
                scale = minOf(base, (width - dp(64f)) / content.width, (height - topInset - dp(64f)) / content.height).coerceIn(minScale, maxScale)
                tx = width / 2f - (content.left + content.right) / 2 * scale
                ty = (height + topInset) / 2f - (content.top + content.bottom) / 2 * scale
            } else { tx = dp(24f); ty = topInset + dp(24f) }
        } else { tx = width / 2f; ty = topInset + dp(16f) }
    }

    private val minScale get() = base * if (doc.canvas) .1f else .3f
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

    fun showPage(index: Int) {
        val page = doc.pages.getOrNull(index) ?: return
        finish(); scroller.forceFinished(true)
        ty = topInset + dp(16f) - page.top * scale
        constrain(); dirty()
    }

    fun fitWidth() { finish(); fitted = false; dirty() }

    private fun pageAt(x: Float, y: Float): DocPage? {
        if (doc.canvas) return doc.pages.first()
        val wx = (x - tx) / scale; val wy = (y - ty) / scale
        return doc.pages.firstOrNull { wx in it.left..it.left + it.info.width && wy in it.top..it.top + it.info.height }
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

    private fun stale(k: Float): Boolean {
        if (sceneDirty || !scene.hasDisplayList() || k > 1.9f || k < .55f || (!panning && abs(k - 1) > .001f)) return true
        val left = tx - k * sceneTx; val top = ty - k * sceneTy
        return left > .5f || top > .5f || left + k * scene.width < width - .5f || top + k * scene.height < height - .5f
    }

    private fun record() {
        val mx = (width * MARGIN).toInt(); val my = (height * MARGIN).toInt()
        scene.setPosition(0, 0, width + 2 * mx, height + 2 * my)
        sceneScale = scale; sceneTx = tx + mx; sceneTy = ty + my
        fresh.clear()
        val canvas = scene.beginRecording()
        try {
            canvas.drawColor(desk)
            val skip = if (lifted) hidden + selection?.ids.orEmpty() else hidden
            for (page in doc.pages) {
                val area = Box((-mx - ox(page)) / scale, (-my - oy(page)) / scale, (width + mx - ox(page)) / scale, (height + my - oy(page)) / scale)
                val seen = doc.canvas || Box(0f, 0f, page.info.width, page.info.height).touches(area)
                if (!seen) { forget(page); continue }
                prepare(page)
                painter.page(canvas, page.info.paper, page.info.width, page.info.height, page.picture, if (page.ready) page.strokes.orEmpty() else emptyList(),
                    { page.mesh(it, paperDark(page)) }, scale, ox(page) + mx, oy(page) + my, area, dark, edges = !doc.canvas, skip)
            }
        } finally { scene.endRecording() }
        sceneDirty = false
    }

    private fun paperDark(page: DocPage) = dark && page.info.pdfPage == null

    /** Построить геометрию штрихов и страницу PDF в стороне, чтобы лист не задерживал кадр. */
    private fun prepare(page: DocPage) {
        val strokes = page.strokes
        val needsPicture = page.info.pdfPage != null && page.picture == null && pdf != null
        if (page.preparing || (page.ready && !needsPicture) || (strokes == null && !needsPicture)) return
        page.preparing = true
        val night = paperDark(page); val source = pdf; val index = page.info.pdfPage
        scope.launch {
            withContext(Dispatchers.Default) { strokes?.forEach { if (!it.shape) page.mesh(it, night) } }
            val picture = if (needsPicture && source != null && index != null) withContext(Dispatchers.IO) { source.picture(index, PDF_PIXELS) } else null
            if (picture != null) page.picture = picture
            // Бумагу успели сменить: геометрия построена не тем цветом.
            if (night != paperDark(page)) page.meshes.clear() else if (strokes != null) page.ready = true
            page.preparing = false
            dirty()
        }
    }

    /** Лист далеко от экрана: память под картинку и геометрию вернуть. */
    private fun forget(page: DocPage) {
        if (page.preparing || (!page.ready && page.picture == null) || page === this.page || selection?.page === page) return
        val away = maxOf(page.top * scale + ty - height, -(page.top + page.info.height) * scale - ty)
        if (away > height * 3f) { page.meshes.clear(); page.ready = false; page.picture = null }
    }

    override fun onDraw(canvas: Canvas) {
        firstLook()
        val hardware = canvas.isHardwareAccelerated
        if (hardware) {
            if (stale(scale / sceneScale)) record()
            val k = scale / sceneScale
            canvas.drawColor(desk)
            canvas.save()
            canvas.translate(tx - k * sceneTx, ty - k * sceneTy); canvas.scale(k, k)
            canvas.drawRenderNode(scene)
            canvas.restore()
        }
        for ((page, stroke) in fresh) if (stroke.id !in hidden && !(lifted && selection?.ids?.contains(stroke.id) == true)) onPage(canvas, page) {
            painter.stroke(canvas, stroke, { page.mesh(it, paperDark(page)) }, scale, ox(page), oy(page), paperDark(page))
        }
        slow?.let { live -> page?.let { page -> onPage(canvas, page) {
            canvas.save(); canvas.translate(ox(page), oy(page)); canvas.scale(scale, scale)
            slowRenderer.draw(canvas, live, Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) })
            canvas.restore()
        } } }
        if (!doc.canvas) addPlace().let { place ->
            if (place.top < height) {
                canvas.drawRoundRect(place, dp(10f), dp(10f), ring.apply { pathEffect = line.pathEffect })
                canvas.drawText("Новый лист", place.centerX(), place.centerY() + dp(5f), hint)
                ring.pathEffect = null
            }
        }
        drawLasso(canvas)
        if (act == Act.Erase) canvas.drawCircle(lastX, lastY, dp(settings.eraserSize / 2), ring)
        report()
    }

    private val slowRenderer by lazy { Brushes.renderer() }

    private inline fun onPage(canvas: Canvas, page: DocPage, draw: () -> Unit) {
        canvas.save()
        if (!doc.canvas) canvas.clipRect(ox(page), oy(page), ox(page) + page.info.width * scale, oy(page) + page.info.height * scale)
        draw()
        canvas.restore()
    }

    private fun addPlace(): RectF {
        val half = (doc.pages.lastOrNull()?.info?.width ?: 1000f) / 2 * scale
        val top = (doc.bottom + InkDocument.GAP) * scale + ty
        return RectF(tx - half, top, tx + half, top + ADD * scale)
    }

    private fun selectionBox(): RectF? {
        val s = selection ?: return null
        val box = s.strokes().box() ?: return null
        val cx = box.left; val cy = box.top
        val l = ox(s.page) + (cx + liftX) * scale; val t = oy(s.page) + (cy + liftY) * scale
        return RectF(l, t, l + box.width * liftScale * scale, t + box.height * liftScale * scale)
    }

    private fun drawLasso(canvas: Canvas) {
        if (act == Act.Lasso && loop.size >= 4) {
            val path = Path().apply { moveTo(loop[0], loop[1]); for (i in 2 until loop.size step 2) lineTo(loop[i], loop[i + 1]) }
            canvas.drawPath(path, line)
        }
        val s = selection ?: return
        val box = selectionBox() ?: return
        if (lifted) {
            // Поднятые штрихи летят отдельно от листа: сам лист при этом не переписывается.
            val origin = s.strokes().box() ?: return
            val k = scale * liftScale
            val x = box.left - origin.left * k; val y = box.top - origin.top * k
            for (stroke in s.strokes()) painter.stroke(canvas, stroke, { s.page.mesh(it, paperDark(s.page)) }, k, x, y, paperDark(s.page))
        }
        canvas.drawRoundRect(box, dp(4f), dp(4f), line)
        canvas.drawCircle(box.right, box.bottom, dp(7f), dot)
    }

    private var reportedPage = -1
    private var reportedZoom = 0f
    private fun report() {
        val box = if (lifted || act == Act.Lasso) null else selectionBox()
        if (box != shownSelection) { shownSelection = box; onSelection(box) }
        val middle = ((height + topInset) / 2f - ty) / scale
        val index = if (doc.canvas) 0 else doc.pages.indexOfLast { it.top - InkDocument.GAP <= middle }.coerceAtLeast(0)
        val zoom = scale / base
        if (index != reportedPage || abs(zoom - reportedZoom) > .005f) { reportedPage = index; reportedZoom = zoom; onViewport(index, zoom) }
    }

    // ------------------------------------------------------------ касания

    override fun onInterceptTouchEvent(event: MotionEvent) = true

    private fun pen(e: MotionEvent, i: Int) = e.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }
    private fun mouse(e: MotionEvent, i: Int) = e.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    // Замеры пера приходят сразу, а не пачкой к следующему кадру.
                    requestUnbufferedDispatch(e)
                    fingersIgnored = false; tapFingers = 0; tapMoved = false; tapTime = e.eventTime
                    downX = e.x; downY = e.y
                    velocity?.recycle(); velocity = VelocityTracker.obtain()
                }
                if (pen(e, i) || mouse(e, i)) {
                    if (pen(e, i)) penSeen(e.eventTime)
                    // Рука уже лежала на экране: её движение и случайная линия не считаются.
                    if (byFinger) abort()
                    stopFingers(); fingersIgnored = true
                    if (act == Act.None) begin(e, i, finger = false)
                } else fingerDown(e, i)
            }
            MotionEvent.ACTION_MOVE -> {
                if (act != Act.None) follow(e) else if (panning) pan(e)
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (e.getPointerId(i) == pointer) {
                    if (pen(e, i)) proximity.touched(e.eventTime)
                    finish()
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) fingersUp(e) else if (panning) aim(e, except = i)
            }
            MotionEvent.ACTION_CANCEL -> { abort(); stopFingers() }
        }
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (pen(event, 0)) { proximity.hovered(event.eventTime); return true }
        return super.onHoverEvent(event)
    }

    private fun penSeen(time: Long) {
        proximity.touched(time)
        if (settings.penSeen) return
        settings.penSeen = true
        if (settings.fingerDraws) { settings.fingerDraws = false; onPenSeen() }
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
        if (e.pointerCount > 1 && oldSpan > dp(12f) && span > dp(12f)) {
            val next = (scale * span / oldSpan).coerceIn(minScale, maxScale)
            val k = next / scale
            tx = focusX - (oldX - tx) * k; ty = focusY - (oldY - ty) * k
            scale = next
            if (abs(k - 1) > .02f) tapMoved = true
        } else { tx += focusX - oldX; ty += focusY - oldY }
        constrain(); postInvalidateOnAnimation()
    }

    private fun fingersUp(e: MotionEvent) {
        if (!panning) return
        panning = false
        val quick = e.eventTime - tapTime < TAP_MS && !tapMoved
        when {
            quick && tapFingers == 2 -> { doc.undo(); performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
            quick && tapFingers == 3 -> { doc.redo(); performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
            quick && tapFingers == 1 -> {
                if (!doc.canvas && addPlace().contains(e.x, e.y)) onAddPage() else select(null)
                performClick()
            }
            else -> velocity?.let { v ->
                v.computeCurrentVelocity(1000, dp(6000f))
                if (hypot(v.xVelocity, v.yVelocity) > dp(120f)) {
                    scroller.fling(tx.toInt(), ty.toInt(), v.xVelocity.toInt(), v.yVelocity.toInt(), -LIMIT, LIMIT, -LIMIT, LIMIT)
                }
            }
        }
        postInvalidateOnAnimation()
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun stopFingers() { panning = false; tapMoved = true; scroller.forceFinished(true) }

    // ------------------------------------------------------------ перо

    private fun grown(box: RectF) = RectF(box).apply { inset(-dp(14f), -dp(14f)) }

    private fun begin(e: MotionEvent, i: Int, finger: Boolean) {
        scroller.forceFinished(true)
        val x = e.getX(i); val y = e.getY(i)
        pointer = e.getPointerId(i); byFinger = finger
        lastX = x; lastY = y; startTime = e.eventTime
        val box = selectionBox()
        if (box != null) {
            if (hypot(x - box.right, y - box.bottom) < dp(22f)) { act = Act.Resize; lift(); return }
            if (grown(box).contains(x, y)) { act = Act.Move; lift(); return }
        }
        val rubber = e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER ||
            e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY or MotionEvent.BUTTON_SECONDARY) != 0
        select(null)
        if (!doc.canvas && !finger && addPlace().contains(x, y)) { act = Act.Ignore; onAddPage(); return }
        val at = pageAt(x, y)
        when {
            rubber || settings.tool == Tool.Erase -> { act = Act.Erase; erasedFrom.clear(); erase(x, y) }
            settings.tool == Tool.Lasso -> { act = Act.Lasso; loop.clear(); loop.add(x); loop.add(y) }
            at == null || at.strokes == null -> { if (finger) { pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false } else act = Act.Ignore }
            else -> {
                act = Act.Write; page = at; pointCount = 0
                stabilizing = settings.stabilization > 0f
                if (stabilizing) stabilizer.reset(settings.stabilization)
                holdX = x; holdY = y
                write(x, y, if (finger) .5f else e.getPressure(i), e.eventTime)
                if (settings.holdShapes) postDelayed(hold, HOLD_MS)
            }
        }
        postInvalidateOnAnimation()
    }

    private fun follow(e: MotionEvent) {
        val i = e.findPointerIndex(pointer)
        if (i < 0) return
        if (!byFinger) proximity.touched(e.eventTime)
        when (act) {
            Act.Write -> {
                for (h in 0 until e.historySize) if (act == Act.Write) write(e.getHistoricalX(i, h), e.getHistoricalY(i, h), if (byFinger) .5f else e.getHistoricalPressure(i, h), e.getHistoricalEventTime(h))
                write(e.getX(i), e.getY(i), if (byFinger) .5f else e.getPressure(i), e.eventTime)
            }
            Act.Erase -> { for (h in 0 until e.historySize) erase(e.getHistoricalX(i, h), e.getHistoricalY(i, h)); erase(e.getX(i), e.getY(i)) }
            Act.Lasso -> {
                val x = e.getX(i); val y = e.getY(i)
                if (hypot(x - loop[loop.size - 2], y - loop[loop.size - 1]) > dp(2f)) { loop.add(x); loop.add(y) }
            }
            Act.Move -> { liftX += (e.getX(i) - lastX) / scale; liftY += (e.getY(i) - lastY) / scale; lastX = e.getX(i); lastY = e.getY(i) }
            Act.Resize -> selection?.let { s ->
                val box = s.strokes().box() ?: return
                val left = ox(s.page) + box.left * scale; val top = oy(s.page) + box.top * scale
                liftScale = maxOf((e.getX(i) - left) / (box.width * scale), (e.getY(i) - top) / (box.height * scale)).coerceIn(.1f, 10f)
            }
            Act.None, Act.Ignore -> return
        }
        // Пока пишем, лист под пером не меняется: кадр нужен только без быстрого слоя.
        if (act != Act.Write || wet == null) postInvalidateOnAnimation()
    }

    private fun write(x: Float, y: Float, rawPressure: Float, time: Long) {
        val page = page ?: return
        lastX = x; lastY = y
        val millis = maxOf(time - startTime, if (pointCount == 0) 0L else points[(pointCount - 1) * 4 + 3].toLong() + 1)
        // Отклик на нажим из Folio: чувствительность 0,5 — линейно, больше — полная толщина легче.
        val pressure = rawPressure.coerceIn(.02f, 1f).pow(1.8f - settings.sensitivity * 1.6f)
        tipX = x; tipY = y; tipPressure = pressure
        if (stabilizing) {
            stabilizer.add(x / density, y / density, millis)
            append(page, stabilizer.x * density, stabilizer.y * density, pressure, millis)
        } else append(page, x, y, pressure, millis)
        if (settings.holdShapes && hypot(x - holdX, y - holdY) > slop) {
            holdX = x; holdY = y
            removeCallbacks(hold); postDelayed(hold, HOLD_MS)
        }
    }

    private fun append(page: DocPage, x: Float, y: Float, pressure: Float, millis: Long) {
        var px = ux(page, x); var py = uy(page, y)
        if (!doc.canvas) { px = px.coerceIn(0f, page.info.width); py = py.coerceIn(0f, page.info.height) }
        if ((pointCount + 1) * 4 > points.size) points = points.copyOf(points.size * 2)
        val at = pointCount++ * 4
        points[at] = px; points[at + 1] = py; points[at + 2] = pressure; points[at + 3] = millis.toFloat()
        val view = wet
        val live = active
        when {
            view == null -> {
                val stroke = slow ?: InProgressStroke().also { it.start(brush(page)); slow = it }
                batch.clear(); batch.point(px, py, pressure, millis)
                stroke.enqueueInputs(batch, nothing); stroke.updateShape()
            }
            live == null -> active = view.startStroke(input(px, py, pressure, millis), brush(page),
                Matrix().apply { setScale(scale, scale); postTranslate(ox(page), oy(page)) })
            else -> { batch.clear(); batch.point(px, py, pressure, millis); view.addToStroke(batch, live) }
        }
    }

    private fun brush(page: DocPage) = Brushes.of(settings.pen, settings.color(), settings.size(), paperDark(page))
    private fun input(x: Float, y: Float, pressure: Float, millis: Long) =
        StrokeInput.create(x = x, y = y, elapsedTimeMillis = millis, toolType = InputToolType.STYLUS, pressure = pressure)

    /** Перо поднято, а сглаженная линия чуть отстала: дотянуть хвостик. */
    private fun catchUp(page: DocPage) {
        if (!stabilizing || pointCount == 0) return
        val from = (pointCount - 1) * 4
        val x = points[from] * scale + ox(page); val y = points[from + 1] * scale + oy(page)
        val gap = hypot(tipX - x, tipY - y)
        if (gap < dp(.5f)) return
        val steps = (gap / dp(2f)).toInt().coerceIn(1, 8)
        val time = points[from + 3].toLong()
        for (n in 1..steps) append(page, x + (tipX - x) * n / steps, y + (tipY - y) * n / steps, tipPressure, time + n * 2)
    }

    private fun dropWet() {
        active?.let { wet?.cancelStroke(it) }
        active = null; slow = null
    }

    private fun outline(): FloatArray = FloatArray(pointCount * 2) { points[it / 2 * 4 + it % 2] * scale }

    private fun finishWriting() {
        removeCallbacks(hold)
        val page = page ?: return
        if (pointCount == 0) { dropWet(); return }
        val pen = settings.pen
        val before = page.strokes.orEmpty()
        if (settings.scribbleErases && pen != PenKind.Highlighter) {
            val mine = outline()
            if (isScribble(mine, dp(24f))) {
                val struck = before.filter { s -> crossesOut(mine, s.outline().also { for (i in it.indices) it[i] *= scale }, dp(6f)) }
                if (struck.isNotEmpty()) {
                    dropWet()
                    val ids = struck.mapTo(HashSet()) { it.id }
                    doc.edit(page, before.filterNot { it.id in ids }); dirty()
                    return
                }
            }
        }
        catchUp(page)
        val stroke = InkStroke(pen, settings.color(), settings.size(), points.copyOf(pointCount * 4))
        val view = wet; val id = active
        active = null; slow = null
        add(page, stroke, solid = pen != PenKind.Highlighter)
        if (view != null && id != null) {
            val last = (pointCount - 1) * 4
            val end = input(points[last], points[last + 1], points[last + 2], points[last + 3].toLong())
            drying[id] = stroke.id
            if (pen == PenKind.Highlighter) { hidden += stroke.id; view.finishStroke(end, id) }
            else postDelayed({ if (id in drying && view === wet) view.finishStroke(end, id) }, OVERLAP_MS)
        }
    }

    private fun add(page: DocPage, stroke: InkStroke, solid: Boolean) {
        doc.edit(page, page.strokes.orEmpty() + stroke)
        if (solid && page.ready && fresh.size < FRESH) { fresh += page to stroke; invalidate() } else dirty()
        again()
    }

    /** Перо замерло в конце линии: похожее на фигуру становится ровной фигурой. */
    private fun straighten() {
        val page = page ?: return
        if (act != Act.Write) return
        val shape = recognizeShape(outline(), dp(48f)) ?: return
        dropWet()
        val flat = FloatArray(shape.size / 2 * 4) { val i = it / 4; when (it % 4) { 0 -> shape[i * 2] / scale; 1 -> shape[i * 2 + 1] / scale; 2 -> .5f; else -> i * 4f } }
        add(page, InkStroke(settings.pen, settings.color(), settings.size(), flat, shape = true), solid = settings.pen != PenKind.Highlighter)
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        act = Act.Ignore; this.page = null
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ ластик и лассо

    private fun erase(x: Float, y: Float) {
        val at = pageAt(x, y)
        val strokes = at?.strokes
        if (at != null && strokes != null) {
            val r = dp(settings.eraserSize / 2) / scale
            val ax = ux(at, lastX); val ay = uy(at, lastY); val bx = ux(at, x); val by = uy(at, y)
            var hit = false
            val left = strokes.flatMap { s ->
                if (settings.eraseWhole) { if (InkGeometry.hit(s, ax, ay, bx, by, r)) { hit = true; emptyList() } else listOf(s) }
                else InkGeometry.cut(s, ax, ay, bx, by, r)?.also { hit = true } ?: listOf(s)
            }
            if (hit) { erasedFrom.putIfAbsent(at, strokes); at.strokes = left; sceneDirty = true }
        }
        lastX = x; lastY = y
        postInvalidateOnAnimation()
    }

    private fun finishErasing() {
        for ((page, before) in erasedFrom) doc.edit(page, page.strokes.orEmpty(), before)
        erasedFrom.clear(); dirty()
    }

    fun select(next: Selection?) {
        if (selection == null && next == null) return
        drop()
        selection = next
        postInvalidateOnAnimation()
    }

    private fun finishLasso() {
        val page = pageAt(loop[0], loop[1]) ?: doc.pages.firstOrNull { p -> loop.indices.step(2).any { pageAt(loop[it], loop[it + 1]) === p } }
        val strokes = page?.strokes
        if (page != null && strokes != null) {
            val path = FloatArray(loop.size) { if (it % 2 == 0) ux(page, loop[it]) else uy(page, loop[it]) }
            val r = dp(8f) / scale
            val far = loop.indices.step(2).maxOf { hypot(loop[it] - loop[0], loop[it + 1] - loop[1]) }
            val chosen = if (far < dp(10f)) listOfNotNull(strokes.lastOrNull { InkGeometry.hit(it, path[0], path[1], path[0], path[1], r) })
                else InkGeometry.inside(strokes, path)
            if (chosen.isNotEmpty()) selection = Selection(page, chosen.mapTo(LinkedHashSet()) { it.id })
        }
        loop.clear()
        postInvalidateOnAnimation()
    }

    private fun lift() { liftX = 0f; liftY = 0f; liftScale = 1f; lifted = true; dirty() }

    /** Опустить поднятое на новое место. */
    private fun drop() {
        val s = selection
        if (!lifted || s == null) { lifted = false; return }
        lifted = false
        val moved = abs(liftX) * scale > 1f || abs(liftY) * scale > 1f || abs(liftScale - 1) > .005f
        val box = s.strokes().box()
        if (moved && box != null) replace(s) { (if (liftScale == 1f) it else it.scaled(liftScale, box.left, box.top)).moved(liftX, liftY) }
        liftX = 0f; liftY = 0f; liftScale = 1f
        dirty()
    }

    private fun replace(s: Selection, change: (InkStroke) -> InkStroke) {
        val ids = LinkedHashSet<UUID>()
        val after = s.page.strokes.orEmpty().map { if (it.id in s.ids) change(it).also { n -> ids += n.id } else it }
        selection = Selection(s.page, ids)
        doc.edit(s.page, after); dirty()
    }

    fun paintSelection(color: Int) { selection?.let { s -> replace(s) { it.painted(color) } } }
    fun deleteSelection() {
        val s = selection ?: return
        selection = null
        doc.edit(s.page, s.page.strokes.orEmpty().filterNot { it.id in s.ids }); dirty()
    }
    fun copySelection() {
        val s = selection ?: return
        val copies = s.strokes().map { it.moved(24f, 24f) }
        doc.edit(s.page, s.page.strokes.orEmpty() + copies)
        selection = Selection(s.page, copies.mapTo(LinkedHashSet()) { it.id }); dirty()
    }

    /** Картинка обведённого вместе с тем, что под ним: для вопроса агенту. */
    fun selectionPicture(): android.graphics.Bitmap? {
        val s = selection ?: return null
        val box = s.strokes().box()?.grown(16f) ?: return null
        val area = if (doc.canvas) box else Box(maxOf(0f, box.left), maxOf(0f, box.top), minOf(s.page.info.width, box.right), minOf(s.page.info.height, box.bottom))
        val strokes = if (s.page.info.pdfPage != null) s.page.strokes.orEmpty() else s.strokes()
        return painter.picture(s.page.info, strokes, s.page.picture, doc.canvas, 1400, area)
    }

    // ------------------------------------------------------------ конец жеста

    /** Закончить начатое и сохранить. */
    fun finish() {
        when (act) {
            Act.Write -> finishWriting()
            Act.Erase -> finishErasing()
            Act.Lasso -> finishLasso()
            Act.Move, Act.Resize -> drop()
            Act.None, Act.Ignore -> {}
        }
        reset()
    }

    /** Жест отменён (система или ладонь): ничего не менять. */
    private fun abort() {
        when (act) {
            Act.Write -> dropWet()
            Act.Erase -> { for ((page, before) in erasedFrom) page.strokes = before; erasedFrom.clear(); dirty() }
            Act.Lasso -> loop.clear()
            Act.Move, Act.Resize -> { lifted = false; liftX = 0f; liftY = 0f; liftScale = 1f; dirty() }
            Act.None, Act.Ignore -> {}
        }
        reset()
    }

    private fun reset() {
        removeCallbacks(hold)
        act = Act.None; pointer = MotionEvent.INVALID_POINTER_ID; byFinger = false; page = null; pointCount = 0
        active = null; slow = null
        postInvalidateOnAnimation()
    }

    private companion object {
        const val SKY = 0xFF3EA9E8.toInt()
        /** Запас записанного листа за краем экрана, доля экрана. */
        const val MARGIN = .3f
        /** Высота места «Новый лист», единицы листа. */
        const val ADD = 120f
        const val PDF_PIXELS = 2_000
        const val HOLD_MS = 550L
        const val TAP_MS = 280L
        const val OVERLAP_MS = 100L
        const val SETTLE_MS = 900L
        const val FRESH = 80
        const val LIMIT = 10_000_000
    }
}
