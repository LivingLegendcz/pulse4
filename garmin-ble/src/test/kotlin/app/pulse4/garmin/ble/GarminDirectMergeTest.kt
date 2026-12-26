package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.domain.WatchWindows
import app.pulse4.fit.FitHealth
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.NapEvent
import app.pulse4.fit.UnstagedSleep
import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.HrvValueMesg
import com.garmin.fit.Mesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.SleepAssessmentMesg
import com.garmin.fit.SleepLevel
import com.garmin.fit.SleepLevelMesg
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Skládání měření z více souborů hodinek. Soubory jsou skutečné FIT soubory zapsané oficiálním FIT SDK a jdou přes
 * produkční parser, mapper a slučování ve stejném pořadí jako v aplikaci.
 */
class GarminDirectMergeTest {
    private val zone = "Europe/Prague"

    private fun health(bytes: ByteArray) = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health

    /** Úložiště, které dělá totéž co aplikace: načte řádky podle [GarminDirectMerge.idsToLoad] a zapíše výsledek [GarminDirectMerge.mergeAll]. */
    private inner class Store {
        val rows = HashMap<String, MetricObservation>()
        var lastWritten: List<MetricObservation> = emptyList()

        fun add(items: List<MetricObservation>) {
            val existing = GarminDirectMerge.idsToLoad(items).mapNotNull { rows[it] }.associateBy { it.id }
            lastWritten = GarminDirectMerge.mergeAll(existing, items)
            lastWritten.forEach { rows[it.id] = it }
        }

        fun addFile(file: ByteArray) = add(GarminDirectMapper.map(health(file), "acc", zone, "watch"))
        fun addHealth(h: FitHealth) = add(GarminDirectMapper.map(h, "acc", zone, "watch"))

        fun live(type: MetricType, date: String? = null) = rows.values.filter { it.type == type && !it.deleted && (date == null || it.localDate == date) }
    }

    /** Slučování po řádcích bez souvisejících řádků (pro volající, kteří [GarminDirectMerge.mergeAll] nepoužijí). */
    private fun MutableMap<String, MetricObservation>.storeRowByRow(file: ByteArray) {
        for (o in GarminDirectMapper.map(health(file), "acc", zone, "watch")) this[o.id] = GarminDirectMerge.merge(this[o.id], o)
    }

    private fun sleepFile(startFit: Long, minutes: Int, level: SleepLevel = SleepLevel.LIGHT, score: Short? = null): ByteArray {
        val mesgs = ArrayList<Mesg>()
        repeat(minutes) { i -> mesgs += SleepLevelMesg().apply { timestamp = DateTime(startFit + i * 60L); sleepLevel = level } }
        if (score != null) mesgs += SleepAssessmentMesg().apply { overallSleepScore = score; awakeningsCount = 0 }
        return FitFixtures.encode(File.MONITORING_B, *mesgs.toTypedArray())
    }

    private fun hrFile(startFit: Long, minutes: Int, bpm: Short): ByteArray {
        val mesgs = ArrayList<Mesg>()
        repeat(minutes) { i -> mesgs += MonitoringMesg().apply { timestamp = DateTime(startFit + i * 60L); heartRate = bpm } }
        return FitFixtures.encode(File.MONITORING_B, *mesgs.toTypedArray())
    }

    private fun ms(fit: Long) = GarminTime.toEpochMs(fit)

    // ---- spánek: jedna noc na den, druhý spánek ji nenahradí ----

    @Test fun `second sleep file ending on the same local date does not replace the night`() {
        val db = HashMap<String, MetricObservation>()
        // Noc 2026-12-11 23:00 → 2026-12-12 06:30 v Praze (7,5 h), den probuzení 2026-12-12.
        db.storeRowByRow(sleepFile(FitFixtures.night, 450))
        val night = db.values.single { it.type == MetricType.SLEEP_DURATION }
        assertEquals("2026-12-12", night.localDate)
        assertEquals(450 * 60.0, night.value)

        // Zdřímnutí 2026-12-12 14:00 → 14:30 v Praze, pozdější soubor téhož dne.
        db.storeRowByRow(sleepFile(FitFixtures.night + 15 * 3600, 30))

        val stored = db.values.filter { it.type == MetricType.SLEEP_DURATION && it.localDate == "2026-12-12" }
        assertEquals(listOf(450 * 60.0), stored.map { it.value }, "noc 7,5 h nesmí být nahrazena zdřímnutím")
        val nap = db.values.single { it.type == MetricType.SLEEP_NAP }
        assertEquals(30 * 60.0, nap.value)
        assertEquals("2026-12-12", nap.localDate)
    }

