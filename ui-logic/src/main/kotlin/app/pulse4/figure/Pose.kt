package app.pulse4.figure

/**
 * Jedna poloha těla z `moves.txt`. Klíče jsou krátké, protože se píšou ručně: `c` pánev (x, y, z; `?` místo y postaví
 * figurínu na zem), `r` a `u` natočení pánve a trupu, `n` hlava, `s` ramena, `a`/`l` úhly paže a nohy, `h`/`f` místo
 * zápěstí a kotníku, `e`/`k` kam míří loket a koleno, `t` a `o` chodidlo, `w` zápěstí. `L`/`R` na konci je strana.
 */
class Pose private constructor(private val values: Map<String, DoubleArray>) {
    operator fun contains(key: String) = key in values

    /** Hodnoty klíče doplněné na délku [defaults]. */
    fun get(key: String, vararg defaults: Double): DoubleArray {
        val v = values[key] ?: return defaults
        return DoubleArray(defaults.size) { if (it < v.size) v[it] else defaults[it] }
    }

    fun point(key: String, mirror: Double = 1.0): V3 = get(key, 0.0, 0.0, 0.0).let { V3(it[0], it[1], it[2] * mirror) }

    fun with(key: String, at: V3, mirror: Double) = Pose(values + (key to doubleArrayOf(at.x, at.y, at.z * mirror)))

    /** Následující řádek polohy říká jen to, co se proti této změnilo. */
    fun then(line: String): Pose {
        val next = values.toMutableMap()
        line.trim().split(' ').forEach { token ->
            val (key, list) = token.split('=')
            val v = list.split(',').map { if (it == "?") Double.NaN else it.toDouble() }.toDoubleArray()
            val targets = if (key in BOTH_SIDES) listOf(key + "L", key + "R") else listOf(key)
            targets.forEach { k ->
                if (k.length == 2) INSTEAD[k[0]]?.let { next.remove("$it${k[1]}") }
                next[k] = v
            }
        }
        return Pose(next)
    }

    /** Poloha mezi touto a [o]; co v jedné chybí, je nula, u kloubů platí ta druhá. */
    fun towards(o: Pose, t: Double): Pose = Pose(
        (values.keys + o.values.keys).associateWith { k ->
            val a = values[k] ?: usual(k) ?: return@associateWith o.values.getValue(k)
            val b = o.values[k] ?: usual(k) ?: return@associateWith a
            DoubleArray(maxOf(a.size, b.size)) { i -> a.getOrElse(i) { 0.0 }.let { it + (b.getOrElse(i) { 0.0 } - it) * t } }
        },
    )

    companion object {
        /** Kam míří loket a koleno, když to poloha neříká. */
        internal val ELBOW = doubleArrayOf(-0.6, -0.7, 0.5)
        internal val KNEE = doubleArrayOf(1.0, 0.0, 0.25)

        private fun usual(key: String): DoubleArray? = when {
            key in FROM_ZERO -> doubleArrayOf()
            key[0] == 'e' -> ELBOW
            key[0] == 'k' -> KNEE
            else -> null
        }

        private val BOTH_SIDES = "ahlfekto".map { it.toString() }.toSet()
        private val INSTEAD = mapOf('a' to 'h', 'h' to 'a', 'l' to 'f', 'f' to 'l')
        private val FROM_ZERO = setOf("r", "u", "n", "s", "w", "tL", "tR")
        val EMPTY = Pose(emptyMap())

        /** Klidová poloha, ve které je uložený povrch těla. */
        val REST = EMPTY.then("c=0,.935 a=1,43,30,0 l=2,5,4,0 o=8")
    }
}
