package online.qubiteapp.app.ink.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Симметрия: каждая линия повторяется отражённой или по кругу. */
enum class Symmetry(val title: String) { None("Нет"), Sides("Лево — право"), Tops("Верх — низ"), Four("На четыре"), Six("По кругу, 6"), Eight("По кругу, 8") }

/** Одна копия: отразить влево-вправо относительно центра, потом повернуть вокруг него. */
class Twin(private val cx: Float, private val cy: Float, private val flip: Boolean, angle: Float) {
    private val c = cos(angle); private val s = sin(angle)
    private fun side(x: Float) = if (flip) cx - x else x - cx
    fun x(x: Float, y: Float) = cx + side(x) * c - (y - cy) * s
    fun y(x: Float, y: Float) = cy + side(x) * s + (y - cy) * c
}

/** Копии вокруг центра (cx, cy); сама линия сюда не входит. */
fun Symmetry.twins(cx: Float, cy: Float): List<Twin> {
    fun around(n: Int) = List(n - 1) { Twin(cx, cy, false, 2 * PI.toFloat() * (it + 1) / n) }
    val half = PI.toFloat()
    return when (this) {
        Symmetry.None -> emptyList()
        Symmetry.Sides -> listOf(Twin(cx, cy, true, 0f))
        Symmetry.Tops -> listOf(Twin(cx, cy, true, half))
        Symmetry.Four -> listOf(Twin(cx, cy, true, 0f), Twin(cx, cy, true, half), Twin(cx, cy, false, half))
        Symmetry.Six -> around(6)
        Symmetry.Eight -> around(8)
    }
}
