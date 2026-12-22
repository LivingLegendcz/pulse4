package app.pulse4.fit

import com.garmin.fit.MesgNum
import com.garmin.fit.SessionMesg
import com.garmin.fit.TimeInZoneMesg

/**
 * Čas v tepových zónách tak, jak ho do souboru zapsaly hodinky podle zón uživatele (FIT zpráva `time_in_zone`, 216).
 * Je to jediný zdroj zón pro import bez shrnutí z Garmin Connect; z maxima samotné aktivity se zóny nikdy neodhadují.
 *
 * Garmin zapisuje o jednu až dvě hodnoty víc, než je zón: index 0 je čas pod spodní hranicí Z1, indexy 1–5 jsou
 * Z1–Z5 (stejně jako `hrTimeInZone_1..5` ve shrnutí z Garmin Connect) a případný další index je čas nad maximem.
 */
internal object FitHrZones {
    const val ZONES = 5

    /** Zpráva patřící relaci [session]; u souboru s jedinou relací stačí jediná zpráva vztažená k relaci. */
    fun forSession(session: SessionMesg?, sessionCount: Int, zones: List<TimeInZoneMesg>): List<Double> {
        val ofSessions = zones.filter { it.referenceMesg == MesgNum.SESSION }
        val index = session?.messageIndex
        val match = ofSessions.firstOrNull { index != null && it.referenceIndex == index }
            ?: ofSessions.singleOrNull()?.takeIf { sessionCount <= 1 }
        return fromTimes(match?.timeInHrZone?.map { it?.toDouble() }.orEmpty())
    }

    fun fromTimes(times: List<Double?>): List<Double> {
        val clean = times.map { it?.takeIf { v -> v.isFinite() && v >= 0.0 } ?: 0.0 }
        val zones = when {
            clean.size > ZONES -> clean.subList(1, ZONES) + clean.drop(ZONES).sum()
            clean.size == ZONES -> clean
            else -> emptyList()
        }
        return zones.takeIf { z -> z.any { it > 0.0 } }.orEmpty()
    }
}
