package online.qubiteapp.app.ink.tour

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ui.DotIcons

/** Живые картинки обучения: каждая кнопка и каждый жест в движении. */
object Scenes {
    private fun o(x: Float, y: Float) = Offset(x, y)
    private fun o(x: Int, y: Int) = Offset(x.toFloat(), y.toFloat())
    private fun wave(x: Float, y: Float, long: Float, high: Float = 9f, turns: Float = 2.5f) = Track.of(60) { o(x + long * it, y - sin(it * turns * 2 * PI.toFloat()) * high) }
    /** Дрожь руки: одна и та же каждый раз. */
    private fun shaky(track: (Float) -> Offset, by: Float) = Track.of(70) { val p = track(it); val n = it * 70; o(p.x + sin(n * 2.3f) * by * .5f, p.y + (sin(n * 1.7f) + sin(n * 2.9f + 1)) * by) }
    private fun oval(box: Rect, from: Float = -100f, sweep: Float = 372f, rough: Float = 0f) = Track.of(64) {
        val a = (from + sweep * it) * PI.toFloat() / 180; val r = 1 + rough * (sin(a * 2 + 1) * .6f + sin(a * 3) * .5f) - rough * it
        o(box.center.x + cos(a) * box.width / 2 * r, box.center.y + sin(a) * box.height / 2 * r)
    }
    private fun lines(p: List<Offset>) = Track.of((p.size - 1) * 12) { part -> val at = part * (p.size - 1); val i = (at + 1e-3f).toInt().coerceAtMost(p.size - 2); p[i] + (p[i + 1] - p[i]) * (at - i) }
    private val REST = o(292, 150)

    // ------------------------------------------------------------ писать

    val write = Scene {
        val one = word("Физика", 160f, 72f, 17f); val two = word("сила тока", 160f, 112f, 14f)
        val pen = Trip(REST, .2f); val a = pen.write(one); val b = pen.write(two); pen.go(o(330, 120), .6f)
        val hand = Trip(o(230, 190), pen.now - .2f); hand.go(o(214, 128)); val drag = hand.drag(o(150, 84), 1f); hand.go(o(130, 200), .5f)
        val near = Span(hand.now + .5f, hand.now + 1.7f); seconds = near.to + 1.2f
        return@Scene {
            val k = near.soft(t)
            moved(o(-64f, -44f) * drag.soft(t) + o(40f, 34f) * k, 1 + .55f * k, pivot = o(110, 60)) { write(one, a.even(t), width = 2f); write(two, b.even(t)) }
            if (t < pen.now) pen(pen)
            finger(hand, seen(drag.from - .5f, drag.to + .4f))
            val s = seen(near.from - .35f, near.to + .3f); val d = mix(14f, 46f, k); val press = min1(s)
            finger(o(160f - d, 100f + d * .5f), press, s); finger(o(160f + d, 100f - d * .5f), press, s)
            note("перо пишет", a.from, b.to); note("палец двигает лист", drag.from - .3f, drag.to + .4f); note("два пальца — ближе и дальше", near.from - .3f, near.to + .9f)
        }
    }
    private fun min1(v: Float) = v.coerceIn(0f, 1f)

    val pens = Scene {
        val icons = listOf(DotIcons.Pen, DotIcons.Fountain, DotIcons.Pencil, DotIcons.Highlighter); val names = listOf("Ручка", "Перо", "Карандаш", "Маркер")
        val rows = List(4) { wave(106f, 50f + it * 25, 150f, if (it == 3) 2f else 6f, 3f) }
        val pen = Trip(REST, .1f); val taps = ArrayList<Span>(); val drawn = ArrayList<Span>()
        for (i in 0..3) { pen.go(Stage.spot(icons[i]), .45f); taps += pen.tap(); drawn += pen.draw(rows[i], .95f) }
        pen.go(Stage.spot(icons[3]), .5f); val again = pen.tap(); pen.go(o(160, 62)); val slide = pen.drag(o(212, 62), .8f); pen.go(REST, .5f); seconds = pen.now + .8f
        return@Scene {
            tools(icons[taps.indexOfLast { t >= it.from }.coerceAtLeast(0)])
            for (i in 0..3) {
                val part = drawn[i].even(t); if (part <= 0) continue
                label(names[i], o(58f, 50f + i * 25), c.mute, 8.5f)
                when (i) {
                    0 -> line(rows[i], part, width = 2f)
                    1 -> for (n in 0 until 40) { val from = n / 40f; if (from < part) line(rows[i], minOf(part, from + .03f), width = 1.4f + 3.4f * abs(sin(from * 3 * PI.toFloat() * 2 + .8f)), from = from) }
                    2 -> { line(rows[i], part, width = 2.4f, alpha = .35f); scope.drawPath(rows[i].path(part), ink, .75f, Stroke(1.5f, cap = StrokeCap.Butt, pathEffect = PathEffect.dashPathEffect(floatArrayOf(1.6f, .9f)))) }
                    3 -> line(rows[i], part, Color(0xFFEDB500), mix(9f, 17f, slide.soft(t)), .42f)
                }
            }
            val p = seen(again.from + .1f, slide.to + .7f); panel(Rect(142f, 34f, 226f, 72f), p); slider("Толщина", o(152, 46), 64f, mix(.2f, .85f, slide.soft(t)), p)
            for (one in taps + again) ring(pen.where(one.from), one.from); pen(pen)
            note("нажали ещё раз — настройки", again.from, slide.to + 1.2f)
        }
    }

    val steady = Scene {
        fun path(y: Float): (Float) -> Offset = { o(70 + 180 * it, y - sin(it * 2 * PI.toFloat() * 1.6f) * 15) }
        val hand = List(2) { shaky(path(if (it == 0) 74f else 124f), 2.1f) }; val calm = Track.of(70, path(124f))
        val pen = Trip(REST, .2f); val rough = pen.draw(hand[0], 1.7f); pen.go(o(132, 27)); val slide = pen.drag(o(206, 27), .7f); val even = pen.draw(hand[1], 1.7f); pen.go(REST, .5f); seconds = pen.now + 1f
        return@Scene {
            val v = slide.soft(t); panel(Rect(76f, 6f, 244f, 40f)); label("Стабилизация", o(86, 16), c.mute, 7.5f, center = false); label("${(v * 80).toInt()}%", o(228, 16), c.ink, 7.5f)
            scope.drawLine(c.panel2, o(86, 28), o(234, 28), 2.6f, StrokeCap.Round); val end = 86 + 148 * v * .8f; scope.drawLine(c.orange, o(86, 28), o(end, 28f), 2.6f, StrokeCap.Round); dot(o(end, 28f), 4.6f, c.orange)
            line(hand[0], rough.even(t)); line(calm, even.even(t), blue)
            // Рука дрожит так же, а линия — нет.
            if (even.even(t) in .001f..<1f) line(hand[1], even.even(t), c.mute, 1f, .35f)
            pen(pen); note("0% — как рука", rough.from, rough.to + .3f); note("80% — рука та же, линия ровная", even.from, even.to + 1f)
        }
    }

