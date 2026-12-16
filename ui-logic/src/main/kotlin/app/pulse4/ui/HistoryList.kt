package app.pulse4.ui

/** Pravidla seznamu historie naměřených hodnot. */
object HistoryList {
    /**
     * Změna proti nejbližší starší započítané hodnotě ([items] jsou od nejnovější). Nezapočítaný řádek (vážení
     * čekající na rozhodnutí, cizí osoba) žádnou změnu nemá a ostatní se s ním neporovnávají – jinak by seznam
     * ukazoval „−45 kg“ proti vážení dítěte.
     */
    fun <T> deltaToPreviousCounted(
        items: List<T>,
        index: Int,
        counted: (T) -> Boolean,
        value: (T) -> Double,
    ): Double? {
        val current = items.getOrNull(index)?.takeIf(counted) ?: return null
        for (i in index + 1 until items.size) {
            val older = items[i]
            if (counted(older)) return value(current) - value(older)
        }
        return null
    }
}
