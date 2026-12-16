package app.pulse4.ui

import app.pulse4.training.ExportRecord

/**
 * Co říct u tréninku vlastního plánu o jeho položce v kalendáři Garmin Connect, když se plán a kalendář rozešly:
 * trénink se v plánu přesunul a ještě se znovu neexportoval, nebo po přesunu zůstala na starém dni položka, kterou
 * export odebrat neuměl.
 */
sealed interface GarminCalendarHint {
    /** V plánu je trénink jinde, v kalendáři Garmin Connect pořád na [garminDate]: exportovat znovu. */
    data class MovedSinceExport(val garminDate: String) : GarminCalendarHint

    /** Na těchto dnech zůstala v kalendáři stará položka tréninku: smazat ručně, další export to ověří. */
    data class LeftOnOldDays(val dates: List<String>) : GarminCalendarHint

    companion object {
        /** [stored] je uložený záznam exportu tréninku, [planDate] jeho den v plánu. */
        fun of(stored: ExportRecord?, planDate: String): GarminCalendarHint? {
            val oldDays = stored?.staleDates.orEmpty().filter { it != planDate }.distinct().sorted()
            return when {
                stored == null -> null
                stored.date != planDate && stored.garminCalendarId != null -> MovedSinceExport(stored.date)
                oldDays.isNotEmpty() -> LeftOnOldDays(oldDays)
                else -> null
            }
        }
    }
}