    val colors = Scene {
        val shown = InkSettings.PALETTES.take(3); val flower = Track.of(110) { val a = it * 2 * PI.toFloat() - 1.57f; val r = 26 * (1 + .36f * cos(a * 5 + 1.57f * 5 - PI.toFloat() * 4.5f)); o(160 + cos(a) * r, 106 + sin(a) * r) }
        val hand = Trip(o(262, 120), .5f); hand.go(o(214, 28)); val first = hand.drag(o(140, 28), .55f); hand.go(o(214, 28), .5f); val second = hand.drag(o(140, 28), .55f); hand.go(o(262, 190), .5f)
        val pen = Trip(o(330, 150), hand.now - .1f); pen.go(o(161, 28)); val pick = pen.tap(); val draw = pen.draw(flower, 1.6f); pen.go(REST, .5f); seconds = pen.now + .8f
        return@Scene {
            val box = Rect(88f, 12f, 232f, 44f); panel(box); val at = first.soft(t) + second.soft(t); val clip = Path().apply { addRect(box.inflate(-3f)) }
            inside(clip) { shown.forEachIndexed { n, one -> for (i in 0..4) { val x = 108 + i * 26f + (n - at) * 144; val on = n == 2 && i == 2 && t > pick.from; val color = if (one.colors[i] == 0) ink else Color(one.colors[i]); dot(o(x, 28f), if (on) 10f else 7.5f, color) } } }
            val name = shown[(at + .5f).toInt().coerceAtMost(2)].name
            for (one in listOf(first, second)) { val a = Span(one.from + .1f, one.to + .8f).seen(t); panel(Rect(120f, 50f, 200f, 67f), a, 8f); label(name, o(160f, 58.5f), alpha = a) }
            line(flower, draw.even(t), Color(shown[2].colors[2]), 3.4f)
            finger(hand, seen(.4f, second.to + .4f)); if (t > pen.now - 4.4f) pen(pen); ring(pen.where(pick.from), pick.from)
            note("ведите по цветам вбок", first.from - .4f, second.to + .5f); note("другая палитра", pick.from - .3f, draw.to + .8f)
        }
    }

    val undo = Scene {
        val text = word("формула", 160f, 88f, 18f); val under = Track.soft(listOf(o(text.box.left, 104f), o(150f, 101f), o(text.box.right, 105f)))
        val pen = Trip(REST, .1f); val draw = pen.draw(under, .7f); pen.go(o(330, 150), .6f)
        val two = Span(pen.now + .3f, pen.now + .6f); val three = Span(two.to + 1.6f, two.to + 1.9f); seconds = three.to + 1.8f
        return@Scene {
            write(text, width = 2f); val gone = seen(two.from + .15f, three.from + .15f); line(under, draw.even(t), orange, 2.6f, 1 - gone); if (t < pen.now) pen(pen)
            for ((span, n) in listOf(two to 2, three to 3)) {
                val a = seen(span.from - .4f, span.to + .35f); val press = Span(span.from - .05f, span.to + .1f).seen(t, .1f)
                for (i in 0 until n) { val at = o(160 + (i - (n - 1) / 2f) * 31, 130f - if (n == 3 && i == 1) 7f else 0f); finger(at, press, a); ring(at, span.from + .1f) }
            }
            note("два пальца коснулись — отменить", two.from - .3f, two.to + 1.1f); note("три пальца — вернуть", three.from - .3f, three.to + 1.4f)
        }
    }

    // ------------------------------------------------------------ исправлять

    val eraser = Scene {
        val text = word("лишнее", 160f, 78f, 18f); val long = wave(80f, 124f, 160f, 5f, 2f)
        val pen = Trip(REST, .2f); pen.go(Stage.spot(DotIcons.Eraser)); val tap = pen.tap(); val wipe = pen.draw(Track.soft(listOf(o(text.box.left - 6, 70f), o(130, 74), o(190, 68), o(text.box.right + 8, 74f))), 1.4f)
        pen.go(Stage.spot(DotIcons.Eraser)); val again = pen.tap(); pen.go(o(196, 48)); val part = pen.tap(); val cut = pen.draw(Track.of(o(148, 124), o(176, 124)), .7f); pen.go(REST, .5f); seconds = pen.now + .8f
        return@Scene {
            tools(DotIcons.Eraser.takeIf { t > tap.from } ?: DotIcons.Pen); val at = pen.where(t)
            for (one in text.tracks) { val time = wipe.from + (wipe.to - wipe.from) * ((one.box.center.x - text.box.left + 6) / (text.box.width + 14)); line(one, width = 2f, alpha = 1 - ((t - time) / .15f).coerceIn(0f, 1f)) }
            // «Только под собой»: в линии остаётся дырка по ширине ластика.
            val hole = cut.even(t) * 28; line(long, .5f - .062f - .004f, blue, 3f); if (hole <= 0) line(long, width = 3f, color = blue) else { line(long, .5f - 20f / 170, blue, 3f); line(long, 1f, blue, 3f, from = (.5f + (hole - 4) / 170)) }
            val p = seen(again.from + .1f, part.to + .3f); panel(Rect(82f, 34f, 238f, 62f), p); fill(if (t > part.from) Rect(162f, 38f, 234f, 58f) else Rect(86f, 38f, 158f, 58f), c.panel2, 6f, p); label("Штрих целиком", o(122, 48), size = 7.5f, alpha = p); label("Под собой", o(198, 48), size = 7.5f, alpha = p)
            if (pen.touches(t) && t > tap.to && (t < again.from || t > part.to)) { scope.drawCircle(c.panel.copy(alpha = .7f), 9f, at); scope.drawCircle(c.mute, 9f, at, style = Stroke(1.2f)) }
            for (one in listOf(tap, again, part)) ring(pen.where(one.from), one.from); pen(pen)
            note("задели — штрих исчез", wipe.from, wipe.to + .4f); note("или только под ластиком", part.from, cut.to + .9f)
        }
    }

    val scribble = Scene {
        val wrong = word("ашибка", 160f, 92f, 19f); val right = word("ошибка", 160f, 92f, 19f); val b = wrong.box
        val zig = Track.soft(List(9) { o(b.left + 2 + b.width * it / 8f, if (it % 2 == 0) b.bottom - 2 else b.top + 4) })
        val pen = Trip(REST, .5f); val cross = pen.draw(zig, 1.1f); pen.go(o(120, 120), .6f); val anew = pen.write(right, 1.7f); pen.go(REST, .6f); seconds = pen.now + .8f
        return@Scene {
            val gone = ((t - cross.to - .12f) / .3f).coerceIn(0f, 1f)
            write(wrong, width = 2.1f, alpha = 1 - gone); line(zig, cross.even(t), width = 2.1f, alpha = 1 - gone); write(right, anew.even(t), width = 2.1f); pen(pen)
            note("зачеркнули — стёрлось само", cross.from + .2f, cross.to + 1.1f); note("и пишете дальше", anew.from, anew.to + .8f)
        }
    }

