package online.qubiteapp.app.ink.tour

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.QColors
import online.qubiteapp.app.ui.QText

/** Линия, которую ведут: точки подряд x, y. Рисуется до любого места — вместе с пером. */
class Track(private val xy: FloatArray) {
    private val gone = FloatArray(xy.size / 2).also { for (i in 1 until it.size) it[i] = it[i - 1] + hypot(xy[i * 2] - xy[i * 2 - 2], xy[i * 2 + 1] - xy[i * 2 - 1]) }
    val length get() = gone.last()
    val count get() = gone.size
    fun point(i: Int) = Offset(xy[i * 2], xy[i * 2 + 1])
    val start get() = point(0)
    val end get() = point(count - 1)
    val box get() = Rect((0 until count).minOf { xy[it * 2] }, (0 until count).minOf { xy[it * 2 + 1] }, (0 until count).maxOf { xy[it * 2] }, (0 until count).maxOf { xy[it * 2 + 1] })
    fun at(part: Float): Offset {
        val goal = length * part.coerceIn(0f, 1f); val i = gone.indexOfFirst { it >= goal }
        if (i <= 0) return if (i == 0) start else end
        val k = if (gone[i] == gone[i - 1]) 0f else (goal - gone[i - 1]) / (gone[i] - gone[i - 1])
        return Offset(xy[i * 2 - 2] + (xy[i * 2] - xy[i * 2 - 2]) * k, xy[i * 2 - 1] + (xy[i * 2 + 1] - xy[i * 2 - 1]) * k)
    }
    /** Кусок пути от доли [from] до [to]. */
    fun path(to: Float = 1f, from: Float = 0f) = Path().apply {
        var last = at(from); moveTo(last.x, last.y)
        // Замеры пера редкие, а картинка крупная: между ними — дугами, а не углами.
        for (i in 0 until count) if (gone[i] > length * from && gone[i] < length * to) { val next = point(i); quadraticTo(last.x, last.y, (last.x + next.x) / 2, (last.y + next.y) / 2); last = next }
        // Точка — тоже линия: у неё круглые концы.
        val end = at(to); quadraticTo(last.x, last.y, end.x + .01f, end.y)
    }
    fun moved(dx: Float, dy: Float) = Track(FloatArray(xy.size) { xy[it] + if (it % 2 == 0) dx else dy })
    /** Между этой линией и [o]: точек поровну. */
    fun toward(o: Track, k: Float) = Track(FloatArray(xy.size) { xy[it] + (o.xy[it] - xy[it]) * k })
    fun reversed() = Track(FloatArray(xy.size) { xy[(count - 1 - it / 2) * 2 + it % 2] })
    companion object {
        fun of(a: Offset, b: Offset) = Track(floatArrayOf(a.x, a.y, b.x, b.y))
        /** Плавная линия по формуле: [make] получает долю пути 0…1. */
        fun of(steps: Int, make: (Float) -> Offset) = Track(FloatArray((steps + 1) * 2) { val p = make(it / 2 / steps.toFloat()); if (it % 2 == 0) p.x else p.y })
        /** Скругления через вершины — рука не умеет острых углов. */
        fun soft(p: List<Offset>) = of((p.size - 1) * 14) { part ->
            val at = part * (p.size - 1); val i = min(at.toInt(), p.size - 2); val u = at - i
            val a = p[maxOf(i - 1, 0)]; val b = p[i]; val c = p[i + 1]; val d = p[min(i + 2, p.lastIndex)]
            fun one(a: Float, b: Float, c: Float, d: Float) = .5f * (2 * b + (c - a) * u + (2 * a - 5 * b + 4 * c - d) * u * u + (3 * b - a - 3 * c + d) * u * u * u)
            Offset(one(a.x, b.x, c.x, d.x), one(a.y, b.y, c.y, d.y))
        }
    }
}

