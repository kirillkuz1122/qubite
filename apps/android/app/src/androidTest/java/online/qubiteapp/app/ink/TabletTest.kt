package online.qubiteapp.app.ink

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Deed
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.screen.EditorActivity
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TestName

/** Настоящий планшет: экран рисования, стилус, пальцы и снимки. */
abstract class TabletTest {
    protected val app = ApplicationProvider.getApplicationContext<QubiteApp>()
    protected val tools = InstrumentationRegistry.getInstrumentation()
    protected val settings = InkSettings.of(app)

    @get:Rule val name = TestName()

    @Before fun start() {
        settings.tool = Tool.Write; settings.pen = PenKind.Pen; settings.fingerDraws = false; settings.penSeen = true
        settings.darkPaper = false; settings.paint(InkStroke.INK_COLOR)
        settings.symmetry = Symmetry.None; settings.snaps = true; settings.snapsToGrid = false; settings.penButton = Deed.Eraser; settings.longPress = Deed.Pick
        settings.twoFingers = Deed.Undo; settings.threeFingers = Deed.Redo; settings.eraseOnce = false; settings.penHold = Deed.Near; settings.fourFingers = Deed.Bare
        // Эти проверки ищут инструменты по кнопкам: полный ряд. Главный проверяет обучение.
        settings.fullBar = true
    }

    /** Экран глазами читалки. Она запоминает прошлый вид, и без сброса отвечает про то, чего уже нет. */
    protected fun screen(): AccessibilityNodeInfo? { if (Build.VERSION.SDK_INT >= 34) tools.uiAutomation.clearCache(); return tools.uiAutomation.rootInActiveWindow }

