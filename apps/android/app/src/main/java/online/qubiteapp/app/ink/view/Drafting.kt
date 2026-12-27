package online.qubiteapp.app.ink.view

import kotlin.math.hypot
import online.qubiteapp.app.ink.engine.ShapeKind
import online.qubiteapp.app.ink.engine.curveNodes
import online.qubiteapp.app.ink.engine.lines
import online.qubiteapp.app.ink.model.InkStroke

/**
 * Фигура, которую ещё правят: видна на листе, но не записана. Её опорные точки можно тянуть; коснулся в стороне или сменил
 * инструмент — она встала на лист. [look] — каким пером, цветом и на каком слое.
 */
class Draft(val page: DocPage, val kind: ShapeKind, at: FloatArray, private val look: InkStroke) {
    /** Опорные точки, единицы листа: x, y, x, y… */
    var at = at
        private set
    var strokes = build()
        private set
    /** Кривую ещё ведут: точек много, узлы появятся, когда перо поднимут. */
    var rough = kind == ShapeKind.Curve
        private set

    private fun build() = (if (kind == ShapeKind.Curve && at.size > 60) listOf(at) else kind.lines(at, look.size))
        .map { InkStroke.figure(look.pen, look.color, look.size, it, look.place, look.opacity) }

    fun put(i: Int, x: Float, y: Float) { at = at.copyOf().also { it[i * 2] = x; it[i * 2 + 1] = y }; strokes = build() }
    fun lead(x: Float, y: Float) { at = at + floatArrayOf(x, y); strokes = build() }
    fun settle() { if (rough) { rough = false; at = curveNodes(at); strokes = build() } }
    /** Опорная точка рядом с (x, y); -1 — нет. */
    fun grip(x: Float, y: Float, reach: Float) = (0 until at.size / 2).filter { hypot(at[it * 2] - x, at[it * 2 + 1] - y) <= reach }.minByOrNull { hypot(at[it * 2] - x, at[it * 2 + 1] - y) } ?: -1
    val length: Float get() { var l = 0f; for (i in 2 until at.size step 2) l += hypot(at[i] - at[i - 2], at[i + 1] - at[i - 1]); return l }
}