/** Слово от руки на листе. */
class Word(val tracks: List<Track>) {
    val length = tracks.sumOf { it.length.toDouble() }.toFloat()
    val box = tracks.map { it.box }.reduce { a, b -> Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom)) }
    fun each(part: Float, draw: (Track, Float) -> Unit) { var left = length * part; for (one in tracks) { if (left <= 0) return; draw(one, (left / one.length.coerceAtLeast(1e-3f)).coerceAtMost(1f)); left -= one.length } }
    fun tip(part: Float): Offset { var at = tracks.first().start; each(part) { track, k -> at = track.at(k) }; return at }
}

/** Когда шаг начался и кончился, секунды. */
class Span(val from: Float, val to: Float) {
    /** Доля шага: ровно. */
    fun even(t: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)
    /** Доля шага: плавно в начале и в конце. */
    fun soft(t: Float) = even(t).let { it * it * (3 - 2 * it) }
    /** 1, пока шаг идёт; появляется и гаснет за [fade] секунд. */
    fun seen(t: Float, fade: Float = .2f) = min(((t - from) / fade).coerceIn(0f, 1f), ((to - t) / fade).coerceIn(0f, 1f))
    operator fun rangeTo(o: Span) = Span(from, o.to)
}

/** Рука: перо или пальцы идут по шагам один за другим, а сценка по шагам узнаёт, когда что показать. */
class Trip(at: Offset, start: Float = 0f) {
    private class Leg(val span: Span, val touch: Boolean, val where: (Float) -> Offset)
    private val legs = ArrayList<Leg>(); private var last = at; private val begin = at
    var now = start; private set
    private fun leg(sec: Float, touch: Boolean, where: (Float) -> Offset): Span { val span = Span(now, now + sec); legs += Leg(span, touch, where); now += sec; last = where(1f); return span }
    /** Перелететь, не касаясь. */
    fun go(to: Offset, sec: Float = .5f): Span { val from = last; return leg(sec, false) { from + (to - from) * smooth(it) } }
    /** Коснуться и отпустить; касание — в начале шага. */
    fun tap(sec: Float = .22f): Span { val at = last; return leg(sec, true) { at } }
    /** Вести по листу. */
    fun draw(track: Track, sec: Float): Span { if ((track.start - last).let { hypot(it.x, it.y) } > 1f) go(track.start); return leg(sec, true) { track.at(it) } }
    /** Написать слово: перо не отрывают, пока оно не кончится. */
    fun write(word: Word, sec: Float = word.length / SPEED): Span { go(word.tip(0f)); return leg(sec, true) { word.tip(it) } }
    /** Прижать и тащить. */
    fun drag(to: Offset, sec: Float = .9f): Span { val from = last; return leg(sec, true) { from + (to - from) * smooth(it) } }
    /** Прижато и стоит на месте. */
    fun hold(sec: Float): Span { val at = last; return leg(sec, true) { at } }
    /** Поднято и ждёт. */
    fun wait(sec: Float): Span { val at = last; return leg(sec, false) { at } }

    private fun leg(t: Float) = legs.lastOrNull { t >= it.span.from }
    fun where(t: Float): Offset = leg(t)?.let { it.where(it.span.even(t)) } ?: begin
    /** Насколько поднято: коснулось и отпустило плавно, а не рывком. */
    fun up(t: Float): Float {
        val i = legs.indexOfLast { t >= it.span.from }; val one = legs.getOrNull(i) ?: return 1f
        if (one.touch) return 0f
        val down = if (legs.getOrNull(i + 1)?.touch == true) ((one.span.to - t) / .14f).coerceIn(0f, 1f) else 1f
        val rise = if (legs.getOrNull(i - 1)?.touch == true) ((t - one.span.from) / .14f).coerceIn(0f, 1f) else 1f
        return min(down, rise)
    }
    fun touches(t: Float) = leg(t)?.let { it.touch && t <= it.span.to } == true
    companion object { fun smooth(k: Float) = k * k * (3 - 2 * k); /** Единиц в секунду: спокойное письмо. */ const val SPEED = 210f }
}

