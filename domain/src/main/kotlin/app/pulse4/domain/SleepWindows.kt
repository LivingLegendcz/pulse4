package app.pulse4.domain

/**
 * Ochrana čtecí strany proti dvojímu započtení téhož spánku.
 *
 * Délka spánku se za den sčítá (víc oddělených úseků jednoho zdroje je v pořádku), jenže dva řádky téhož zdroje,
 * jejichž okna se překrývají, nemohou být dva různé spánky: je to tatáž noc uložená dvakrát (například předběžné a
 * opravené okno, které poskytovatel vrátil pod jiným identifikátorem). Z každé skupiny překrývajících se oken se
 * proto bere jediný řádek. Ukládání má zajistit, aby taková dvojice vůbec nevznikla; tohle je druhá pojistka pro
 * data, která už v databázi nebo v záloze jsou.
 */
object SleepWindows {
    /**
     * Vrátí řádky bez překryvů. Ze skupiny překrývajících se oken zůstane řádek s nejdelším oknem (poskytovatel okno
     * po dopočítání noci typicky rozšiřuje), při shodě vyšší hodnota a pak pozdější ID, aby byl výběr deterministický.
     * Řádky bez konce (bodová měření) se nikdy neslučují. Pořadí výsledku je podle začátku.
     */
    fun distinctNights(rows: List<MetricObservation>): List<MetricObservation> {
        if (rows.size < 2) return rows
        val sorted = rows.sortedWith(compareBy<MetricObservation> { it.startUtcMs }.thenBy { it.id })
        val out = ArrayList<MetricObservation>(sorted.size)
        var best: MetricObservation? = null
        var clusterEnd = Long.MIN_VALUE
        for (row in sorted) {
            val end = row.endUtcMs
            val current = best
            // clusterEnd je MIN_VALUE, dokud rozpracovaná skupina nemá konec, takže s bodovým řádkem se nic nepřekryje.
            if (current != null && end != null && row.startUtcMs < clusterEnd) {
                clusterEnd = maxOf(clusterEnd, end)
                if (PREFERENCE.compare(row, current) > 0) best = row
            } else {
                if (current != null) out += current
                best = row
                clusterEnd = end ?: Long.MIN_VALUE
            }
        }
        best?.let { out += it }
        return out
    }

    private val PREFERENCE: Comparator<MetricObservation> =
        compareBy<MetricObservation> { (it.endUtcMs ?: it.startUtcMs) - it.startUtcMs }.thenBy { it.value }.thenBy { it.id }
}