    @Test fun `nap read before the night does not become the night either`() {
        val db = Store()
        db.addFile(sleepFile(FitFixtures.night + 15 * 3600, 30))
        assertTrue(db.live(MetricType.SLEEP_DURATION).isEmpty(), "krátký denní spánek není noc")
        db.addFile(sleepFile(FitFixtures.night, 450))
        assertEquals(listOf(450 * 60.0), db.live(MetricType.SLEEP_DURATION, "2026-12-12").map { it.value })
        assertEquals(listOf(30 * 60.0), db.live(MetricType.SLEEP_NAP, "2026-12-12").map { it.value })
    }

    @Test fun `shorter sleep of the same date that is not a daytime nap is kept as a nap next to the night`() {
        val db = Store()
        // Večerní spánek 2026-12-11 20:30 → 22:00 v Praze: končí před půlnocí, patří tedy k noci 12. 12.
        db.addFile(sleepFile(FitFixtures.night - 150 * 60, 90, score = 40))
        val evening = db.live(MetricType.SLEEP_DURATION).single()
        assertEquals("2026-12-12", evening.localDate)
        assertEquals(1, db.live(MetricType.SLEEP_SCORE).size)

        // Skutečná noc 23:00 → 06:30 se stejným klíčem dne, bez hodnocení spánku.
        db.addFile(sleepFile(FitFixtures.night, 450))

        val night = db.live(MetricType.SLEEP_DURATION, "2026-12-12").single()
        assertEquals(450 * 60.0, night.value)
        // Kratší spánek zůstal jako zdřímnutí v den, kdy skončil, a jeho skóre už k noci nepatří.
        val nap = db.live(MetricType.SLEEP_NAP).single()
        assertEquals(90 * 60.0, nap.value)
        assertEquals("2026-12-11", nap.localDate)
        assertTrue(db.live(MetricType.SLEEP_SCORE).isEmpty(), "skóre večerního spánku nesmí zůstat viset u noci")
        assertTrue(db.rows.values.any { it.type == MetricType.SLEEP_SCORE && it.deleted })

        // Opačné pořadí souborů dá stejný výsledek.
        val other = Store()
        other.addFile(sleepFile(FitFixtures.night, 450))
        other.addFile(sleepFile(FitFixtures.night - 150 * 60, 90, score = 40))
        assertEquals(listOf(450 * 60.0), other.live(MetricType.SLEEP_DURATION, "2026-12-12").map { it.value })
        assertEquals(listOf(90 * 60.0 to "2026-12-11"), other.live(MetricType.SLEEP_NAP).map { it.value to it.localDate })
        assertTrue(other.live(MetricType.SLEEP_SCORE).isEmpty())
    }

    @Test fun `night read before midnight is completed by the next read of the same file`() {
        val db = Store()
        // Soubor právě začaté noci načtený ve 23:45: 22:30 → 23:40 v Praze.
        db.addFile(sleepFile(FitFixtures.night - 30 * 60, 70))
        assertEquals("2026-12-12", db.live(MetricType.SLEEP_DURATION).single().localDate)
        // Ráno tentýž soubor celý: 22:30 → 06:30.
        db.addFile(sleepFile(FitFixtures.night - 30 * 60, 480))
        assertEquals(listOf(480 * 60.0), db.live(MetricType.SLEEP_DURATION).map { it.value })
        assertTrue(db.live(MetricType.SLEEP_NAP).isEmpty(), "tatáž noc načtená dvakrát není zdřímnutí")
    }

    @Test fun `estimate without stages does not replace a night with stages`() {
        val db = Store()
        db.addFile(sleepFile(FitFixtures.night, 450))
        val start = ms(FitFixtures.night + 600)
        db.addHealth(FitHealth(info = null, unstagedSleep = UnstagedSleep(start, start + 400 * 60_000L)))
        val night = db.live(MetricType.SLEEP_DURATION).single()
        assertEquals(450 * 60.0, night.value)
        assertEquals(Quality.OK, night.quality)
        assertEquals(1, db.live(MetricType.SLEEP_LIGHT).size)

        // Naopak: noc s fázemi odhad nahradí.
        val other = Store()
        other.addHealth(FitHealth(info = null, unstagedSleep = UnstagedSleep(start, start + 400 * 60_000L)))
        assertEquals(Quality.ESTIMATED, other.live(MetricType.SLEEP_DURATION).single().quality)
        other.addFile(sleepFile(FitFixtures.night, 450))
        assertEquals(Quality.OK, other.live(MetricType.SLEEP_DURATION).single().quality)
    }

