package app.pulse4.ui

import java.time.LocalTime
import java.time.ZoneId

/**
 * Pořadí aktivit v seznamu Aktivit a ve feedu kruhu (H1-V01). Sdílená aktivita bez přesného času (výchozí sdílení
 * nese jen den) se dřív řadila jako rok 1970, tedy na úplný konec seznamu. Bez času se řadí na poledne svého dne
 * v pásmu prohlížejícího; shodné klíče rozhoduje den a pak klíč položky, aby pořadí nezáviselo na pořadí v databázi.
 */
object ActivityOrdering {
    private val NOON: LocalTime = LocalTime.NOON

    /** Klíč řazení: přesný start, jinak poledne dne [localDate] v [viewerZone]; bez obojího úplně na konec. */
    fun sortKey(startUtcMs: Long?, localDate: String?, viewerZone: ZoneId): Long =
        startUtcMs
            ?: DayWindow.parse(localDate)?.atTime(NOON)?.atZone(viewerZone)?.toInstant()?.toEpochMilli()
            ?: Long.MIN_VALUE

    /** Nejnovější první. */
    fun <T> newestFirst(
        items: List<T>,
        viewerZone: ZoneId,
        startUtcMs: (T) -> Long?,
        localDate: (T) -> String?,
        key: (T) -> String,
    ): List<T> = items.sortedWith(
        compareByDescending<T> { sortKey(startUtcMs(it), localDate(it), viewerZone) }
            .thenByDescending { localDate(it).orEmpty() }
            .thenBy { key(it) },
    )
}
