package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.sharing.Field
import app.pulse4.sharing.OwnerDayAssembler
import java.time.LocalDate
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Čtecí strana nesmí jednu noc započítat dvakrát. Dva řádky jsou přesně to, co starší verze uložila pro tutéž noc
 * před a po opravě času usnutí u Garminu: ID `GARMIN_PERSONAL|acc|id:SLEEP_DURATION:<začátek>`. Ukládání už takovou
 * dvojici nevytváří (viz GarminNightKeyTest v :connector-garmin-personal), ale data ze zálohy nebo ze starší verze ano.
 */
class SleepNightAggregationTest {
    private val date = LocalDate.of(2025, 1, 15)

    private fun sleep(startMs: Long, endMs: Long, seconds: Double, provider: Provider = Provider.GARMIN_PERSONAL) = MetricObservation(
        id = "${provider.name}|acc|id:SLEEP_DURATION:$startMs", provider = provider, accountId = "acc",
        externalId = startMs.toString(), type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = endMs,
        value = seconds, zoneId = "Europe/Prague", localDate = date.toString(),
    )

    private val tentative = sleep(1_736_897_964_000L, 1_736_924_405_000L, 26_000.0)
    private val revised = sleep(1_736_896_464_000L, 1_736_924_405_000L, 27_500.0)

    @Test fun `one night stored twice is not shown as double sleep on the dashboard`() {
        assertEquals(27_500.0, Aggregation.value(MetricType.SLEEP_DURATION, listOf(tentative, revised)))
    }

    @Test fun `one night stored twice is not shared as double sleep`() {
        val day = OwnerDayAssembler.assemble(date, listOf(tentative, revised))
        assertEquals(27_500.0, (day.values[Field.SLEEP_DURATION] as JsonPrimitive).double)
    }

    @Test fun `separate sleep segments of one source are still summed`() {
        val night = sleep(1_736_896_464_000L, 1_736_924_405_000L, 27_500.0, Provider.HEALTH_CONNECT)
        val nap = sleep(1_736_946_000_000L, 1_736_949_600_000L, 3_000.0, Provider.HEALTH_CONNECT)
        assertEquals(30_500.0, Aggregation.value(MetricType.SLEEP_DURATION, listOf(night, nap)))
        val day = OwnerDayAssembler.assemble(date, listOf(night, nap))
        assertEquals(30_500.0, (day.values[Field.SLEEP_DURATION] as JsonPrimitive).double)
    }
}