    @Test fun `naps of one day add up and reading them again does not count them twice`() {
        val db = Store()
        val noon = ms(FitFixtures.night + 13 * 3600) // 2026-12-12 12:00 v Praze
        val first = FitHealth(info = null, naps = listOf(NapEvent(noon, noon + 20 * 60_000L)))
        val second = FitHealth(info = null, naps = listOf(NapEvent(noon + 4 * 3_600_000L, noon + 4 * 3_600_000L + 30 * 60_000L)))
        db.addHealth(first)
        db.addHealth(second)
        assertEquals(listOf(50 * 60.0), db.live(MetricType.SLEEP_NAP, "2026-12-12").map { it.value })
        db.addHealth(first)
        db.addHealth(second)
        assertEquals(listOf(50 * 60.0), db.live(MetricType.SLEEP_NAP, "2026-12-12").map { it.value })
        assertTrue(db.lastWritten.isEmpty(), "opakované čtení nic nemění")

        // Zdřímnutí smazané v hodinkách zmizí i tady.
        db.addHealth(FitHealth(info = null, naps = first.naps.map { it.copy(deleted = true) } + second.naps.map { it.copy(deleted = true) }))
        assertTrue(db.live(MetricType.SLEEP_NAP).isEmpty())
    }

    // ---- HRV ----

    @Test fun `hrv samples of the next evening do not replace the last night average of the same date`() {
        val db = HashMap<String, MetricObservation>()
        db.storeRowByRow(FitFixtures.hrv()) // noc na 2026-12-12: souhrn hodinek 48 ms, kvalita OK
        val first = db.values.single { it.type == MetricType.HRV }
        assertEquals("2026-12-12", first.localDate)
        assertEquals(48.0, first.value)

        // 2026-12-12 22:30 a 22:35 v Praze: začala další noc, její soubor ještě nemá souhrn.
        val evening = FitFixtures.night + 23 * 3600 + 1800
        val eveningFile = FitFixtures.encode(
            File.MONITORING_B,
            HrvValueMesg().apply { timestamp = DateTime(evening); value = 80f },
            HrvValueMesg().apply { timestamp = DateTime(evening + 300); value = 90f },
        )
        db.storeRowByRow(eveningFile)

        val hrv = db.values.single { it.type == MetricType.HRV && it.localDate == "2026-12-12" }
        assertEquals(48.0, hrv.value)
        assertEquals(Quality.OK, hrv.quality)
        // Večerní vzorky patří k následujícímu ránu a jsou jen odhad, dokud nepřijde souhrn hodinek.
        val next = db.values.single { it.type == MetricType.HRV && it.localDate == "2026-12-13" }
        assertEquals(85.0, next.value)
        assertEquals(Quality.ESTIMATED, next.quality)
    }

    @Test fun `own hrv estimate never replaces the watch summary and a longer estimate replaces a shorter one`() {
        val summary = GarminDirectMapper.map(health(FitFixtures.hrv()), "acc", zone, null).single { it.type == MetricType.HRV }
        val estimate = summary.copy(value = 70.0, quality = Quality.ESTIMATED)
        assertEquals(48.0, GarminDirectMerge.merge(summary, estimate).value)
        assertEquals(48.0, GarminDirectMerge.merge(estimate, summary).value)
        val short = estimate.copy(endUtcMs = estimate.startUtcMs + 300_000, value = 60.0)
        assertEquals(70.0, GarminDirectMerge.merge(short, estimate).value)
        assertEquals(70.0, GarminDirectMerge.merge(estimate, short).value)
    }

    // ---- 15minutová okna na hranici souborů ----

    @Test fun `15 minute bucket split over two monitoring files averages all its samples`() {
        val db = HashMap<String, MetricObservation>()
        val t0 = FitFixtures.night + 14 * 3600 // 2026-12-12 12:00:00Z, začátek okna
        db.storeRowByRow(hrFile(t0, 8, 60)) // 12:00 .. 12:07 v klidu, konec souboru A
        db.storeRowByRow(hrFile(t0 + 8 * 60, 7, 120)) // 12:08 .. 12:14 do kopce, začátek souboru B

        val bucket = db.values.single { it.type == MetricType.HEART_RATE && it.startUtcMs == ms(t0) }
        val expected = (8 * 60.0 + 7 * 120.0) / 15
        assertTrue(abs(bucket.value - expected) < 0.01, "okno 12:00 má být průměr všech 15 vzorků ($expected), je ${bucket.value}")
        assertEquals(ms(t0 + 15 * 60) - 1, bucket.endUtcMs)
        // Poslední vzorek okna zůstává vedle průměru, aby karta ukázala totéž co hodinky.
        val last = WatchWindows.lastSample(bucket)
        assertEquals(120.0 to ms(t0 + 14 * 60), last.value to last.startUtcMs)

        // Opačné pořadí souborů (např. USB čte složku jinak) dá totéž.
        val reversed = HashMap<String, MetricObservation>()
        reversed.storeRowByRow(hrFile(t0 + 8 * 60, 7, 120))
        reversed.storeRowByRow(hrFile(t0, 8, 60))
        val swapped = reversed.values.single { it.type == MetricType.HEART_RATE }
        assertTrue(abs(swapped.value - expected) < 0.01)
        assertEquals(last, WatchWindows.lastSample(swapped).copy(value = last.value))
        assertEquals(120.0, WatchWindows.lastSample(swapped).value)
    }