    val select = Scene {
        val text = word("обведи", 160f, 112f, 18f); val area = text.box.inflate(11f); val loop = oval(area.inflate(5f), 200f, 366f, .05f)
        val pen = Trip(REST, .4f); val round = pen.draw(loop, 1.5f); val hold = pen.hold(.6f); pen.go(REST, .6f); seconds = pen.now + 2f
        return@Scene {
            write(text, width = 2f); line(loop, round.even(t), width = 2f, alpha = 1 - seen(hold.to))
            val on = seen(hold.to); frame(area, on); marks(o(160f, 30f + 6 * (1 - on)), on)
            wait(loop.end, hold); pen(pen); note("обвели", round.from, round.to); note("и замерли на полсекунды", hold.from, hold.to + .4f); note("выделилось: что сделать?", hold.to + .5f, seconds)
        }
    }
    private val MARKS = listOf(DotIcons.Copy, DotIcons.Paste, DotIcons.Group, DotIcons.Steady, DotIcons.Star, DotIcons.Lock, DotIcons.Trash)
    private fun Stage.marks(at: Offset, alpha: Float, on: Int = -1) {
        panel(Rect(at.x - 78, at.y - 11, at.x + 78, at.y + 11), alpha, 7f)
        MARKS.forEachIndexed { i, one -> icon(one, o(at.x + (i - 3) * 21.5f, at.y), i == on, alpha, if (i == MARKS.lastIndex) c.redInk else null) }
    }

    val move = Scene {
        val text = word("блок", 0f, 6f, 17f); val area = text.box.inflate(10f); val a = o(92, 70); val b = o(150, 92); val zoom = 1.55f; val turn = -16f
        fun corner(k: Float, deg: Float, x: Float, y: Float): Offset { val r = deg * PI.toFloat() / 180; return o(b.x + (x * cos(r) - y * sin(r)) * k, b.y + (x * sin(r) + y * cos(r)) * k) }
        val pen = Trip(REST, .3f); pen.go(a); val drag = pen.drag(b, 1f); pen.go(corner(1f, 0f, area.right, area.bottom)); val grow = pen.drag(corner(zoom, 0f, area.right, area.bottom), .9f)
        pen.go(corner(zoom, 0f, 0f, area.top - 13)); val spin = pen.draw(Track.of(20) { corner(zoom, turn * it, 0f, area.top - 13) }, .9f); pen.go(REST, .6f); seconds = pen.now + .9f
        return@Scene {
            moved(mix(a, b, drag.soft(t)), mix(1f, zoom, grow.soft(t)), turn * spin.even(t), Offset.Zero) { write(text, width = 2f); frame(area) }
            pen(pen); note("взяли за середину — двигаете", drag); note("за угол — размер", grow.from, grow.to + .2f); note("за кружок — поворот", spin.from, spin.to + .9f)
        }
    }

    val pinch = Scene {
        val text = word("схема", 0f, 5f, 16f); val area = text.box.inflate(9f); val a = o(90, 70); val b = o(222, 108)
        val take = Span(1.1f, 1.9f); val put = Span(3.7f, 4.5f); seconds = 6.6f
        return@Scene {
            fun hand(at: Offset, open: Float, press: Float, alpha: Float) { for (i in 0..2) { val r = (i * 120 - 90) * PI.toFloat() / 180; val far = mix(11f, 44f, open); finger(at + o(cos(r) * far * 1.15f, sin(r) * far * .85f), press, alpha) } }
            moved(a, pivot = Offset.Zero) { write(text, width = 1.9f); frame(area, 1 - seen(put.to, 9f) * .6f, knobs = false) }
            val lifted = take.soft(t); if (t in take.from..take.to + .3f) moved(a, mix(1f, .35f, lifted), pivot = Offset.Zero) { write(text, color = blue, width = 1.9f, alpha = 1 - seen(take.to, 9f)) }
            val grown = put.soft(t); if (grown > 0) moved(b, mix(.3f, 1f, grown), pivot = Offset.Zero) { write(text, width = 1.9f); frame(area, seen(put.to), knobs = false) }
            hand(a, 1 - lifted, min1((t - .7f) * 4), seen(.5f, take.to + .4f)); hand(b, grown, min1((t - put.from + .3f) * 4), seen(put.from - .6f, put.to + .35f))
            note("три пальца сжали — скопировано", take.from - .3f, take.to + .9f); note("развели в другом месте — вставлено", put.from - .4f, put.to + 1.8f)
        }
    }

    val relined = Scene {
        val rough = shaky({ o(52 + 108 * it, 92 - sin(it * 2 * PI.toFloat() * 1.3f) * 20) }, 1.9f); val calm = Track.of(70) { o(52 + 108 * it, 92 - sin(it * 2 * PI.toFloat() * 1.3f) * 20) }
        val pen = Trip(REST, .4f); pen.go(o(214, 51)); val thick = pen.drag(o(258, 51), 1.1f); pen.go(o(208, 85)); val smooth = pen.drag(o(284, 85), 1.3f); pen.go(o(300, 160), .6f); seconds = pen.now + 1f
        return@Scene {
            frame(Rect(38f, 56f, 174f, 128f), knobs = false); line(rough.toward(calm, smooth.soft(t)), width = mix(1.6f, 5f, thick.soft(t)))
            panel(Rect(196f, 26f, 308f, 142f)); slider("Толщина", o(208, 40), 88f, mix(.08f, .58f, thick.soft(t))); slider("Плавность", o(208, 74), 88f, mix(.02f, .86f, smooth.soft(t))); slider("Нажим", o(208, 108), 88f, .5f)
            pen(pen); note("уже нарисованное становится толще", thick.from, thick.to + .3f); note("и ровнее", smooth.from, smooth.to + 1f)
        }
    }

