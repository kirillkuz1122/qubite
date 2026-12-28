package online.qubiteapp.app.ink.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin
import online.qubiteapp.app.R
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.AtomBody
import online.qubiteapp.app.ui.Mood

/** Наклейка: [width] × [height] — её размер на листе. Рисуется в этих же единицах от левого верхнего угла. */
class Sticker(val name: String, val title: String, val width: Float, val height: Float, private val paint: Canvas.() -> Unit) {
    /** Картинка, у которой большая сторона — [pixels]. */
    fun picture(pixels: Int): Bitmap {
        val k = pixels / maxOf(width, height)
        return Bitmap.createBitmap(ceil(width * k).toInt(), ceil(height * k).toInt(), Bitmap.Config.ARGB_8888).also { Canvas(it).apply { scale(k, k); paint() } }
    }

    /** Записать в папку файлов тетради; имя одно и то же, поэтому вторая такая наклейка места не займёт. Не с главного потока. */
    fun save(folder: File): String {
        val file = "${UUID.nameUUIDFromBytes("qubite-sticker:$LOOK:$name".toByteArray())}.png"; val to = File(folder, file)
        if (!to.exists()) {
            folder.mkdirs(); val temp = File(folder, "$file.tmp")
            temp.outputStream().use { picture((maxOf(width, height) * SHARP).toInt().coerceAtMost(MOST)).compress(Bitmap.CompressFormat.PNG, 100, it) }
            temp.renameTo(to)
        }
        return file
    }

    private companion object {
        /** Рисунок поменяли — номер другой: файл под своим именем не меняется. */
        const val LOOK = 1
        /** Точек на единицу листа: чётко и на приближенном листе. */
        const val SHARP = 5
        const val MOST = 1_400
    }
}

/**
 * Наклейки и украшения. Большинство собраны из точек, как помощники Qubite (`assets/stickers.txt`); бумажки, ленты и рамки рисует
 * код. На листе наклейка — обычная картинка из файлов тетради: её видно на любом устройстве и на сайте.
 */
object Stickers {
    class Group(val title: String, val all: List<Sticker>)

    private var ready: List<Group>? = null
    /** Не с главного потока: первый раз читает рисунки. */
    @Synchronized fun groups(context: Context): List<Group> = ready ?: (listOf(Group("Помощники", friends(context))) + dotted(context) + Group("Бумага", paper())).also { ready = it }

    private val shown = LruCache<String, Bitmap>(120)
    fun preview(sticker: Sticker): Bitmap = shown[sticker.name] ?: sticker.picture(PREVIEW).also { shown.put(sticker.name, it) }

    // ------------------------------------------------------------ из точек

    /** Единиц листа на точку. */
    private const val DOT = 6.4f
    private const val PREVIEW = 200
    private const val INK = 0xFF1F1A17.toInt()
    private const val PAPER = 0xFFFFFCF6.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val SHADE = 0x291F1A17
    private const val ORANGE = 0xFFF7883E.toInt()
    private const val SKY = 0xFF3EA9E8.toInt()
    private const val GREEN = 0xFF3FAE69.toInt()
    private const val YELLOW = 0xFFEDB500.toInt()
    private val COLORS = mapOf(
        'k' to INK, 'w' to PAPER, 'o' to ORANGE, 'O' to 0xFFFFAD74.toInt(), 's' to SKY, 'S' to 0xFF8FD8FF.toInt(), 'g' to GREEN, 'G' to 0xFF90DEA5.toInt(), 'y' to YELLOW, 'Y' to 0xFFFFE163.toInt(),
        'r' to 0xFFC33F38.toInt(), 'R' to 0xFFF08B85.toInt(), 'd' to 0xFFE9E2D6.toInt(), 'm' to 0xFF968D82.toInt(), 'b' to 0xFF8A5A33.toInt(),
    )