    /**
     * Что сейчас на экране: по надписи или подписи для чтения вслух. [top] — таких несколько, нужна верхняя: у окна и у панели
     * инструментов под ним бывают одинаковые кнопки.
     */
    protected fun node(label: String, top: Boolean = false): AccessibilityNodeInfo? {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (!top && n.isVisibleToUser && (n.text?.toString() == label || n.contentDescription?.toString() == label)) return n
            for (i in if (top) (n.childCount - 1 downTo 0) else (0 until n.childCount)) find(n.getChild(i))?.let { return it }
            return n.takeIf { top && it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }
        }
        return find(screen())
    }
    protected fun see(label: String, limit: Long = 10_000, top: Boolean = false): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + limit
        while (true) { node(label, top)?.let { return it }; if (SystemClock.uptimeMillis() > end) return null; SystemClock.sleep(150) }
    }
    /** На экране есть надпись, в которой встречается [part]: длинный ответ, строка состояния. */
    protected fun heard(part: String, limit: Long = 20_000): AccessibilityNodeInfo? {
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isVisibleToUser && n.text?.contains(part) == true) return n
            for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
            return null
        }
        val end = SystemClock.uptimeMillis() + limit
        while (true) { find(screen())?.let { return it }; if (SystemClock.uptimeMillis() > end) return null; SystemClock.sleep(150) }
    }
    /** Сколько раз эта подпись сейчас на виду: в окне и под ним бывают одинаковые. */
    protected fun count(label: String): Int {
        fun all(n: AccessibilityNodeInfo?): Int = if (n == null) 0 else (if (n.isVisibleToUser && (n.text?.toString() == label || n.contentDescription?.toString() == label)) 1 else 0) + (0 until n.childCount).sumOf { all(n.getChild(it)) }
        return all(screen())
    }
    /** Ушло с экрана: эмулятор без видеокарты рисует движение и по секунде. */
    protected fun gone(label: String, limit: Long = 10_000): Boolean {
        val end = SystemClock.uptimeMillis() + limit
        while (node(label) != null) { if (SystemClock.uptimeMillis() > end) return false; SystemClock.sleep(150) }
        return true
    }
    /** Всё, что сейчас написано на экране. */
    private fun labels(): String {
        val all = LinkedHashSet<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isVisibleToUser) (n.text ?: n.contentDescription)?.let { all += it.toString() }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(screen())
        return all.joinToString(" · ").takeLast(700)
    }
    /** Не вышло — оставить снимок и сказать, что было на экране. */
    protected fun <T> told(name: String, use: () -> T): T = try { use() } catch (error: AssertionError) {
        tools.uiAutomation.takeScreenshot()?.let { p -> File(app.getExternalFilesDir("shots"), "x-$name.png").outputStream().use { p.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        throw AssertionError("${error.message}; на экране: ${labels()}", error)
    }
    /** Нажать кнопку на экране. */
    protected fun press(label: String, top: Boolean = false) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var n = see(label, top = top) ?: throw AssertionError("нет «$label»")
            while (!n.isClickable) n = n.parent ?: throw AssertionError("«$label» не нажимается")
            // Кнопка могла ещё не проснуться: кадр на эмуляторе идёт полсекунды.
            if (n.isEnabled && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) break
            if (SystemClock.uptimeMillis() > end) throw AssertionError("«$label» выключена"); SystemClock.sleep(150)
        }
        tools.waitForIdleSync(); SystemClock.sleep(600)
    }

    private fun editable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? = if (n.isEditable) n else (0 until n.childCount).firstNotNullOfOrNull { i -> n.getChild(i)?.let(::editable) }
    /** Вписать текст в поле: по его подписи. [top] — как у [node]. */
    protected fun type(field: String, text: String, top: Boolean = false) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            // Подпись — у рамки поля, а текст — у того, что внутри неё.
            val node = generateSequence(see(field, top = top) ?: throw AssertionError("нет поля «$field»")) { it.parent }.take(4).firstNotNullOfOrNull { editable(it) } ?: throw AssertionError("в «$field» не пишут")
            if (node.text?.toString() == text) return
            if (SystemClock.uptimeMillis() > end) throw AssertionError("в «$field» осталось «${node.text}»")
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) })
            tools.waitForIdleSync(); SystemClock.sleep(300)
        }
    }

    /** Палец через систему, как настоящий: его видят и лист, и панели. [stop] — где задержаться посередине. */
    protected fun finger(ax: Float, ay: Float, bx: Float, by: Float, ms: Long = 260, middle: (() -> Unit)? = null) {
        val start = SystemClock.uptimeMillis(); val steps = (ms / 16).toInt().coerceAtLeast(4)
        fun send(action: Int, x: Float, y: Float, at: Long) {
            val e = MotionEvent.obtain(start, at, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            check(tools.uiAutomation.injectInputEvent(e, true)) { "касание не прошло" }; e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, ax, ay, start)
        for (i in 1..steps) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, ax + (bx - ax) * i / steps, ay + (by - ay) * i / steps, SystemClock.uptimeMillis())
            if (i == steps / 2 && middle != null) middle()
        }
        send(MotionEvent.ACTION_UP, bx, by, SystemClock.uptimeMillis())
        tools.waitForIdleSync(); SystemClock.sleep(700)
    }
    /** Снимок экрана, когда движение на нём улеглось; [wait] — 0, если снимают на ходу. */
    protected fun shoot(name: String, wait: Long = 900) {
        SystemClock.sleep(wait)
        tools.uiAutomation.takeScreenshot()?.let { p -> File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { p.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    protected inner class Desk(val scenario: ActivityScenario<EditorActivity>) {
        private var clock = SystemClock.uptimeMillis()
        fun <T> on(use: (EditorActivity) -> T): T { var out: T? = null; scenario.onActivity { out = use(it) }; @Suppress("UNCHECKED_CAST") return out as T }
        val items: List<InkItem> get() = on { it.doc.pages[0].items }
        val width = on { it.view.width }; val height = on { it.view.height }
        /** Перо идёт по своим часам, а [finger] — по настоящим. Перо не должно остаться впереди: палец сразу за ним — это ладонь. */
        fun pause(ms: Long) { clock += ms; tools.waitForIdleSync(); SystemClock.sleep(maxOf(ms, clock - SystemClock.uptimeMillis())) }
        fun until(what: String, limit: Long = 20_000, ok: () -> Boolean) { val end = SystemClock.uptimeMillis() + limit; while (!ok()) { if (SystemClock.uptimeMillis() > end) throw AssertionError("не дождались: $what"); SystemClock.sleep(30) } }

        /** Как наклонено перо: 0 — прямо, π/2 — лежит. */
        var tilt = 0f
        /** [second] — чем касается второй: перо и палец вместе. */
        fun touch(action: Int, at: List<Pair<Float, Float>>, type: Int, index: Int = 0, second: Int = type) = send(listOf(event(action, at, type, index, second)))
        /** Контакты 0…3 отпускают по очереди, между подъёмами Android шлёт MOVE. */
        fun fourTap() {
            val points = List(4) { width * (.3f + it * .12f) to height * .55f }
            val finger = MotionEvent.TOOL_TYPE_FINGER
            send(buildList {
                add(event(MotionEvent.ACTION_DOWN, points.take(1), finger))
                for (n in 2..4) add(event(MotionEvent.ACTION_POINTER_DOWN, points.take(n), finger, n - 1))
                for (i in 0..2) {
                    add(event(MotionEvent.ACTION_POINTER_UP, points.drop(i), finger, firstId = i))
                    add(event(MotionEvent.ACTION_MOVE, points.drop(i + 1), finger, firstId = i + 1))
                }
                add(event(MotionEvent.ACTION_UP, points.drop(3), finger, firstId = 3))
            })
        }
        private fun send(events: List<MotionEvent>) { on { for (e in events) it.view.dispatchTouchEvent(e) }; events.forEach(MotionEvent::recycle) }
        private fun event(action: Int, at: List<Pair<Float, Float>>, type: Int, index: Int = 0, second: Int = type, firstId: Int = 0): MotionEvent {
            clock = maxOf(clock + 8, SystemClock.uptimeMillis())
            val props = Array(at.size) { i -> MotionEvent.PointerProperties().apply { id = firstId + i; toolType = if (i == 0) type else second } }
            val coords = Array(at.size) { i -> MotionEvent.PointerCoords().apply { x = at[i].first; y = at[i].second; pressure = .6f; size = 1f; if (props[i].toolType == MotionEvent.TOOL_TYPE_STYLUS) setAxisValue(MotionEvent.AXIS_TILT, tilt) } }
            return MotionEvent.obtain(clock, clock, action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), at.size, props, coords, 0, 0, 1f, 1f, 0, 0,
                if (type == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        /**
         * Линия стилусом; [hold] — сколько подержать в конце, мс. Вся разом: на медленном эмуляторе между точками выходили паузы, и
         * лист честно решал, что перо замерло.
         */
        fun pen(points: List<Pair<Float, Float>>, hold: Long = 0) {
            send(points.mapIndexed { i, p -> event(if (i == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE, listOf(p), MotionEvent.TOOL_TYPE_STYLUS) })
            if (hold > 0) pause(hold)
            touch(MotionEvent.ACTION_UP, listOf(points.last()), MotionEvent.TOOL_TYPE_STYLUS)
            tools.waitForIdleSync()
        }
        /** Планшет отменяет палец при появлении пера. Не ждём простоя UI между событиями:
         * иначе истекает время ожидания пера или возврата инструмента в FingerHold. */
        fun penTakesOver(finger: List<Pair<Float, Float>>, hoverAt: Pair<Float, Float>?, vararg lines: List<Pair<Float, Float>>): Tool {
            val active = on { editor ->
                fun dispatch(action: Int, at: List<Pair<Float, Float>>, type: Int) {
                    val e = event(action, at, type)
                    try {
                        if (action == MotionEvent.ACTION_HOVER_MOVE) editor.view.onHoverEvent(e)
                        else editor.view.dispatchTouchEvent(e)
                    } finally { e.recycle() }
                }
                dispatch(MotionEvent.ACTION_CANCEL, finger, MotionEvent.TOOL_TYPE_FINGER)
                if (hoverAt != null) dispatch(MotionEvent.ACTION_HOVER_MOVE, listOf(hoverAt), MotionEvent.TOOL_TYPE_STYLUS)
                for (points in lines) {
                    points.forEachIndexed { i, p -> dispatch(if (i == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE, listOf(p), MotionEvent.TOOL_TYPE_STYLUS) }
                    dispatch(MotionEvent.ACTION_UP, listOf(points.last()), MotionEvent.TOOL_TYPE_STYLUS)
                }
                settings.tool
            }
            tools.waitForIdleSync()
            return active
        }
        /** Перо висит над экраном, не касаясь. */
        fun hover(x: Float, y: Float, deed: Deed? = null) {
            clock = maxOf(clock + 8, SystemClock.uptimeMillis())
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }); val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y })
            val e = MotionEvent.obtain(clock, clock, MotionEvent.ACTION_HOVER_MOVE, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
            try {
                on { editor ->
                    editor.view.onHoverEvent(e)
                    if (deed != null) editor.view.perform(deed)
                }
            } finally { e.recycle() }
        }
        /** Несколько пальцев вокруг точки: размах меняется от [from] до [to]. [after] — сколько прошло после пера: ладонь сразу за ним не считается пальцем. Вся пачка разом, как в [pen]: на медленном эмуляторе паузы между событиями срывали быстрый щипок. */
        fun fingers(count: Int, cx: Float, cy: Float, from: Float, to: Float, after: Long = 1_000) {
            clock += after
            fun at(r: Float) = List(count) { i -> val a = 2 * PI.toFloat() * i / count + .3f; (cx + r * cos(a)) to (cy + r * sin(a)) }
            send(buildList(count * 2 + 12) {
                add(event(MotionEvent.ACTION_DOWN, at(from).take(1), MotionEvent.TOOL_TYPE_FINGER))
                for (n in 2..count) add(event(MotionEvent.ACTION_POINTER_DOWN, at(from).take(n), MotionEvent.TOOL_TYPE_FINGER, n - 1))
                for (i in 1..12) add(event(MotionEvent.ACTION_MOVE, at(from + (to - from) * i / 12), MotionEvent.TOOL_TYPE_FINGER))
                for (n in count downTo 2) add(event(MotionEvent.ACTION_POINTER_UP, at(to).take(n), MotionEvent.TOOL_TYPE_FINGER, n - 1))
                add(event(MotionEvent.ACTION_UP, at(to).take(1), MotionEvent.TOOL_TYPE_FINGER))
            })
            tools.waitForIdleSync()
        }
        /** Щипок, который забрал планшет: легли два пальца в [r] от середины, и касание тут же отменили. */
        fun stolen(cx: Float, cy: Float, r: Float, after: Long = 1_000) {
            clock += after; val two = listOf(cx - r to cy, cx + r to cy)
            touch(MotionEvent.ACTION_DOWN, two.take(1), MotionEvent.TOOL_TYPE_FINGER); touch(MotionEvent.ACTION_POINTER_DOWN, two, MotionEvent.TOOL_TYPE_FINGER, 1)
            touch(MotionEvent.ACTION_CANCEL, two, MotionEvent.TOOL_TYPE_FINGER); pause(700)
        }
        /** Касание из потока интерфейса, когда нужно проверить результат до следующего кадра. */
        fun tapInFrame(editor: EditorActivity, x: Float, y: Float) {
            clock += 1_000
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val e = event(action, listOf(x to y), MotionEvent.TOOL_TYPE_FINGER)
                try { editor.view.dispatchTouchEvent(e) } finally { e.recycle() }
            }
        }
        /** Палец коснулся и отпустил; [hold] — подержать, мс. */
        fun tap(x: Float, y: Float, hold: Long = 0) {
            clock += 1_000
            touch(MotionEvent.ACTION_DOWN, listOf(x to y), MotionEvent.TOOL_TYPE_FINGER)
            if (hold > 0) pause(hold)
            touch(MotionEvent.ACTION_UP, listOf(x to y), MotionEvent.TOOL_TYPE_FINGER)
            tools.waitForIdleSync()
        }
        fun line(ax: Float, ay: Float, bx: Float, by: Float, n: Int = 24) = List(n + 1) { (ax + (bx - ax) * it / n) to (ay + (by - ay) * it / n) }
        fun shot(name: String) {
            until("лист не дорисован", 20_000) { on { it.view.drawn } }
            pause(400)
            val picture = tools.uiAutomation.takeScreenshot() ?: return
            File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    protected fun open(items: List<InkItem>, canvas: Boolean = true, use: Desk.() -> Unit) {
        val store = InkStore.of(app)
        val book = store.create("Проверка", canvas, Paper.Grid)
        store.save(book.id, book.pages[0].id, Content(items))
        ActivityScenario.launch<EditorActivity>(EditorActivity.intent(app, book.id)).use { scenario ->
            told(name.methodName) { Desk(scenario).run { until("лист не открылся") { on { it.view.width > 0 && it.doc.pages[0].content != null } }; pause(600); use() } }
        }
        store.forget(book.id)
    }

    protected fun stroke(points: List<Pair<Float, Float>>) = InkStroke(PenKind.Pen, 0, 3.2f, FloatArray(points.size * 4) { val p = points[it / 4]; when (it % 4) { 0 -> p.first; 1 -> p.second; 2 -> .5f; else -> it / 4 * 6f } })
    protected fun circle(cx: Float, cy: Float, r: Float, turns: Float = 1f, n: Int = 80) = List(n + 1) { val a = it * 2 * PI.toFloat() * turns / n; (cx + r * cos(a)) to (cy + r * sin(a)) }
}
