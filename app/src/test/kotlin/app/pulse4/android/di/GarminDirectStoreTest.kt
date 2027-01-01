package app.pulse4.android.di

import app.pulse4.android.PlainSealer
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.effectiveDurationS
import app.pulse4.android.ui.DiagnosticsTexts
import app.pulse4.android.ui.GarminDirectTexts
import app.pulse4.android.ui.WatchState
import app.pulse4.android.ui.onlyGarmin
import app.pulse4.android.testContext
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.android.work.BleSessions
import app.pulse4.android.work.RetiredLiveDelivery
import app.pulse4.android.work.StartMarker
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.fit.DayTotal
import app.pulse4.fit.FitHealth
import app.pulse4.fit.SleepAssessment
import app.pulse4.fit.SleepSegment
import app.pulse4.fit.SleepStage
import app.pulse4.fit.StepSample
import app.pulse4.fit.TimedValue
import app.pulse4.garmin.ble.GarminDirectMapper
import app.pulse4.garmin.ble.LiveSnapshot
import app.pulse4.garmin.ble.MlService
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Ukládání měření přečtených přímo z hodinek do databáze: stejná cesta pro Bluetooth i USB-C. */
class GarminDirectStoreTest {
    private val zone = "Europe/Prague"
    private val day = "2026-12-12"

    /** 2026-12-11 23:00 v Praze. */
    private val night = 1_797_026_400_000L
    private val minute = 60_000L

    private fun AppDatabase.put(health: FitHealth) = GarminDirectStore.store(this, GarminDirectMapper.map(health, "acc", zone, "watch"))

    private fun AppDatabase.live(type: MetricType, date: String = day) = observations().forTypeInRange(type.name, date, date)

    private fun sleep(start: Long, minutes: Int, score: Int? = null) = FitHealth(
        info = null,
        sleep = listOf(SleepSegment(start, start + minutes * minute, SleepStage.LIGHT)),
        sleepAssessment = score?.let { SleepAssessment(it, 0, null) },
    )

    @Test
    fun `second sleep of the day does not replace the stored night and stays as a nap`() = withJdbcRoomDb { db ->
        // Večerní spánek 20:30 → 22:00 s hodnocením, potom skutečná noc 23:00 → 06:30 bez hodnocení.
        db.put(sleep(night - 150 * minute, 90, score = 40))
        assertEquals(listOf(90 * 60.0), db.live(MetricType.SLEEP_DURATION).map { it.value })
        assertEquals(1, db.live(MetricType.SLEEP_SCORE).size)

        db.put(sleep(night, 450))

        assertEquals(listOf(450 * 60.0), db.live(MetricType.SLEEP_DURATION).map { it.value })
        assertEquals(listOf(450 * 60.0), db.live(MetricType.SLEEP_LIGHT).map { it.value })
        assertTrue(db.live(MetricType.SLEEP_SCORE).isEmpty(), "skóre večerního spánku nesmí zůstat u noci")
        assertEquals(listOf(90 * 60.0), db.live(MetricType.SLEEP_NAP, "2026-12-11").map { it.value })

        // Zdřímnutí téhož dne odpoledne noc také nenahradí.
        db.put(sleep(night + 15 * 60 * minute, 30))
        assertEquals(listOf(450 * 60.0), db.live(MetricType.SLEEP_DURATION).map { it.value })
        assertEquals(listOf(30 * 60.0), db.live(MetricType.SLEEP_NAP).map { it.value })
    }

    @Test
    fun `two parts of a heart rate window from two files are averaged, not overwritten`() = withJdbcRoomDb { db ->
        val window = night + 13 * 60 * minute // 12:00 v Praze, začátek 15minutového okna
        fun part(from: Int, count: Int, bpm: Double) =
            FitHealth(info = null, heartRate = (0 until count).map { TimedValue(window + (from + it) * minute, bpm) })
        db.put(part(0, 8, 60.0))
        db.put(part(8, 7, 120.0))
        val row = db.live(MetricType.HEART_RATE).single()
        assertEquals(88.0, row.value, 0.01)
        assertEquals(window, row.startUtcMs)

        // Tytéž soubory podruhé (USB po Bluetooth): žádná změna, nic se nezapočítá dvakrát.
        db.put(part(0, 8, 60.0))
        db.put(part(8, 7, 120.0))
        assertEquals(88.0, db.live(MetricType.HEART_RATE).single().value, 0.01)
    }

