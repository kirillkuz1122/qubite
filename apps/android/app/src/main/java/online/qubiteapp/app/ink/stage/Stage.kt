package online.qubiteapp.app.ink.stage

import android.graphics.Canvas
import android.graphics.Path
import kotlin.math.hypot
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.GraphPainter
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Schemes

/**
 * Сцена: всё, что программа делает на листе, появляется из-под стилуса ([Stylus]) — линия за линией, пока модель ещё пишет. Готовая
 * линия сразу ложится на лист настоящим штрихом, поэтому прервать можно в любой миг и ничего не потерять. Дело от [open] до [end] —
 * один шаг отмены, даже если человек тем временем писал сам.
 *
 * Человека сцена не держит: он пишет, где хочет, и лист за ним не дёргается; коснулся самого рисунка — остаток появляется сразу.
 */
class Stage(private val view: InkView) {
    /** [area] — рисунок, к которому относится предмет. */
    private class Job(val page: DocPage, val item: InkItem, val area: Box, val long: Float)

    private var act: InkDocument.Act? = null
    /** Дело ещё не кончено: очередь может опустеть и пополниться. */
    private var going = false
    private val queue = ArrayDeque<Job>()
    private var now: Job? = null
    /** Сколько мс живой руки ушло на [now]; меньше нуля — перо ещё летит к его началу. */
    private var spent = 0f
    private var fly = 0f
    private var from = 0f to 0f
    /** Нарисовано, но лист об этом ещё не знает: отдаём пачками, чтобы не перерисовывать плитки на каждую черту. */
    private val ready = ArrayList<Job>()
    private var given = 0L
    /** Стёртое: доля, на которую уже растаяло. */
    private val melting = ArrayList<Pair<DocPage, InkItem>>()
    private var melted = 0f
    /** Человек коснулся рисунка: дальше без показа. */
    private var hurry = false
    /** Лист едет за пером, пока человек сам за него не взялся. */
    private var follows = true

    private val stylus = Stylus(view.resources.displayMetrics.density)
    private val ripple = Ripple()
    private var speed = 1f
    private var last = 0L
    private var clock = 0f
    /** Где появится следующий рисунок и где рисуют сейчас. */
    private var next: Pair<DocPage, Box>? = null
    private var place: Pair<DocPage, Box>? = null
    /** На этом месте ещё нет ни одной линии: перо бродит и думает. */
    private var blank = true
    /** Остриё в единицах листа [on]. */
    private var on: DocPage? = null
    private var tip = 0f to 0f

    private val idle get() = now == null && queue.isEmpty()
    /** Здесь ещё рисуют. */
    val busy get() = act != null
    /** Человек отменил шаг посреди рисунка: остального он не ждёт. */
    val unwanted get() = act?.dead == true
    /** Куда смотрит остриё, px: за ним следит и Нейт. */
    val eye get() = if (busy && !stylus.gone) stylus.x to stylus.y else null

    // ------------------------------------------------------------ дело

    fun open() {
        if (busy) { rush(); close() }
        act = view.doc.act(); going = true; hurry = false; follows = true; blank = true
        // Перо приходит сверху справа — оттуда, где живёт Нейт.
        if (stylus.gone) { val dp = view.resources.displayMetrics.density; stylus.put(view.width - 60 * dp, 40 * dp) }
        wake()
    }
    /** Лист для этого дела — после [after], такой же. Отменят дело — уйдёт и он. */
    fun sheet(after: DocPage, paper: Paper): DocPage = checkNotNull(act).page(view.doc.pages.indexOf(after), paper)
    /** Следующее появится здесь; пока линий нет, перо бродит над этим местом. */
    fun aim(page: DocPage, area: Box) { next = page to area; if (idle) arrive(page, area); wake() }
    private fun arrive(page: DocPage, area: Box) {
        if (place?.first !== page || place?.second != area) { place = page to area; if (follows) view.follow(page, area) }
        blank = true
    }
    /** Нарисовать после того, что уже в очереди. */
    fun add(page: DocPage, items: List<InkItem>) {
        val area = next?.takeIf { it.first === page }?.second ?: return
        for (item in items) queue += Job(page, item, area, long(item))
        if (hurry) rush() else wake()
    }
    /** Убрать с листа своё, нарисованное раньше: тает на глазах. */
    fun take(page: DocPage, items: List<InkItem>) { if (act?.put(page, emptyList(), items.mapTo(HashSet()) { it.id }) == true) { melting += items.map { page to it }; melted = 0f; wake() } }
    /** Заменить свои линии на перекрашенные одной правкой. */
    fun paint(page: DocPage, old: List<InkItem>, next: List<InkItem>) { if (act?.put(page, next, old.mapTo(HashSet()) { it.id }) == true) wake() }
    /** Всё, что было в очереди, уже на листе. */
    val still get() = idle && ready.isEmpty()
    /** Больше ничего не будет: дорисовать, что есть, и уйти. */
    fun end() { going = false; wake() }
    /** Дорисовать всё, что известно, сразу. */
    fun rush() { hurry = true; val rest = ready + listOfNotNull(now) + queue; ready.clear(); queue.clear(); now = null; give(rest); wake() }
    /** Бросить: показанное остаётся, остального не будет. */
    fun drop() { queue.clear(); now = null; give(ready.toList()); ready.clear(); end() }
    private fun close() { act?.end(); act = null; going = false; place = null; next = null }

