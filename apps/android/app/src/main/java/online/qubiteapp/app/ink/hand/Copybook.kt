package online.qubiteapp.app.ink.hand

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkStroke

/**
 * Прописи: листы, где человек один раз пишет буквы и короткий текст своим почерком. Это обычная тетрадь с печатной основой,
 * поэтому она сохраняется, синхронизируется и правится как все.
 *
 * Раскладка клеток зависит только от номера листа: менять её нельзя, иначе написанное попадёт не в свои буквы.
 */
object Copybook {
    /** Что написать в клетке (или строке) и где она. */
    class Cell(val text: String, val box: Box, val line: Boolean = false) {
        /** Строка, на которой стоят буквы. */
        val base get() = box.top + box.height * if (line) .74f else .70f
    }

    const val TITLE = "Мой почерк"
    const val PREFIX = "hand:"
    private const val COLUMNS = 9
    private const val WIDE = 104f
    private const val HIGH = 122f
    private const val LEFT = 32f
    private const val TOP = 110f

    private val LETTERS = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя"
    private val sheets: List<List<Cell>> = listOf(
        // Каждая буква дважды: у почерка нет двух одинаковых. Трудные — ещё раз, в конце.
        grid((LETTERS.flatMap { listOf(it, it) } + "ддддттиишшмм".toList()).map(Char::toString)),
        grid((LETTERS.uppercase().filter { it !in "ЪЫЬ" }.toList() + "ДД".toList() + "0123456789".flatMap { listOf(it, it) } + ".,!?:;()-=+×/<>%√".toList()).map(Char::toString)),
        grid(("abcdefghijklmnopqrstuvwxyz".toList() + "ABCDEFGHIKLMNPQRSTUVWX".toList() + "αβγλμπρφωΔΩ°²".toList()).map(Char::toString)),
        lines(listOf(
            "Дедушка Данил подарил внуку дудку и медаль.",
            "Съешь ещё этих мягких французских булок,",
            "да выпей же чаю.",
            "Тело движется по прямой с ускорением.",
            "Дано: масса тела 2 кг, путь 15 м, время 3 с.",
            "Найти: скорость, силу и работу.",
            "Производная функции равна нулю в точке.",
            "Сделать к пятнице: физика, §12, задачи 3, 5.",
            "Ширина, шум, тишина, машина, мышь, щука.",
        )),
    )
    val count get() = sheets.size
    fun cells(sheet: Int): List<Cell> = sheets.getOrElse(sheet) { emptyList() }
    /** Номер листа прописей по основе страницы; -1 — это не прописи. */
    fun sheet(template: String) = if (template.startsWith(PREFIX)) template.removePrefix(PREFIX).toIntOrNull() ?: -1 else -1

    private fun grid(signs: List<String>) = signs.mapIndexed { i, sign ->
        val x = LEFT + i % COLUMNS * WIDE; val y = TOP + i / COLUMNS * HIGH
        Cell(sign, Box(x, y, x + WIDE, y + HIGH))
    }
    private fun lines(rows: List<String>) = rows.mapIndexed { i, row -> val y = TOP + i * 136f; Cell(row, Box(LEFT, y, 1000f - LEFT, y + 130f), line = true) }

    /** Штрихи клетки: куда попала середина штриха. Точка над «ё» чуть выше клетки всё равно её. */
    fun written(sheet: Int, strokes: List<InkStroke>): Map<Cell, List<InkStroke>> {
        val cells = cells(sheet)
        return strokes.groupBy { s -> cells.firstOrNull { it.box.contains(s.bounds.cx, s.bounds.cy) } }.entries.mapNotNull { (cell, all) -> cell?.let { it to all } }.toMap()
    }

    /** Печатная основа листа. Холст — в единицах листа. */
    fun draw(canvas: Canvas, sheet: Int, dark: Boolean) {
        val cells = cells(sheet)
        if (cells.isEmpty()) return
        val ink = if (dark) 0xFFA59C90.toInt() else 0xFF968D82.toInt()
        val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { color = ink; typeface = Typeface.SANS_SERIF }
        val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink and 0xFFFFFF or (0x40 shl 24); strokeWidth = 1f; style = Paint.Style.STROKE }
        text.textSize = 30f; text.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        canvas.drawText(if (cells[0].line) "Перепишите строки как пишете в тетради" else "Впишите буквы своим почерком", LEFT, 56f, text)
        text.textSize = 19f; text.typeface = Typeface.SANS_SERIF
        canvas.drawText("Лист ${sheet + 1} из $count. Пишите как обычно, не старайтесь: программа учится читать именно вас.", LEFT, 86f, text)
        for (cell in cells) {
            canvas.drawLine(cell.box.left + 8, cell.base, cell.box.right - 8, cell.base, rule)
            if (cell.line) { text.textSize = 22f; canvas.drawText(cell.text, cell.box.left + 4, cell.box.top + 24, text) }
            else { canvas.drawRect(cell.box.left, cell.box.top, cell.box.right, cell.box.bottom, rule); text.textSize = 24f; canvas.drawText(cell.text, cell.box.left + 8, cell.box.top + 26, text) }
        }
    }
}
