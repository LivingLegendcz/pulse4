package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.fit.DayTotal
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.FitHealth
import app.pulse4.fit.NapEvent
import app.pulse4.fit.StepSample
import app.pulse4.fit.TimedValue
import app.pulse4.fit.UnstagedSleep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MapperTest {
    private val zone = "Europe/Prague"

    private fun health(bytes: ByteArray) = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health

    @Test fun `monitoring maps heart rate buckets, steps, resting hr and stress`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, "FR265")
        assertTrue(obs.all { it.provider == Provider.GARMIN_DIRECT && it.origin?.substringBefore('|') == "FR265" })
        val hr = obs.filter { it.type == MetricType.HEART_RATE }.sortedBy { it.startUtcMs }
        // 61, 63, 65 v prvním 15min okně (timestamp_16 dopočítán), 90 v okně o 30 min později.
        assertEquals(2, hr.size)
        assertEquals(63.0, hr[0].value)
        assertEquals(90.0, hr[1].value)
        val steps = obs.single { it.type == MetricType.STEPS }
        assertEquals(2500.0 + 800.0, steps.value)
        assertEquals("2026-12-12", steps.localDate)
        // Hodnota dne (52), ne sedmidenní průměr (57) ze stejné zprávy.
        val rhr = obs.single { it.type == MetricType.RESTING_HEART_RATE }
        assertEquals(52.0, rhr.value)
        assertEquals(Quality.OK, rhr.quality)
        val stress = obs.filter { it.type == MetricType.STRESS }
        assertEquals(listOf(35.0), stress.map { it.value })
    }

    @Test fun `sleep window excludes awake before and after and counts awakenings`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.sleep()), "acc", zone, null).associateBy { it.type }
        assertEquals((40 + 20 + 15) * 60.0, obs.getValue(MetricType.SLEEP_DURATION).value)
        assertEquals(20 * 60.0, obs.getValue(MetricType.SLEEP_DEEP).value)
        assertEquals(40 * 60.0, obs.getValue(MetricType.SLEEP_LIGHT).value)
        assertEquals(15 * 60.0, obs.getValue(MetricType.SLEEP_REM).value)
        assertEquals(2 * 60.0, obs.getValue(MetricType.SLEEP_AWAKE).value)
        assertEquals(1.0, obs.getValue(MetricType.SLEEP_AWAKE_COUNT).value)
        assertEquals(82.0, obs.getValue(MetricType.SLEEP_SCORE).value)
        val d = obs.getValue(MetricType.SLEEP_DURATION)
        // Značky úrovní jsou horní meze: první minuta lehkého spánku končí značkou v 5. minutě, začala tedy ve 4.
        assertEquals(GarminTime.toEpochMs(FitFixtures.night + 4 * 60), d.startUtcMs)
        assertEquals(GarminTime.toEpochMs(FitFixtures.night + 81 * 60), d.endUtcMs)
        assertEquals("2026-12-12", d.localDate) // den probuzení v Praze
        assertEquals(Quality.OK, d.quality)
    }

    @Test fun `sleep without stages is stored as an estimated duration only`() {
        // Hodinky bez vlastního výpočtu fází: okno ze surových vzorků, 23:00 → 06:00 v Praze.
        val start = GarminTime.toEpochMs(FitFixtures.night)
        val obs = GarminDirectMapper.map(FitHealth(info = null, unstagedSleep = UnstagedSleep(start, start + 420 * 60_000L)), "acc", zone, null)
        val night = obs.single()
        assertEquals(MetricType.SLEEP_DURATION, night.type)
        assertEquals(420 * 60.0, night.value)
        assertEquals(Quality.ESTIMATED, night.quality)
        assertEquals("2026-12-12", night.localDate)
    }

    @Test fun `short daytime sleep is a nap and a night read before midnight belongs to the next day`() {
        fun window(startHourPrague: Int, minutes: Int): List<MetricObservation> {
            // FitFixtures.night je 23:00 v Praze 11. 12.; hodina se počítá od půlnoci 12. 12.
            val start = GarminTime.toEpochMs(FitFixtures.night + 3600 + startHourPrague * 3600L)
            return GarminDirectMapper.map(FitHealth(info = null, unstagedSleep = UnstagedSleep(start, start + minutes * 60_000L)), "acc", zone, null)
        }
        val nap = window(14, 30).single()
        assertEquals(MetricType.SLEEP_NAP, nap.type)
        assertEquals(30 * 60.0, nap.value)
        assertEquals("2026-12-12", nap.localDate)
        // Dlouhý denní spánek (např. po noční směně) je hlavní spánek dne, ne zdřímnutí.
        assertEquals(MetricType.SLEEP_DURATION, window(9, 300).single().type)
        // Spánek od 5:00 do 6:30 je konec noci, ne zdřímnutí.
        assertEquals(MetricType.SLEEP_DURATION, window(5, 90).single().type)
        // Noc načtená ještě před půlnocí (22:00 → 23:10) patří k následujícímu dni.
        val evening = window(22, 70).single()
        assertEquals(MetricType.SLEEP_DURATION, evening.type)
        assertEquals("2026-12-13", evening.localDate)
    }

    @Test fun `nap events of a day are summed into one row`() {
        val noon = GarminTime.toEpochMs(FitFixtures.night + 13 * 3600)
        val naps = listOf(
            NapEvent(noon, noon + 20 * 60_000L),
            NapEvent(noon + 3 * 3_600_000L, noon + 3 * 3_600_000L + 25 * 60_000L),
            NapEvent(noon + 5 * 3_600_000L, noon + 5 * 3_600_000L + 10 * 60_000L, deleted = true),
        )
        val row = GarminDirectMapper.map(FitHealth(info = null, naps = naps), "acc", zone, null).single()
        assertEquals(MetricType.SLEEP_NAP, row.type)
        assertEquals(45 * 60.0, row.value)
        assertEquals(noon, row.startUtcMs)
        assertEquals("2026-12-12", row.localDate)
        val allDeleted = GarminDirectMapper.map(FitHealth(info = null, naps = naps.map { it.copy(deleted = true) }), "acc", zone, null).single()
        assertTrue(allDeleted.deleted)
        assertEquals(row.id, allDeleted.id)
    }

    @Test fun `bucket row covers only the sampled part of its window`() {
        val t0 = FitFixtures.night + 14 * 3600 + 8 * 60 // 12:08, uprostřed okna 12:00
        val samples = (0 until 4).map { TimedValue(GarminTime.toEpochMs(t0 + it * 60L), 100.0 + it) }
        val row = GarminDirectMapper.map(FitHealth(info = null, heartRate = samples), "acc", zone, null).single()
        assertEquals(GarminTime.toEpochMs(t0), row.startUtcMs)
        assertEquals(GarminTime.toEpochMs(t0 + 4 * 60) - 1, row.endUtcMs)
        assertEquals(101.5, row.value)
        // ID zůstává podle začátku okna, takže části okna z různých souborů se potkají.
        val whole = GarminDirectMapper.map(FitHealth(info = null, heartRate = listOf(TimedValue(GarminTime.toEpochMs(t0 - 8 * 60), 60.0))), "acc", zone, null).single()
        assertEquals(whole.id, row.id)
    }

    @Test fun `steps are counted in the day of the watch, not in the analysis zone`() {
        // Hodinky v New Yorku (UTC−5), pulse4 dělí dny v Praze. Večer místního dne 1 a ráno dne 2 padnou do jednoho pražského dne.
        val nyEvening = 1_797_048_000_000L // 2026-12-12 04:00 UTC = 11. 12. 23:00 v New Yorku = 12. 12. 05:00 v Praze
        val nyMorning = nyEvening + 9 * 3_600_000L // 12. 12. 08:00 v New Yorku = 14:00 v Praze
        val h = FitHealth(
            info = null,
            stepSamples = listOf(StepSample(nyEvening, 6, 9000), StepSample(nyMorning, 6, 300)),
            localTimeOffsetS = -5 * 3600,
        )
        val rows = GarminDirectMapper.map(h, "a", zone, null).sortedBy { it.startUtcMs }
        assertEquals(listOf("2026-12-11" to 9000.0, "2026-12-12" to 300.0), rows.map { it.localDate to it.value })
        assertEquals("-05:00", rows.first().zoneId)
        // Bez posunu v souboru rozhoduje pásmo telefonu, podle kterého hodinky běží.
        val byPhone = GarminDirectMapper.map(h.copy(localTimeOffsetS = null), "a", zone, null, watchZoneId = "America/New_York")
        assertEquals(setOf<String?>("2026-12-11", "2026-12-12"), byPhone.map { it.localDate }.toSet())
        // Shodný posun: použije se pásmo s pravidly letního času, řádek je stejný jako dřív.
        val same = GarminDirectMapper.map(h.copy(localTimeOffsetS = 3600), "a", zone, null).single()
        assertEquals(9000.0, same.value)
        assertEquals(zone, same.zoneId)
    }

    @Test fun `hrv prefers watch summary over own average`() {
        val obs = GarminDirectMapper.map(health(FitFixtures.hrv()), "acc", zone, null).single { it.type == MetricType.HRV }
        assertEquals(48.0, obs.value)
        assertEquals(Quality.OK, obs.quality)
        val noSummary = health(FitFixtures.hrv()).copy(hrvSummary = null)
        val own = GarminDirectMapper.map(noSummary, "acc", zone, null).single { it.type == MetricType.HRV }
        assertEquals(50.0, own.value)
        assertEquals(Quality.ESTIMATED, own.quality)
    }

    @Test fun `seven-day resting average is stored only as an estimate and never replaces the value of the day`() {
        val noon = 1_797_073_200_000L // 2026-12-12 11:00 UTC
        val weekly = FitHealth(info = null, restingHeartRateWeekAverage = listOf(TimedValue(noon, 57.0)))
        val estimate = GarminDirectMapper.map(weekly, "a", zone, null).single()
        assertEquals(MetricType.RESTING_HEART_RATE, estimate.type)
        assertEquals(57.0, estimate.value)
        assertEquals(Quality.ESTIMATED, estimate.quality)

        // Den, který hodnotu dne má, průměr nedostane vůbec; den bez ní ano.
        val both = FitHealth(
            info = null,
            restingHeartRate = listOf(TimedValue(noon, 52.0)),
            restingHeartRateWeekAverage = listOf(TimedValue(noon + 60_000, 57.0), TimedValue(noon + 24 * 3_600_000L, 58.0)),
        )
        val rows = GarminDirectMapper.map(both, "a", zone, null).sortedBy { it.startUtcMs }
        assertEquals(listOf(52.0 to Quality.OK, 58.0 to Quality.ESTIMATED), rows.map { it.value to it.quality })

        val dayValue = rows.first()
        assertEquals(estimate.id, dayValue.id)
        assertEquals(52.0, GarminDirectMerge.merge(dayValue, estimate.copy(startUtcMs = noon + 3_600_000)).value)
        assertEquals(52.0, GarminDirectMerge.merge(estimate, dayValue).value)
    }

    @Test fun `older resting heart rate record of the day does not replace a later one`() {
        val noon = 1_797_073_200_000L
        val morning = GarminDirectMapper.map(FitHealth(info = null, restingHeartRate = listOf(TimedValue(noon - 4 * 3_600_000L, 55.0))), "a", zone, null).single()
        val later = GarminDirectMapper.map(FitHealth(info = null, restingHeartRate = listOf(TimedValue(noon, 52.0))), "a", zone, null).single()
        assertEquals(morning.id, later.id)
        assertEquals(52.0, GarminDirectMerge.merge(later, morning).value)
        assertEquals(52.0, GarminDirectMerge.merge(morning, later).value)
    }

    @Test fun `running totals of the watch are one row per day and the higher state wins`() {
        val noon = 1_797_100_000_000L
        fun row(value: Double, at: Long) = GarminDirectMapper.map(FitHealth(null, dayTotals = listOf(DayTotal(MetricType.CALORIES, at, value))), "acc", "Europe/Prague", null).single()
        val later = row(1_900.0, noon + 3_600_000)
        val earlier = row(1_500.0, noon)
        assertEquals(later.id, earlier.id)
        assertEquals(1_900.0, GarminDirectMerge.merge(later, earlier).value)
        assertEquals(1_900.0, GarminDirectMerge.merge(earlier, later).value)
    }

    @Test fun `ids are deterministic so re-sync overwrites instead of duplicating`() {
        val a = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, null).map { it.id }
        val b = GarminDirectMapper.map(health(FitFixtures.monitoring()), "acc", zone, null).map { it.id }
        assertEquals(a, b)
        assertEquals(a.size, a.toSet().size)
    }

    @Test fun `steps merge keeps the higher cumulative day total`() {
        val day = 1_765_530_000_000L
        val h1 = FitHealth(info = null, stepSamples = listOf(StepSample(day, 6, 5000)))
        val h2 = FitHealth(info = null, stepSamples = listOf(StepSample(day - 3_600_000, 6, 3000)))
        val newer = GarminDirectMapper.map(h1, "a", zone, null).single()
        val older = GarminDirectMapper.map(h2, "a", zone, null).single()
        assertEquals(newer.id, older.id)
        assertEquals(5000.0, GarminDirectMerge.merge(newer, older).value)
        assertEquals(5000.0, GarminDirectMerge.merge(older, newer).value)
        assertEquals(3000.0, GarminDirectMerge.merge(null, older).value)
    }
}
