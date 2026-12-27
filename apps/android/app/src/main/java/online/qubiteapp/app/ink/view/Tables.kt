package online.qubiteapp.app.ink.view

import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Table

/** Раскладка таблицы: высота строк — по самому высокому тексту. */
object Tables {
    /** Отступ текста от линий, единицы листа. */
    const val PAD = 7f
    /** Пустая строка — место для письма от руки. */
    private const val LOW = 44f

    /** Та же левая верхняя точка и ширина; высота — сколько нужно тексту. */
    fun fit(cells: List<List<String>>, widths: List<Float>, size: Float, color: Int, head: Boolean, frame: Frame): Table {
        val whole = widths.sum().coerceAtLeast(.001f); val shares = widths.map { it / whole }
        val tall = cells.map { row -> maxOf(LOW, row.indices.maxOf { c -> if (row[c].isBlank()) 0f else RichText.height(row[c], size, shares[c] * frame.width - 2 * PAD) + 2 * PAD }) }
        val height = tall.sum()
        return Table(cells, shares, tall.map { it / height }, size, color, head, frame.resized(frame.width, height))
    }

    /** Новая пустая таблица. */
    fun empty(rows: Int, columns: Int, size: Float, color: Int, frame: Frame) = fit(List(rows) { List(columns) { "" } }, List(columns) { 1f }, size, color, true, frame)
}
