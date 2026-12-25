package app.pulse4.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

object TimeRules {
    /** Místní den ve vlastním časovém pásmu měření (správné i přes změnu času a při cestování). */
    fun localDate(utcMs: Long, zoneId: String): LocalDate =
        Instant.ofEpochMilli(utcMs).atZone(ZoneId.of(zoneId)).toLocalDate()
}