    val marks = Scene {
        val text = word("ответ", 160f, 130f, 17f); val area = text.box.inflate(9f); val step = 1.45f; val from = .6f; seconds = from + MARKS.size * step + .5f
        val says = listOf("Копия рядом", "В буфер — вставить в другом месте", "Склеить в одно целое", "Толщина, плавность, нажим", "В мою библиотеку рисунков", "Закрепить: не сдвинется", "Удалить")
        return@Scene {
            val at = ((t - from) / step).let { if (it < 0) -1 else it.toInt() }.coerceAtMost(MARKS.lastIndex); val k = if (at < 0) 0f else ((t - from) / step - at).coerceIn(0f, 1f); val go = Trip.smooth(min1(k * 2.2f)); val a = Span(from + at * step, from + (at + 1) * step).seen(t)
            val trash = if (at == 6) go else 0f
            if (at == 0) moved(o(30f, 18f) * go) { write(text, color = blue, width = 2f, alpha = a) }
            if (at == 1) moved(o(96f, -4f) * go, mix(1f, .4f, go), pivot = text.box.center) { write(text, color = blue, width = 2.6f, alpha = a) }
            moved(if (at == 5) o(sin(k * 30) * 2.4f * (1 - k), 0f) else Offset.Zero, 1 - trash * .3f, pivot = text.box.center) { write(text, width = if (at == 3) mix(1.8f, 4.4f, go * a) else 2f, alpha = 1 - trash) }
            if (at == 2) for (one in text.tracks) scope.drawRect(c.sky.copy(alpha = a * (1 - go) * .9f), one.box.topLeft - o(1.5f, 1.5f), one.box.inflate(1.5f).size, style = Stroke(.9f))
            frame(area, 1 - trash, knobs = false)
            if (at == 4) icon(DotIcons.Star, mix(text.box.center, o(286, 24), go), alpha = a, tint = orange, size = 20f)
            if (at == 5) { dot(area.topRight, 10f, c.panel, a); icon(DotIcons.Lock, area.topRight, alpha = a, tint = orange, size = 13f) }
            marks(o(160, 36), 1f, at); if (at >= 0) { val x = 160 + (at - 3) * 21.5f; val half = wide(says[at], 8.5f) / 2 + 8; val mid = x.coerceIn(half + 6, 314 - half); panel(Rect(mid - half, 52f, mid + half, 69f), a); label(says[at], o(mid, 60.5f), size = 8.5f, alpha = a) }
        }
    }

    // ------------------------------------------------------------ рисовать

    val hold = Scene {
        val ring = oval(Rect(56f, 52f, 128f, 122f), -90f, 368f, .1f); val round = oval(Rect(57f, 52f, 127f, 122f), -90f, 368f); val bent = Track.of(70) { o(188 + 88 * it - sin(it * 9) * 1.4f, 122 - 56 * it - sin(it * 3.1f) * 6 + sin(it * 15) * 1.5f) }; val straight = Track.of(70) { o(188 + 88 * it, 122 - 56 * it) }
        val pen = Trip(REST, .3f); val a = pen.draw(ring, 1.3f); val first = pen.hold(.55f); pen.wait(.25f); val b = pen.draw(bent, .8f); val second = pen.hold(.55f); pen.go(REST, .5f); seconds = pen.now + 1.1f
        return@Scene {
            fun snap(one: Span) = ((t - one.to) / .22f).coerceIn(0f, 1f)
            line(ring.toward(round, Trip.smooth(snap(first))), a.even(t), width = 2.4f); line(bent.toward(straight, Trip.smooth(snap(second))), b.even(t), width = 2.4f)
            wait(ring.end, first); wait(bent.end, second); pen(pen)
            note("ведите от руки", a); note("замрите в конце — выровняется", first.from, first.to + .5f); note("линии — тоже", b.from, second.to + 1.2f)
        }
    }

