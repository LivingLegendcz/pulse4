package app.pulse4.physio

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MorningHrvTrendTest {
    private val today = LocalDate.of(2026, 12, 12)
    private val zone = ZoneId.of("Europe/Prague")

    /** Ustálená historie: střídavě 48 a 52 ms (průměr ln odpovídá 50 ms, SD asi 4 %). */
    private fun steady(days: Int): Map<LocalDate, Double> =
        (1..days).associate { today.minusDays(it.toLong()) to if (it % 2 == 0) 48.0 else 52.0 }

    private data class Shares(val below: Double, val above: Double, val advice: Double, val evaluated: Int)

    /** Podíl dní se stavem pod/nad pásmem a s doporučením na řadě bez jakékoli změny stavu: lnRMSSD ~ N(ln 60 ms, 0,08). */
    private fun stationaryShares(seed: Long, measuredShare: Double): Shares {
        val rnd = Random(seed)
        val start = LocalDate.of(2026, 1, 1)
        val daily = LinkedHashMap<LocalDate, Double>()
        repeat(400) { d ->
            val value = exp(ln(60.0) + 0.08 * rnd.nextGaussian())
            if (rnd.nextDouble() < measuredShare) daily[start.plusDays(d.toLong())] = value
        }
        val evaluations = (30 until 400).map { start.plusDays(it.toLong()) }
            .filter { it in daily }
            .map { day -> MorningHrvTrend.evaluate(daily.filterKeys { !it.isAfter(day) }, day) }
            .filter { it.status != MorningHrvTrend.Status.NOT_ENOUGH_DATA }
        val evaluated = evaluations.size
        val below = evaluations.count { it.status == MorningHrvTrend.Status.BELOW }
        val above = evaluations.count { it.status == MorningHrvTrend.Status.ABOVE }
        val advice = evaluations.count { it.adviseEasierDay }
        return Shares(below.toDouble() / evaluated, above.toDouble() / evaluated, advice.toDouble() / evaluated, evaluated)
    }

    @Test fun `stationary data rarely read as below band and rarely give advice`() {
        // Původní pravidlo (dnešní hodnota proti průměru ± 0,5 SD) hlásilo „pod pásmem“ ve 31 % běžných dní.
        // 7denní průměr: teoreticky asi 9 % při denním měření; tato řada 370 dní dává 6,5 % pod pásmem,
        // 8,1 % nad pásmem a doporučení v 8,1 % dní.
        val daily = stationaryShares(seed = 20261213, measuredShare = 1.0)
        assertEquals(370, daily.evaluated)
        assertTrue(daily.below <= 0.12, "pod pásmem ${daily.below}")
        assertTrue(daily.above <= 0.12, "nad pásmem ${daily.above}")
        assertTrue(daily.advice <= 0.14, "doporučení ${daily.advice}")
        // Měření jen 4 dny v týdnu: průměr z méně hodnot kolísá víc (teoreticky asi 14 %; tato řada 8,2 % a 9,3 %).
        val sparse = stationaryShares(seed = 20261213, measuredShare = 4.0 / 7.0)
        assertTrue(sparse.below <= 0.20, "pod pásmem při řídkém měření ${sparse.below}")
        assertTrue(sparse.advice <= 0.22, "doporučení při řídkém měření ${sparse.advice}")
    }

    @Test fun `band needs two weeks of history and the average needs three recent values`() {
        val few = steady(13) + (today to 50.0)
        val e1 = MorningHrvTrend.evaluate(few, today)
        assertEquals(MorningHrvTrend.Status.NOT_ENOUGH_DATA, e1.status)
        assertEquals(13, e1.historyCount)
        assertNull(e1.normalLowMs)
        assertNotNull(e1.baseline7Ms)
        assertFalse(e1.adviseEasierDay)

        val enough = MorningHrvTrend.evaluate(steady(14) + (today to 50.0), today)
        assertEquals(MorningHrvTrend.Status.WITHIN, enough.status)
        assertEquals(14, enough.historyCount)
        assertTrue(enough.normalLowMs!! < 50.0 && enough.normalHighMs!! > 50.0)

        // Dlouhá historie, ale za posledních 7 dní jen dvě měření: pásmo je známé, stav ne.
        val sparse = steady(40).filterKeys { it.isBefore(today.minusDays(6)) } + (today.minusDays(2) to 49.0) + (today to 51.0)
        val e2 = MorningHrvTrend.evaluate(sparse, today)
        assertEquals(MorningHrvTrend.Status.NOT_ENOUGH_DATA, e2.status)
        assertEquals(2, e2.recentCount)
        assertNull(e2.baseline7Ms)
        assertNotNull(e2.normalLowMs)
    }

    @Test fun `one low morning is information only`() {
        val e = MorningHrvTrend.evaluate(steady(30) + (today to 40.0), today)
        // 40 ms je hluboko pod pásmem (asi 49–51 ms), ale 7denní průměr (48,4 ms) pásmo sotva opustí.
        assertEquals(40.0, e.todayMs)
        assertEquals(48.4, e.baseline7Ms!!, 0.1)
        assertFalse(e.twoLowDays)
        val mild = MorningHrvTrend.evaluate(steady(30) + (today to 46.0), today)
        assertEquals(MorningHrvTrend.Status.WITHIN, mild.status)
        assertFalse(mild.adviseEasierDay)
    }

    @Test fun `two low mornings in a row give advice even when the weekly average holds`() {
        // Dnes i včera pod průměrem − 1 SD (asi 48 ms), předtím pět dní nad průměrem: 7denní průměr zůstává v pásmu.
        val base = steady(30).toMutableMap()
        for (back in 2..6) base[today.minusDays(back.toLong())] = 54.0
        base[today.minusDays(1)] = 45.0
        val e = MorningHrvTrend.evaluate(base + (today to 45.0), today)
        assertTrue(e.twoLowDays)
        assertTrue(e.adviseEasierDay)
        // Jen jeden nízký den (včera v normě) doporučení nedá.
        base[today.minusDays(1)] = 52.0
        val single = MorningHrvTrend.evaluate(base + (today to 45.0), today)
        assertFalse(single.twoLowDays)
        assertFalse(single.adviseEasierDay)
        // Včera se neměřilo: dva dny po sobě to nejsou.
        base.remove(today.minusDays(1))
        assertFalse(MorningHrvTrend.evaluate(base + (today to 45.0), today).twoLowDays)
    }

    @Test fun `sustained drop moves the weekly average below the band and a rise above it`() {
        val history = steady(40).filterKeys { it.isBefore(today.minusDays(6)) }
        val low = history + (0..6).associate { today.minusDays(it.toLong()) to 46.0 }
        val below = MorningHrvTrend.evaluate(low, today)
        assertEquals(MorningHrvTrend.Status.BELOW, below.status)
        assertTrue(below.adviseEasierDay)
        assertEquals(46.0, below.baseline7Ms!!, 1e-6)
        val high = history + (0..6).associate { today.minusDays(it.toLong()) to 55.0 }
        val above = MorningHrvTrend.evaluate(high, today)
        assertEquals(MorningHrvTrend.Status.ABOVE, above.status)
        assertFalse(above.adviseEasierDay)
    }

    @Test fun `baseline uses the last sixty days and never today`() {
        // Starší hodnoty (před 60 dny) pásmo neovlivní; dnešní extrém také ne.
        val old = (61..90).associate { today.minusDays(it.toLong()) to 20.0 }
        val e = MorningHrvTrend.evaluate(old + steady(60) + (today to 200.0), today)
        assertEquals(60, e.historyCount)
        assertTrue(e.normalLowMs!! in 48.5..50.0, "dolní mez ${e.normalLowMs}")
        assertTrue(e.normalHighMs!! in 50.0..51.5, "horní mez ${e.normalHighMs}")
    }

    private fun obs(id: String, start: Long, value: Double, localDate: String?, quality: Quality = Quality.OK, deleted: Boolean = false) =
        MetricObservation(
            id = id, provider = Provider.BLE_HEART_RATE, accountId = "ble-local", externalId = null,
            type = MetricType.HRV_MORNING, startUtcMs = start, endUtcMs = start + 180_000, value = value,
            zoneId = zone.id, localDate = localDate, quality = quality, deleted = deleted,
        )

    @Test fun `one value per day prefers ok quality and the latest measurement`() {
        val d1 = LocalDate.of(2026, 12, 10)
        val d1Start = d1.atStartOfDay(zone).toInstant().toEpochMilli()
        val rows = listOf(
            obs("a", d1Start + 6 * 3_600_000L, 50.0, d1.toString()),
            obs("b", d1Start + 7 * 3_600_000L, 55.0, d1.toString()),
            obs("c", d1Start + 8 * 3_600_000L, 20.0, d1.toString(), quality = Quality.SUSPECT),
            obs("d", d1Start + 9 * 3_600_000L, 99.0, d1.toString(), deleted = true),
            obs("e", d1Start + 10 * 3_600_000L, 48.0, d1.toString(), quality = Quality.ESTIMATED),
        )
        assertEquals(mapOf(d1 to 55.0), MorningHrvTrend.dailyValues(rows, zone))
    }

    @Test fun `suspect measurements stay out of the trend`() {
        val d = LocalDate.of(2026, 12, 9)
        val start = d.atStartOfDay(zone).toInstant().toEpochMilli() + 6 * 3_600_000L
        val estimatedAndSuspect = listOf(
            obs("e", start, 48.0, d.toString(), quality = Quality.ESTIMATED),
            obs("s", start + 3_600_000L, 30.0, d.toString(), quality = Quality.SUSPECT),
        )
        assertEquals(mapOf(d to 48.0), MorningHrvTrend.dailyValues(estimatedAndSuspect, zone))
        // Den, kdy existuje jen podezřelé měření, v trendu chybí (dřív posouval 7denní průměr i pásmo).
        val suspectOnly = listOf(obs("s", start, 20.0, d.toString(), quality = Quality.SUSPECT))
        assertEquals(emptyMap(), MorningHrvTrend.dailyValues(suspectOnly, zone))
    }

    @Test fun `an evening measurement neither replaces the morning one nor makes a day of its own`() {
        val d = LocalDate.of(2026, 12, 9)
        fun at(hour: Int, minute: Int, value: Double, quality: Quality = Quality.OK) =
            obs("$hour:$minute", d.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli(), value, d.toString(), quality)
        val evening = listOf(at(0, 30, 70.0), at(12, 0, 30.0), at(23, 18, 16.0))
        assertEquals(mapOf(d to 48.0), MorningHrvTrend.dailyValues(evening + at(7, 0, 48.0, Quality.ESTIMATED), zone))
        assertEquals(emptyMap(), MorningHrvTrend.dailyValues(evening, zone))
    }

    @Test fun `missing local date falls back to the zone of the device`() {
        val d2 = LocalDate.of(2026, 12, 11)
        val start = d2.atTime(6, 30).atZone(zone).toInstant().toEpochMilli()
        assertEquals(mapOf(d2 to 42.0), MorningHrvTrend.dailyValues(listOf(obs("x", start, 42.0, null)), zone))
        assertEquals(mapOf(d2 to 42.0), MorningHrvTrend.dailyValues(listOf(obs("y", start, 42.0, "not-a-date")), zone))
    }

    @Test
    fun `prubezny prumer je stejny jako v hodnoceni a dny s malo merenimi vynecha`() {
        val first = LocalDate.of(2026, 12, 1)
        val daily = (listOf(0L, 1L, 2L, 3L, 9L, 20L)).associate { first.plusDays(it) to 30.0 + it }
        val rolling = MorningHrvTrend.rollingAverages(daily)
        assertEquals(listOf(2L, 3L).map(first::plusDays), rolling.keys.toList())
        rolling.forEach { (day, average) -> assertEquals(MorningHrvTrend.evaluate(daily, day).baseline7Ms!!, average, 1e-9) }
    }
}
