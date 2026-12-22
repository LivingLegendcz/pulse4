package app.pulse4.android.ui

import app.pulse4.ui.DayWindow
import java.time.LocalDate

private const val LAST_WEEK_DAYS = 7
private const val LAST_MONTH_DAYS = 30

/**
 * Filtr data v seznamu Aktivit. „7 dní“ a „30 dní“ jsou posledních 7 / 30 kalendářních dnů včetně dneška, stejné
 * okno jako na Metrikách (H1-12); dřív `minusDays(7)` bralo 8 dnů. Shora okno omezené není: den aktivity je den
 * v pásmu, kde vznikla, takže aktivita z pásma, kde už je zítra, do posledních dnů patří také.
 */
internal fun activityDateMatches(
    filter: ActivityDateFilter,
    localDate: String?,
    today: LocalDate,
    customDate: LocalDate?,
): Boolean {
    val d = DayWindow.parse(localDate)
    return when (filter) {
        ActivityDateFilter.ALL -> true
        ActivityDateFilter.LAST_7D -> DayWindow.notOlderThanLastDays(d, today, LAST_WEEK_DAYS)
        ActivityDateFilter.LAST_30D -> DayWindow.notOlderThanLastDays(d, today, LAST_MONTH_DAYS)
        ActivityDateFilter.THIS_MONTH -> d != null && d.year == today.year && d.monthValue == today.monthValue
        ActivityDateFilter.THIS_YEAR -> d != null && d.year == today.year
        ActivityDateFilter.CUSTOM_DATE -> customDate != null && d == customDate
    }
}

/**
 * Seznam Aktivit a feed kruhu: nejnovější první. Sdílená aktivita bez přesného času se řadí na svůj den, ne jako
 * rok 1970 na konec seznamu (H1-V01, [app.pulse4.ui.ActivityOrdering]).
 */
internal fun sortActivitiesNewestFirst(items: List<UnifiedActivityItem>, viewerZone: java.time.ZoneId): List<UnifiedActivityItem> =
    app.pulse4.ui.ActivityOrdering.newestFirst(items, viewerZone, { it.startUtcMs }, { it.localDate }, { it.key })
