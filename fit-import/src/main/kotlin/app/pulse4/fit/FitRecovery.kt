package app.pulse4.fit

import com.garmin.fit.Decode
import com.garmin.fit.Event
import com.garmin.fit.EventMesgListener
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.SessionMesgListener
import java.io.ByteArrayInputStream

/** Tep, který si hodinky samy změřily po skončení aktivity (událost `recovery_hr` veřejného FIT profilu). */
data class FitRecoveryHr(val activityStartMs: Long, val measuredAtMs: Long, val bpm: Int)

object FitRecovery {
    private const val MAX_BPM = 240L

    /** `null`, když událost v souboru není (uživatel aktivitu uložil dřív) nebo soubor nejde přečíst. */
    @Suppress("ReturnCount") // jedna podmínka na řádek se čte líp než vnořené větve
    fun read(bytes: ByteArray): FitRecoveryHr? {
        if (bytes.isEmpty() || bytes.size > FitImporter.MAX_BYTES) return null
        var start: Long? = null
        var found: Pair<Long, Int>? = null
        val decode = Decode()
        val broadcaster = MesgBroadcaster(decode)
        broadcaster.addListener(SessionMesgListener { s -> s.startTime?.date?.time?.let { start = minOf(start ?: it, it) } })
        broadcaster.addListener(EventMesgListener { e ->
            val at = e.timestamp?.date?.time
            val bpm = (e.data ?: e.data16?.toLong())?.takeIf { it in 1..MAX_BPM }
            if (e.event == Event.RECOVERY_HR && at != null && bpm != null) found = at to bpm.toInt()
        })
        try {
            broadcaster.run(ByteArrayInputStream(bytes))
        } catch (@Suppress("SwallowedException") e: FitRuntimeException) {
            return null
        }
        return start?.let { s -> found?.let { (at, bpm) -> FitRecoveryHr(s, at, bpm) } }
    }
}
