package app.pulse4.sync

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cost of one steady-state share run (everything already sent, nothing changed). The planner runs on every
 * background tick, so its work must grow with the number of shared days, not with its square.
 */
class SharePlannerCostTest {
    private val zone = "Europe/Prague"
    private val self = "owner"
    private val recipients = setOf("r1", "r2", "r3")
    private val start = LocalDate.of(2025, 1, 1)

    /** Read-only list that counts complete traversals started through iterator() (what `filter {}` and `groupBy {}` use). */
    private class CountingList(private val inner: List<MetricObservation>) : AbstractList<MetricObservation>() {
        var fullPasses = 0
            private set
        override val size: Int get() = inner.size
        override fun get(index: Int): MetricObservation = inner[index]
        override fun iterator(): Iterator<MetricObservation> {
            fullPasses++
            return inner.iterator()
        }
    }

    private class MapLedger(val sent: MutableMap<Pair<String, String>, SentRecord> = HashMap()) : SentLedger {
        override fun last(recipient: String, objectKey: String) = sent[recipient to objectKey]
    }

    private fun observations(days: Int, dense: Boolean): List<MetricObservation> {
        val zoneId = ZoneId.of(zone)
        val out = ArrayList<MetricObservation>()
        for (d in 0 until days) {
            val date = start.plusDays(d.toLong())
            val t = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
            val ld = date.toString()
            if (dense) {
                // 15-minute buckets as a watch writes them (HR, stress, respiration, SpO2).
                for (type in listOf(MetricType.HEART_RATE, MetricType.STRESS, MetricType.RESPIRATION, MetricType.SPO2)) {
                    for (b in 0 until 96) {
                        val at = t + b * 15 * 60_000L
                        out += MetricObservation("$type-$ld-$b", Provider.GARMIN_DIRECT, "acc", null, type, at, at + 899_999, 60.0 + b % 7, zone, ld)
                    }
                }
            }
            out += MetricObservation("sleep-$ld", Provider.GARMIN_PERSONAL, "acc", null, MetricType.SLEEP_DURATION, t - 25_200_000L, t, 25_000.0, zone, ld)
            out += MetricObservation("hrv-$ld", Provider.GARMIN_PERSONAL, "acc", null, MetricType.HRV, t, t, 45.0, zone, ld)
        }
        return out
    }

    private val grants = listOf(
        ShareGrant("g-sleep", self, recipients, setOf(Field.SLEEP_DURATION, Field.HRV_DAILY), scope = TimeScope.continuousFrom(start), createdAtMs = 0L),
        ShareGrant("g-heart", self, recipients, setOf(Field.HR_SERIES), scope = TimeScope.continuousFrom(start), createdAtMs = 0L),
    )

    private fun dates(days: Int) = (0 until days).map { start.plusDays(it.toLong()) }.sortedDescending()

    private fun ledgerAfterFirstRun(days: Int, observations: List<MetricObservation>): MapLedger {
        val ledger = MapLedger()
        val first = ShareBuilder(self).plan(grants, emptyMap(), dates(days), observations, ledger, 1L)
        assertEquals(days * recipients.size, first.size)
        first.forEach { p -> ledger.sent[p.message.envelope.recipient to p.objectKey] = SentRecord(p.message.envelope.objectVersion, p.contentHash) }
        return ledger
    }

    private fun steadyStateFullPasses(days: Int): Int {
        val plain = observations(days, dense = false)
        val ledger = ledgerAfterFirstRun(days, plain)
        val counted = CountingList(plain)
        val second = ShareBuilder(self).plan(grants, emptyMap(), dates(days), counted, ledger, 2L)
        assertTrue(second.isEmpty(), "steady state must enqueue nothing, got ${second.size}")
        return counted.fullPasses
    }

    @Test
    fun `steady-state planning walks the whole observation list a constant number of times`() {
        val short = steadyStateFullPasses(30)
        val long = steadyStateFullPasses(120)

        assertTrue(
            long <= short && long <= 8,
            "full passes over all observations: $short for 30 days, $long for 120 days (must not grow with the shared days)",
        )
    }

    @Test
    fun `a year of dense data is planned within the budget of one background tick`() {
        val days = 360
        val dense = observations(days, dense = true)
        val ledger = ledgerAfterFirstRun(days, dense)
        ShareBuilder(self).plan(grants, emptyMap(), dates(days), dense, ledger, 2L) // warm-up
        val best = (1..3).minOf {
            val t0 = System.nanoTime()
            val again = ShareBuilder(self).plan(grants, emptyMap(), dates(days), dense, ledger, 3L)
            assertTrue(again.isEmpty())
            (System.nanoTime() - t0) / 1_000_000
        }

        assertTrue(best < 2_000, "steady-state plan over $days days and ${dense.size} observations took $best ms")
    }
}