    @Test
    fun `estimated resting heart rate never replaces the value of the day`() = withJdbcRoomDb { db ->
        val noon = night + 13 * 60 * minute
        db.put(FitHealth(info = null, restingHeartRate = listOf(TimedValue(noon, 52.0))))
        db.put(FitHealth(info = null, restingHeartRateWeekAverage = listOf(TimedValue(noon + 60 * minute, 57.0))))
        val row = db.live(MetricType.RESTING_HEART_RATE).single()
        assertEquals(52.0, row.value)
        assertEquals(Quality.OK.name, row.quality)
    }

    @Test
    fun `live values are stored and later replaced by the higher step count from a file`() = withJdbcRoomDb { db ->
        val noon = night + 13 * 60 * minute
        db.put(LiveSnapshot(noon, listOf(TimedValue(noon, 61.0)), steps = 5_000, bodyBattery = 70).toHealth())
        db.put(FitHealth(info = null, stepSamples = listOf(StepSample(noon + minute, 6, 5_300))))
        assertEquals(listOf(5_300.0), db.live(MetricType.STEPS).map { it.value })
        assertEquals(listOf(61.0), db.live(MetricType.HEART_RATE).map { it.value })
        assertEquals(listOf(70.0), db.live(MetricType.BODY_BATTERY).map { it.value })
    }

    @Test
    fun `counters written exactly at midnight close the previous day and repair a day stored before`() = withJdbcRoomDb { db ->
        val midnight = night + 60 * minute
        val files = listOf(
            FitHealth(
                info = null, stepSamples = listOf(StepSample(midnight - 80 * minute, 6, 4_000), StepSample(midnight, 6, 4_244)),
                altitude = listOf(TimedValue(midnight + 2 * minute, 210.0)),
                dayTotals = listOf(DayTotal(MetricType.CALORIES, midnight, 2_464.0)),
            ),
            FitHealth(info = null, stepSamples = listOf(StepSample(midnight + 586 * minute, 6, 66))),
        )
        fun steps(date: String) = db.live(MetricType.STEPS, date).map { it.value }
        files.forEach { db.put(it) }
        assertEquals(listOf(4_244.0) to listOf(66.0), steps("2026-12-11") to steps(day))
        assertEquals(listOf(2_464.0), db.live(MetricType.CALORIES, "2026-12-11").map { it.value })
        assertTrue(db.live(MetricType.CALORIES).isEmpty())

        // Stav po verzi, která půlnoční záznam připsala i novému dni; vyšší hodnotu by samo další čtení nepřepsalo.
        db.observations().upsert(db.live(MetricType.STEPS).map { it.copy(value = 4_244.0) })
        db.put(files.last())
        assertEquals(listOf(4_244.0), steps(day))
        // Soubor uložený verzí, která nadmořskou výšku ještě nečetla.
        db.observations().markDeleted(db.live(MetricType.ALTITUDE).map { it.id })
        repeat(2) { GarminDirectStore.rebuildDayCounters(db, files, "acc", zone, "watch", zone) }
        assertEquals(listOf(4_244.0) to listOf(66.0), steps("2026-12-11") to steps(day))
        assertEquals(listOf(210.0), db.live(MetricType.ALTITUDE).map { it.value })
    }

    @Test
    fun `watch with a wrong clock or counter does not change the stored days`() = withJdbcRoomDb { db ->
        val now = night + 13 * 60 * minute
        fun put(tMs: Long, distance: Double) = GarminDirectStore.store(
            db, GarminDirectMapper.map(FitHealth(info = null, dayTotals = listOf(DayTotal(MetricType.DISTANCE, tMs, distance))), "acc", zone, "watch"),
            GarminDirectStore.HEARD_MAX_AGE_MS, now,
        )
        val dayMs = 24 * 60 * minute
        put(now, 1_200.0)
        put(now, 4_000_000.0)
        put(now + 2 * dayMs, 1_000.0)
        put(now - 200 * dayMs, 1_000.0)
        assertEquals(listOf(1_200.0), db.observations().forTypeInRange(MetricType.DISTANCE.name, "2000-01-01", "2100-01-01").map { it.value })
    }

