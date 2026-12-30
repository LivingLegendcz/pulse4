package app.pulse4.android.ui

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** Start obrazovky Dnes: jedno načtení místo několika souběžných a žádné nekonečné čekání po chybě. */
class TodayDashboardTest {
    private val day = LocalDate.of(2026, 12, 30)
    private val start = TodayRefreshKey(day.toString(), 14, areas = null, revision = null)
    private val settled = start.copy(areas = emptyList(), revision = "1|2")

    private fun bundle(sleep: Double) = TodayDashboardBundle(day, emptyList(), emptyMap(), sleep, null, null, null, null, false)

    private class Run(first: TodayRefreshKey) {
        val keys = MutableStateFlow(first)
        val states = mutableListOf<TodayDashboardState>()
        val loads = mutableListOf<TodayRefreshKey>()
        suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) kotlinx.coroutines.delay(5) }
    }

    private fun follow(run: Run, warm: suspend () -> TodayDashboardBundle?, load: suspend (TodayRefreshKey) -> TodayDashboardBundle, check: suspend Run.() -> Unit) = runBlocking {
        val job = launch { TodayDashboard.follow(run.keys, { run.keys.value }, null, warm, run.states::add) { run.loads += it; load(it) } }
        run.check()
        job.cancel()
    }

    @Test
    fun `changes during the first load do not start it again and end in one refresh`() {
        val warm = CompletableDeferred<TodayDashboardBundle?>()
        follow(Run(start), { warm.await() }, { bundle(2.0) }) {
            yield()
            keys.value = start.copy(areas = emptyList())
            keys.value = settled
            keys.value = settled.copy(ticks = 1 to 0)
            yield()
            assertTrue(loads.isEmpty(), "the running first load is not repeated")
            warm.complete(bundle(1.0))
            until { states.size == 2 }
            assertEquals(listOf(1.0, 2.0), states.map { it.bundle?.todaySleepScore })
            assertEquals(listOf(settled.copy(ticks = 1 to 0)), loads)
        }
    }

    @Test
    fun `failure without data is visible and a retry recovers`() {
        var broken = true
        follow(Run(start), { null }, { if (broken) error("db locked") else bundle(3.0) }) {
            until { states.isNotEmpty() }
            assertEquals(TodayDashboardState(null, failed = true), states.last())
            broken = false
            keys.value = start.copy(ticks = 1 to 0)
            until { states.last().bundle != null }
            assertEquals(false, states.last().failed)
        }
    }

    @Test
    fun `failed refresh keeps the shown overview and midnight loads at once`() {
        follow(Run(settled), { bundle(1.0) }, { if (it.day == day.toString()) error("busy") else bundle(4.0) }) {
            until { states.size == 2 }
            assertEquals(1.0, states.last().bundle?.todaySleepScore)
            keys.value = start.copy(day = day.plusDays(1).toString())
            until { states.size == 3 }
            assertEquals(4.0, states.last().bundle?.todaySleepScore)
        }
    }
}
