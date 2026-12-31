package app.pulse4.fit

import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport
import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.LapMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitImporterTest {
    private val t0 = 1_000_000_000L // FIT sekundy od 1989-12-31
    private fun sc(deg: Double) = (deg / 180.0 * 2147483648.0).toInt()

    private fun build(withSession: Boolean = true): ByteArray {
        val f = java.io.File.createTempFile("pulse4-test", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { type = File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 123L; timeCreated = DateTime(t0) })
            for (i in 0 until 5) {
                enc.write(RecordMesg().apply {
                    timestamp = DateTime(t0 + i * 5)
                    if (i != 3) { positionLat = sc(50.0 + i * 0.0001); positionLong = sc(14.0) } // 4. záznam bez GPS
                    heartRate = (140 + i).toShort()
                    enhancedSpeed = 3.0f
                    distance = i * 15f
                    enhancedAltitude = 200f + i
                })
            }
            enc.write(LapMesg().apply { startTime = DateTime(t0); totalElapsedTime = 20f; totalDistance = 60f; startPositionLat = sc(50.0); startPositionLong = sc(14.0); avgHeartRate = 142.toShort() })
            if (withSession) enc.write(SessionMesg().apply {
                startTime = DateTime(t0); sport = com.garmin.fit.Sport.RUNNING; totalElapsedTime = 20f; totalTimerTime = 18f
                totalDistance = 60f; totalAscent = 4; avgHeartRate = 142.toShort(); maxHeartRate = 144.toShort()
            })
            enc.close()
            return f.readBytes()
        } finally { f.delete() }
    }

    @Test fun `decodes records laps and session, missing gps stays null`() {
        val r = assertIs<FitResult.Ok>(FitImporter.parse(build())).parsed
        assertEquals(Sport.RUNNING, r.sport)
        assertEquals(5, r.points.size)
        assertEquals(20.0, r.totalTimeS); assertEquals(18.0, r.movingTimeS); assertEquals(60.0, r.distanceM)
        assertEquals(142, r.avgHeartRate)
        val noGps = r.points[3]
        assertNull(noGps.lat); assertNull(noGps.lon); assertEquals(false, noGps.hasPosition)
        assertEquals(50.0, assertNotNull(r.points[0].lat), 1e-6)
        assertEquals(14.0, assertNotNull(r.points[0].lon), 1e-6)
        assertEquals(1, r.laps.size); assertEquals(60.0, r.laps[0].distanceM); assertEquals(50.0, assertNotNull(r.laps[0].startLat), 1e-6)
        assertTrue(r.points.zipWithNext().all { (a, b) -> a.tMs < b.tMs })
    }

    @Test fun `without a session message summary is computed from records`() {
        val r = assertIs<FitResult.Ok>(FitImporter.parse(build(withSession = false))).parsed
        assertEquals(Sport.OTHER, r.sport)
        assertEquals(20.0, r.totalTimeS)
        assertTrue(assertNotNull(r.distanceM) > 0)
    }

    @Test fun `corrupt oversized empty and non fit input is rejected without throwing`() {
        val good = build()
        assertIs<FitResult.Invalid>(FitImporter.parse(ByteArray(0)))
        assertIs<FitResult.Invalid>(FitImporter.parse("hello world, not fit".toByteArray()))
        val flipped = good.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x55).toByte() }
        assertIs<FitResult.Invalid>(FitImporter.parse(flipped))
        assertIs<FitResult.Invalid>(FitImporter.parse(good.copyOf(good.size - 7)))
        assertIs<FitResult.Invalid>(FitImporter.parse(ByteArray(FitImporter.MAX_BYTES + 1)))
    }

    @Test fun `HLT-1 HLT-4 D3 D5 stepLength is not perfCondition, cadence is unified spm, verticalOscillation always mm to cm`() {
        val f = java.io.File.createTempFile("pulse4-truth", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { type = File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 123L; timeCreated = DateTime(t0) })
            enc.write(RecordMesg().apply {
                timestamp = DateTime(t0)
                cadence = 86.toShort() // 86 strides/min -> 172 spm
                stepLength = 1050f // mm -> 1.05 m (field 85!)
                verticalOscillation = 20f // 20 mm -> 2.0 cm (not 20 cm!)
            })
            enc.write(LapMesg().apply {
                startTime = DateTime(t0)
                totalElapsedTime = 120f
                totalTimerTime = 90f // 30s pauza
                avgCadence = 86.toShort() // bez m.sport -> musí zdvojnásobit podle session RUNNING
            })
            enc.write(SessionMesg().apply {
                startTime = DateTime(t0)
                sport = com.garmin.fit.Sport.RUNNING
                totalElapsedTime = 120f
                totalTimerTime = 90f
                avgCadence = 86.toShort()
                totalStrides = 100L
            })
            enc.close()
            val r = assertIs<FitResult.Ok>(FitImporter.parse(f.readBytes())).parsed
            val pt = r.points.single()
            assertNull(pt.performanceCondition)
            assertNull(pt.staminaPct)
            assertNull(pt.staminaPotentialPct)
            assertEquals(1.05, assertNotNull(pt.strideLengthM), 1e-3)
            assertEquals(2.0, assertNotNull(pt.verticalOscillationCm), 1e-3)
            assertEquals(172, pt.cadence)
            assertEquals(172.0, assertNotNull(r.avgCadence), 1e-3)
            assertEquals(172.0, assertNotNull(r.laps.single().avgCadence), 1e-3)
            assertEquals(120_000L, r.laps.single().endMs - r.laps.single().startMs)
            assertEquals(200, r.steps)
        } finally { f.delete() }
    }

    @Test fun `D3 cycling does not double cadence or compute steps`() {
        val f = java.io.File.createTempFile("pulse4-bike", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { type = File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 123L; timeCreated = DateTime(t0) })
            enc.write(RecordMesg().apply {
                timestamp = DateTime(t0)
                cadence = 85.toShort()
            })
            enc.write(SessionMesg().apply {
                startTime = DateTime(t0)
                sport = com.garmin.fit.Sport.CYCLING
                totalElapsedTime = 60f
                avgCadence = 85.toShort()
                totalStrides = 50L
            })
            enc.close()
            val r = assertIs<FitResult.Ok>(FitImporter.parse(f.readBytes())).parsed
            assertEquals(85, r.points.single().cadence)
            assertEquals(85.0, assertNotNull(r.avgCadence), 1e-3)
            assertNull(r.steps)
        } finally { f.delete() }
    }

    @Test fun `HLT-10 multisport FIT keeps all sessions`() {
        val f = java.io.File.createTempFile("pulse4-multi", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { type = File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 123L; timeCreated = DateTime(t0) })
            enc.write(RecordMesg().apply { timestamp = DateTime(t0); cadence = 80.toShort() })
            enc.write(SessionMesg().apply { startTime = DateTime(t0); sport = com.garmin.fit.Sport.CYCLING; totalElapsedTime = 60f; avgCadence = 80.toShort() })
            enc.write(RecordMesg().apply { timestamp = DateTime(t0 + 100); cadence = 90.toShort() })
            enc.write(SessionMesg().apply { startTime = DateTime(t0 + 100); sport = com.garmin.fit.Sport.RUNNING; totalElapsedTime = 60f; avgCadence = 90.toShort() })
            enc.close()
            val ok = assertIs<FitResult.Ok>(FitImporter.parse(f.readBytes()))
            assertEquals(2, ok.sessions.size)
            assertEquals(Sport.CYCLING, ok.sessions[0].sport)
            assertEquals(80, ok.sessions[0].points.single().cadence)
            assertEquals(Sport.RUNNING, ok.sessions[1].sport)
            assertEquals(180, ok.sessions[1].points.single().cadence)
        } finally { f.delete() }
    }

    @Test fun `R3-2 parseSessionIndex extracts sport and startMs without parsing records`() {
        val bytes = build(withSession = true)
        val full = assertIs<FitResult.Ok>(FitImporter.parse(bytes)).parsed
        val indexed = FitImporter.parseSessionIndex(bytes)
        assertEquals(listOf(FitSessionIndex(full.sport, full.startMs, full.kind, full.profileName)), indexed)
        assertTrue(FitImporter.parseSessionIndex(ByteArray(0)).isEmpty())
        assertTrue(FitImporter.parseSessionIndex("not-a-fit".toByteArray()).isEmpty())
    }

    @Test fun `yoga breathing elliptical and indoor rowing are other activities, strength stays strength`() {
        val training = com.garmin.fit.Sport.TRAINING
        val equipment = com.garmin.fit.Sport.FITNESS_EQUIPMENT
        assertEquals(Sport.OTHER, FitActivityKinds.sportOf(training, com.garmin.fit.SubSport.YOGA))
        assertEquals(Sport.OTHER, FitActivityKinds.sportOf(training, com.garmin.fit.SubSport.BREATHING))
        assertEquals(Sport.OTHER, FitActivityKinds.sportOf(equipment, com.garmin.fit.SubSport.ELLIPTICAL))
        assertEquals(Sport.OTHER, FitActivityKinds.sportOf(equipment, com.garmin.fit.SubSport.INDOOR_ROWING))
        assertEquals(Sport.OTHER, FitActivityKinds.sportOf(com.garmin.fit.Sport.ROWING, null))
        assertEquals(Sport.STRENGTH, FitActivityKinds.sportOf(training, com.garmin.fit.SubSport.STRENGTH_TRAINING))
        assertEquals(Sport.SWIMMING, FitActivityKinds.sportOf(com.garmin.fit.Sport.SWIMMING, com.garmin.fit.SubSport.LAP_SWIMMING))
    }

    @Test fun `every kind the watch can write has a name, breathing is breathwork and unknown stays unknown`() {
        val named = com.garmin.fit.Sport.entries.associateWith { FitActivityKinds.keyOf(it, null) }
        val nameless = named.filterValues { it == null }.keys.map { it.name }.toSet()
        assertEquals(setOf("GENERIC", "TRAINING", "TACTICAL", "JUMPMASTER", "GEOCACHING", "ALL", "INVALID"), nameless)
        val subs = com.garmin.fit.Sport.entries.flatMap { s -> com.garmin.fit.SubSport.entries.map { FitActivityKinds.keyOf(s, it) } }
        assertEquals(emptyList(), (named.values + subs).filterNotNull().distinct().filter { ActivityKinds.of(it) == null })
        assertEquals("breathwork", FitActivityKinds.keyOf(com.garmin.fit.Sport.TRAINING, com.garmin.fit.SubSport.BREATHING))
        assertEquals(null, FitActivityKinds.keyOf(null, null))
    }

    @Test fun `only a record of really different sports is multisport`() {
        fun whole(vararg parts: Pair<Sport, String?>) = wholeOf(parts.toList())
        val breath = (Sport.OTHER to "breathwork")
        val run = (Sport.RUNNING to "running")
        val change = (Sport.OTHER to "transition")
        assertEquals(Sport.OTHER to "breathwork", whole(breath, breath))
        assertEquals(Sport.RUNNING to null, whole(run, (Sport.RUNNING to "trail_running")))
        assertEquals(Sport.RUNNING to "running", whole(run, change, run))
        assertEquals(Sport.OTHER to null, whole((Sport.OTHER to null), (Sport.OTHER to null)))
        assertEquals(Sport.OTHER to "multi_sport", whole((Sport.CYCLING to "cycling"), change, run))
        assertEquals(Sport.OTHER to "multi_sport", whole(breath, (Sport.OTHER to "yoga")))
    }
}
