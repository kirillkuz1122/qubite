package online.qubiteapp.app.ui

/**
 * Значки из точек на сетке 20×20 (DESIGN_SYSTEM §7): x, y, радиус подряд.
 * Общие взяты из `packages/ui/src/icons.tsx`, инструменты рисования добавлены в том же стиле.
 */
object DotIcons {
    val Back = floatArrayOf(4f, 10f, 1.7f, 8f, 6f, 1.5f, 8f, 14f, 1.5f, 12f, 10f, 1.4f, 16f, 10f, 1.4f)
    val Close = floatArrayOf(4f, 4f, 1.5f, 7f, 7f, 1.5f, 10f, 10f, 1.5f, 13f, 13f, 1.5f, 16f, 16f, 1.5f, 16f, 4f, 1.5f, 13f, 7f, 1.5f, 7f, 13f, 1.5f, 4f, 16f, 1.5f)
    val Plus = floatArrayOf(10f, 3f, 1.8f, 10f, 6.5f, 1.8f, 10f, 10f, 1.8f, 10f, 13.5f, 1.8f, 10f, 17f, 1.8f, 3f, 10f, 1.8f, 6.5f, 10f, 1.8f, 13.5f, 10f, 1.8f, 17f, 10f, 1.8f)
    val More = floatArrayOf(4f, 10f, 1.9f, 10f, 10f, 1.9f, 16f, 10f, 1.9f)
    val Undo = floatArrayOf(4f, 8f, 1.7f, 7.5f, 4.5f, 1.4f, 7.5f, 11.5f, 1.4f, 8.3f, 8f, 1.3f, 12.3f, 8f, 1.3f, 15.6f, 10f, 1.3f, 16.5f, 13.5f, 1.3f, 14f, 16.5f, 1.3f, 10f, 17f, 1.3f)
    val Trash = floatArrayOf(8f, 3f, 1.4f, 12f, 3f, 1.4f, 4f, 6f, 1.4f, 10f, 6f, 1.4f, 16f, 6f, 1.4f, 6f, 10f, 1.4f, 14f, 10f, 1.4f, 6f, 14f, 1.4f, 14f, 14f, 1.4f, 7f, 18f, 1.4f, 13f, 18f, 1.4f)
    val Ink = floatArrayOf(3f, 13.5f, 1.2f, 5.5f, 10.5f, 1.4f, 8f, 8f, 1.6f, 10.5f, 10.3f, 1.6f, 13f, 12.6f, 1.4f, 15.5f, 10f, 1.2f, 17.5f, 6.5f, 1.1f, 5f, 17.5f, 1f, 10f, 17.5f, 1f, 15f, 17.5f, 1f)
    val Download = floatArrayOf(10f, 3.5f, 1.4f, 10f, 7.8f, 1.4f, 10f, 12.3f, 1.7f, 6.5f, 9f, 1.4f, 13.5f, 9f, 1.4f, 3f, 17f, 1.3f, 7.7f, 17f, 1.3f, 12.3f, 17f, 1.3f, 17f, 17f, 1.3f)
    val Upload = floatArrayOf(10f, 12.5f, 1.4f, 10f, 8.2f, 1.4f, 10f, 3.7f, 1.7f, 6.5f, 7f, 1.4f, 13.5f, 7f, 1.4f, 3f, 17f, 1.3f, 7.7f, 17f, 1.3f, 12.3f, 17f, 1.3f, 17f, 17f, 1.3f)
    val Send = floatArrayOf(4f, 10f, 1.7f, 8f, 10f, 1.7f, 12f, 10f, 1.7f, 16f, 10f, 1.7f, 12f, 6f, 1.7f, 12f, 14f, 1.7f, 8.5f, 3f, 1.4f, 8.5f, 17f, 1.4f)
    val Pen = floatArrayOf(15.5f, 3.5f, 1.7f, 13f, 6f, 1.7f, 10.5f, 8.5f, 1.7f, 8f, 11f, 1.7f, 5.7f, 13.5f, 1.4f, 4f, 16.5f, 1f)
    val Fountain = floatArrayOf(10f, 2.8f, 1.5f, 7.5f, 6f, 1.5f, 12.5f, 6f, 1.5f, 6.2f, 9.6f, 1.5f, 13.8f, 9.6f, 1.5f, 10f, 9.8f, 1.2f, 8f, 13f, 1.4f, 12f, 13f, 1.4f, 10f, 16.8f, 1.2f)
    val Pencil = floatArrayOf(16f, 3f, 1.5f, 14f, 5f, 1.5f, 12f, 7f, 1.5f, 10f, 9f, 1.5f, 8f, 11f, 1.5f, 6f, 13f, 1.2f, 4.4f, 15f, 0.9f, 3f, 17f, 0.7f)
    val Highlighter = floatArrayOf(14.5f, 3.5f, 2f, 11.7f, 6.3f, 2f, 8.9f, 9.1f, 2f, 3.5f, 16.5f, 1.6f, 7f, 16.5f, 1.6f, 10.5f, 16.5f, 1.6f, 14f, 16.5f, 1.6f)
    val Eraser = floatArrayOf(12f, 4f, 1.6f, 15f, 7f, 1.6f, 9f, 7f, 1.6f, 12f, 10f, 1.6f, 6f, 10f, 1.6f, 9f, 13f, 1.6f, 4f, 17f, 1.1f, 8f, 17f, 1.1f, 12f, 17f, 1.1f, 16f, 17f, 1.1f)
    val Lasso = floatArrayOf(10f, 3f, 1.3f, 14.6f, 4.3f, 1.3f, 17f, 8f, 1.3f, 14.6f, 11.7f, 1.3f, 10f, 13f, 1.3f, 5.4f, 11.7f, 1.3f, 3f, 8f, 1.3f, 5.4f, 4.3f, 1.3f, 6.5f, 15f, 1.2f, 8f, 17.6f, 1.2f)
    val Redo = floatArrayOf(16f, 8f, 1.7f, 12.5f, 4.5f, 1.4f, 12.5f, 11.5f, 1.4f, 11.7f, 8f, 1.3f, 7.7f, 8f, 1.3f, 4.4f, 10f, 1.3f, 3.5f, 13.5f, 1.3f, 6f, 16.5f, 1.3f, 10f, 17f, 1.3f)
    val Share = floatArrayOf(10f, 3f, 1.6f, 7.2f, 5.8f, 1.3f, 12.8f, 5.8f, 1.3f, 10f, 7f, 1.3f, 10f, 11f, 1.3f, 4f, 11f, 1.3f, 4f, 15f, 1.3f, 6f, 17.5f, 1.3f, 10f, 17.5f, 1.3f, 14f, 17.5f, 1.3f, 16f, 15f, 1.3f, 16f, 11f, 1.3f)
    val Paper = floatArrayOf(5f, 3f, 1.3f, 10f, 3f, 1.3f, 15f, 3f, 1.3f, 5f, 7f, 1.3f, 15f, 7f, 1.3f, 5f, 11f, 1.3f, 15f, 11f, 1.3f, 5f, 17f, 1.3f, 10f, 17f, 1.3f, 15f, 17f, 1.3f, 10f, 8f, 1f, 10f, 12f, 1f)
    val Canvas = floatArrayOf(3f, 6f, 1.3f, 3f, 3f, 1.3f, 6f, 3f, 1.3f, 14f, 3f, 1.3f, 17f, 3f, 1.3f, 17f, 6f, 1.3f, 17f, 14f, 1.3f, 17f, 17f, 1.3f, 14f, 17f, 1.3f, 6f, 17f, 1.3f, 3f, 17f, 1.3f, 3f, 14f, 1.3f, 10f, 10f, 2f)
    val Copy = floatArrayOf(4f, 4f, 1.3f, 8f, 4f, 1.3f, 12f, 4f, 1.3f, 4f, 8f, 1.3f, 4f, 12f, 1.3f, 9f, 9f, 1.3f, 13f, 9f, 1.3f, 16.5f, 9f, 1.3f, 9f, 13f, 1.3f, 9f, 16.5f, 1.3f, 13f, 16.5f, 1.3f, 16.5f, 16.5f, 1.3f, 16.5f, 13f, 1.3f)
    val Eye = floatArrayOf(1.2f, 10f, 1f, 4.6f, 7.4f, 1f, 10f, 6.2f, 1f, 15.4f, 7.4f, 1f, 18.8f, 10f, 1f, 15.4f, 12.6f, 1f, 10f, 13.8f, 1f, 4.6f, 12.6f, 1f, 10f, 10f, 2.5f)
    val EyeOff = floatArrayOf(1.2f, 8.6f, 1f, 5f, 11.2f, 1f, 10f, 12.3f, 1f, 15f, 11.2f, 1f, 18.8f, 8.6f, 1f, 5.2f, 15.2f, 0.9f, 10f, 16.4f, 0.9f, 14.8f, 15.2f, 0.9f)
    val Lock = floatArrayOf(7f, 6.3f, 1.2f, 8f, 3.5f, 1.2f, 12f, 3.5f, 1.2f, 13f, 6.3f, 1.2f, 5f, 9.8f, 1.4f, 10f, 9.8f, 1.4f, 15f, 9.8f, 1.4f, 5f, 13.6f, 1.4f, 15f, 13.6f, 1.4f, 5f, 17.2f, 1.4f, 10f, 17.2f, 1.4f, 15f, 17.2f, 1.4f, 10f, 13.5f, 1.5f)
    val Up = floatArrayOf(4f, 13f, 1.6f, 7f, 10f, 1.6f, 10f, 7f, 1.6f, 13f, 10f, 1.6f, 16f, 13f, 1.6f)
    val Down = floatArrayOf(4f, 7f, 1.6f, 7f, 10f, 1.6f, 10f, 13f, 1.6f, 13f, 10f, 1.6f, 16f, 7f, 1.6f)
    val Edit = floatArrayOf(15.5f, 4.5f, 1.7f, 12.7f, 7.3f, 1.4f, 9.9f, 10.1f, 1.4f, 7.1f, 12.9f, 1.4f, 4.3f, 15.7f, 1.2f, 9f, 17f, 1f, 13f, 17f, 1f, 17f, 17f, 1f)
    /** Три листа стопкой, со сдвигом. */
    val Layers = floatArrayOf(7.6f, 4f, 1.6f, 11f, 4f, 1.6f, 14.4f, 4f, 1.6f, 17.6f, 4f, 1.6f, 5.2f, 10f, 1.6f, 8.6f, 10f, 1.6f, 12f, 10f, 1.6f, 15.2f, 10f, 1.6f, 2.6f, 16f, 1.6f, 6f, 16f, 1.6f, 9.4f, 16f, 1.6f, 12.8f, 16f, 1.6f)
    val Fill = floatArrayOf(9f, 3f, 1.2f, 6.2f, 6f, 1.5f, 12f, 6f, 1.5f, 3.8f, 9.3f, 1.6f, 9f, 9f, 1.9f, 14.4f, 9.3f, 1.6f, 6.2f, 12.6f, 1.5f, 11.9f, 12.6f, 1.5f, 9f, 15.4f, 1.3f, 16.8f, 13.4f, 1.1f, 16.8f, 16.6f, 1.6f)
    /** Дрожащая линия сверху, ровная снизу. */
    val Steady = floatArrayOf(2.5f, 6.5f, 1f, 5f, 4f, 1f, 7.5f, 7.4f, 1f, 10f, 3.8f, 1f, 12.5f, 7f, 1f, 15f, 4.4f, 1f, 17.5f, 6.4f, 1f, 2.5f, 14.8f, 1.4f, 6f, 13f, 1.4f, 10f, 12.4f, 1.4f, 14f, 13f, 1.4f, 17.5f, 14.8f, 1.4f)
    val Group = floatArrayOf(3f, 3f, 1.3f, 7f, 3f, 1f, 13f, 3f, 1f, 17f, 3f, 1.3f, 3f, 7f, 1f, 17f, 7f, 1f, 3f, 13f, 1f, 17f, 13f, 1f, 3f, 17f, 1.3f, 7f, 17f, 1f, 13f, 17f, 1f, 17f, 17f, 1.3f, 7.6f, 8f, 1.9f, 12.4f, 12f, 1.9f)
    val Keyboard = floatArrayOf(3f, 6f, 1.3f, 6.5f, 6f, 1.3f, 10f, 6f, 1.3f, 13.5f, 6f, 1.3f, 17f, 6f, 1.3f, 3f, 10f, 1.3f, 6.5f, 10f, 1.3f, 10f, 10f, 1.3f, 13.5f, 10f, 1.3f, 17f, 10f, 1.3f, 6.5f, 14f, 1.3f, 10f, 14f, 1.3f, 13.5f, 14f, 1.3f)
    val Minus = floatArrayOf(4f, 10f, 1.5f, 8f, 10f, 1.5f, 12f, 10f, 1.5f, 16f, 10f, 1.5f)
    val Center = floatArrayOf(3f, 5f, 1.3f, 6.5f, 5f, 1.3f, 10f, 5f, 1.3f, 13.5f, 5f, 1.3f, 17f, 5f, 1.3f, 6.5f, 10f, 1.3f, 10f, 10f, 1.3f, 13.5f, 10f, 1.3f, 3f, 15f, 1.3f, 6.5f, 15f, 1.3f, 10f, 15f, 1.3f, 13.5f, 15f, 1.3f, 17f, 15f, 1.3f)
    /** Буква «Т». */
    val Text = floatArrayOf(4f, 4f, 1.5f, 7f, 4f, 1.5f, 10f, 4f, 1.5f, 13f, 4f, 1.5f, 16f, 4f, 1.5f, 10f, 7.2f, 1.5f, 10f, 10.4f, 1.5f, 10f, 13.6f, 1.5f, 10f, 16.8f, 1.5f)
    val Paste = floatArrayOf(5f, 5f, 1.2f, 5f, 9f, 1.2f, 5f, 13f, 1.2f, 5f, 17f, 1.2f, 10f, 17f, 1.2f, 15f, 17f, 1.2f, 15f, 13f, 1.2f, 15f, 9f, 1.2f, 15f, 5f, 1.2f, 10f, 3.6f, 1.8f, 10f, 9f, 1.2f, 10f, 13f, 1.2f)
}