    @Test
    fun `quiet mode starts only when the phone watches for the paired watch`() {
        val context = testContext(createTempDirectory("quiet").toFile())
        BleSessions.quietMarker.set(context, on = true)
        assertFalse(BleSessions.setQuiet(context, "AA:BB:CC:DD:EE:FF", on = true), "bez hlídání přítomnosti hodinek by čtení nic nedrželo")
        assertFalse(BleSessions.quietMarker.isSet(context), "čtení se vrací ke službě s oznámením")
    }

    @Test
    fun `update from 0_2_18 with a paired watch starts nothing by itself`() = withJdbcRoomDb { db ->
        val sl = ServiceLocator(testContext(createTempDirectory("update").toFile()), dbOverride = db, sealerOverride = PlainSealer)
        sl.settings.put("garminBle.address", "AA:BB:CC:DD:EE:FF")
        // 0.2.18 znala jen hodinky a volbu „Spolu s Garmin Connect“; stálé spojení v ní nebylo.
        for (withConnect in listOf("0", "1")) {
            sl.settings.put("garminBle.coexistence", withConnect)
            assertFalse(sl.garminDirect.listening, "stálé spojení i průběžné čtení čekají na zapnutí")
        }
        assertFalse(BleSessions.listenMarker.isSet(sl.context), "po aktualizaci ani po startu telefonu se nic nespustí")
    }

    @Test
    fun `update with live delivery on ends it, keeps the quiet watch and explains the change once`() = withJdbcRoomDb { db ->
        val sl = ServiceLocator(testContext(createTempDirectory("retired").toFile()), dbOverride = db, sealerOverride = PlainSealer)
        fun notice() = sl.settings.getRaw(RetiredLiveDelivery.KEY_NOTICE)
        sl.settings.put(RetiredLiveDelivery.KEY_ENABLED, "true")
        sl.settings.put(RetiredLiveDelivery.KEY_NOTICE, RetiredLiveDelivery.NOTICE_DONE) // vysvětlení z 0.2.16 už viděl
        val running = StartMarker("live-delivery.on").apply { set(sl.context, on = true) }
        BleSessions.quietMarker.set(sl.context, on = true)

        RetiredLiveDelivery.cleanUpOnce(sl.context, sl)
        assertEquals(RetiredLiveDelivery.NOTICE_PENDING, notice())
        assertEquals("false", sl.settings.getRaw(RetiredLiveDelivery.KEY_ENABLED))
        assertFalse(running.isSet(sl.context))
        assertTrue(BleSessions.quietMarker.isSet(sl.context), "čtení hodinek se nemění")

        sl.settings.put(RetiredLiveDelivery.KEY_NOTICE, RetiredLiveDelivery.NOTICE_DONE)
        RetiredLiveDelivery.cleanUpOnce(sl.context, sl)
        assertEquals(RetiredLiveDelivery.NOTICE_DONE, notice(), "podruhé se neukáže")
    }

    @Test
    fun `the only Garmin on the phone is chosen without asking`() {
        val fenix = BondedWatchCandidate("AA", "fenix 7", looksLikeGarmin = true)
        val headset = BondedWatchCandidate("BB", "Sluchátka", looksLikeGarmin = false)
        assertEquals(fenix, onlyGarmin(listOf(headset, fenix)))
        assertEquals(null, onlyGarmin(listOf(fenix, fenix.copy(address = "CC"))), "ze dvou vybírá uživatel")
        assertEquals(null, onlyGarmin(listOf(headset)), "neznámé zařízení se samo nepoužije")
    }