    /** Человек коснулся листа здесь. */
    fun touched(page: DocPage?, x: Float, y: Float) {
        if (!busy) return
        if (page != null && place?.let { (at, area) -> at === page && !blank && area.contains(x, y) } == true) rush() else follows = false
    }

    private fun wake() = view.postInvalidateOnAnimation()

    private fun give(jobs: List<Job>) {
        given = System.nanoTime(); val act = act ?: return
        for ((page, some) in jobs.groupBy { it.page }) { val items = some.map { it.item }; if (act.put(page, items)) view.laid(page, items) }
    }

    // ------------------------------------------------------------ ход времени

    /** Сколько мс рисовала бы это живая рука. */
    private fun long(item: InkItem): Float = when (item) {
        is InkStroke -> if (item.count > 1) item.time(item.count - 1).coerceIn(30f, 1_500f) else 40f
        is Area -> 200f
        is Scheme -> 260f + 210f * item.nodes.size
        is Table -> 300f + 190f * item.rows
        is Graph -> 1_700f
        else -> 240f
    }
    private fun start(item: InkItem): Pair<Float, Float> = when (item) {
        // Заливка растекается сама: перо остаётся там, где закончило контур.
        is Area -> tip
        else -> tipOf(item, 0f)
    }

    /** Остриё, когда готова доля [part]. */
    private fun tipOf(item: InkItem, part: Float): Pair<Float, Float> = when (item) {
        is InkStroke -> { val until = item.time(item.count - 1) * part; var i = 0; while (i < item.count - 1 && item.time(i + 1) <= until) i++; item.x(i) to item.y(i) }
        is Area -> tip
        is Scheme -> item.nodes[(part * item.nodes.size).toInt().coerceAtMost(item.nodes.lastIndex)].box.let { inside(item.frame, it.cx * item.frame.width, it.cy * item.frame.height) }
        is Graph -> GraphPainter.tip(item, part)?.let { (x, y) -> inside(item.frame, x, y) } ?: tip
        // Строка за строкой, слева направо.
        else -> { val b = item.bounds; val rows = if (item is Table) item.rows else maxOf(1, (b.height / 32f).toInt()); val at = (part * rows).coerceAtMost(rows - .001f); b.left + b.width * (at - at.toInt()) to b.top + b.height * (at.toInt() + .6f) / rows }
    }
    private fun inside(f: Frame, x: Float, y: Float) = f.cx - f.width / 2 + x to f.cy - f.height / 2 + y

    /** Зовётся в начале кадра, до плиток: готовое успевает попасть на лист. false — на сцене пусто. */
    fun advance(): Boolean {
        if (act == null && stylus.gone && ripple.gone && melting.isEmpty()) { last = 0; speed = 1f; return false }
        // Кадр бывает долгим: рисунок всё равно идёт по часам, но после паузы не перескакивает.
        val time = System.nanoTime(); val dt = if (last == 0L) 0f else ((time - last) / 1e6f).coerceAtMost(LONGEST_MS); last = time; clock += dt
        if (melting.isNotEmpty()) { melted += dt / MELT_MS; if (melted >= 1) melting.clear() }
        if (unwanted) { queue.clear(); ready.clear(); now = null }
        val left = (now?.let { it.long - spent } ?: 0f) + queue.sumOf { it.long + 45.0 }.toFloat()
        speed = Tempo.ease(speed, Tempo.speed(left, going), dt)
        var budget = dt * speed
        while (budget > 0) {
            val job = now ?: begin() ?: break
            val take = minOf(budget, job.long - spent); spent += take; budget -= take
            tip = if (spent < 0) { val part = 1 + spent / fly; val ease = part * part * (3 - 2 * part); val (x, y) = start(job.item); from.first + (x - from.first) * ease to from.second + (y - from.second) * ease }
                else tipOf(job.item, (spent / job.long).coerceIn(0f, 1f))
            if (spent >= job.long - .01f) { ready += job; now = null }
        }
        // Ластик ещё на листе: чужая правка подождёт, а на экране линия уже есть.
        if (ready.isNotEmpty() && !view.doc.hold && (time - given > GIVE_NS || idle)) { give(ready.toList()); ready.clear() }
        if (act != null && !going && idle && ready.isEmpty()) close()
        ripple.step(going && idle && !hurry && !unwanted, dt)
        if (going && idle) place?.let { (page, area) ->
            // Пока он думает, перо бродит над местом рисунка; между линиями — ждёт у последней.
            if (blank) { val (a, b) = Stylus.wander(clock); on = page; tip = area.cx + a * minOf(150f, area.width * .2f) to area.top + minOf(170f, area.height / 2) + b * 70f }
        }
        on?.let { page -> val (x, y) = view.toScreen(page, tip.first, tip.second); stylus.move(x, y, down = spent > 0 && now != null && now?.item !is Area, here = !hurry && !unwanted && (going || !idle), dt, loose = speed > 5) }
        return true
    }