    @Test fun `grown monitoring file read again replaces its bucket instead of being averaged twice`() {
        val db = Store()
        val t0 = FitFixtures.night + 14 * 3600
        db.addFile(hrFile(t0, 5, 60)) // dnešní soubor načtený ve 12:05
        // Tentýž soubor o pár minut později: prvních 5 vzorků stejných, dalších 5 vyšších.
        val grown = ArrayList<Mesg>()
        repeat(5) { i -> grown += MonitoringMesg().apply { timestamp = DateTime(t0 + i * 60L); heartRate = 60 } }
        repeat(5) { i -> grown += MonitoringMesg().apply { timestamp = DateTime(t0 + (5 + i) * 60L); heartRate = 100 } }
        db.addFile(FitFixtures.encode(File.MONITORING_B, *grown.toTypedArray()))
        assertEquals(listOf(80.0), db.live(MetricType.HEART_RATE).map { it.value })

        // Starší (kratší) verze souboru přečtená dodatečně novější stav nezhorší.
        db.addFile(hrFile(t0, 5, 60))
        assertEquals(listOf(80.0), db.live(MetricType.HEART_RATE).map { it.value })
    }

    @Test fun `reading the same files again changes nothing`() {
        val db = Store()
        val files = listOf(FitFixtures.monitoring(), FitFixtures.sleep(), FitFixtures.hrv(), hrFile(FitFixtures.night + 14 * 3600, 8, 60))
        files.forEach(db::addFile)
        val before = HashMap(db.rows)
        // Stejné soubory podruhé (po Bluetooth ještě přes USB, které má vlastní evidenci stažených souborů).
        files.reversed().forEach { file ->
            db.addFile(file)
            assertTrue(db.lastWritten.isEmpty(), "opakované čtení nesmí nic zapsat: ${db.lastWritten.map { it.type }}")
        }
        assertEquals(before, db.rows)
    }

    @Test fun `bucket stored by an older version keeps working with the new merge`() {
        val t0 = FitFixtures.night + 14 * 3600
        val fresh = GarminDirectMapper.map(health(hrFile(t0 + 8 * 60, 7, 120)), "acc", zone, null).single()
        // Starší verze ukládala okno s plným rozsahem bez ohledu na to, kolik ho vzorky pokrývaly.
        val legacy = fresh.copy(startUtcMs = ms(t0), endUtcMs = ms(t0 + 15 * 60) - 1, value = 60.0)
        assertEquals(60.0, GarminDirectMerge.merge(legacy, fresh).value, "část okna nesmí přepsat uložené celé okno")
        val whole = GarminDirectMapper.map(health(hrFile(t0, 15, 90)), "acc", zone, null).single()
        assertEquals(90.0, GarminDirectMerge.merge(legacy, whole).value, "celé okno z nového čtení staré nahradí")
    }

    @Test fun `ids to load cover the rest of the night and the naps a shorter sleep may move to`() {
        val items = GarminDirectMapper.map(health(sleepFile(FitFixtures.night, 450)), "acc", zone, null)
        val ids = GarminDirectMerge.idsToLoad(items)
        assertTrue(ids.containsAll(items.map { it.id }))
        for (type in listOf(MetricType.SLEEP_SCORE, MetricType.SLEEP_REM)) assertTrue(GarminDirectIds.of("acc", type, "2026-12-12") in ids)
        for (date in listOf("2026-12-11", "2026-12-12")) assertTrue(GarminDirectIds.of("acc", MetricType.SLEEP_NAP, date) in ids)
        assertNull(ids.groupingBy { it }.eachCount().values.firstOrNull { it > 1 }, "žádné ID dvakrát")
    }
}