    @Test
    fun `card tells apart waiting, silence and data really heard from the watch`() {
        val time = { ms: Long -> "v $ms" }
        val nothing = WatchListenStatus(enabled = true, lastHeardMs = null, lastFileMs = null, files = 0, incomplete = 0)
        val heard = nothing.copy(lastHeardMs = 15, lastFileMs = 16, files = 3, incomplete = 1)
        val status = GarminDirectStatus("AA", "Hodinky", null, null, recordTraffic = false, coexistenceMode = true, heard, running = false, permissionGranted = true)
        fun label(s: GarminDirectStatus, phase: WatchListenPhase = WatchListenPhase.OFF, link: WatchLinkPhase = WatchLinkPhase.OFF) = WatchState.of(s, phase, link).label
        val alone = status.copy(coexistenceMode = false)
        assertEquals(WatchListenPhase.entries.size, WatchListenPhase.entries.map { label(status, it) }.toSet().size)
        assertEquals(WatchLinkPhase.entries.size, WatchLinkPhase.entries.map { label(alone, link = it) }.toSet().size)
        assertEquals("Připojeno", label(status, WatchListenPhase.CONNECTED))
        assertEquals("Připojeno", label(alone, link = WatchLinkPhase.CONNECTED))
        assertEquals("Připojeno, čtu data", label(status.copy(running = true), WatchListenPhase.CONNECTED))
        assertEquals("Čtu data z hodinek…", label(status.copy(running = true), WatchListenPhase.WAITING))
        assertEquals("Čtení je vypnuté", label(status.copy(listen = heard.copy(enabled = false))), "vypnuté čtení se nesmí tvářit jako čekání na hodinky")
        assertEquals("Chybí oprávnění", label(status.copy(permissionGranted = false), WatchListenPhase.CONNECTED))
        val fixes = listOf(
            WatchState.of(status.copy(permissionGranted = false), WatchListenPhase.OFF, WatchLinkPhase.OFF),
            WatchState.of(status, WatchListenPhase.RADIO_OFF, WatchLinkPhase.OFF),
            WatchState.of(status, WatchListenPhase.OFF, WatchLinkPhase.OFF),
            WatchState.of(status, WatchListenPhase.CONNECTED, WatchLinkPhase.OFF),
        ).map { it.fix }
        assertEquals(listOf("Povolit „Zařízení v okolí“", "Zapnout Bluetooth", "Spustit čtení", null), fixes, "co brání čtení, jde spravit na místě")
        assertTrue("teď z hodinek nechodí" in GarminDirectTexts.LISTEN_OFF, "vypnuté čtení nesmí slibovat spánek a aktivity")
        assertTrue("v 15" in GarminDirectTexts.lastHeard(heard, time)!!)
        assertTrue("nic neposlaly" in GarminDirectTexts.lastHeard(nothing, time)!!)
        val notes = listOf(true to false, true to true, false to false).map { (withConnect, on) -> GarminDirectTexts.readNote(withConnect, on) }
        assertEquals(listOf(true, true, false), notes.map { "Spánek a aktivity ne" in it }, "vedle Garmin Connect tlačítko soubory nestahuje")
        assertTrue("po dvou hodinách" in notes[0] && "ohlásí nová data" in notes[1] && notes.take(2).all { "po otevření" in it })
        assertEquals(null, GarminDirectTexts.listenFiles(nothing, time))
        assertEquals("Uloženo 3 soubory, naposledy v 16. Nedošlo celých: 1.", GarminDirectTexts.listenFiles(heard, time))
        assertEquals("Teď v hodinkách: tep 61, kroky 5000.", GarminLiveTexts.describe(LiveSnapshot(1, listOf(TimedValue(1, 61.0)), steps = 5_000)))
        assertEquals("Teď v hodinkách: kalorie 2100, patra 7.", GarminLiveTexts.describe(LiveSnapshot(1, totals = mapOf(MetricType.FLOORS to 7L, MetricType.CALORIES to 2_100L))))
        assertEquals(listOf("Tep" to "61", "Minuty intenzity tento týden" to "92"), GarminLiveTexts.values("Teď v hodinkách: tep 61, minuty intenzity tento týden 92. Záznam provozu uložen."))
        assertEquals(emptyList(), GarminLiveTexts.values(GarminLiveTexts.NOTHING))
        assertEquals(GarminLiveTexts.BUSY, GarminLiveTexts.describe(LiveSnapshot(1, refused = mapOf(MlService.REALTIME_HR to 3))))
        val gap = GarminWatchListener.LIVE_GAP_MS
        assertEquals(listOf(true, false, true, true), listOf(null, 1L, 1L - gap, 5L).map { GarminWatchListener.liveReadDue(2L, it) }, "živé hodnoty po synchronizaci nejvýš jednou za 10 minut")
        val every = GarminWatchListener.LIVE_EVERY_MS
        assertEquals(listOf(false, false, true), listOf(gap, every - 1, every).map { GarminWatchListener.liveReadDue(it, 0L, every) }, "pojistka po dvou hodinách")
        val open = GarminWatchListener.OPEN_GAP_MS
        assertEquals(listOf(false, true), listOf(open - 1, open).map { GarminWatchListener.liveReadDue(it, 0L, open) }, "otevření aplikace nečeká na odstup po synchronizaci")
        assertEquals(listOf("0 B", "300 B", "10 kB"), listOf(0L, 300L, 10_500L).map(DiagnosticsTexts::kb), "malý log nesmí vypadat jako prázdný")
        assertEquals(GarminLiveTexts.NOTHING, GarminLiveTexts.describe(LiveSnapshot(1)))
    }