    /** Взять следующее из очереди: перо летит к его началу. */
    private fun begin(): Job? {
        val job = queue.removeFirstOrNull() ?: return null; now = job
        if (place?.first !== job.page || place?.second != job.area) arrive(job.page, job.area)
        blank = false; val goal = start(job.item)
        // На другом листе — сразу к началу: лететь через весь экран незачем, стилус сам его догонит.
        from = if (on === job.page) tip else goal
        fly = if (on !== job.page) 160f else if (job.item is Area) 1f else (hypot(goal.first - tip.first, goal.second - tip.second) / 2.6f).coerceIn(1f, 190f)
        spent = -fly; on = job.page
        // Длинное письмо уходит за край экрана: лист едет следом.
        if (follows && job.item is InkStroke) view.follow(job.page, job.item.bounds.grown(40f))
        return job
    }

    // ------------------------------------------------------------ кадр

    /** Недорисованное и волны под пером. */
    fun draw(canvas: Canvas) {
        place?.takeIf { !ripple.gone }?.let { (page, area) -> view.onPaper(canvas, page) { ripple.draw(canvas, area, tip.first, tip.second, clock, if (blank) 330f else 150f, view.isDark(page)) } }
        if (melting.isNotEmpty()) canvas.saveLayerAlpha(null, (255 * (1 - melted)).toInt().coerceIn(0, 255)).let { saved -> for ((page, item) in melting) view.onPaper(canvas, page) { view.painter.draw(canvas, item, view.scale, view.isDark(page)) }; canvas.restoreToCount(saved) }
        for (job in ready) view.onPaper(canvas, job.page) { view.painter.draw(canvas, job.item, view.scale, view.isDark(job.page)) }
        now?.takeIf { spent > 0 }?.let { job -> view.onPaper(canvas, job.page) { part(canvas, job.item, (spent / job.long).coerceIn(0f, 1f), view.isDark(job.page)) } }
    }
    /** Стилус — поверх всего остального. */
    fun drawPen(canvas: Canvas) = stylus.draw(canvas)

    private fun part(canvas: Canvas, item: InkItem, part: Float, dark: Boolean) {
        val scale = view.scale; val b = item.bounds; val saved = canvas.save()
        when (item) {
            is InkStroke -> view.painter.draw(canvas, Timeline.begun(item, part), scale, dark)
            is Scheme -> { framed(canvas, item.frame); Schemes.draw(canvas, item, scale, dark) { i -> part * (item.nodes.size + 1.4f) - i } }
            is Graph -> { framed(canvas, item.frame); GraphPainter.draw(canvas, item, scale, dark, part) }
            // От пера во все стороны, как капля.
            is Area -> { val (x, y) = tip; val far = listOf(b.left to b.top, b.right to b.top, b.left to b.bottom, b.right to b.bottom).maxOf { (a, c) -> hypot(a - x, c - y) }; canvas.clipPath(Path().apply { addCircle(x, y, far * part * (2 - part), Path.Direction.CW) }); view.painter.draw(canvas, item, scale, dark) }
            is Table -> { canvas.clipRect(b.left - 4, b.top - 4, b.right + 4, b.top + (b.height + 4) * part); view.painter.draw(canvas, item, scale, dark) }
            // Готовые строки целиком, а та, что пишется, — до острия.
            else -> { val (x, y) = tip; val rows = maxOf(1, (b.height / 32f).toInt()); val row = ((y - b.top) / b.height * rows).toInt()
                canvas.clipPath(Path().apply { addRect(b.left - 8, b.top - 8, b.right + 8, b.top + b.height * row / rows, Path.Direction.CW); addRect(b.left - 8, b.top + b.height * row / rows - 8, x, b.top + b.height * (row + 1) / rows + 8, Path.Direction.CW) })
                view.painter.draw(canvas, item, scale, dark) }
        }
        canvas.restoreToCount(saved)
    }
    private fun framed(canvas: Canvas, f: Frame) { canvas.translate(f.cx, f.cy); canvas.rotate(Math.toDegrees(f.angle.toDouble()).toFloat()); canvas.translate(-f.width / 2, -f.height / 2) }

    private companion object { const val GIVE_NS = 180_000_000L; const val LONGEST_MS = 250f; const val MELT_MS = 320f }
}
