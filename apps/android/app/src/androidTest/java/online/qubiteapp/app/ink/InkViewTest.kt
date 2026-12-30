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
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Stamps
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.model.tight
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.view.InkClipboard
import online.qubiteapp.app.ink.view.Mark
import online.qubiteapp.app.ink.view.Pictures
import online.qubiteapp.app.ink.view.Typing
import online.qubiteapp.app.ink.view.copyOut
import online.qubiteapp.app.ink.view.crop
import online.qubiteapp.app.ink.view.insertCard
import online.qubiteapp.app.ink.view.insertItems
import online.qubiteapp.app.ink.view.insertPicture
import online.qubiteapp.app.ink.view.insertTable
import online.qubiteapp.app.ink.view.mark
import online.qubiteapp.app.ink.view.retable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Холст целиком: настоящий экран, стилус и пальцы, фоновые плитки. */
@RunWith(AndroidJUnit4::class)
class InkViewTest : TabletTest() {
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

    /** Планшет сам забирает касание, когда три пальца легли почти разом. Чего хотели, лист не знает — и ничего не трогает. */
    @Test fun pinchTakenByTheTabletChangesNothing() = open(List(3) { i -> stroke(List(20) { (100f + it * 4) to (100f + i * 20f + 6 * sin(it / 2f)) }) }) {
        settings.tool = Tool.Lasso
        pen(circle(width / 2f, height / 2f, minOf(width, height) * .45f)); assertEquals(3, on { it.view.selection?.items?.size })
        fingers(3, width * .5f, height * .5f, 260f, 80f); val copied = on { InkClipboard.items }; assertEquals(3, copied.size)
        for (r in listOf(90f, 320f)) { stolen(width * .3f, height * .7f, r); assertEquals("само ничего не вставилось", 3, items.size); assertTrue("и не скопировалось", on { InkClipboard.items === copied }) }
    }

    /** Перо висит над экраном — рука с ним рядом, но три пальца всё равно вставляют; ладонь, которая просто легла, — нет. */
    @Test fun spreadPastesUnderTheHoveringPen() = open(listOf(stroke(List(20) { (100f + it * 4) to (100f + 6 * sin(it / 2f)) }))) {
        settings.tool = Tool.Lasso
        pen(circle(width / 2f, height / 2f, minOf(width, height) * .45f))
        on { it.view.copyOut(); it.view.select(null) }
        assertNotNull("после копирования — кнопка", see("Вставить"))
        val before = on { it.view.scale }
        hover(width * .8f, height * .4f)
        fingers(3, width * .3f, height * .6f, 110f, 280f, after = 20)
        assertEquals("вставилось с первого раза", 2, items.size)
        hover(width * .8f, height * .4f)
        fingers(3, width * .3f, height * .3f, 200f, 225f, after = 20)
        assertEquals("ладонь", 2, items.size)
        fingers(3, width * .6f, height * .3f, 60f, 90f)
        assertEquals("без пера хватает и малого движения", 3, items.size)
        assertEquals("лист не сдвинулся", before, on { it.view.scale }, .001f)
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
        // На медленном эмуляторе между двумя точками проходит и полсекунды, и перо «замирает» посреди круга. Тогда — ещё раз.
        for (i in 1..4) {
            pen(circle(width / 2f, height / 2f, minOf(width, height) * .4f), hold = 900)
            if (on { it.view.selection } != null) break
            on { it.doc.undo() }
        }
        assertEquals(4, on { it.view.selection?.items?.size })
        assertEquals("сама обводка на лист не попала", 4, items.size)
        shot("t4-obvel")
        on { it.view.keepOutline() }
        assertEquals(5, items.size)
        assertTrue((items.last() as InkStroke).shape)
    }

