package app.pulse4.ui

/**
 * Složení těla podle dnů, kdy se opravdu měřilo (H1-07). Grafy dřív doplňovaly dny bez rozboru poslední známou
 * (nebo vymyšlenou: 72 % svalů, 23 % tuku) hodnotou a ukazovaly ji pod vybraným datem jako naměřenou.
 *
 * - Skládané plochy svalů a tuku patří jen dnům, kdy jsou změřeny váha, svaly i tuk ([compositionDays]).
 * - Legenda a 3D postava smí ukázat starší hodnotu, ale vždy s dnem měření ([Carried.measuredIdx], [Dated.measuredOn]),
 *   a nikdy hodnotu z pozdějšího dne.
 */
object BodyCompositionDays {
    private fun measured(v: Double?): Boolean = v != null && v.isFinite() && v > 0.0

    /** Indexy dnů s vážením i rozborem svalů a tuku. */
    fun compositionDays(weight: List<Double?>, muscle: List<Double?>, fat: List<Double?>): List<Int> =
        weight.indices.filter { measured(weight[it]) && measured(muscle.getOrNull(it)) && measured(fat.getOrNull(it)) }

    /** Hodnota pro den [idx]: změřená ten den, jinak poslední dřívější; [carried] = nebyla změřena ten den. */
    class Carried(val value: Double, val measuredIdx: Int) {
        fun carriedFor(idx: Int): Boolean = measuredIdx != idx
    }

    fun onOrBefore(values: List<Double?>, idx: Int): Carried? =
        (idx.coerceAtMost(values.lastIndex) downTo 0)
            .firstOrNull { measured(values[it]) }
            ?.let { i -> values[i]?.let { Carried(it, i) } }

    /**
     * Váhy dnů, ze kterých snímek dne [day] přebírá složky ([measuredOn]; `null` = změřeno ten den), pro přepočet mezi
     * kg a %. Přes váhu dne snímku by vyšla hodnota, kterou nikdo nezměřil a která by se s každým dalším vážením
     * měnila, i když žádný nový rozbor není (H1-07). Den bez vážení v mapě chybí; složka se pak ukáže jen tak,
     * jak byla změřena.
     */
    fun carriedWeights(day: String, measuredOn: List<String?>, weightByDay: Map<String, Double>): Map<String, Double> =
        measuredOn.asSequence()
            .filterNotNull()
            .filter { it != day }
            .distinct()
            .mapNotNull { d -> weightByDay[d]?.takeIf { it.isFinite() && it > 0.0 }?.let { d to it } }
            .toMap()

    /** Hodnota s dnem měření (ISO datum). */
    data class Dated(val value: Double, val measuredOn: String)

    /**
     * Pro každý den v [days] (ISO data, vzestupně) poslední měření v [byDate] ze stejného nebo dřívějšího dne.
     * Den před prvním měřením hodnotu nemá (dřív dostal poslední měření celého období, tedy i z budoucnosti).
     */
    fun carryForward(days: List<String>, byDate: Map<String, Double>): List<Dated?> {
        val measuredDays = byDate.filterValues { it.isFinite() }.keys.sorted()
        var next = 0
        var last: Dated? = null
        return days.map { day ->
            while (next < measuredDays.size && measuredDays[next] <= day) {
                val d = measuredDays[next]
                last = Dated(byDate.getValue(d), d)
                next++
            }
            last
        }
    }
}