    @Test
    fun `snapshot saved earlier as an activity moves to snapshots`() = withJdbcRoomDb { db ->
        val sl = ServiceLocator(testContext(createTempDirectory("snapshots").toFile()), dbOverride = db, sealerOverride = PlainSealer)
        val start = com.garmin.fit.DateTime(1_166_000_000L)
        fun fit(number: Int) = java.io.File.createTempFile("snapshot", ".fit").let { f ->
            val enc = com.garmin.fit.FileEncoder(f, com.garmin.fit.Fit.ProtocolVersion.V2_0)
            enc.write(com.garmin.fit.FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY; timeCreated = start })
            enc.write(com.garmin.fit.RecordMesg().apply { timestamp = start; heartRate = 80 })
            enc.write(
                com.garmin.fit.SessionMesg().apply {
                    startTime = start; totalElapsedTime = 119f; totalTimerTime = 119f; avgHeartRate = 81; maxHeartRate = 85
                    setFieldValue(com.garmin.fit.SessionMesg.SportFieldNum, 0, number.toShort(), com.garmin.fit.Fit.SUBFIELD_INDEX_MAIN_FIELD)
                },
            )
            enc.close()
            f.readBytes().also { f.delete() }
        }
        // Dřívější verze: soubor snímku uložený vedle importu a z něj založená aktivita. Krátký běh zůstává.
        val snapshot = fit(60)
        assertTrue(sl.importService.importFit(snapshot, 1L) is FitImportResult.Rejected, "nový import už ze snímku aktivitu nezaloží")
        sl.importService.importFit(fit(1), 1L)
        val run = db.activities().allNow().single()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(snapshot).joinToString("") { "%02x".format(it) }
        db.activities().upsert(run.copy(id = "fit-$hash", sport = app.pulse4.domain.Sport.OTHER.name, movingTimeS = 119.0))

        sl.garminDirect.rebuildDayCountersOnce()

        assertEquals(listOf(run.id), db.activities().allIds())
        assertEquals(listOf(81.0), db.observations().latestRows(MetricType.HEALTH_SNAPSHOT.name, 9).map { it.value })
    }

    @Test
    fun `activities stored by an older version get their duration, readable even before the backfill`() = withJdbcRoomDb { db ->
        val sl = ServiceLocator(testContext(createTempDirectory("duration").toFile()), dbOverride = db, sealerOverride = PlainSealer)
        fun old(id: String, json: String) = db.activities().upsert(
            app.pulse4.android.data.ActivityRow(id, night, "STRENGTH", json, title = "Síla", movingTimeS = 240.0),
        )
        fun json(id: String, total: Double, moving: Double) = app.pulse4.sync.Wire.json.encodeToString(
            app.pulse4.domain.Activity.serializer(),
            app.pulse4.domain.Activity(id, app.pulse4.domain.Provider.GARMIN_PERSONAL, "acc", id, app.pulse4.domain.Sport.STRENGTH, night, zone, total, moving),
        )
        old("garmin-1", json("garmin-1", 3600.0, 240.0))
        old("fit-a", json("fit-a", 3600.0, 3000.0))
        old("garmin-2", "{broken")
        fun shown() = db.activities().allSummariesNow().associate { it.id to it.effectiveDurationS() }
        val expected = mapOf("garmin-1" to 3600.0, "fit-a" to 3000.0, "garmin-2" to 240.0)
        assertEquals(expected, shown())
        assertEquals(2, sl.importService.backfillActivitySummaries())
        assertEquals(expected, shown())
        assertTrue(db.activities().allSummariesNow().all { it.json == null })
        assertEquals(0, sl.importService.backfillActivitySummaries())
    }
}