    /** Черновик на 3000 штрихов: движение и щипки не ждут рисования. Чужая нагрузка на сервере проверок только замедляет, поэтому судим по лучшему из трёх заходов. */
    @Test fun heavyDraftMovesSmoothly() = open(List(3_000) { i ->
        val x = i % 60 * 90f; val y = i / 60 * 70f
        stroke(List(60) { (x + it * 1.1f + 8 * cos(it * .7f + i)) to (y + 14 * sin(it * .6f + i)) })
    }) {
        pause(2_500); shot("t5-tyazhelyi")
        val tries = ArrayList<Pair<Long, String>>()
        while (tries.size < 3 && tries.none { it.first < 12_000 }) tries += speed()
        shot("t5-posle")
        val (middle, report) = tries.minBy { it.first }
        File(app.getExternalFilesDir("shots"), "speed.txt").writeText(report + "\n")
        // На эмуляторе без видеокарты её работу делают те же ядра, поэтому строго судим только середину.
        assertTrue(report, middle < 12_000)
    }

    /** Двигать и щипать лист четыре секунды; ответ — сколько микросекунд главный поток тратит на средний кадр, и подробности. */
    private fun Desk.speed(): Pair<Long, String> {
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
        pause(500); on { it.window.removeOnFrameMetricsAvailableListener(listener) }; thread.quitSafely()
        val sorted = synchronized(work) { work.sorted() }; val all = synchronized(work) { total.sorted() }
        val report = "кадров ${sorted.size}; главный поток: середина ${sorted[sorted.size / 2]} мкс, 95% ${sorted[sorted.size * 95 / 100]} мкс, худший ${sorted.last()} мкс; весь кадр: середина ${all[all.size / 2]} мкс, 95% ${all[all.size * 95 / 100]} мкс"
        Log.i("QubiteSpeed", report)
        return sorted[sorted.size / 2] to report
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

    /** Прописи: написанное в клетке становится буквой, которой планшет пишет сам. */
    @Test fun copybookTeachesTheHand() {
        val id = MyHand.openBook(app); val store = InkStore.of(app)
        try {
            assertEquals("второй раз — та же тетрадь", id, MyHand.openBook(app))
            assertEquals(0, MyHand.known(app)); assertEquals("", MyHand.draft(app, listOf(stroke(circle(100f, 100f, 18f)))))
            val page = store[id]!!.pages[0]; val content = store.content(id, page.id)!!
            assertEquals("hand:0", content.style.template)
            val cells = Copybook.cells(0).filter { it.text == "д" }
            store.save(id, page.id, content.with(cells.map { cell -> stroke(circle(cell.box.cx, cell.box.cy, 18f, .95f, 30)) }))
            val known = MyHand.hand(app)['д']
            assertEquals(cells.size, known.size); assertEquals(1, MyHand.known(app))
            assertTrue("на строке, в высотах строчной", known.all { p -> p.strokes[0].tight.let { it.bottom < .2f && it.height in 1f..1.4f } })
            ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, id)).use { scenario -> Desk(scenario).run { pause(1_500); shot("t9-propisi") } }
        } finally { store.forget(id) }
    }

    /** Буквы — движение руки, а не картинки: программа ведёт их любым пером, какое выбрали, и пример это сразу показывает. */
    @Test fun handWritesWithTheChosenPen() {
        val book = MyHand.openBook(app); val store = InkStore.of(app)
        try {
            val page = store[book]!!.pages[0]; val content = store.content(book, page.id)!!
            // Выдуманный почерк: у каждой буквы своя завитушка в высоту строчной.
            store.save(book, page.id, content.with(Copybook.cells(0).map { cell ->
                val n = cell.text[0].code; stroke(List(50) { i -> val a = i / 49f * 6f; (cell.box.cx + 13 * cos(a * (1 + n % 3)) + a) to (cell.base - 17 + 17 * sin(a + n)) })
            }))
            assertTrue("знает ${MyHand.known(app)} букв", MyHand.known(app) >= 33)
            settings.nib(null); settings.scribeSmooth = 0f; settings.scribePress = 1f; settings.scribeManner = Manner.Alive
            open(emptyList(), canvas = false) {
                press("Вставить"); press("Моим почерком"); type("Текст", "Сила упругости растёт вместе с удлинением", top = true)
                assertNotNull(see("Пример вашим почерком: Сила упругости растёт вместе с удлинением")); assertNotNull("пока пером, что в руке", see("Ручка, как в жизни")); shot("t9-pocherk")
                press("Буквы, перо и линия"); until("перья и цвета выехали на вид") { count("Голубой") > 1 }
                press("Перо", top = true); press("Голубой", top = true); assertNotNull(see("Перо, как в жизни")); shot("t9-pocherk-pero")
                press("Написать"); until("написано") { items.size > 20 }
                val ink = items.filterIsInstance<InkStroke>()
                assertTrue(ink.all { it.pen == PenKind.Fountain && it.color == InkSettings.PALETTE[2] && it.size == settings.size(PenKind.Fountain) })
                assertTrue("движение осталось при штрихах", ink.all { it.raw != null })
                assertEquals("перо в руке прежнее", PenKind.Pen, settings.pen); shot("t9-pocherk-list")
            }
        } finally { settings.nib(null); store.forget(book) }
    }

    /** Калькулятор: «2+3=» — ответ дописался сам, стёрли знак — ушёл вместе с ним, отменили — вернулись оба. */
    @Test fun sumsAreAnsweredOnTheSheet() = open(emptyList(), canvas = false) {
        settings.counts = true; val high = 90f; var x = width * .3f; val y = height * .5f
        fun sign(wide: Float, vararg lines: List<Pair<Float, Float>>) {
            for (line in lines) pen(line.zipWithNext().flatMap { (a, b) -> List(6) { k -> x + (a.first + (b.first - a.first) * k / 6) * high to y + (a.second + (b.second - a.second) * k / 6) * high } } + (x + line.last().first * high to y + line.last().second * high))
            x += (wide + .25f) * high
        }
        sign(.55f, listOf(0f to -.8f, .15f to -.97f, .35f to -.97f, .5f to -.8f, .4f to -.5f, 0f to 0f, .55f to 0f))
        sign(.5f, listOf(0f to -.45f, .5f to -.45f), listOf(.25f to -.7f, .25f to -.2f))
        sign(.5f, listOf(0f to -.95f, .3f to -1f, .45f to -.8f, .15f to -.55f, .48f to -.3f, .3f to 0f, 0f to -.08f))
        val body = items.size; val from = x
        sign(.55f, listOf(0f to -.6f, .55f to -.6f), listOf(0f to -.33f, .55f to -.33f))
        until("ответ на листе") { items.any { it.place.by == By.Machine } }
        val answer = items.filter { it.place.by == By.Machine }; assertEquals("5", (answer.single() as TextBox).text); shot("t21-schet")
        assertTrue("сразу за «=», на той же строке", on { (answer[0].bounds.left - it.view.ux(it.doc.pages[0], 0f)) * it.view.scale } > x - high * .4f)
        // Своим почерком он пишет дальше — ответ никуда не лезет; стёрли «=» — исчез.
        settings.tool = Tool.Erase; pen(line(from + 10, y - high * .8f, from + 30, y))
        until("ответ ушёл") { items.none { it.place.by == By.Machine } }; assertTrue(items.size <= body + 1)
        on { it.doc.undo() }; assertEquals("отмена вернула и знак, и ответ", body + 3, items.size)
        // Справа от «=» уже напечатано: ответ поверх чужих букв не ложится.
        on { s ->
            val page = s.doc.pages[0]; val k = high / s.view.scale
            s.doc.edit(page, page.items.take(body) + TextBox("12", k * .9f, InkStroke.INK_COLOR, Frame(s.view.ux(page, x + high * .5f), s.view.uy(page, y - high * .45f), k * 1.4f, k * 1.1f)))
        }
        settings.tool = Tool.Write; x = from; sign(.55f, listOf(0f to -.6f, .55f to -.6f), listOf(0f to -.33f, .55f to -.33f))
        pause(3_000); assertTrue("место занято", items.none { it.place.by == By.Machine }); shot("t21-zanyato")
    }

    /** Удержание двух пальцев не запускает серию отмен: при перемещении листа ничего не пропадает. */
    @Test fun heldFingersUndoStepByStep() = open(emptyList()) {
        repeat(6) { i -> pen(line(width * .3f, height * (.35f + i * .06f), width * .6f, height * (.35f + i * .06f))) }
        assertEquals(6, items.size); val two = listOf(width * .45f to height * .55f, width * .52f to height * .55f)
        pause(1_000); touch(MotionEvent.ACTION_DOWN, two.take(1), MotionEvent.TOOL_TYPE_FINGER); touch(MotionEvent.ACTION_POINTER_DOWN, two, MotionEvent.TOOL_TYPE_FINGER, 1)
        pause(1_200); assertEquals("удержание не отменяет серией", 6, items.size)
        touch(MotionEvent.ACTION_POINTER_UP, two, MotionEvent.TOOL_TYPE_FINGER, 1); touch(MotionEvent.ACTION_UP, two.take(1), MotionEvent.TOOL_TYPE_FINGER)
        pause(500); assertEquals("долгое касание не отменяет", 6, items.size)
    }

    /** Пока держат палец, в руке ластик: и когда планшет отобрал палец, едва подошло перо, — пока перо не убрали. */
    @Test fun heldFingerLendsATool() = open(emptyList()) {
        fun row(i: Int) = height * (.35f + i * .1f)
        repeat(3) { i -> pen(line(width * .5f, row(i), width * .8f, row(i))) }; assertEquals(3, items.size)
        fun cross(i: Int) = line(width * .65f, row(i) - 24, width * .66f, row(i) + 24)
        settings.longPress = Deed.Eraser; val aside = listOf(width * .15f to height * .75f)
        pause(1_000); touch(MotionEvent.ACTION_DOWN, aside, MotionEvent.TOOL_TYPE_FINGER); until("ластик в руке") { settings.tool == Tool.Erase }; shot("t23-derzhat")
        touch(MotionEvent.ACTION_UP, aside, MotionEvent.TOOL_TYPE_FINGER); until("палец убрали") { settings.tool == Tool.Write }; assertEquals("ничего не стёрто", 3, items.size)
        // Как на Lenovo: перо подошло — палец отменён, хотя лежит.
        pause(1_000); touch(MotionEvent.ACTION_DOWN, aside, MotionEvent.TOOL_TYPE_FINGER); until("ластик в руке") { settings.tool == Tool.Erase }
        val active = penTakesOver(aside, width * .65f to row(0) - 40, cross(0), cross(1))
        assertEquals("стирает", 1, items.size); assertEquals(Tool.Erase, active)
        until("перо убрали — снова кисть") { settings.tool == Tool.Write }; pen(line(width * .3f, height * .8f, width * .6f, height * .8f)); assertEquals(2, items.size)
        // Рука легла раньше пера: это ладонь, она справа снизу от острия.
        pause(1_000); val palm = listOf(width * .6f to height * .8f); touch(MotionEvent.ACTION_DOWN, palm, MotionEvent.TOOL_TYPE_FINGER); until("решили, что палец") { settings.tool == Tool.Erase }
        assertEquals("ладонь ничего не меняет", Tool.Write, penTakesOver(palm, width * .55f to height * .7f))
    }

    /** «Ровная линия», пока держат палец: ведут как попало, а она прямая. */
    @Test fun heldFingerKeepsTheLineStraight() = open(emptyList()) {
        settings.longPress = Deed.Straight; val aside = listOf(width * .15f to height * .75f)
        pause(1_000); touch(MotionEvent.ACTION_DOWN, aside, MotionEvent.TOOL_TYPE_FINGER); until("ровная линия") { settings.straight }
        penTakesOver(aside, null, line(width * .4f, height * .4f, width * .8f, height * .5f).mapIndexed { i, (x, y) -> x to y + if (i % 2 == 0) 14f else -14f })
        val made = items.single() as InkStroke; assertTrue("прямая", made.shape); assertTrue("вся линия: ${made.bounds.width}", made.bounds.width > 200)
    }

    /** Палитра у пера: сначала круговое меню из 8 слотов, «Палитра» открывает плоскую; выбрали — ушла, коснулись листа — ушла, а линия пишется. */
    @Test fun paletteOpensAtThePen() = open(emptyList()) {
        settings.radialMenu = true
        try {
            hover(width * .5f, height * .6f); shot("t22-pero-visit")
            // Снимок на эмуляторе бывает дольше GAZE_MS. Открываем меню при свежем наведении.
            hover(width * .5f, height * .6f, Deed.Near)
            until("круговое меню у пера") { count("Закрыть круговое меню") > 0 }; shot("t22-palitra")
            press("Палитра", top = true)
            until("плоская палитра") { count("Лассо") > 1 }
            press("Маркер", top = true); assertEquals(PenKind.Highlighter, settings.pen); until("выбрали — ушла") { count("Лассо") == 1 }
            hover(width * .5f, height * .6f, Deed.Near); until("снова здесь") { count("Лассо") > 1 }
            pen(line(width * .3f, height * .7f, width * .6f, height * .7f)); assertEquals("линия не потеряна", 1, items.size); until("коснулись листа — ушла") { count("Лассо") == 1 }
        } finally {
            settings.radialMenu = true
        }
    }

    // ------------------------------------------------------------ инструменты листа

    /** Фигуру тянут от угла до угла, правят за точки, и только потом она встаёт на лист. */
    @Test fun shapesAreAdjustedBeforeTheyStand() = open(emptyList()) {
        settings.tool = Tool.Shape; settings.shape = ShapeKind.Rect
        pen(line(width * .3f, height * .4f, width * .45f, height * .7f))
        assertTrue("пока не на листе", items.isEmpty())
        shot("t12-figura")
        // Взялись за угол и растянули.
        pen(line(width * .45f, height * .7f, width * .5f, height * .6f))
        assertTrue(items.isEmpty())
        // Начали стрелку — прямоугольник встал; сама стрелка встаёт сразу.
        settings.shape = ShapeKind.Arrow
        pen(line(width * .6f, height * .4f, width * .8f, height * .55f))
        val box = items.first() as InkStroke
        assertEquals(3, items.size)
        assertTrue(box.shape); assertEquals(5, box.count)
        val scale = on { it.view.scale }
        assertEquals("ширина после правки", width * .2f / scale, box.tight.width, 3f)
        settings.shape = ShapeKind.Curve
        pen(List(60) { (width * (.3f + it * .006f)) to (height * .8f + 60 * sin(it / 8f)) })
        assertEquals("стрелка — две линии одной группой", 3, items.size)
        assertEquals(1, items.drop(1).map { it.place.group }.toSet().size)
        shot("t13-krivaya")
        on { it.view.finish() }
        val curve = items.last() as InkStroke
        assertTrue("кривая гладкая: ${curve.count}", curve.count > 40)
        on { it.doc.undo(); it.doc.undo() }
        assertEquals("каждая фигура — один шаг", 1, items.size)
    }

    /** Новая линия начинается точно в вершине прошлой фигуры. */
    @Test fun shapesStickToEachOther() = open(emptyList()) {
        settings.tool = Tool.Shape; settings.shape = ShapeKind.Rect
        pen(line(width * .3f, height * .4f, width * .5f, height * .6f))
        settings.shape = ShapeKind.Line
        pen(line(width * .5f + 9, height * .6f - 8, width * .7f, height * .75f))
        on { it.view.finish() }
        val box = items[0] as InkStroke; val link = items[1] as InkStroke
        val corner = (0 until box.count).minOf { hypot(box.x(it) - link.x(0), box.y(it) - link.y(0)) }
        assertEquals("в вершине", 0f, corner, .05f)
    }

    /** По линейке рука дрожит, а линия нет; транспортир держит целый угол. */
    @Test fun rulerKeepsTheLineStraight() = open(emptyList()) {
        on { it.view.lay(RuleKind.Ruler) }
        shot("t14-lineika")
        val y = height / 2f
        pen(List(60) { (width * .25f + it * 12) to (y - 10 + 9 * sin(it.toFloat())) })
        val ruled = items.single() as InkStroke
        assertTrue("ровно", (0 until ruled.count).all { abs(ruled.y(it) - ruled.y(0)) < .1f })
        on { it.view.lay(RuleKind.Protractor) }
        val density = app.resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f + 90 * density
        // 37° с дрожью.
        val a = 37.3f * PI.toFloat() / 180
        pen(List(50) { val r = 6f + it * 9; (cx + r * cos(a)) to (cy - r * sin(a) + 3 * sin(it.toFloat())) })
        val ray = items.last() as InkStroke
        assertEquals("прямая линия", 2, ray.count)
        val angle = Math.toDegrees(kotlin.math.atan2(ray.y(0) - ray.y(1), ray.x(1) - ray.x(0)).toDouble())
        assertTrue("целый угол рядом с 37°: $angle", abs(angle - Math.rint(angle)) < .05 && angle in 36.5..38.5)
        shot("t15-transportir")
        on { it.view.lay(null) }
    }

    /** Симметрия: одна линия — две на листе, один шаг отмены. */
    @Test fun symmetryDrawsTheOtherHalf() = open(emptyList()) {
        on { it.view.mirror(Symmetry.Sides) }
        pen(List(60) { (width * .3f + it * 4) to (height * .4f + 50 * sin(it / 7f)) })
        assertEquals(2, items.size)
        val (one, two) = items.map { it as InkStroke }
        val axis = (one.x(0) + two.x(0)) / 2
        assertTrue((0 until one.count).all { abs((one.x(it) + two.x(it)) / 2 - axis) < .1f && abs(one.y(it) - two.y(it)) < .1f })
        on { it.view.mirror(Symmetry.Six) }
        pen(line(width * .55f, height * .45f, width * .62f, height * .3f))
        assertEquals(8, items.size)
        shot("t16-simmetriya")
        on { it.view.mirror(Symmetry.None); it.doc.undo(); it.doc.undo() }
        assertTrue(items.isEmpty())
    }

    /** Лента закрывает написанное, палец открывает её и закрывает, ластик снимает. */
    @Test fun tapeHidesTheAnswer() = open(listOf(stroke(List(40) { (100f + it * 5) to 200f }))) {
        val ink = items.single()
        settings.tool = Tool.Tape
        val scale = on { it.view.scale }; val at = on { ink.bounds.let { b -> it.view.toScreen(it.doc.pages[0], b.left, b.cy) } }; val end = at.first + ink.bounds.width * scale
        pen(line(at.first - 20, at.second, end + 20, at.second + 2))
        val tape = items.last() as Tape
        assertTrue(!tape.open && tape.frame.width * scale > end - at.first)
        shot("t17-lenta")
        tap((at.first + end) / 2, at.second)
        assertTrue("открылась", (items.last() as Tape).open)
        shot("t18-lenta-otkryta")
        tap((at.first + end) / 2, at.second)
        assertTrue("закрылась", !(items.last() as Tape).open)
        settings.tool = Tool.Erase
        pen(line((at.first + end) / 2, at.second - 200, (at.first + end) / 2, at.second - 5))
        assertEquals("ластик снял ленту и ничего больше", listOf(ink.id), items.map { it.id })
    }

    /** Пипетка: палец задержали на линии — перо берёт её цвет. */
    @Test fun heldFingerTakesTheColor() = open(listOf(stroke(List(40) { (100f + it * 5) to 200f }).painted(0xFF2F9A58.toInt()))) {
        val at = on { items.single().bounds.let { b -> it.view.toScreen(it.doc.pages[0], b.cx, b.cy) } }
        tap(at.first, at.second, hold = 700)
        assertEquals(0xFF2F9A58.toInt(), settings.color())
        assertEquals("инструмент прежний", Tool.Write, settings.tool)
    }

    /** Картинка, таблица, карточка и рисунок из библиотеки — на листе; обрезка картинки двигает только край. */
    @Test fun thingsAreInsertedAndEdited() = open(emptyList(), canvas = false) {
        val picture = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888).also { b -> val c = android.graphics.Canvas(b); c.drawColor(0xFF9FC7E8.toInt()); c.drawCircle(300f, 200f, 120f, android.graphics.Paint().apply { color = 0xFFE0702A.toInt() }) }
        val (name, w, h) = Pictures.save(picture, on { it.doc.files })
        on { it.doc.attached(name); it.view.insertPicture(name, w, h) }
        val put = items.single() as Picture
        assertEquals(1.5f, put.frame.width / put.frame.height, .01f)
        assertEquals(Tool.Lasso, settings.tool); assertEquals(1, on { it.view.selection?.items?.size })
        on { it.view.crop(put, Box(.5f, 0f, 1f, 1f)) }
        val cut = items.single() as Picture
        assertEquals("правый край на месте", put.frame.box.right, cut.frame.box.right, .5f); assertEquals(put.frame.width / 2, cut.frame.width, .5f)
        on { it.view.select(null); it.view.insertTable(3, 3) }
        val table = items.last() as Table
        on { it.view.retable(table, listOf(listOf("Величина", "Знак", "Единица"), listOf("Сила", "F", "Н"), listOf("Очень длинное название величины", "", "")), listOf(2f, 1f, 1f), true) }
        val full = items.last() as Table
        assertTrue("высокий текст — высокая строка", full.heights[2] > full.heights[1]); assertEquals(.5f, full.widths[0], .01f)
        on { a -> a.view.select(null); a.view.insertCard("https://www.youtube.com/watch?v=x", "Закон Ома за пять минут", "youtube.com", "", film = true) }
        val card = items.last()
        // Разложим, чтобы на снимке было видно всё.
        on { a -> a.view.select(null); a.doc.edit(a.doc.pages[0], items.map { when (it.id) { cut.id -> it.moved(-150f, -300f); card.id -> it.moved(0f, 260f); else -> it } }) }
        shot("t19-vstavki")
        // Библиотека: сохранили и вставили в другой тетради вместе с файлом картинки.
        Stamps.save(app, listOf(items.first()), on { it.doc.id })
        val page = Stamps.book(app)!!.pages.single().id
        val store = InkStore.of(app)
        try {
            assertEquals(1, Stamps.items(app, page).size)
            val other = store.create("Другая", true, Paper.Grid)
            ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, other.id)).use { scenario -> Desk(scenario).run {
                until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }
                on { it.view.insertItems(Stamps.items(app, page), Stamps.id(app)) }
                val got = items.single() as Picture
                assertTrue("файл приехал", on { it.doc.file(got.file)!!.exists() }); assertTrue(got.file in store[other.id]!!.newFiles)
            } }
            store.forget(other.id)
        } finally { store.forget(Stamps.id(app)) }
    }

    /** Листы: такой же новый, копия, перестановка, корзина и возврат. */
    @Test fun sheetsMoveAndComeBack() = open(listOf(stroke(List(20) { (100f + it * 5) to 200f })), canvas = false) {
        on { a -> a.doc.pages[0].let { p -> a.doc.reshape(p) { it.copy(width = 705f, height = 1000f, paper = Paper.Lines) }; a.doc.edit(p, p.content!!.with(style = PageStyle(margin = 95f, tint = 0xF7EFD9))) } }
        on { it.doc.addPage() }
        assertEquals("новый — как соседний", listOf(705f, Paper.Lines, 95f), on { it.doc.pages[1].run { listOf(info.width, info.paper, content!!.style.margin) } })
        on { it.doc.copyPage(it.doc.pages[0]) }
        val order = on { a -> a.doc.pages.map { it.info.id } }
        assertEquals(3, order.size); assertEquals(1, on { it.doc.pages[1].items.size })
        on { it.doc.movePage(order[0], 2) }
        assertEquals(listOf(order[1], order[2], order[0]), on { a -> a.doc.pages.map { it.info.id } })
        on { it.doc.removePage(it.doc.pages[2]) }
        until("лист не ушёл в корзину") { on { it.doc.pages.size } == 2 }
        val store = InkStore.of(app); val id = on { it.doc.id }
        val gone = store[id]!!.trash.single()
        assertEquals(order[0], gone.page.id)
        on { it.doc.restorePage(gone) }
        until("лист не вернулся") { on { it.doc.pages.size == 3 && it.doc.pages[2].content?.items?.size == 1 } }
        assertTrue(store[id]!!.trash.isEmpty())
        assertEquals("порядок записан", listOf(order[1], order[2], order[0]), store[id]!!.pages.map { it.id })
        shot("t20-listy")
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
        pause(400)
        val (x, y) = on { it.view.toScreen(it.doc.pages[0], 487f, 1300f) }
        assertTrue("после сдвига первый лист виден: y=$y", y > top && y < height * .7f)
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