/** Подготовка сценки: слова рукой [hand] и сколько она длится. */
class Making(private val hand: Hand) {
    var seconds = 6f
    /** Слово на строке [y] от [x]; [center] — [x] его середина. У кого почерк шире [most], у того буквы мельче: место на сцене одно. */
    fun word(text: String, x: Float, y: Float, height: Float = 15f, center: Boolean = true, most: Float = 290f): Word {
        fun write(height: Float) = Scribe(hand, Scribe.Look(height, Manner.Even, size = 1f), text.hashCode()).write(text)
        val row = write(height).let { if (it.width > most) write(height * most / it.width) else it }; val left = if (center) x - row.width / 2 else x
        return Word(row.strokes.filter { it.count > 0 }.map { s -> Track(FloatArray(s.count * 2) { if (it % 2 == 0) s.x(it / 2) + left else s.y(it / 2) + y }) })
    }
}

/** Живая картинка обучения: [make] один раз готовит её под почерк человека и отдаёт рисунок для любого мгновения. */
class Scene(val make: Making.() -> Stage.() -> Unit)

/**
 * Лист 320 × 180 с пером, пальцами и кнопками. Всё зависит только от [t], секунд от начала: сценку можно остановить на любом
 * мгновении.
 */
class Stage(val scope: DrawScope, val t: Float, val c: QColors, private val measurer: TextMeasurer) {
    /** Чернила: бумага здесь всегда под тему, иначе подписи на ней не прочесть. */
    val ink = Color(Brushes.visible(0, c.dark))
    val blue = Color(0xFF2E93D1); val orange = Color(0xFFE0702A); val green = Color(0xFF2F9A58)
    fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
    fun mix(a: Offset, b: Offset, k: Float) = Offset(mix(a.x, b.x, k), mix(a.y, b.y, k))
    /** Виден с [from] до [to]. */
    fun seen(from: Float, to: Float = 99f) = Span(from, to).seen(t)

