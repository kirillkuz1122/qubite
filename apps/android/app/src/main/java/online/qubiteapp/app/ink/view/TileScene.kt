package online.qubiteapp.app.ink.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Process
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.model.Box

/** Лист и его место на общем полотне. */
class Placed(val shot: PageShot, val left: Float, val top: Float) {
    val box get() = Box(left, top, left + shot.info.width, top + shot.info.height)
}

/**
 * Всё, что надо показать, в один момент времени. [version] растёт с каждой правкой, [skip] — предметы, которые сейчас в руке или
 * ещё не написаны (повтор), [ghost] — показать бледно: при прослушивании урока это написанное позже.
 */
class Scenery(val version: Long, val pages: List<Placed>, val desk: Int, val edges: Boolean, val skip: Set<UUID>, val ghost: Set<UUID> = emptySet())

/** Куда смотрим: пиксель = единица × [scale] + сдвиг. [calm] — масштаб больше не меняется, можно рисовать начисто. */
class Look(val scale: Float, val tx: Float, val ty: Float, val width: Int, val height: Int, val calm: Boolean)

/**
 * Полотно плитками, как карта: штрихи рисуются в картинки 512×512 в фоновых потоках, а кадр только раскладывает готовые.
 * Поэтому движение и масштаб не зависят от того, сколько на листе нарисовано.
 *
 * Пока плиток нового масштаба нет, под ними видны растянутые прежние, а у черновика ещё ниже — грубая картинка всего
 * ([overview]). Правка перерисовывает только задетые плитки; старая картинка остаётся, пока не готова новая.
 */
class TileScene(private val files: (String) -> File?, private val ready: () -> Unit) {
    private class Cell(val i: Int, val j: Int) {
        var picture: Bitmap? = null
        /** Какая правка на картинке и какая нужна. */
        var version = -1L
        var need = 0L
        var busy = false
        val stale get() = !busy && version < need
    }
    private class Level(val scale: Float) {
        val cells = HashMap<Long, Cell>()
        /** Сторона плитки в единицах листа. */
        val side get() = SIZE / scale
        fun cell(i: Int, j: Int) = cells.getOrPut(key(i, j)) { Cell(i, j) }
        fun keep(near: Range) = cells.values.removeAll { cell -> (cell.picture == null || !near.has(cell.i, cell.j)).also { if (it) cell.picture?.recycle() } }
        fun drop() { cells.values.forEach { it.picture?.recycle(); it.picture = null }; cells.clear() }
    }
    private class Range(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        inline fun each(use: (Int, Int) -> Unit) { for (j in y0..y1) for (i in x0..x1) use(i, j) }
        fun grown(by: Int) = Range(x0 - by, y0 - by, x1 + by, y1 + by)
        fun has(i: Int, j: Int) = i in x0..x1 && j in y0..y1
    }

