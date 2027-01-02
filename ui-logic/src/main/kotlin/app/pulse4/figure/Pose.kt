package app.pulse4.figure

/**
 * Jedna poloha těla z `moves.txt`. Klíče jsou krátké, protože se píšou ručně: `c` pánev (x, y, z; `?` místo y postaví
 * figurínu na zem), `r` a `u` natočení pánve a trupu, `n` hlava, `s` ramena, `a`/`l` úhly paže a nohy, `h`/`f` místo
 * zápěstí a kotníku, `e`/`k` kam míří loket a koleno, `t` a `o` chodidlo, `w` zápěstí, `g` výška opory pod rukou, `b` místo
 * míče, který ruce pustily (`b=-` je zase v rukou), `d` sekundy do další polohy, `p` výdrž v ní v sekundách. `L`/`R` na konci je strana.
 */
class Pose internal constructor(private val values: Map<String, DoubleArray>) {
    internal val keys: Set<String> get() = values.keys

    internal fun raw(key: String): DoubleArray = values.getValue(key)

    operator fun contains(key: String) = key in values

    /** Hodnoty klíče doplněné na délku [defaults]. */
    fun get(key: String, vararg defaults: Double): DoubleArray {
        val v = values[key] ?: return defaults
        return DoubleArray(defaults.size) { if (it < v.size) v[it] else defaults[it] }
    }

    fun point(key: String, mirror: Double = 1.0): V3 = get(key, 0.0, 0.0, 0.0).let { V3(it[0], it[1], it[2] * mirror) }

    fun with(key: String, at: V3, mirror: Double) = Pose(values + (key to doubleArrayOf(at.x, at.y, at.z * mirror)))

    /** Stejná poloha s prohozenou levou a pravou stranou. */
    fun mirrored() = Pose(
        values.entries.associate { (k, v) ->
            when (k) {
                "c", "b" -> k to doubleArrayOf(v[0], v[1], -v.getOrElse(2) { 0.0 })
                "r", "u", "n" -> k to DoubleArray(v.size) { if (it == 0) v[0] else -v[it] }
                else -> (if (k.length == 2) k.take(1) + (if (k[1] == 'L') "R" else "L") else k) to v
            }
        },
    )

    /** Následující řádek polohy říká jen to, co se proti této změnilo. */
    fun then(line: String): Pose {
        val next = values.toMutableMap()
        line.trim().split(' ').forEach { token ->
            val (key, list) = token.split('=')
            if (list == "-") return@forEach Unit.also { next.remove(key) }
            val v = list.split(',').map { if (it == "?") Double.NaN else it.toDouble() }.toDoubleArray()
            val targets = if (key in BOTH_SIDES) listOf(key + "L", key + "R") else listOf(key)
            targets.forEach { k ->
                if (k.length == 2) INSTEAD[k[0]]?.let { next.remove("$it${k[1]}") }
                next[k] = v
            }
        }
        return Pose(next)
    }

    companion object {
        /** Kam míří loket a koleno, když to poloha neříká. */
        internal val ELBOW = doubleArrayOf(-0.6, -0.7, 0.5)
        internal val KNEE = doubleArrayOf(1.0, 0.0, 0.25)

        /** Hodnota, kterou má klíč, když ho poloha neříká. */
        internal fun usual(key: String): DoubleArray? = when {
            key in FROM_ZERO -> doubleArrayOf()
            key[0] == 'e' -> ELBOW
            key[0] == 'k' -> KNEE
            else -> null
        }

        private val BOTH_SIDES = "ahlfektog".map { it.toString() }.toSet()
        private val INSTEAD = mapOf('a' to 'h', 'h' to 'a', 'l' to 'f', 'f' to 'l')
        private val FROM_ZERO = setOf("r", "u", "n", "s", "w", "tL", "tR", "gL", "gR")
        val EMPTY = Pose(emptyMap())

        /** Klidová poloha, ve které je uložený povrch těla. */
        val REST = EMPTY.then("c=0,.935 a=1,43,30,0 l=2,5,4,0 o=8")
    }
}