    // --- чернила ---
    fun line(track: Track, part: Float = 1f, color: Color = ink, width: Float = 2.2f, alpha: Float = 1f, from: Float = 0f) {
        if (part > from && alpha > 0) scope.drawPath(track.path(part, from), color, alpha, Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    fun write(word: Word, part: Float = 1f, color: Color = ink, width: Float = 1.7f, alpha: Float = 1f) = word.each(part) { track, k -> line(track, k, color, width, alpha) }
    /** Сдвинуть, увеличить и повернуть всё, что рисует [block], вокруг [pivot]. */
    fun moved(by: Offset = Offset.Zero, zoom: Float = 1f, turn: Float = 0f, pivot: Offset = MIDDLE, block: () -> Unit) =
        scope.translate(by.x, by.y) { rotate(turn, pivot) { scale(zoom, zoom, pivot) { block() } } }
    fun inside(shape: Path, block: () -> Unit) = scope.clipPath(shape) { block() }

    // --- рука ---
    /** Перо остриём в точке; [up] — насколько поднято, [lean] 1 — почти лежит. [button] — нажата кнопка на корпусе. */
    fun pen(at: Offset, up: Float = 0f, alpha: Float = 1f, button: Float = 0f, lean: Float = 0f) {
        if (alpha <= 0) return
        val turn = mix(.913f, .3f, lean); val dx = cos(turn); val dy = sin(turn)
        val a = Offset(at.x + up * 5, at.y - up * 8); fun p(along: Float, side: Float = 0f) = Offset(a.x + along * dx + side * dy, a.y - along * dy + side * dx)
        scope.drawLine(Color.Black.copy(alpha = .14f * alpha * (1 - up * .6f)), Offset(at.x + 3 + up * 9, at.y + 1.5f), Offset(at.x + mix(42f, 58f, lean) + up * 9, at.y - mix(34f, 11f, lean)), 5.5f, StrokeCap.Round)
        val body = if (c.dark) Color(0xFFF3EDE3) else Color(0xFF3A342F)
        scope.drawLine(body.copy(alpha = alpha), p(15f), p(58f), 8f, StrokeCap.Round)
        val nose = Path().apply { p(0f).let { moveTo(it.x, it.y) }; p(14f, 4f).let { lineTo(it.x, it.y) }; p(14f, -4f).let { lineTo(it.x, it.y) }; close() }
        scope.drawPath(nose, c.orange.copy(alpha = alpha))
        scope.drawLine(androidx.compose.ui.graphics.lerp(c.mute, c.orange, button).copy(alpha = alpha), p(25f, -1f), p(35f, -1f), 3f, StrokeCap.Round)
        if (button > 0) scope.drawCircle(c.orange.copy(alpha = button * alpha), 9f, p(30f, -1f), style = Stroke(1.4f))
    }
    fun pen(trip: Trip, alpha: Float = 1f, button: Float = 0f, lean: Float = 0f) = pen(trip.where(t), trip.up(t), alpha, button, lean)
    /** Подушечка пальца; [press] 1 — касается. */
    fun finger(at: Offset, press: Float = 1f, alpha: Float = 1f) {
        if (alpha <= 0) return
        val r = mix(13.5f, 10.5f, press)
        scope.drawCircle(c.sky.copy(alpha = (.16f + .26f * press) * alpha), r, at); scope.drawCircle(c.sky.copy(alpha = (.45f + .5f * press) * alpha), r, at, style = Stroke(1.5f))
    }
    fun finger(trip: Trip, alpha: Float = 1f) = finger(trip.where(t), 1 - trip.up(t), alpha)
    /** Волна от касания в секунду [from]. */
    fun ring(at: Offset, from: Float, color: Color = c.sky) { val k = (t - from) / .5f; if (k in 0f..1f) scope.drawCircle(color.copy(alpha = 1 - k), 9 + 15 * k, at, style = Stroke(1.6f)) }
    /** Кольцо «держите»: заполняется, пока ждут. */
    fun wait(at: Offset, span: Span) { if (t in span.from..span.to + .15f) scope.drawArc(c.orange, -90f, 360 * span.even(t), false, at - Offset(12f, 12f), Size(24f, 24f), style = Stroke(2.4f, cap = StrokeCap.Round)) }

    // --- кнопки и панели ---
    fun panel(box: Rect, alpha: Float = 1f, round: Float = 8f) {
        if (alpha <= 0) return
        scope.drawRoundRect(Color.Black.copy(alpha = .07f * alpha), box.topLeft + Offset(0f, 2f), box.size, CornerRadius(round))
        scope.drawRoundRect(c.panel.copy(alpha = alpha), box.topLeft, box.size, CornerRadius(round)); scope.drawRoundRect(c.line2.copy(alpha = c.line2.alpha * alpha), box.topLeft, box.size, CornerRadius(round), style = Stroke(.8f))
    }
    fun icon(dots: FloatArray, at: Offset, on: Boolean = false, alpha: Float = 1f, tint: Color? = null, size: Float = 13f) {
        if (alpha <= 0) return
        if (on) scope.drawRoundRect(c.panel2.copy(alpha = alpha), at - Offset(size * .75f, size * .75f), Size(size * 1.5f, size * 1.5f), CornerRadius(4.5f))
        val k = size / 20f; val color = tint ?: if (on) c.ink else c.mute
        for (i in dots.indices step 3) scope.drawCircle(color.copy(alpha = alpha), dots[i + 2] * k, at + Offset(dots[i] * k - size / 2, dots[i + 1] * k - size / 2))
    }
    fun label(text: String, at: Offset, color: Color = c.ink, size: Float = 9f, alpha: Float = 1f, center: Boolean = true) {
        if (alpha <= 0) return
        // Буквы измеряются крупно и сжимаются: иначе на мелком масштабе они пляшут.
        val big = (size * 4).sp; val made = measurer.measure(text, QText.small.copy(fontSize = big, lineHeight = (size * 5.4f).sp)); val k = size / with(scope) { big.toPx() }
        scope.scale(k, k, at) { drawText(made, color, at - Offset(if (center) made.size.width / 2f else 0f, made.size.height / 2f), alpha) }
    }
    /** Ширина подписи: Fira Code — моноширинный. */
    fun wide(text: String, size: Float = 9f) = text.length * size * .6f
    fun button(text: String, box: Rect, main: Boolean = false, press: Float = 0f, alpha: Float = 1f) {
        if (alpha <= 0) return
        val b = box.inflate(-press * 1.3f)
        if (main) scope.drawRoundRect(c.orange.copy(alpha = alpha), b.topLeft, b.size, CornerRadius(6f)) else if (press > 0) scope.drawRoundRect(c.panel2.copy(alpha = alpha), b.topLeft, b.size, CornerRadius(6f))
        label(text, b.center, if (main) c.onAccent else c.ink, 8f, alpha)
    }
    /** Ползунок: [value] 0…1. */
    fun slider(text: String, at: Offset, long: Float, value: Float, alpha: Float = 1f) {
        if (alpha <= 0) return
        label(text, at, c.mute, 7.5f, alpha, center = false); val y = at.y + 11; val end = at.x + long * value
        scope.drawLine(c.panel2.copy(alpha = alpha), Offset(at.x, y), Offset(at.x + long, y), 2.6f, StrokeCap.Round); scope.drawLine(c.orange.copy(alpha = alpha), Offset(at.x, y), Offset(end, y), 2.6f, StrokeCap.Round)
        scope.drawCircle(c.orange.copy(alpha = alpha), 4.6f, Offset(end, y))
    }
    /** Рамка выделенного: угол тянут, кружок над ней крутят. */
    fun frame(box: Rect, alpha: Float = 1f, knobs: Boolean = true) {
        if (alpha <= 0) return
        scope.drawRect(FRAME.copy(alpha = alpha), box.topLeft, box.size, style = Stroke(1.3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 3.4f))))
        if (!knobs) return
        val top = Offset(box.center.x, box.top - 13)
        scope.drawLine(FRAME.copy(alpha = alpha), Offset(top.x, box.top), top, 1.2f); scope.drawCircle(FRAME.copy(alpha = alpha), 4f, top); scope.drawCircle(FRAME.copy(alpha = alpha), 4.4f, box.bottomRight)
    }
    fun dot(at: Offset, r: Float, color: Color, alpha: Float = 1f) { if (alpha > 0) scope.drawCircle(color.copy(alpha = alpha), r, at) }
    fun fill(box: Rect, color: Color, round: Float = 0f, alpha: Float = 1f) { if (alpha > 0) scope.drawRoundRect(color.copy(alpha = color.alpha * alpha), box.topLeft, box.size, CornerRadius(round)) }
    /** Что сейчас происходит — словами внизу. */
    fun note(text: String, from: Float, to: Float = 99f) {
        val a = seen(from, to); if (a <= 0) return
        val half = wide(text, 8.5f) / 2 + 9; panel(Rect(160 - half, 157f, 160 + half, 174f), a, 8.5f); label(text, Offset(160f, 165.5f), c.ink, 8.5f, a)
    }
    fun note(text: String, span: Span) = note(text, span.from, span.to)