    private val lock = Any()
    private var scenery: Scenery? = null
    private var look: Look? = null
    /** Масштабы от старого к новому; последний — нынешний. */
    private val levels = ArrayList<Level>()
    private var overview: Level? = null
    private var overviewRange: Range? = null
    private var running = 0
    private var closed = false
    private val count = if (Runtime.getRuntime().availableProcessors() >= 6) 3 else 2
    private val pool = Executors.newFixedThreadPool(count) { job -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 1); job.run() }, "qubite-tiles") }
    private val painters = object : ThreadLocal<PagePainter>() { override fun initialValue() = PagePainter(files) }

    private val stretch = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paper = Paint()
    private val spot = Rect()

    /** Новое содержимое. [changed] — задетые места в единицах полотна; null — изменилось всё. */
    fun show(next: Scenery, changed: List<Box>?) {
        synchronized(lock) {
            scenery = next
            for (level in listOfNotNull(levels.lastOrNull(), overview)) for (cell in level.cells.values) {
                val side = level.side
                if (changed == null || changed.any { it.left < (cell.i + 1) * side && it.right > cell.i * side && it.top < (cell.j + 1) * side && it.bottom > cell.j * side }) cell.need = next.version
            }
            if (!next.edges) survey(next)
        }
        kick()
    }

    /** Грубая картинка всего черновика: при быстром отдалении видно сразу всё. Масштаб — степень двойки, чтобы не менялся от каждой линии. */
    private fun survey(next: Scenery) {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (page in next.pages) for (item in page.shot.content.items) { val box = item.bounds; if (box.right < Float.MAX_VALUE) { l = minOf(l, box.left); t = minOf(t, box.top); r = maxOf(r, box.right); b = maxOf(b, box.bottom) } }
        if (l > r) { overview?.drop(); overview = null; overviewRange = null; return }
        val scale = 2f.pow(floor(log2(OVERVIEW / maxOf(r - l, b - t, 1f)))).coerceIn(.0005f, .5f)
        if (overview?.scale != scale) { overview?.drop(); overview = Level(scale) }
        val side = SIZE / scale
        overviewRange = Range(floor(l / side).toInt(), floor(t / side).toInt(), floor(r / side).toInt(), floor(b / side).toInt())
    }

    fun draw(canvas: Canvas, next: Look) {
        synchronized(lock) {
            look = next
            val view = scenery ?: return
            val level = levelFor(next)
            val seen = range(level, next)
            var whole = true
            seen.each { i, j -> if (level.cell(i, j).picture == null) whole = false }
            if (whole) { while (levels.size > 1) levels.removeAt(0).drop() } else {
                backdrop(canvas, view, next)
                overview?.let { paint(canvas, it, next) }
                for (old in levels) if (old !== level) paint(canvas, old, next)
            }
            paint(canvas, level, next)
            tidy(level, seen)
        }
        kick()
    }

    private fun levelFor(next: Look): Level {
        val now = levels.lastOrNull()
        if (now != null) {
            val k = next.scale / now.scale
            if (k == 1f || (!next.calm && k in .58f..1.72f)) return now
            // Прежний масштаб остаётся подложкой, пока новый не готов: только то, что видно. Не успел показаться — не пригодится.
            now.keep(range(now, next))
            if (now.cells.isEmpty()) levels.removeAt(levels.lastIndex)
        }
        while (levels.size > 2) levels.removeAt(0).drop()
        return Level(next.scale).also { levels += it }
    }

    private fun range(level: Level, at: Look): Range {
        val side = level.side * at.scale
        return Range(floor(-at.tx / side).toInt(), floor(-at.ty / side).toInt(), floor((at.width - 1 - at.tx) / side).toInt(), floor((at.height - 1 - at.ty) / side).toInt())
    }

    /** Бумага и стол там, где плиток ещё нет. */
    private fun backdrop(canvas: Canvas, view: Scenery, at: Look) {
        canvas.drawColor(if (view.edges) view.desk else paperOf(view.pages.first()))
        if (view.edges) for (page in view.pages) {
            val box = page.box
            val top = box.top * at.scale + at.ty; val bottom = box.bottom * at.scale + at.ty
            if (bottom < 0 || top > at.height) continue
            paper.color = paperOf(page)
            canvas.drawRect(box.left * at.scale + at.tx, top, box.right * at.scale + at.tx, bottom, paper)
        }
    }
    private fun paperOf(page: Placed) = if (page.shot.dark && page.shot.info.pdfPage == null) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER

    private fun paint(canvas: Canvas, level: Level, at: Look) {
        val exact = level.scale == at.scale
        val range = range(level, at)
        fun put(cell: Cell) { cell.picture?.let { place(level, at, cell.i, cell.j); if (exact) canvas.drawBitmap(it, spot.left.toFloat(), spot.top.toFloat(), null) else canvas.drawBitmap(it, null, spot, stretch) } }
        // Издалека мелких плиток в кадре тысячи, а готовых среди них немного.
        if ((range.x1 - range.x0 + 1L) * (range.y1 - range.y0 + 1L) > level.cells.size) level.cells.values.forEach { if (range.has(it.i, it.j)) put(it) }
        else range.each { i, j -> level.cells[key(i, j)]?.let(::put) }
    }

    /** Место плитки на экране. Края соседних плиток считаются одинаково, поэтому щелей между ними нет. */
    private fun place(level: Level, at: Look, i: Int, j: Int) {
        val side = level.side * at.scale
        spot.set((i * side + at.tx).roundToInt(), (j * side + at.ty).roundToInt(), ((i + 1) * side + at.tx).roundToInt(), ((j + 1) * side + at.ty).roundToInt())
    }

    private fun tidy(level: Level, seen: Range) {
        if (level.cells.size <= MAX_CELLS) return
        val near = seen.grown(1)
        level.cells.values.removeAll { cell -> (!near.has(cell.i, cell.j) && !cell.busy).also { if (it) cell.picture?.recycle() } }
    }

    /**
     * Куда в видимых плитках ещё не попала правка [version] в месте [box]: там её пока рисует сам экран.
     * false — уже везде.
     */
    fun gaps(box: Box, version: Long, at: Look, use: (Rect) -> Unit): Boolean = synchronized(lock) {
        val level = levels.lastOrNull() ?: return false
        val side = level.side; val seen = range(level, at)
        var any = false
        for (j in maxOf(seen.y0, floor(box.top / side).toInt())..minOf(seen.y1, floor(box.bottom / side).toInt()))
            for (i in maxOf(seen.x0, floor(box.left / side).toInt())..minOf(seen.x1, floor(box.right / side).toInt())) {
                val cell = level.cells[key(i, j)]
                if (cell?.picture == null || cell.version < version) { any = true; place(level, at, i, j); use(spot) }
            }
        any
    }

    // ------------------------------------------------------------ фоновые потоки

    private class Job(val level: Level, val cell: Cell, val scenery: Scenery)

    private fun kick() = synchronized(lock) {
        while (!closed && running < count && next(take = false) != null) { running++; pool.execute(::work) }
    }

    private fun work() {
        while (true) {
            val job = synchronized(lock) { (if (closed) null else next(take = true)) ?: run { running--; null } } ?: return
            val picture = try { render(job) } catch (error: Throwable) {
                // Памяти не хватило или контур не построился: плитка останется прежней, приложение — живым.
                Log.e("QubiteInk", "плитка ${job.cell.i}:${job.cell.j}", error); null
            }
            synchronized(lock) {
                val cell = job.cell
                cell.busy = false
                if (picture == null) cell.version = job.scenery.version
                else if (closed || job.level.cells[key(cell.i, cell.j)] !== cell) picture.recycle()
                else { cell.picture?.recycle(); cell.picture = picture; cell.version = job.scenery.version }
            }
            ready()
        }
    }

    /** Самая нужная плитка: сначала задетые правкой на экране, потом пустые от середины экрана, потом запас по краям и общая картинка. */
    private fun next(take: Boolean): Job? {
        val at = look ?: return null; val view = scenery ?: return null; val level = levels.lastOrNull() ?: return null
        val seen = range(level, at)
        val cx = (at.width / 2f - at.tx) / (level.side * at.scale) - .5f; val cy = (at.height / 2f - at.ty) / (level.side * at.scale) - .5f
        var best: Cell? = null; var cost = Float.MAX_VALUE
        seen.grown(1).each { i, j ->
            val cell = level.cell(i, j)
            if (cell.stale) {
                var price = hypot(i - cx, j - cy)
                if (!seen.has(i, j)) price += 1_000f
                if (cell.picture != null) price -= 100f
                if (price < cost) { cost = price; best = cell }
            }
        }
        var from = level
        if (best == null && at.calm) overview?.let { whole ->
            from = whole
            overviewRange?.each { i, j -> val cell = whole.cell(i, j); if (best == null && cell.stale) best = cell }
        }
        return best?.let { if (take) it.busy = true; Job(from, it, view) }
    }

    private fun render(job: Job): Bitmap {
        val scale = job.level.scale; val side = job.level.side
        val left = job.cell.i * side; val top = job.cell.j * side
        val picture = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        picture.density = Bitmap.DENSITY_NONE
        val canvas = Canvas(picture); val painter = checkNotNull(painters.get())
        canvas.drawColor(job.scenery.desk)
        for (page in job.scenery.pages) {
            val area = Box(left - page.left, top - page.top, left - page.left + side, top - page.top + side)
            if (job.scenery.edges && !Box(0f, 0f, page.shot.info.width, page.shot.info.height).touches(area)) continue
            painter.page(canvas, page.shot, scale, (page.left - left) * scale, (page.top - top) * scale, area, job.scenery.edges, job.scenery.skip, job.scenery.ghost)
        }
        // В видеопамять — тоже здесь, а не в кадре. Не вышло — кадр загрузит сам.
        val ready = picture.copy(Bitmap.Config.HARDWARE, false) ?: return picture
        picture.recycle()
        return ready
    }

    /** Всё, что видно, нарисовано начисто. */
    val still: Boolean get() = synchronized(lock) { running == 0 && next(take = false) == null }

    fun close() = synchronized(lock) {
        closed = true
        levels.forEach { it.drop() }; levels.clear(); overview?.drop(); overview = null
        pool.shutdown()
    }

    private companion object {
        const val SIZE = 512
        /** Общая картинка черновика не больше этого, px. */
        const val OVERVIEW = 1536f
        /** По 1 МБ на плитку. */
        const val MAX_CELLS = 110
        fun key(i: Int, j: Int) = (i.toLong() shl 32) or (j.toLong() and 0xffffffffL)
    }
}
