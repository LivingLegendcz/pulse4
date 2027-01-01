package app.pulse4.android.ui

import app.pulse4.android.data.Settings
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.physio.RecoverySource
import app.pulse4.sync.Wire
import com.garmin.fit.BufferEncoder
import com.garmin.fit.DateTime
import com.garmin.fit.Event
import com.garmin.fit.EventMesg
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.SessionMesg
import java.io.File
import java.util.Date
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer

class ActivityRecoveryLoaderTest {
    private val t0 = 1_700_000_000_000L

    /** Soubor z hodinek: dvě minuty po 700 s dlouhé aktivitě byl tep [bpm]. */
    private fun fit(bpm: Long) = BufferEncoder(Fit.ProtocolVersion.V2_0).apply {
        write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY })
        write(SessionMesg().apply { startTime = DateTime(Date(t0)) })
        write(EventMesg().apply { timestamp = DateTime(Date(t0 + 820_000)); event = Event.RECOVERY_HR; data = bpm })
    }.close()

    @Test
    fun `stops and watch readings come from stored activities and are read only once`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        val dir = createTempDirectory("fit").toFile()
        var opened = 0
        // Běh, 90 s stání s klesajícím tepem a znovu běh až do konce.
        val track = (0..700).map { s ->
            val standing = s in 300..390
            TrackPoint(t0 + s * 1000L, heartRate = if (standing) 165 - (s - 300) / 2 else 165, speedMps = if (standing) 0.0 else 3.0)
        }
        fun save(id: String, start: Long, sport: Sport) {
            val a = Activity(id, Provider.GARMIN_PERSONAL, "me", id, sport, start, "Europe/Prague", totalTimeS = 700.0, distanceM = 2000.0)
            db.activities().upsert(a.toRow(Wire.json.encodeToString(Activity.serializer(), a)))
            db.activities().upsertTrack(TrackRow(id, Wire.json.encodeToString(ListSerializer(TrackPoint.serializer()), track)))
        }
        fun load() = runBlocking {
            buildList {
                ActivityRecoveryLoader.load(db, settings, dir, { opened++; it }, db.activities().allSummariesNow(), setOf("run", "gym")) { list ->
                    add(list.map { Triple(it.activityId, it.source, it.startBpm to it.drop) })
                }
            }
        }
        save("run", t0, Sport.RUNNING)
        save("gym", t0 - 86_400_000, Sport.STRENGTH)
        val stop = Triple("run", RecoverySource.STOP, 165 to 29)
        assertEquals(listOf(listOf(stop)), load())

        // Soubor přibyl: nejdřív platí zapamatované, po přečtení i hodnota hodinek. Cizí soubor bez měření nevadí.
        File(dir, "a.fit.enc").writeBytes(fit(120))
        File(dir, "b.fit.enc").writeBytes(byteArrayOf(1, 2))
        val both = listOf(stop, Triple("run", RecoverySource.WATCH, 165 to 45))
        assertEquals(listOf(stop), load().first())
        assertEquals(2, opened)
        assertEquals(listOf(both), load())
        assertEquals(2, opened)

        // Trasa je zapamatovaná; po smazání aktivity její poklesy zmizí.
        db.activities().deleteAllTracks()
        assertEquals(both, load().last())
        db.activities().delete("run")
        assertEquals(emptyList(), load().last())
    }
}
