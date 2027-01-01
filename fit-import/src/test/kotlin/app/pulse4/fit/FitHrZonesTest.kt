package app.pulse4.fit

import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.Manufacturer
import com.garmin.fit.MesgNum
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.TimeInZoneMesg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FitHrZonesTest {
    private val t0 = 1_000_000_000L

    private fun zoneMesg(reference: Int, index: Int, times: List<Float>) = TimeInZoneMesg().apply {
        referenceMesg = reference
        referenceIndex = index
        times.forEachIndexed { i, t -> setTimeInHrZone(i, t) }
        listOf(94, 112, 131, 150, 169, 188).forEachIndexed { i, b -> setHrZoneHighBoundary(i, b.toShort()) }
    }

    private fun fit(sessions: Int, zones: List<com.garmin.fit.Mesg>): ByteArray {
        val f = java.io.File.createTempFile("pulse4-zones", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { type = File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 1L; timeCreated = DateTime(t0) })
            for (s in 0 until sessions) {
                for (i in 0 until 5) {
                    enc.write(RecordMesg().apply { timestamp = DateTime(t0 + s * 1000 + i * 5); heartRate = (172 + i).toShort(); distance = i * 15f })
                }
            }
            zones.forEach { enc.write(it) }
            for (s in 0 until sessions) {
                enc.write(SessionMesg().apply {
                    messageIndex = s; startTime = DateTime(t0 + s * 1000); timestamp = DateTime(t0 + s * 1000 + 20)
                    sport = com.garmin.fit.Sport.RUNNING; totalElapsedTime = 20f; totalTimerTime = 20f; maxHeartRate = 176.toShort()
                })
            }
            enc.close()
            return f.readBytes()
        } finally { f.delete() }
    }

    @Test
    fun `watch zone times from the file become Z1 to Z5`() {
        // Garmin: index 0 = pod Z1, 1–5 = Z1–Z5, 6 = nad maximem.
        val session = zoneMesg(MesgNum.SESSION, 0, listOf(30f, 600f, 1800f, 900f, 240f, 60f, 5f))
        val lap = zoneMesg(MesgNum.LAP, 0, listOf(1f, 2f, 3f, 4f, 5f, 6f, 7f))
        val parsed = assertIs<FitResult.Ok>(FitImporter.parse(fit(1, listOf(lap, session)))).parsed
        assertEquals(listOf(600.0, 1800.0, 900.0, 240.0, 65.0), parsed.hrZoneTimesS)
    }

    @Test
    fun `file without zone messages has no zones even when the session peaks high`() {
        val parsed = assertIs<FitResult.Ok>(FitImporter.parse(fit(1, emptyList()))).parsed
        assertEquals(176, parsed.maxHeartRate)
        assertTrue(parsed.hrZoneTimesS.isEmpty())
    }

    @Test
    fun `each session of a multisport file gets its own zone message`() {
        val zones = listOf(
            zoneMesg(MesgNum.SESSION, 1, listOf(0f, 10f, 20f, 30f, 40f, 50f)),
            zoneMesg(MesgNum.SESSION, 0, listOf(0f, 1f, 2f, 3f, 4f, 5f)),
        )
        val all = assertIs<FitResult.Ok>(FitImporter.parse(fit(2, zones))).sessions
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0), all[0].hrZoneTimesS)
        assertEquals(listOf(10.0, 20.0, 30.0, 40.0, 50.0), all[1].hrZoneTimesS)
    }

    @Test
    fun `zone arrays of unexpected shape or without time give no zones`() {
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0), FitHrZones.fromTimes(listOf(1.0, 2.0, 3.0, 4.0, 5.0)))
        assertEquals(listOf(2.0, 3.0, 4.0, 5.0, 6.0), FitHrZones.fromTimes(listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0)))
        assertTrue(FitHrZones.fromTimes(listOf(100.0, 200.0, 300.0)).isEmpty())
        assertTrue(FitHrZones.fromTimes(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)).isEmpty())
        assertTrue(FitHrZones.fromTimes(emptyList()).isEmpty())
        assertEquals(listOf(0.0, 3.0, 0.0, 0.0, 0.0), FitHrZones.fromTimes(listOf(9.0, null, 3.0, Double.NaN, -4.0, null)))
    }

    @Test
    fun `heart rate measured after the activity is read from its event`() {
        fun event(kind: com.garmin.fit.Event, value: Long) = com.garmin.fit.EventMesg().apply { timestamp = DateTime(t0 + 140); event = kind; data = value }
        val startMs = DateTime(t0).date.time
        val events = listOf(event(com.garmin.fit.Event.TIMER, 1), event(com.garmin.fit.Event.RECOVERY_HR, 112))
        assertEquals(FitRecoveryHr(startMs, startMs + 140_000, 112), FitRecovery.read(fit(1, events)))
        assertEquals(null, FitRecovery.read(fit(1, emptyList())))
        assertEquals(null, FitRecovery.read(byteArrayOf(1, 2, 3)))
    }
}
