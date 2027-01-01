package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.WithingsWatchPrecedence
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** Hodinky Withings a účet Withings (a Health Connect) hlásí totéž: den se nikdy nezapočítá dvakrát, ať přijde první kterýkoli. */
class WithingsWatchServiceTest {
    private val day = "2027-01-02"
    private val noon = 1_798_887_600_000L

    private fun row(type: MetricType, value: Double, provider: Provider = Provider.WITHINGS_DIRECT, origin: String? = null, at: Long = noon, key: String = "k") =
        MetricObservation("${provider.name}|$type|$key", provider, "42", null, type, at, at + 840_000, value, "Europe/Prague", day, origin = origin)

    private fun AppDatabase.watch(vararg rows: MetricObservation) = WithingsWatchService.store(this, rows.toList(), "42", day)
    private fun AppDatabase.account(vararg rows: MetricObservation) = observations().upsert(rows.map { it.toRow() })
    private fun AppDatabase.live(type: MetricType) = observations().forTypeInRange(type.name, day, day).map { it.provider.substringAfter('_') to it.value }

    private fun test(block: (AppDatabase) -> Unit) = withJdbcRoomDb { db -> runBlocking { WithingsWatchPrecedence.install(db) }; block(db) }

    @Test
    fun `steps follow whichever source is ahead`() = test { db ->
        val stale = row(MetricType.STEPS, 4000.0, Provider.WITHINGS_API)
        db.account(stale)
        db.watch(row(MetricType.STEPS, 5200.0))
        assertEquals(listOf("DIRECT" to 5200.0), db.live(MetricType.STEPS))
        db.account(stale) // import čte posledních 14 dní pokaždé znovu
        assertEquals(listOf("DIRECT" to 5200.0), db.live(MetricType.STEPS))
        db.account(row(MetricType.STEPS, 6000.0, Provider.WITHINGS_API))
        db.watch(row(MetricType.STEPS, 5200.0))
        assertEquals(listOf("API" to 6000.0), db.live(MetricType.STEPS))
        db.watch(row(MetricType.STEPS, 6100.0))
        assertEquals(listOf("DIRECT" to 6100.0), db.live(MetricType.STEPS))
    }

    @Test
    fun `the account takes over a finished night in either order`() = test { db ->
        val night = arrayOf(row(MetricType.SLEEP_DURATION, 25_000.0), row(MetricType.SLEEP_DEEP, 5000.0), row(MetricType.SLEEP_NAP, 1800.0), row(MetricType.RESPIRATION, 14.0), row(MetricType.HRV, 44.0))
        db.watch(*night)
        assertEquals(listOf("DIRECT" to 5000.0), db.live(MetricType.SLEEP_DEEP))
        db.account(row(MetricType.SLEEP_DURATION, 25_500.0, Provider.WITHINGS_API), row(MetricType.RESPIRATION, 15.0, Provider.WITHINGS_API))
        repeat(2) { round ->
            assertEquals(listOf("API" to 25_500.0), db.live(MetricType.SLEEP_DURATION))
            assertEquals(emptyList(), db.live(MetricType.SLEEP_DEEP) + db.live(MetricType.SLEEP_NAP))
            assertEquals(listOf("API" to 15.0), db.live(MetricType.RESPIRATION))
            assertEquals(1, db.live(MetricType.HRV).size, "the account has no HRV")
            db.watch(*night.map { it.copy(value = it.value + round + 1) }.toTypedArray())
        }
    }

    @Test
    fun `heart rate and oxygen during the day replace single account values but not a weighing`() = test { db ->
        db.account(
            row(MetricType.HEART_RATE, 70.0, Provider.WITHINGS_API, "withings:activity:9", key = "day"), row(MetricType.HEART_RATE, 62.0, Provider.WITHINGS_API, "withings:16", key = "scale"),
            row(MetricType.SPO2, 97.0, Provider.WITHINGS_API, at = noon + 60_000), row(MetricType.SPO2, 95.0, Provider.WITHINGS_API, at = noon + 7_200_000, key = "later"),
        )
        db.watch(row(MetricType.HEART_RATE, 66.0), row(MetricType.SPO2, 96.0))
        assertEquals(setOf("API" to 62.0, "DIRECT" to 66.0), db.live(MetricType.HEART_RATE).toSet())
        assertEquals(setOf("API" to 95.0, "DIRECT" to 96.0), db.live(MetricType.SPO2).toSet())
        db.account(row(MetricType.HEART_RATE, 71.0, Provider.WITHINGS_API, "withings:activity:9", key = "day"))
        assertEquals(2, db.live(MetricType.HEART_RATE).size)
    }

    @Test
    fun `a nap that turned into a night disappears and Health Connect steps aside`() = test { db ->
        db.account(row(MetricType.STEPS, 9000.0, Provider.HEALTH_CONNECT, "other.app"))
        db.watch(row(MetricType.STEPS, 5000.0), row(MetricType.SLEEP_NAP, 5400.0))
        assertEquals(listOf("DIRECT" to 5000.0), db.live(MetricType.STEPS))
        db.watch(row(MetricType.STEPS, 5000.0), row(MetricType.SLEEP_DURATION, 27_000.0))
        assertEquals(emptyList(), db.live(MetricType.SLEEP_NAP))
        assertEquals(1, db.live(MetricType.SLEEP_DURATION).size)
    }
}