    private fun solid(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private fun line(color: Int, width: Float) = solid(color).apply { style = Paint.Style.STROKE; strokeWidth = width; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private fun Path.spot(x: Float, y: Float, r: Float, round: Float = r / 2) = addRoundRect(x - r, y - r, x + r, y + r, round, round, Path.Direction.CW)

    /** Белая кромка, как у вырезанной наклейки, и лёгкая тень под ней. */
    private fun Canvas.cut(spots: List<Pair<Float, Float>>, dot: Float) {
        val r = dot * .95f; val path = Path(); for ((x, y) in spots) path.spot(x, y, r, dot * .85f)
        save(); translate(0f, dot * .28f); drawPath(path, solid(SHADE)); restore()
        drawPath(path, solid(WHITE))
    }

    private fun dotted(context: Context): List<Group> {
        val groups = ArrayList<Group>(); var all = ArrayList<Sticker>(); var head: String? = null; val rows = ArrayList<String>()
        fun done() { head?.let { val (name, title) = it.split(' ', limit = 2); all += dots(name, title, rows.toList()) }; head = null; rows.clear() }
        context.assets.open("stickers.txt").bufferedReader().useLines { lines ->
            for (line in lines.drop(1)) when {
                line.startsWith("# ") -> { done(); all = ArrayList(); groups += Group(line.drop(2), all) }
                line.startsWith("= ") -> { done(); head = line.drop(2) }
                else -> rows += line
            }
        }
        done()
        return groups
    }

    private fun dots(name: String, title: String, rows: List<String>): Sticker {
        val cells = rows.flatMapIndexed { y, row -> row.mapIndexedNotNull { x, c -> COLORS[c]?.let { Triple((x + 1.3f) * DOT, (y + 1.3f) * DOT, it) } } }
        return Sticker(name, title, (rows.maxOf { it.length } + 1.6f) * DOT, (rows.size + 1.7f) * DOT) {
            cut(cells.map { it.first to it.second }, DOT)
            for ((color, same) in cells.groupBy { it.third }) drawPath(Path().apply { for ((x, y) in same) spot(x, y, DOT * .45f) }, solid(color))
        }
    }

    // ------------------------------------------------------------ помощники

    private fun friends(context: Context): List<Sticker> {
        val font = Typeface.create(context.resources.getFont(R.font.fira_code), 600, false)
        fun one(kind: Atom, name: String, title: String, mood: Mood, words: String = "") = friend("$kind-$name", title, kind, mood, words, font)
        return listOf(
            one(Atom.Neit, "happy", "Нейт", Mood.Happy), one(Atom.Neit, "remember", "Запомни!", Mood.Idle, "Запомни!"), one(Atom.Neit, "why", "Почему?", Mood.Think, "Почему?"), one(Atom.Neit, "check", "Проверь!", Mood.Idle, "Проверь!"),
            one(Atom.Elik, "happy", "Элик", Mood.Idle), one(Atom.Elik, "idea", "Идея!", Mood.Happy, "Идея!"), one(Atom.Proto, "happy", "Прото", Mood.Happy), one(Atom.Proto, "done", "Готово!", Mood.Happy, "Готово!"),
            one(Atom.Foti, "happy", "Фоти", Mood.Happy), one(Atom.Foti, "rest", "Отдохни", Mood.Shut, "Отдохни"), one(Atom.Neit, "sad", "Ой", Mood.Sad, "Ой…"), one(Atom.Proto, "plan", "По плану", Mood.Idle, "По плану"),
        )
    }

    private fun friend(name: String, title: String, kind: Atom, mood: Mood, words: String, font: Typeface): Sticker {
        val p = 5.6f; val edge = p * 1.3f
        val text = solid(INK).apply { typeface = font; textSize = 24f }
        // Мысли над головой и подпрыгнувший рот не должны упереться в край.
        val body = kind.wide * p; val tall = (kind.high + if (mood == Mood.Think) 3.4f else 0f) * p
        val say = if (words.isEmpty()) 0f else text.measureText(words) + 32f; val high = 48f
        val lift = if (words.isEmpty()) 0f else maxOf(0f, high * .6f - (tall - kind.high * p))
        val width = edge * 2 + body + if (words.isEmpty()) 0f else say + 14f; val height = tall + lift + edge * 2
        return Sticker(name, title, width, height) {
            // Клюв торчит вбок: середина тела — без него.
            val x = edge + (kind.cells.maxOf { it.first } - kind.cells.minOf { it.first } + 1) / 2 * p; val y = height - edge
            save(); translate(x, y)
            cut(kind.cells.map { (u, h) -> u * p to -(h + .5f) * p } + if (kind.beak == null) emptyList() else (3..6).map { (.4f + it) * p to -kind.beak * p }, p)
            AtomBody(kind, p, 1).apply { still = true; this.mood = mood; move(1f, 0f) }.draw(this, 1f, when (kind) { Atom.Neit -> SKY; Atom.Proto -> INK; Atom.Elik -> YELLOW; Atom.Foti -> ORANGE }, PAPER, INK)
            restore()
            if (words.isEmpty()) return@Sticker
            val left = edge + body + 14f; val box = RectF(left, 2f, left + say - 4f, high)
            val bubble = Path().apply { addRoundRect(box, 16f, 16f, Path.Direction.CW); op(Path().apply { moveTo(left + 3, high * .5f); lineTo(left - 13, high * .82f); lineTo(left + 12, high * .8f); close() }, Path.Op.UNION) }
            drawPath(bubble, solid(WHITE)); drawPath(bubble, line(INK, 2.6f)); drawText(words, box.centerX() - text.measureText(words) / 2, box.centerY() + 8.5f, text)
        }
    }

    // ------------------------------------------------------------ бумажки, ленты, рамки

    private fun paper(): List<Sticker> = listOf(
        note("yellow", "Жёлтая бумажка", 0xFFFFE98A.toInt(), 0xFFE9C94B.toInt()), note("sky", "Голубая бумажка", 0xFFC4E8FF.toInt(), 0xFF8CCBF2.toInt()),
        note("green", "Зелёная бумажка", 0xFFC6EDD1.toInt(), 0xFF93D3A6.toInt()), note("peach", "Персиковая бумажка", 0xFFFFD3BA.toInt(), 0xFFF5A77C.toInt()),
        tape("dots", "Лента в точку", ORANGE) { w, h -> for (i in 0..(w / 22).toInt()) for (j in 0..1) drawPath(Path().apply { spot(i * 22f + j * 11 + 6, h * (.3f + j * .4f), 4f) }, solid(0x99FFFFFF.toInt())) },
        tape("stripes", "Лента в полоску", SKY) { w, h -> for (i in -2..(w / 20).toInt()) drawLine(i * 20f, h + 6, i * 20f + h + 12, -6f, line(0x88FFFFFF.toInt(), 7f)) },
        tape("check", "Лента в клетку", GREEN) { w, h -> for (i in 0..(w / 16).toInt()) drawRect(i * 16f, 0f, i * 16f + 7, h, solid(0x44FFFFFF)); for (j in 0..2) drawRect(0f, j * 16f + 2, w, j * 16f + 9, solid(0x44FFFFFF)) },
        tape("wave", "Лента с волной", YELLOW) { w, h -> drawPath(wave(w, h / 2, 22f, 8f), line(0xAAFFFFFF.toInt(), 5f)) },
        ribbon("orange", "Плашка для темы", ORANGE, 0xFFC4601F.toInt()), ribbon("sky", "Голубая плашка", 0xFF71CFFF.toInt(), 0xFF2B86BD.toInt()),
        Sticker("frame-dots", "Рамка из точек", 400f, 200f) { for ((n, at) in along(RectF(10f, 10f, 390f, 190f), 24f, 15f).withIndex()) drawPath(Path().apply { spot(at.first, at.second, if (n % 2 == 0) 4.6f else 3f) }, solid(if (n % 2 == 0) ORANGE else SKY)) },
        Sticker("frame-dash", "Рамка для формулы", 400f, 160f) { drawRoundRect(RectF(6f, 6f, 394f, 154f), 26f, 26f, line(GREEN, 5f).apply { pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f) }) },
        Sticker("line-dots", "Черта из точек", 700f, 20f) { for (i in 0 until 47) drawPath(Path().apply { spot(9f + i * 14.8f, 10f, 3.6f) }, solid(listOf(ORANGE, SKY, YELLOW, GREEN)[i % 4])) },
        Sticker("line-wave", "Волнистая черта", 700f, 28f) { save(); translate(6f, 0f); drawPath(wave(688f, 14f, 24f, 8f), line(SKY, 5f)); restore() },
    )

    private fun wave(width: Float, y: Float, step: Float, high: Float) = Path().apply { moveTo(0f, y); var x = 0f; while (x < width) { x = minOf(width, x + 2); lineTo(x, y + high * sin(x / step * PI.toFloat())) } }
    /** Места через [step] вдоль рамки со скруглением [round]. */
    private fun along(box: RectF, round: Float, step: Float): List<Pair<Float, Float>> {
        val way = android.graphics.PathMeasure(Path().apply { addRoundRect(box, round, round, Path.Direction.CW) }, true); val n = (way.length / step).toInt() / 2 * 2; val at = FloatArray(2)
        return List(n) { way.getPosTan(way.length * it / n, at, null); at[0] to at[1] }
    }

    /** Липкая бумажка: на ней пишут сверху. */
    private fun note(name: String, title: String, color: Int, fold: Int) = Sticker("note-$name", title, 250f, 256f) {
        val s = 240f; val f = 42f; val x = 5f; val y = 2f
        val sheet = Path().apply { moveTo(x + 8, y); lineTo(x + s - 8, y); quadTo(x + s, y, x + s, y + 8); lineTo(x + s, y + s - f); lineTo(x + s - f, y + s); lineTo(x + 8, y + s); quadTo(x, y + s, x, y + s - 8); lineTo(x, y + 8); quadTo(x, y, x + 8, y); close() }
        save(); translate(0f, 7f); drawPath(sheet, solid(SHADE)); restore(); drawPath(sheet, solid(color))
        drawPath(Path().apply { moveTo(x + s, y + s - f); lineTo(x + s - f + 8, y + s - f); quadTo(x + s - f, y + s - f, x + s - f, y + s - f + 8); lineTo(x + s - f, y + s); close() }, solid(fold))
    }

    /** Декоративная лента: полупрозрачная, края оборваны зубчиками. */
    private fun tape(name: String, title: String, color: Int, pattern: Canvas.(Float, Float) -> Unit) = Sticker("tape-$name", title, 320f, 46f) {
        val w = 320f; val h = 46f; val teeth = 6; val t = h / teeth
        val edge = Path().apply { moveTo(5f, 0f); lineTo(w - 5, 0f); for (i in 0 until teeth) { lineTo(w, t * (i + .5f)); lineTo(w - 5, t * (i + 1)) }; lineTo(5f, h); for (i in teeth - 1 downTo 0) { lineTo(0f, t * (i + .5f)); lineTo(5f, t * i) }; close() }
        save(); clipPath(edge); drawColor(color and 0xFFFFFF or (0xCC shl 24)); pattern(w, h); restore()
    }

    /** Плашка, на которой пишут тему: хвосты ленты загнуты назад. */
    private fun ribbon(name: String, title: String, color: Int, dark: Int) = Sticker("ribbon-$name", title, 460f, 92f) {
        for (side in listOf(1f, -1f)) {
            save(); if (side < 0) { translate(460f, 0f); scale(-1f, 1f) }
            drawPath(Path().apply { moveTo(4f, 22f); lineTo(70f, 22f); lineTo(70f, 88f); lineTo(4f, 88f); lineTo(24f, 55f); close() }, solid(color))
            drawPath(Path().apply { moveTo(44f, 74f); lineTo(70f, 74f); lineTo(70f, 88f); close() }, solid(dark)); restore()
        }
        drawRoundRect(RectF(44f, 4f, 416f, 74f), 10f, 10f, solid(color)); drawRoundRect(RectF(54f, 12f, 406f, 66f), 6f, 6f, line(0x66FFFFFF, 2.4f))
    }
}
