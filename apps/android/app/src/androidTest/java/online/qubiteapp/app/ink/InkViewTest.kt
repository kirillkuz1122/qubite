package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.view.Mark
import online.qubiteapp.app.ink.view.Typing
import online.qubiteapp.app.ink.view.mark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Холст целиком: настоящий экран, стилус и пальцы, фоновые плитки. */
@RunWith(AndroidJUnit4::class)
class InkViewTest {
    private val app = ApplicationProvider.getApplicationContext<QubiteApp>()
    private val tools = InstrumentationRegistry.getInstrumentation()
    private val settings = InkSettings.of(app)

    @Before fun start() {
        settings.tool = Tool.Write; settings.pen = PenKind.Pen; settings.fingerDraws = false; settings.penSeen = true
        settings.darkPaper = false; settings.paint(InkStroke.INK_COLOR)
    }

    private inner class Desk(val scenario: ActivityScenario<EditorActivity>) {
        private var clock = SystemClock.uptimeMillis()
        fun <T> on(use: (EditorActivity) -> T): T { var out: T? = null; scenario.onActivity { out = use(it) }; @Suppress("UNCHECKED_CAST") return out as T }
        val items: List<InkItem> get() = on { it.doc.pages[0].items }
        val width = on { it.view.width }; val height = on { it.view.height }
        fun pause(ms: Long) { clock += ms; tools.waitForIdleSync(); SystemClock.sleep(ms) }
        fun until(what: String, limit: Long = 8_000, ok: () -> Boolean) { val end = SystemClock.uptimeMillis() + limit; while (!ok()) { if (SystemClock.uptimeMillis() > end) throw AssertionError("не дождались: $what"); SystemClock.sleep(30) } }

        fun touch(action: Int, at: List<Pair<Float, Float>>, type: Int, index: Int = 0) {
            clock += 8
            val props = Array(at.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = type } }
            val coords = Array(at.size) { i -> MotionEvent.PointerCoords().apply { x = at[i].first; y = at[i].second; pressure = .6f; size = 1f } }
            val e = MotionEvent.obtain(clock, clock, action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), at.size, props, coords, 0, 0, 1f, 1f, 0, 0,
                if (type == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
            on { it.view.dispatchTouchEvent(e) }
            e.recycle()
        }
        /** Линия стилусом; [hold] — сколько подержать в конце, мс. */
        fun pen(points: List<Pair<Float, Float>>, hold: Long = 0) {
            touch(MotionEvent.ACTION_DOWN, listOf(points.first()), MotionEvent.TOOL_TYPE_STYLUS)
            for (p in points.drop(1)) touch(MotionEvent.ACTION_MOVE, listOf(p), MotionEvent.TOOL_TYPE_STYLUS)
            if (hold > 0) pause(hold)
            touch(MotionEvent.ACTION_UP, listOf(points.last()), MotionEvent.TOOL_TYPE_STYLUS)
            tools.waitForIdleSync()
        }
        /** Несколько пальцев вокруг точки: размах меняется от [from] до [to]. */
        fun fingers(count: Int, cx: Float, cy: Float, from: Float, to: Float) {
            clock += 1_000 // ладонь после пера не считается пальцем
            fun at(r: Float) = List(count) { i -> val a = 2 * PI.toFloat() * i / count + .3f; (cx + r * cos(a)) to (cy + r * sin(a)) }
            touch(MotionEvent.ACTION_DOWN, at(from).take(1), MotionEvent.TOOL_TYPE_FINGER)
            for (n in 2..count) touch(MotionEvent.ACTION_POINTER_DOWN, at(from).take(n), MotionEvent.TOOL_TYPE_FINGER, n - 1)
            for (i in 1..12) touch(MotionEvent.ACTION_MOVE, at(from + (to - from) * i / 12), MotionEvent.TOOL_TYPE_FINGER)
            for (n in count downTo 2) touch(MotionEvent.ACTION_POINTER_UP, at(to).take(n), MotionEvent.TOOL_TYPE_FINGER, n - 1)
            touch(MotionEvent.ACTION_UP, at(to).take(1), MotionEvent.TOOL_TYPE_FINGER)
            tools.waitForIdleSync()
        }
        fun shot(name: String) {
            pause(700)
            val picture = tools.uiAutomation.takeScreenshot() ?: return
            File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun open(items: List<InkItem>, canvas: Boolean = true, use: Desk.() -> Unit) {
        val store = InkStore.of(app)
        val book = store.create("Проверка", canvas, Paper.Grid)
        store.save(book.id, book.pages[0].id, Content(items))
        ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, book.id)).use { scenario ->
            Desk(scenario).run { until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }; pause(600); use() }
        }
        store.forget(book.id)
    }

    private fun stroke(points: List<Pair<Float, Float>>) = InkStroke(PenKind.Pen, 0, 3.2f, FloatArray(points.size * 4) { val p = points[it / 4]; when (it % 4) { 0 -> p.first; 1 -> p.second; 2 -> .5f; else -> it / 4 * 6f } })
    private fun circle(cx: Float, cy: Float, r: Float, turns: Float = 1f, n: Int = 80) = List(n + 1) { val a = it * 2 * PI.toFloat() * turns / n; (cx + r * cos(a)) to (cy + r * sin(a)) }

    @Test fun penLeavesSmoothInkWithTheHandBeside() = open(emptyList()) {
        val y = height / 2f
        pen(List(120) { (200f + it * 6) to (y + 40 * sin(it / 9f)) })
        shot("t1-liniya")
        val ink = items.single() as InkStroke
        assertEquals(ink.count * 2, checkNotNull(ink.raw).size)
        assertTrue("слой и время записаны", ink.place.born > 0)
        // Линия доходит до места, где подняли перо.
        val raw = checkNotNull(ink.raw)
        assertEquals(raw[raw.size - 2], ink.x(ink.count - 1), .2f); assertEquals(raw[raw.size - 1], ink.y(ink.count - 1), .2f)
        assertNotNull(on { it.view.lastStroke })
        on { it.doc.undo() }
        assertTrue(items.isEmpty())
    }

    /** Выделил, сжал три пальца — скопировалось; развёл в другом месте — вставилось туда. */
    @Test fun pinchCopiesAndSpreadPastes() = open(List(3) { i -> stroke(List(20) { (100f + it * 4) to (100f + i * 20f + 6 * sin(it / 2f)) }) }) {
        settings.tool = Tool.Lasso
        pen(circle(width / 2f, height / 2f, minOf(width, height) * .45f))
        assertEquals(3, on { it.view.selection?.items?.size })
        shot("t2-vydeleno")
        val was = items.box()!!
        fingers(3, width * .5f, height * .5f, 300f, 120f)
        assertEquals("щипок только копирует", 3, items.size)
        fingers(3, width * .25f, height * .7f, 110f, 300f)
        assertEquals(6, items.size)
        shot("t2-vstavleno")
        val pasted = items.drop(3).box()!!
        assertEquals(was.width, pasted.width, .1f)
        assertTrue("вставилось рядом со старым", hypot(pasted.cx - was.cx, pasted.cy - was.cy) > 50f)
        on { it.doc.undo() }
        assertEquals(3, items.size)
        // Двумя пальцами — по-прежнему масштаб, а не копия.
        fingers(2, width * .5f, height * .5f, 150f, 300f)
        assertEquals(3, items.size)
    }

    @Test fun fillStaysInsideTheShape() = open(listOf(stroke(circle(300f, 300f, 120f, .995f)), stroke(List(30) { (700f + it * 5) to 300f }))) {
        settings.tool = Tool.Fill; settings.paint(0xFF2E93D1.toInt())
        // Черновик открывается так, что нарисованное посередине: центр круга считаем от общей рамки.
        val box = items.box()!!
        val zoom = minOf(on { it.view.resources.displayMetrics.density } * .8f, (width - 64 * on { it.view.resources.displayMetrics.density }) / box.width)
        val x = width / 2f + (300f - box.cx) * zoom
        pen(listOf(x to height / 2f + 20f, x to height / 2f + 20f))
        until("заливка") { items.size == 3 }
        shot("t3-zalivka")
        val area = items.last() as Area
        assertEquals(240f, area.bounds.width, 12f)
        assertTrue(abs(area.bounds.cx - 300f) < 8f && abs(area.bounds.cy - 300f) < 8f)
        settings.paint(0xFFC33F38.toInt())
        pen(listOf(x to height / 2f + 20f, x to height / 2f + 20f))
        until("перекраска") { (items.last() as Area).color == 0xFFC33F38.toInt() }
        assertEquals(3, items.size)
    }

    @Test fun circledAndHeldBecomesSelected() = open(List(4) { i -> stroke(List(20) { (300f + it * 3) to (300f + i * 16f) }) }) {
        pen(circle(width / 2f, height / 2f, minOf(width, height) * .4f), hold = 900)
        assertEquals(4, on { it.view.selection?.items?.size })
        assertEquals("сама обводка на лист не попала", 4, items.size)
        shot("t4-obvel")
        on { it.view.keepOutline() }
        assertEquals(5, items.size)
        assertTrue((items.last() as InkStroke).shape)
    }

    /** Черновик на 3000 штрихов: движение и щипки не ждут рисования. */
    @Test fun heavyDraftMovesSmoothly() = open(List(3_000) { i ->
        val x = i % 60 * 90f; val y = i / 60 * 70f
        stroke(List(60) { (x + it * 1.1f + 8 * cos(it * .7f + i)) to (y + 14 * sin(it * .6f + i)) })
    }) {
        pause(2_500); shot("t5-tyazhelyi")
        val work = ArrayList<Long>(); val total = ArrayList<Long>()
        val thread = HandlerThread("frames").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
            synchronized(work) {
                // Главный поток: касания, раскладка и запись кадра. Видеокарты у эмулятора нет, её время не показатель.
                work += (m.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) + m.getMetric(FrameMetrics.ANIMATION_DURATION) + m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) + m.getMetric(FrameMetrics.DRAW_DURATION) + m.getMetric(FrameMetrics.SYNC_DURATION)) / 1_000
                total += m.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000
            }
        }
        on { it.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }
        val done = CountDownLatch(1)
        val start = SystemClock.uptimeMillis() + 2_000
        var frame = 0
        lateinit var step: Choreographer.FrameCallback
        // Резкие щипки туда-сюда вместе с движением, по событию на кадр.
        fun hand(activity: EditorActivity, action: Int, n: Int) {
            val r = 260f + 200f * sin(frame * .16f); val cx = width / 2f + 300f * sin(frame * .05f); val cy = height / 2f + 200f * cos(frame * .07f)
            val at = listOf(cx - r to cy, cx + r to cy).take(n)
            val e = MotionEvent.obtain(start, start + frame * 16L, action, n, Array(n) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } },
                Array(n) { i -> MotionEvent.PointerCoords().apply { x = at[i].first; y = at[i].second; pressure = .6f; size = 1f } }, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            activity.view.dispatchTouchEvent(e); e.recycle()
        }
        on { activity ->
            hand(activity, MotionEvent.ACTION_DOWN, 1)
            hand(activity, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            step = Choreographer.FrameCallback {
                frame++
                if (frame < 240) { hand(activity, MotionEvent.ACTION_MOVE, 2); Choreographer.getInstance().postFrameCallback(step) }
                else { hand(activity, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2); hand(activity, MotionEvent.ACTION_UP, 1); done.countDown() }
            }
            Choreographer.getInstance().postFrameCallback(step)
        }
        assertTrue(done.await(60, TimeUnit.SECONDS))
        pause(500); on { it.window.removeOnFrameMetricsAvailableListener(listener) }
        shot("t5-posle")
        val sorted = synchronized(work) { work.sorted() }; val all = synchronized(work) { total.sorted() }
        val report = "кадров ${sorted.size}; главный поток: середина ${sorted[sorted.size / 2]} мкс, 95% ${sorted[sorted.size * 95 / 100]} мкс, худший ${sorted.last()} мкс; весь кадр: середина ${all[all.size / 2]} мкс, 95% ${all[all.size * 95 / 100]} мкс"
        Log.i("QubiteSpeed", report)
        File(app.getExternalFilesDir("shots"), "speed.txt").writeText(report + "\n")
        // На эмуляторе без видеокарты её работу делают те же ядра, поэтому строго судим только середину.
        assertTrue(report, sorted[sorted.size / 2] < 12_000)
    }

    /** Напечатал, поправил, стёр: на листе всегда последнее, и каждый раз один шаг отмены. */
    @Test fun typedTextLivesOnTheSheet() = open(emptyList()) {
        settings.tool = Tool.Text
        var typing: Typing? = null
        on { it.view.onText = { t -> typing = t } }
        pen(listOf(width * .3f to height * .4f, width * .3f to height * .4f))
        val first = checkNotNull(typing)
        on { it.view.typed(first, "# Закон Ома\n**U = I·R**, обычный текст, который не помещается в одну строку и переносится", 24f, 0, false) }
        val text = items.single() as TextBox
        assertTrue("перенёсся: ${text.frame}", text.frame.height > 24f * 3 && text.frame.width <= 521f)
        shot("t7-tekst")
        pen(listOf(width * .32f to height * .41f, width * .32f to height * .41f))
        val second = checkNotNull(typing)
        assertEquals("правят тот же текст", text.id, second.item?.id)
        on { it.view.typed(second, "Коротко", 24f, 0, true) }
        assertEquals("Коротко", (items.single() as TextBox).text)
        // Закрыли второй раз — ничего не меняется.
        on { it.view.typed(second, "поздно", 24f, 0, true) }
        assertEquals("Коротко", (items.single() as TextBox).text)
        on { it.doc.undo() }
        assertEquals(text.text, (items.single() as TextBox).text)
    }

    /** Проверка ложится отдельным слоем, повторная — заменяет прошлую. */
    @Test fun checkMarksComeOnTheirOwnLayer() = open(listOf(stroke(List(40) { (120f + it * 5) to 200f }), stroke(List(40) { (120f + it * 5) to 280f }))) {
        val page = on { it.doc.pages[0] }
        val marks = listOf(Mark(Box(120f, 180f, 320f, 220f), true, ""), Mark(Box(120f, 260f, 320f, 300f), false, "2·9,8·12 = 235,2, а не 245,2"))
        on { it.view.mark(page, marks) }
        shot("t8-proverka")
        assertEquals(listOf("Слой 1", "Проверка"), on { page.content!!.layers.map { it.name } })
        assertEquals(2 + 1 + 2, items.size)
        on { it.view.mark(page, marks.take(1)) }
        assertEquals(2 + 1, items.size)
        assertEquals(2, on { page.content!!.layers.size })
        assertTrue("пометки не мешают писать", on { page.layer } == 0)
    }

    /** Прописи: написанное в клетке становится буквой, лист образцов для чтения собирается. */
    @Test fun copybookTeachesTheHand() {
        val id = MyHand.openBook(app); val store = InkStore.of(app)
        try {
            assertEquals("второй раз — та же тетрадь", id, MyHand.openBook(app))
            assertEquals(0, MyHand.known(app)); assertNull(MyHand.sheet(app))
            val page = store[id]!!.pages[0]; val content = store.content(id, page.id)!!
            assertEquals("hand:0", content.style.template)
            val cells = Copybook.cells(0).filter { it.text == "д" }
            val letters = cells.map { cell -> stroke(circle(cell.box.cx, cell.box.cy, 18f, .95f, 30)) }
            store.save(id, page.id, content.with(letters))
            assertEquals(cells.size, MyHand.glyphs(app).getValue("д").size)
            assertTrue("на строке", MyHand.glyphs(app).getValue("д").all { g -> g.strokes.box()!!.bottom < 10f && abs(g.strokes.box()!!.left) < 1f })
            assertTrue((MyHand.sheet(app)?.size ?: 0) > 1_000)
            ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, id)).use { scenario -> Desk(scenario).run { pause(1_500); shot("t9-propisi") } }
        } finally { store.forget(id) }
    }

    /** Унёс на другой лист — предмет теперь там, и это один шаг отмены. */
    @Test fun dragMovesBetweenPages() = open(listOf(stroke(List(30) { (400f + it * 6) to 1300f })), canvas = false) {
        on { it.doc.addPage(paper = Paper.Grid) }
        on { it.view.showPage(1) }; pause(300)
        val scale = on { minOf((it.view.width - 32 * it.view.resources.displayMetrics.density) / 1000f, 900 * it.view.resources.displayMetrics.density / 1000f) }
        // Низ первого листа чуть выше второго: подвинем вид пальцем вниз.
        fingers(1, width / 2f, height / 2f, 0f, 0f)
        val top = on { it.view.topInset } + 16 * on { it.view.resources.displayMetrics.density }
        val dy = 400f
        touchDrag(width / 2f, height / 2f, 0f, dy)
        val y = top + dy - (1414f + 36f - 1300f) * scale; val x = width / 2f + (487f - 500f) * scale
        settings.tool = Tool.Lasso
        pen(circle(x, y, 130f * scale))
        assertEquals(1, on { it.view.selection?.items?.size })
        pen(List(20) { x to (y + it * 18f * scale) })
        assertEquals(0, items.size)
        assertEquals(1, on { it.doc.pages[1].items.size })
        shot("t6-perenos")
        on { it.doc.undo() }
        assertEquals(1, items.size); assertEquals(0, on { it.doc.pages[1].items.size })
    }

    private fun Desk.touchDrag(x: Float, y: Float, dx: Float, dy: Float) {
        pause(800)
        touch(MotionEvent.ACTION_DOWN, listOf(x to y), MotionEvent.TOOL_TYPE_FINGER)
        for (i in 1..20) touch(MotionEvent.ACTION_MOVE, listOf(x + dx * i / 20 to y + dy * i / 20), MotionEvent.TOOL_TYPE_FINGER)
        pause(300)
        touch(MotionEvent.ACTION_MOVE, listOf(x + dx to y + dy), MotionEvent.TOOL_TYPE_FINGER)
        touch(MotionEvent.ACTION_UP, listOf(x + dx to y + dy), MotionEvent.TOOL_TYPE_FINGER)
        pause(300)
    }
}