    /** Главный ряд — такой же, как над листом: кисть, ластик, лассо, фигуры, инструменты, «+» и цвета. [on] — что взято, [pen] — какая кисть. */
    fun tools(on: FloatArray?, pen: FloatArray = DotIcons.Pen, alpha: Float = 1f, tint: Color? = null) {
        val left = 160 - WIDTH / 2; panel(Rect(left, 6f, left + WIDTH, 27f), alpha, 7f)
        ROW.forEachIndexed { i, one ->
            val at = spot(one); icon(if (i == 0) pen else one, at, one === on, alpha)
            // Уголок: за этой кнопкой не один инструмент.
            if (one !== DotIcons.Lasso) for ((dx, dy) in listOf(0f to 0f, 1.7f to 0f, 0f to 1.7f)) dot(at + Offset(8f - dx, 8f - dy), .6f, c.dim, alpha)
        }
        scope.drawLine(c.line2.copy(alpha = c.line2.alpha * alpha), Offset(hue(0).x - 11, 11f), Offset(hue(0).x - 11, 22f), 1f)
        for (i in 0 until HUES) { val color = InkSettings.PALETTE[i]; dot(hue(i), if (tint == null && i == 0 || tint != null && Color(color) == tint) 5.6f else 4.2f, if (color == 0) ink else Color(color), alpha) }
    }
    /** Список, который выпал из кнопки [from]; [under] — над чем палец. */
    fun menu(from: Offset, rows: List<Pair<FloatArray, String>>, under: Int, alpha: Float) {
        if (alpha <= 0) return
        val box = Rect(from.x.coerceIn(MENU / 2 + 6, WIDE - MENU / 2 - 6) - MENU / 2, 31f, from.x.coerceIn(MENU / 2 + 6, WIDE - MENU / 2 - 6) + MENU / 2, 35f + rows.size * LINE)
        panel(box, alpha)
        rows.forEachIndexed { i, (dots, name) ->
            val y = item(from, i).y; if (i == under) fill(Rect(box.left + 2, y - LINE / 2 + 1, box.right - 2, y + LINE / 2 - 1), c.panel2, 5f, alpha)
            icon(dots, Offset(box.left + 13, y), alpha = alpha, tint = if (i == under) c.ink else null, size = 11f); label(name, Offset(box.left + 26, y), if (i == under) c.ink else c.mute, 8f, alpha, center = false)
        }
    }
    /** Нейт; [p] — шаг его точек, низ середины тела — в [at]. */
    fun neit(at: Offset, p: Float, happy: Boolean = false, alpha: Float = 1f) {
        if (alpha <= 0) return
        fun blob(x: Float, y: Float, r: Float, color: Color, ry: Float = r) = scope.drawRoundRect(color.copy(alpha = alpha), Offset(at.x + x * p - r * p, at.y - y * p - ry * p), Size(r * 2 * p, ry * 2 * p), CornerRadius(min(r, ry) * p * .5f))
        for ((x, y) in Atom.Neit.cells) blob(x, y + .5f, .38f, c.sky)
        val shut = (t * .4f).mod(1f) < .04f
        for ((x, y) in Atom.Neit.eyes) { blob(x, y, 1f, c.panel, if (shut) .18f else 1f); if (!shut) blob(x + .1f, y, .44f, c.ink) }
        for ((x, y) in if (happy) listOf(-1.3f to .45f, -.45f to 0f, .45f to 0f, 1.3f to .45f) else listOf(-.5f to 0f, .5f to 0f)) blob(x, 6.8f + y, .38f, c.panel)
    }

