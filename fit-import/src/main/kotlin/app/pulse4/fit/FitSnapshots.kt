package app.pulse4.fit

import app.pulse4.domain.HealthSnapshot
import app.pulse4.domain.SnapshotReading
import com.garmin.fit.DateTime
import com.garmin.fit.Mesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport

/**
 * Zdravotní snímek v souboru aktivity. Hodinky ho ukládají jako aktivitu se sportem 60 (veřejný profil FIT to číslo nemá,
 * Garmin tomu druhu v rozhraní účtu říká `HEALTH_MONITORING`). Průměry a HRV jsou v `session`, krajní hodnoty dechu
 * a stresu se dopočítají ze záznamů po vteřině. Kdyby hodinky sport neuvedly, pozná se snímek podle délky a naměřených
 * hodnot (viz [isSnapshot]).
 */
internal class FitSnapshots {
    private class Range {
        var min: Double? = null
        var max: Double? = null
        private var sum = 0.0
        private var count = 0
        val average: Double? get() = if (count > 0) sum / count else null

        fun add(value: Double?, valid: ClosedRange<Double>) {
            val v = value?.takeIf { it in valid } ?: return
            min = minOf(min ?: v, v)
            max = maxOf(max ?: v, v)
            sum += v
            count++
        }
    }

    private val sessions = ArrayList<SessionMesg>()
    private val heartRate = Range()
    private val respiration = Range()
    private val stress = Range()

    fun addSession(m: Mesg) {
        if (isSnapshot(m) && sessions.size < FitImporter.MAX_SESSIONS) sessions += SessionMesg(m)
    }

    fun addRecord(m: Mesg) {
        val r = RecordMesg(m)
        heartRate.add(r.heartRate?.toDouble(), HEART_RATE)
        respiration.add((r.enhancedRespirationRate ?: r.respirationRate)?.toDouble(), RESPIRATION)
        stress.add(r.currentStress?.toDouble(), STRESS)
    }

    /** Záznamy patří celému souboru, proto se krajní hodnoty použijí jen u souboru s jediným snímkem. */
    fun result(): List<HealthSnapshot> = sessions.mapNotNull { snapshot(it, sessions.size == 1) }

    private fun snapshot(s: SessionMesg, ownRecords: Boolean): HealthSnapshot? {
        val seconds = (s.totalElapsedTime ?: s.totalTimerTime)?.toDouble()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
        fun reading(average: Double?, valid: ClosedRange<Double>, seen: Range, min: Double? = null, max: Double? = null): SnapshotReading? {
            val records = seen.takeIf { ownRecords }
            return (average?.takeIf { it in valid } ?: records?.average)?.let { SnapshotReading(it, min ?: records?.min, max ?: records?.max) }
        }
        val start = s.startTime?.timestamp?.let(::toMs)
        val bpm = reading(s.avgHeartRate?.toDouble(), HEART_RATE, heartRate, s.minHeartRate?.toDouble(), s.maxHeartRate?.toDouble())
        if (start == null || bpm == null) return null
        return HealthSnapshot(
            startMs = start,
            endMs = start + (seconds * MS_PER_S).toLong(),
            heartRate = bpm,
            respiration = reading((s.enhancedAvgRespirationRate ?: s.avgRespirationRate)?.toDouble(), RESPIRATION, respiration),
            stress = reading(s.avgStress?.toDouble(), STRESS, stress),
            spo2 = s.avgSpo2?.toDouble()?.takeIf { it in SPO2 }?.let { SnapshotReading(it) },
            rmssdMs = s.rmssdHrv?.toDouble()?.takeIf { it > 0 },
            sdrrMs = s.sdrrHrv?.toDouble()?.takeIf { it > 0 },
        )
    }

    companion object {
        private const val SPORT = 60L
        private const val MS_PER_S = 1000L
        private val HEART_RATE = 20.0..250.0
        private val RESPIRATION = 1.0..100.0
        private val STRESS = 0.0..100.0
        private val SPO2 = 50.0..100.0

        /** Měření trvá dvě minuty; o něco delší hranice počítá se zaokrouhlením. */
        private const val MAX_SECONDS = 150f

        /** Číslo sportu se čte přímo: hodnotu mimo svůj výčet by SDK vrátilo jako neplatnou. */
        fun isSnapshot(session: Mesg): Boolean = when (session.getFieldLongValue(SessionMesg.SportFieldNum)) {
            SPORT -> true
            null, Sport.GENERIC.value.toLong() -> looksLikeSnapshot(SessionMesg(session))
            else -> false
        }

        /** Dvě minuty na místě se souhrnem HRV: takový záznam ze sportu nevzniká. */
        private fun looksLikeSnapshot(s: SessionMesg): Boolean =
            (s.totalElapsedTime ?: Float.MAX_VALUE) <= MAX_SECONDS && (s.totalDistance ?: 0f) == 0f &&
                (s.rmssdHrv ?: s.sdrrHrv) != null

        private fun toMs(fitSeconds: Long): Long = fitSeconds * MS_PER_S + DateTime.OFFSET
    }
}