    val shapes = Scene {
        val kinds = 4; val pen = Trip(REST, .2f); pen.go(Stage.spot(DotIcons.Shapes)); val tap = pen.tap(); pen.go(o(168, 52)); val pick = pen.tap(); pen.go(o(86, 78)); val pull = pen.drag(o(196, 132), 1f); pen.go(o(196, 105), .5f); val bend = pen.drag(o(236, 105), .7f); pen.go(o(280, 60), .5f); val out = pen.tap(); pen.go(REST, .5f); seconds = pen.now + .7f
        return@Scene {
            tools(if (t > tap.from) DotIcons.Shapes else DotIcons.Pen)
            val k = pull.soft(t); val box = Rect(86f, 78f, mix(88f, 196f, k) + 40 * bend.soft(t), mix(80f, 132f, k)); val free = seen(pull.from, out.from + .2f)
            if (k > 0) scope.drawRect(ink, box.topLeft, box.size, style = Stroke(2.3f, join = StrokeJoin.Round))
            for (at in listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight, box.centerRight, box.centerLeft, box.topCenter, box.bottomCenter)) { dot(at, 3.8f, c.panel, free); if (free > 0) scope.drawCircle(c.orange.copy(alpha = free), 3.8f, at, style = Stroke(1.5f)) }
            val p = seen(tap.from + .1f, pick.to + .15f); panel(Rect(80f, 34f, 240f, 70f), p)
            for (i in 0 until kinds) { val mid = o(104f + i * 37, 52f); val on = i == 1 && t < pick.from || i == 2 && t >= pick.from; if (p > 0 && i == 2 && t >= pick.from) fill(Rect(mid.x - 16, 37f, mid.x + 16, 67f), c.panel2, 6f, p); shape(i, mid, if (on && i == 2) c.orange else c.ink, p) }
            for (one in listOf(tap, pick, out)) ring(pen.where(one.from), one.from); pen(pen)
            note("тяните от угла до угла", pull); note("точки — поправить", bend.from - .3f, bend.to + .2f); note("коснулись в стороне — готово", out.from, out.to + 1.1f)
        }
    }
    private fun Stage.shape(kind: Int, at: Offset, color: Color, alpha: Float) {
        if (alpha <= 0) return
        val line = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round); val tint = color.copy(alpha = alpha)
        when (kind) {
            0 -> { scope.drawLine(tint, at + o(-9, 8), at + o(9, -8), 1.7f, StrokeCap.Round); scope.drawPath(Path().apply { moveTo(at.x + 2, at.y - 8); lineTo(at.x + 9, at.y - 8); lineTo(at.x + 8, at.y - 1) }, tint, style = line) }
            1 -> scope.drawCircle(tint, 9f, at, style = line)
            2 -> scope.drawRect(tint, at - o(10, 7), androidx.compose.ui.geometry.Size(20f, 14f), style = line)
            else -> scope.drawPath(Path().apply { moveTo(at.x, at.y - 9); lineTo(at.x + 10, at.y + 8); lineTo(at.x - 10, at.y + 8); close() }, tint, style = line)
        }
    }

    val fill = Scene {
        val house = lines(listOf(o(112, 138), o(112, 84), o(160, 50), o(208, 84), o(208, 138), o(118, 138))); val shape = Path().apply { moveTo(112f, 138f); lineTo(112f, 84f); lineTo(160f, 50f); lineTo(208f, 84f); lineTo(208f, 138f); close() }
        val pen = Trip(REST, .3f); pen.go(Stage.spot(DotIcons.Fill)); val tap = pen.tap(); pen.go(o(160, 108)); val pour = pen.tap(); pen.wait(1f); val again = pen.tap(); pen.go(REST, .6f); seconds = pen.now + 1.1f
        return@Scene {
            tools(if (t > tap.from) DotIcons.Fill else DotIcons.Pen)
            fun spread(one: Span, color: Color) { val k = Trip.smooth(((t - one.from) / .55f).coerceIn(0f, 1f)); if (k > 0) inside(shape) { dot(o(160, 108), 90 * k, color, .9f) } }
            spread(pour, Color(0xFFFFB066)); spread(again, Color(0xFF7FD8F5)); line(house, width = 2.6f)
            for (one in listOf(tap, pour, again)) ring(pen.where(one.from), one.from); pen(pen)
            // Щель в углу контура: заливка через неё не утекает.
            scope.drawCircle(c.mute.copy(alpha = seen(pour.from + .4f, pour.from + 1.3f)), 8f, o(115f, 138f), style = Stroke(1.2f))
            note("маленькая щель — не беда", pour.from + .3f, pour.from + 1.4f); note("ещё раз — другой цвет", again.from, again.to + 1.4f)
        }
    }

    val rule = Scene {
        val move = Span(.9f, 1.7f); val spin = Span(2.5f, 3.5f); val turn = -30f; val mid = o(150, 98); val far = o(120, 78)
        fun edge(x: Float): Offset { val r = turn * PI.toFloat() / 180; return o(mid.x + x * cos(r) + 17 * sin(r), mid.y + x * sin(r) - 17 * cos(r)) }
        val pen = Trip(o(330, 150), spin.to + .2f); val draw = pen.draw(Track.of(edge(-86f), edge(96f)), 1.2f); pen.go(REST, .5f); seconds = pen.now + 1f
        return@Scene {
            line(Track.of(edge(-86f), edge(96f)), draw.even(t), blue, 2.8f); val at = mix(far, mid, move.soft(t)); val a = seen(.1f, seconds - .3f); val angle = turn * spin.soft(t)
            moved(at, 1f, angle, Offset.Zero) {
                val box = Rect(-100f, -15f, 100f, 15f); fill(box, c.panel, 3f, a * .92f); scope.drawRect(c.line2.copy(alpha = c.line2.alpha * a), box.topLeft, box.size, style = Stroke(1f))
                for (i in 0..38) scope.drawLine(c.mute.copy(alpha = a), o(-95 + i * 5f, -15f), o(-95 + i * 5f, -15f + if (i % 10 == 0) 9f else if (i % 5 == 0) 6.5f else 4f), .8f)
                val sign = "${(-angle).toInt()}°"; label(sign, o(0f, 5f), if (angle == turn) c.orangeInk else c.mute, 9f, a)
            }
            val one = seen(.5f, move.to + .3f); finger(at + o(20, 2), min1((t - .8f) * 6), one)
            val both = seen(spin.from - .4f, spin.to + .1f); val r = angle * PI.toFloat() / 180; for (s in listOf(-62f, 62f)) finger(o(mid.x + s * cos(r), mid.y + s * sin(r)), min1((t - spin.from + .1f) * 8), both)
            if (t > spin.to) pen(pen)
            note("одним пальцем — двигать", move.from - .2f, move.to + .3f); note("двумя — повернуть", spin.from - .3f, spin.to); note("вдоль края — идеально ровно", draw.from, draw.to + 1f)
        }
    }

    val mirror = Scene {
        val half = Track.soft(listOf(o(160, 48), o(196, 34), o(222, 58), o(206, 88), o(168, 90), o(204, 100), o(208, 128), o(180, 138), o(160, 104))); val pen = Trip(REST, .6f); val draw = pen.draw(half, 2.6f); pen.go(REST, .6f); seconds = pen.now + 1.2f
        val twin = Track.of(110) { half.at(it).let { p -> o(320 - p.x, p.y) } }; val own = Track.of(110) { half.at(it) }
        return@Scene {
            scope.drawLine(c.mute.copy(alpha = .7f), o(160, 20), o(160, 150), 1.1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))); line(own, draw.even(t), orange, 2.8f); line(twin, draw.even(t), orange, 2.8f)
            pen(pen); note("рисуете половину — вторая сама", draw.from, draw.to + 1.2f)
        }
    }

    val layers = Scene {
        val text = word("груз", 88f, 132f, 14f); val rope = Track.of(o(96, 26), o(96, 66)); val box = lines(listOf(o(76, 66), o(116, 66), o(116, 100), o(76, 100), o(76, 66))); val hand = Trip(REST, .8f); hand.go(o(290, 82)); val off = hand.tap(); hand.wait(1f); val on = hand.tap(); hand.go(o(230, 126)); val pick = hand.tap(); hand.go(REST); seconds = hand.now + 1f
        return@Scene {
            val shown = 1 - seen(off.from + .05f, on.from + .05f); line(rope, color = blue, alpha = shown); line(box, color = blue, width = 2.6f, alpha = shown); write(text)
            panel(Rect(176f, 24f, 308f, 150f)); label("Слои", o(188, 40), size = 10f, center = false)
            listOf("Рисунок", "Текст").forEachIndexed { i, name ->
                val y = 82f + i * 44; val mine = i == if (t > pick.from) 1 else 0; if (mine) fill(Rect(182f, y - 17, 302f, y + 17), c.panel2, 6f)
                label(name, o(212f, y), size = 8.5f, center = false); if (i == 0) dot(o(196f, y), 5f, blue, .35f + .65f * shown) else dot(o(196f, y), 5f, ink)
                icon(if (i == 0 && shown < .5f) DotIcons.EyeOff else DotIcons.Eye, o(290f, y), tint = if (i == 0 && shown < .5f) c.dim else c.ink)
            }
            for (one in listOf(off, on, pick)) ring(hand.where(one.from), one.from); finger(hand)
            note("глаз прячет слой", off.from - .2f, on.to + .4f); note("пишете на выбранном", pick.from - .2f, pick.to + 1.6f)
        }
    }

    val tape = Scene {
        val ask = word("столица Перу", 160f, 64f, 14f); val answer = word("Лима", 160f, 124f, 18f); val area = answer.box.inflate(6f); val strip = Track.of(o(area.left, area.center.y), o(area.right, area.center.y))
        val pen = Trip(REST, .3f); val stick = pen.draw(strip, .8f); pen.go(REST, .5f); val hand = Trip(o(200, 200), pen.now); hand.go(area.center); val open = hand.tap(); hand.wait(1.3f); val shut = hand.tap(); hand.go(o(200, 200)); seconds = hand.now + .6f
        return@Scene {
            write(ask); write(answer, width = 2.1f); val clear = seen(open.from + .05f, shut.from + .05f); val tan = Color(0xFFE7B96A); val long = area.width * stick.even(t)
            if (long > 0) { val box = Rect(area.left, area.top, area.left + long, area.bottom); fill(box, tan, 2f, 1 - .84f * clear); for (i in 0..(long / 9).toInt()) scope.drawLine(Color.White.copy(alpha = .35f * (1 - clear)), o(area.left + i * 9f, area.bottom), o(minOf(area.left + i * 9f + 8, box.right), area.top), 1f); scope.drawRect(tan.copy(alpha = clear), box.topLeft, box.size, style = Stroke(1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))) }
            if (t < pen.now) pen(pen); for (one in listOf(open, shut)) ring(area.center, one.from); finger(hand, seen(pen.now + .1f, seconds - .4f))
            note("лента прячет ответ", stick.from, stick.to + .5f); note("вспомнили? коснитесь", open.from - .3f, open.to + 1.1f); note("ещё раз — закрылась", shut.from, shut.to + 1f)
        }
    }

    val laser = Scene {
        val text = word("смотри сюда", 160f, 96f, 16f); val loop = oval(text.box.inflate(16f), 180f, 1080f); val pen = Trip(REST, .3f); val draw = pen.draw(loop, 3.2f); pen.go(REST, .5f); seconds = pen.now + .9f
        return@Scene {
            write(text); val head = draw.even(t); val tail = ((t - draw.from - .75f) / (draw.to - draw.from)).coerceIn(0f, 1f)
            if (head > tail) for (n in 0 until 24) { val piece = loop.path(tail + (head - tail) * (n + 1) / 24, tail + (head - tail) * n / 24); for ((wide, bright) in listOf(8f to .12f, 2.8f to 1f)) scope.drawPath(piece, c.red, bright * (n + 1) / 24, Stroke(wide)) }
            pen(pen); note("показывает и гаснет, листа не пачкает", draw.from, draw.to + .6f)
        }
    }

    val loupe = Scene {
        val big = word("мелкий текст", 22f, 146f, 19f, center = false, most = 274f); val k = .34f; val spot = o(96, 44); val pen = Trip(o(320, 150), .3f); val draw = pen.write(big, 3.4f); pen.go(o(330, 120), .5f); seconds = pen.now + 1f
        return@Scene {
            moved(spot, k, pivot = Offset.Zero) { moved(o(-22, -146)) { write(big, draw.even(t), width = 3f) } }
            val x = spot.x + (big.tip(draw.even(t)).x - 22) * k; scope.drawRoundRect(c.orange, o(spot.x - 6, 27f), androidx.compose.ui.geometry.Size(big.box.right * k + 6, 24f), androidx.compose.ui.geometry.CornerRadius(3f), style = Stroke(1.2f)); if (t < draw.to) dot(o(x, 58f), 2.2f, c.orange)
            panel(Rect(6f, 96f, 314f, 176f)); scope.drawLine(c.line2, o(18, 148), o(302, 148), .8f); write(big, draw.even(t), width = 2.6f); pen(pen)
            label("на листе — мелко", o(244, 39), c.mute, 8f); label("пишете крупно", o(268, 108), c.mute, 7.5f)
        }
    }

    // ------------------------------------------------------------ учиться

    val ask = Scene {
        val text = word("2х + 6 = 14", 94f, 104f, 12.5f, most = 152f); val area = text.box.inflate(8f); val a = word("2х = 8", 252f, 104f, 13f, most = 96f); val b = word("х = 4", 252f, 134f, 13f, most = 80f)
        val pen = Trip(REST, .5f); pen.go(o(46, 46)); val tap = pen.tap(); pen.go(o(330, 170), .7f); val come = Span(tap.from + .2f, tap.from + .7f); val first = Span(come.to + .7f, come.to + 1.5f); val second = Span(first.to + .2f, first.to + .9f); seconds = second.to + 1.8f
        return@Scene {
            write(text); frame(area, knobs = false); panel(Rect(18f, 34f, 170f, 58f)); val press = Span(tap.from, tap.to + .1f).seen(t, .08f)
            button("Реши", Rect(22f, 38f, 64f, 54f), true, press); button("Проверь", Rect(66f, 38f, 114f, 54f)); button("Подскажи", Rect(116f, 38f, 166f, 54f))
            val x = mix(140f, 0f, come.soft(t)); moved(o(x, 0f)) { panel(Rect(194f, 8f, 312f, 150f)); neit(o(220, 52), 2f, t > second.to); label(if (t < first.from) "Думаю…" else "Смотри:", o(238, 40), c.mute, 9f, center = false); write(a, first.even(t), blue); write(b, second.even(t), orange, 2.1f) }
            ring(pen.where(tap.from), tap.from); pen(pen); note("обвели — выбрали, что нужно", .2f, tap.to + .3f); note("Нейт отвечает рядом", first.from - .4f, seconds - .2f)
        }
    }

    val sums = Scene {
        val task = word("12 · 8 =", 124f, 70f, 18f, most = 150f); val answer = word("96", 0f, 70f, 18f, center = false, most = 44f); val x = task.box.right + 16
        val next = word("х = 5", 54f, 126f, 14f, most = 78f); val then = word("3х + 1 =", 184f, 126f, 14f, most = 126f); val result = word("16", 0f, 126f, 14f, center = false, most = 34f); val y = then.box.right + 13
        val pen = Trip(REST, .2f); val a = pen.write(task); pen.go(o(300, 100), .5f); val one = Span(a.to + .45f, a.to + 1.1f); pen.wait(.9f); val b = pen.write(next); val d = pen.write(then); pen.go(REST, .5f); val two = Span(d.to + .45f, d.to + 1f); seconds = two.to + 1.5f
        return@Scene {
            write(task, a.even(t), width = 2.1f); moved(o(x, 0f)) { write(answer, one.even(t), orange, 2.3f) }; write(next, b.even(t), blue, 1.9f); write(then, d.even(t), width = 1.9f); moved(o(y, 0f)) { write(result, two.even(t), orange, 2.1f) }
            pen(pen); note("написали «=» — ответ допишется сам", one.from - .2f, one.to + .7f); note("буквы тоже помнит", d.from, two.to + 1.2f)
        }
    }

    val type = Scene {
        val text = word("площадь круга", 160f, 104f, 17f, most = 256f); val area = text.box.inflate(10f); val pen = Trip(REST, .4f); pen.go(o(136, 50)); val print = pen.tap(); pen.go(o(240, 60), .4f); pen.wait(1.1f); pen.go(o(184, 50)); val hand = pen.tap(); pen.go(REST, .5f); val anew = Span(hand.to + .3f, hand.to + 2.1f); seconds = anew.to + 1f
        return@Scene {
            val typed = seen(print.from + .15f, hand.from + .15f); write(text, if (t > hand.from) anew.even(t) else 1f, width = 2f, alpha = if (t > hand.from + .15f) 1f else 1 - typed); label("площадь круга", area.center, size = 19f, alpha = typed); frame(area, knobs = false)
            panel(Rect(114f, 38f, 206f, 62f)); icon(DotIcons.Text, o(136, 50), t > print.from && t < hand.from, size = 14f); icon(DotIcons.Ink, o(184, 50), t > hand.from, size = 14f); for (one in listOf(print, hand)) ring(pen.where(one.from), one.from); pen(pen)
            note("«Т» — в печатный текст", print.from - .2f, print.to + 1.3f); note("перо — вашим почерком", hand.from - .2f, seconds - .2f)
        }
    }

    val insert = Scene {
        val names = listOf("Фото", "Таблица", "График", "Схема", "Наклейки", "Мои"); val icons = listOf(DotIcons.Photo, DotIcons.Table, DotIcons.Graph, DotIcons.Shapes, DotIcons.Sticker, DotIcons.Star)
        val pen = Trip(REST, .3f); pen.go(Stage.spot(DotIcons.Plus)); val tap = pen.tap(); pen.go(o(214, 62)); val pick = pen.tap(); pen.go(REST, .6f); val grow = Span(pick.to + .3f, pick.to + 1.7f); seconds = grow.to + 1.5f
        val curve = Track.of(60) { val x = -1.55f + 3.1f * it; o(160 + x * 42, 128 - x * x * 30) }
        return@Scene {
            tools(if (t > tap.from && t < pick.to) DotIcons.Plus else DotIcons.Pen); val p = seen(tap.from + .1f, pick.to + .2f)
            panel(Rect(80f, 34f, 240f, 126f), p); names.forEachIndexed { i, name -> val at = o(107f + i % 3 * 53, 56f + i / 3 * 42); if (i == 2 && t > pick.from) fill(Rect(at.x - 25, at.y - 18, at.x + 25, at.y + 21), c.panel2, 6f, p); icon(icons[i], at, alpha = p, size = 18f, tint = if (i == 2 && t > pick.from) c.orange else c.ink); label(name, at + o(0, 15), c.mute, 7f, p) }
            val a = seen(grow.from); val g = grow.even(t)
            if (a > 0) { scope.drawLine(c.mute.copy(alpha = a), o(82, 128), o(238, 128), 1.3f); scope.drawLine(c.mute.copy(alpha = a), o(160, 146), o(160, 46), 1.3f); line(curve, g, blue, 2.8f); label("y = x²", o(262, 66), c.ink, 9.5f, a) }
            for (one in listOf(tap, pick)) ring(pen.where(one.from), one.from); pen(pen); note("«+» кладёт на лист всё остальное", tap.from, pick.to); note("график — по формуле", grow.from, seconds - .2f)
        }
    }

    val lesson = Scene {
        val a = word("сила", 100f, 82f, 17f); val b = word("ток", 210f, 82f, 17f); val pen = Trip(REST, .8f); val one = pen.write(a, 1.1f); val two = pen.write(b, 1f); pen.go(o(340, 120), .5f)
        val hand = Trip(o(230, 200), pen.now + .3f); hand.go(o(210, 78)); val tap = hand.tap(); hand.go(o(250, 200), .5f); val play = Span(tap.from + .1f, tap.from + 2.2f); seconds = play.to + .6f
        return@Scene {
            write(a, one.even(t), width = 2f); write(b, two.even(t), if (t > tap.from) orange else ink, 2f); val on = t < two.to + .4f; val bar = Rect(56f, 118f, 264f, 146f); panel(bar)
            if (on) dot(o(72, 132), 5f + sin(t * 6) * .8f, c.red) else icon(if (t > play.from && t < play.to) DotIcons.Pause else DotIcons.Play, o(72, 132), tint = c.ink)
            val at = if (on) ((t - .4f) / (two.to)).coerceIn(0f, 1f) else if (t > tap.from) mix(.56f, .98f, play.even(t)) else 1f
            for (i in 0..41) { val x = 88 + i * 4f; val done = i / 41f <= at; val h = 3 + 7 * abs(sin(i * 1.7f) * cos(i * .6f)); if (on && !done) continue; scope.drawLine(if (done) c.orange else c.line2, o(x, 132 - h), o(x, 132 + h), 2f, StrokeCap.Round) }
            if (t < pen.now) pen(pen); finger(hand, seen(pen.now + .5f, seconds - .7f)); ring(o(210, 78), tap.from)
            note("пишете — урок записывается", .3f, two.to); note("коснулись слова — слышно, что говорили", tap.from - .4f, seconds - .1f)
        }
    }

    val hand = Scene {
        val letters = "абвгд"; val cells = letters.mapIndexed { i, one -> word("$one", 80f + i * 40, 66f, 16f) }; val text = word("пишет сама", 160f, 124f, 19f)
        val pen = Trip(REST, .2f); val spans = cells.map { pen.write(it, .5f) }; pen.go(o(340, 110), .6f); val self = Span(pen.now + .3f, pen.now + 2.7f); seconds = self.to + 1.3f
        return@Scene {
            for (i in cells.indices) { scope.drawRect(c.line2, o(62f + i * 40, 40f), androidx.compose.ui.geometry.Size(36f, 38f), style = Stroke(1f)); label("${letters[i]}", o(67f + i * 40, 46f), c.dim, 6.5f); write(cells[i], spans[i].even(t), width = 1.9f) }
            if (t < pen.now) pen(pen); write(text, self.even(t), blue, 2.2f); if (self.even(t) in .001f..<1f) dot(text.tip(self.even(t)), 3.4f, c.orange, .9f)
            note("показали буквы — или просто пишете", .2f, spans.last().to); note("программа пишет вашей рукой", self.from, seconds - .1f)
        }
    }

    // ------------------------------------------------------------ найти и не потерять

    val sides = Scene {
        val text = word("лист", 160f, 96f, 18f); val hand = Trip(o(60, 200), .3f); hand.go(o(60, 110)); val open = hand.drag(o(168, 104), .8f); hand.go(o(150, 120), .8f); val shut = hand.drag(o(50, 118), .6f); hand.go(o(250, 116), .7f); val right = hand.drag(o(146, 108), .8f); hand.go(o(200, 210), .6f); seconds = hand.now + 1.2f
        return@Scene {
            val a = open.soft(t) - shut.soft(t); val b = right.soft(t); moved(o(56 * a - 60 * b, 0f)) { write(text, width = 2f) }
            moved(o(-122f * (1 - a), 0f)) { panel(Rect(4f, 6f, 116f, 150f)); label("Рисунки", o(16, 22), size = 9.5f, center = false); listOf("Физика", "Черновик", "Химия").forEachIndexed { i, name -> val y = 48f + i * 32; fill(Rect(12f, y - 13, 108f, y + 13), if (i == 0) c.panel2 else c.panel, 6f); icon(if (i == 1) DotIcons.Canvas else DotIcons.Paper, o(24f, y), tint = c.mute); label(name, o(36f, y), size = 8.5f, center = false) } }
            moved(o(130f * (1 - b), 0f)) { panel(Rect(196f, 6f, 316f, 150f)); listOf(DotIcons.Sheets, DotIcons.Layers, DotIcons.Talk, DotIcons.Mic).forEachIndexed { i, one -> icon(one, o(240f + i * 20, 22f), size = 12f) }; neit(o(214, 31), .9f); neit(o(256, 104), 3f, true); label("Спросите меня", o(256, 124), c.mute, 8.5f) }
            finger(hand, seen(.3f, seconds - .8f)); note("пальцем вправо — другие рисунки", open.from - .3f, open.to + .6f); note("обратно — закрыть", shut); note("влево — Нейт, листы, слои, урок", right.from - .2f, seconds - .1f)
        }
    }

    val button = Scene {
        val text = word("кнопка", 160f, 92f, 19f); val pen = Trip(REST, .2f); val a = pen.write(text, 1.6f); pen.go(o(text.box.right - 34, 70f), .6f); val wipe = pen.draw(Track.soft(listOf(o(text.box.right - 34, 74f), o(text.box.right - 12, 94f), o(text.box.right + 6, 76f))), 1f); pen.go(o(120, 126), .6f); val b = pen.draw(Track.soft(listOf(o(text.box.left, 108f), o(160, 104), o(text.box.right, 109f))), .8f); pen.go(REST, .5f); seconds = pen.now + .8f
        return@Scene {
            val press = Span(wipe.from - .3f, wipe.to + .1f).seen(t)
            for (one in text.tracks) { val x = one.box.center.x; val over = x > text.box.right - 36; val time = wipe.from + (wipe.to - wipe.from) * ((x - text.box.right + 34) / 40); line(one, ((a.even(t) * text.length - text.tracks.takeWhile { it !== one }.sumOf { it.length.toDouble() }.toFloat()) / one.length.coerceAtLeast(.01f)).coerceIn(0f, 1f), width = 2.1f, alpha = if (over) 1 - ((t - time) / .15f).coerceIn(0f, 1f) else 1f) }
            line(Track.soft(listOf(o(text.box.left, 108f), o(160, 104), o(text.box.right, 109f))), b.even(t), orange, 2.5f); if (press > 0) { val at = pen.where(t); dot(at, 9f, c.panel, .7f * press); scope.drawCircle(c.mute.copy(alpha = press), 9f, at, style = Stroke(1.2f)) }
            pen(pen, button = press); note("держите кнопку — перо стало ластиком", wipe.from - .3f, wipe.to + .1f); note("отпустили — снова пишет", b.from - .3f, b.to + .8f)
        }
    }

    val pick = Scene {
        val spot = Color(0xFF9A78AE); val hand = Trip(o(110, 200), .3f); hand.go(o(96, 82)); val hold = hand.hold(1f); hand.go(o(110, 200), .5f); val wavy = wave(168f, 88f, 104f, 12f, 2f); val pen = Trip(o(330, 150), hand.now - .2f); val draw = pen.draw(wavy, 1.3f); pen.go(REST, .5f); seconds = pen.now + .8f
        return@Scene {
            scope.drawCircle(spot, 27f, o(96, 82)); scope.drawCircle(ink, 27f, o(96, 82), style = Stroke(2f)); val a = seen(hold.from + .4f, hold.to + .15f)
            finger(hand, seen(.3f, hold.to + .4f)); if (a > 0) { dot(o(96, 40), 17f, c.panel, a); dot(o(96, 40), 13f, spot, a); scope.drawCircle(c.line2.copy(alpha = c.line2.alpha * a), 17f, o(96, 40), style = Stroke(1f)) }
            line(wavy, draw.even(t), spot, 3.6f); if (t > hand.now - .2f) pen(pen); note("задержите палец на цвете", hold.from - .2f, hold.to + .2f); note("перо взяло этот цвет", draw.from, draw.to + .8f)
        }
    }

    val shelf = Scene {
        val hand = Trip(o(120, 200), .4f); hand.go(o(66, 92)); val hold = hand.hold(.7f); hand.go(o(136, 104), .5f); val put = hand.tap(); hand.go(o(230, 210), .6f); val fly = Span(put.to + .15f, put.to + .9f); seconds = fly.to + 1.6f
        return@Scene {
            fun chip(text: String, x: Float, on: Boolean, big: Float = 0f) { val w = wide(text, 8f) + 18; val b = Rect(x, 14f, x + w, 32f).inflate(big * 2); fill(b, if (on) c.panel2 else c.panel, 6f); scope.drawRoundRect(if (on) c.orange else c.line2, b.topLeft, b.size, androidx.compose.ui.geometry.CornerRadius(6f), style = Stroke(1f)); label(text, b.center, size = 8f) }
            val land = Span(fly.to - .1f, fly.to + .3f).seen(t); chip("Все", 24f, true); chip("Учёба", 68f, false, land); chip("Корзина", 132f, false)
            listOf("Физика", "Черновик", "Химия").forEachIndexed { i, name -> val gone = if (i == 0) fly.soft(t) else 0f; val at = mix(o(66f + i * 94, 92f), o(92, 23), gone); val k = (1 - gone * .85f) * if (i == 0) 1 - .06f * Span(hold.from, put.to).seen(t) else 1f; moved(at, k, pivot = Offset.Zero) { panel(Rect(-40f, -40f, 40f, 40f), 1 - min1(gone * 1.2f - .2f)); label(name, o(0, 28), size = 8.5f, alpha = 1 - min1(gone * 1.6f)); line(wave(-26f, -8f + i * 3, 52f, 6f + i * 2, 1.5f + i), color = listOf(blue, orange, green)[i], width = 2f, alpha = 1 - min1(gone * 1.6f)) } }
            val m = seen(hold.to - .1f, put.to + .1f); panel(Rect(84f, 62f, 204f, 146f), m); listOf("Переименовать" to DotIcons.Edit, "В папку" to DotIcons.Folder, "В корзину" to DotIcons.Trash).forEachIndexed { i, (name, icon) -> val y = 77f + i * 27; if (i == 1 && t > put.from) fill(Rect(88f, y - 12, 200f, y + 12), c.panel2, 5f, m); icon(icon, o(98f, y), alpha = m); label(name, o(112f, y), size = 8f, alpha = m, center = false) }
            wait(o(66, 92), hold); ring(o(136, 104), put.from); finger(hand, seen(.4f, seconds - 1.4f)); note("задержите палец на тетради", hold.from - .2f, hold.to + .2f); note("тетрадь — в папке", fly.to, seconds - .1f)
        }
    }
}
