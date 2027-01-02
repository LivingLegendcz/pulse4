package app.pulse4.figure

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Plochý obrys stojící figuríny zepředu a zezadu vedle sebe: u každého bodu sval, který je na tom místě vidět.
 * Kreslí se z něj ikona cviku, takže svaly na ní leží přesně tam, kde svítí na velké figuríně. Spočítá se jednou.
 */
class BodyMap private constructor(val width: Int, val height: Int, private val cells: ByteArray) {
    /** Barvy po řádcích; [lit] dostane sval, [body] platí pro zbytek těla a mimo tělo je průhledno. */
    fun paint(body: Int, lit: (Muscle) -> Int?): IntArray {
        val colors = IntArray(Muscle.entries.size) { lit(Muscle.entries[it]) ?: body }
        return IntArray(cells.size) { i -> cells[i].toInt().let { if (it == OUTSIDE) 0 else if (it == PLAIN) body else colors[it] } }
    }

    companion object {
        private const val OUTSIDE = -2
        private const val PLAIN = -1
        private const val HEIGHT = 192

        val standing: BodyMap by lazy {
            val mesh = BodyMesh.body
            val at = mesh.posed(FigureScene(Demo(Movements.standing, "", Demo.Seat.NONE)).at(0.0).bones)
            val low = at.minOf { it.y }
            val scale = (HEIGHT - 1) / (at.maxOf { it.y } - low)
            val half = ceil(at.maxOf { abs(it.z) } * scale).toInt() + 1
            val cells = ByteArray(half * 4 * HEIGHT) { OUTSIDE.toByte() }
            val depth = DoubleArray(cells.size) { -Double.MAX_VALUE }
            // Postava hledí ve směru osy x; levá půlka obrázku je pohled zepředu, pravá zezadu.
            listOf(1, -1).forEachIndexed { view, facing ->
                val points = at.map { V3(half * (1 + 2 * view) + it.z * scale * facing, HEIGHT - 1 - (it.y - low) * scale, it.x * facing) }
                mesh.triangles { a, b, c -> fill(points, intArrayOf(a, b, c)) { x, y, z, corner -> (y * half * 4 + x).let { if (z > depth[it]) { depth[it] = z; cells[it] = (mesh.muscle(corner)?.ordinal ?: PLAIN).toByte() } } } }
            }
            BodyMap(half * 4, HEIGHT, cells)
        }

        /** Projde body trojúhelníku [t] a předá jejich hloubku a nejbližší roh. */
        private inline fun fill(p: List<V3>, t: IntArray, dot: (x: Int, y: Int, z: Double, corner: Int) -> Unit) {
            val (a, b, c) = t.map { p[it] }
            val area = (b.x - a.x) * (c.y - a.y) - (c.x - a.x) * (b.y - a.y)
            if (area == 0.0) return
            for (y in floor(minOf(a.y, b.y, c.y)).toInt()..ceil(maxOf(a.y, b.y, c.y)).toInt().coerceAtMost(HEIGHT - 1)) for (x in floor(minOf(a.x, b.x, c.x)).toInt()..ceil(maxOf(a.x, b.x, c.x)).toInt()) {
                val v = ((x - a.x) * (c.y - a.y) - (c.x - a.x) * (y - a.y)) / area
                val w = ((b.x - a.x) * (y - a.y) - (x - a.x) * (b.y - a.y)) / area
                val u = 1 - v - w
                if (minOf(u, v, w) >= 0) dot(x, y, a.z * u + b.z * v + c.z * w, if (u >= v && u >= w) t[0] else if (v >= w) t[1] else t[2])
            }
        }
    }
}