    companion object {
        const val WIDE = 320f
        const val HIGH = 180f
        /** Цвет рамки на настоящем листе. */
        private val FRAME = Color(0xFF3EA9E8)
        val MIDDLE = Offset(WIDE / 2, HIGH / 2)
        private const val STEP = 20f
        private const val HUES = 5
        private const val WIDTH = 6 * STEP + 5 * 13f + 22
        private const val MENU = 116f
        private const val LINE = 17f
        private val ROW = listOf(DotIcons.Pen, DotIcons.Eraser, DotIcons.Lasso, DotIcons.Shapes, DotIcons.Ruler, DotIcons.Plus)
        /** Где в ряду этот значок. */
        fun spot(icon: FloatArray) = Offset(160 - WIDTH / 2 + 15 + ROW.indexOfFirst { it === icon } * STEP, 16.5f)
        /** Где в ряду цвет номер [i]. */
        fun hue(i: Int) = Offset(160 - WIDTH / 2 + 5 + ROW.size * STEP + 13 + i * 13, 16.5f)
        /** Где пункт [i] списка, выпавшего из кнопки [from]. */
        fun item(from: Offset, i: Int) = Offset(from.x.coerceIn(MENU / 2 + 6, WIDE - MENU / 2 - 6) + 20, 33 + LINE * (i + .5f))
    }
}
