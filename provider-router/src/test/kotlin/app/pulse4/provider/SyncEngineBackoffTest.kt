package app.pulse4.provider

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How long the engine waits before the next run after a failure: a service that keeps limiting us is asked less and
 * less often, while an outage never delays recovery beyond the next scheduled run.
 */
class SyncEngineBackoffTest {

    private class States : AreaStateStore {
        var s = AreaState()
        override fun get(area: SyncArea) = s
        override fun put(area: SyncArea, state: AreaState) { s = state }
    }

    /** Fails with the scripted error, or succeeds with an empty batch when the script says `null`. */
    private class Scripted(var next: () -> ProviderError?) : AreaFetcher {
        override fun fetch(area: SyncArea, sinceMs: Long?): Batch = next()?.let { throw it } ?: Batch(emptyList(), 1L)
        override fun refreshSession() = Unit
    }

    private class Run(error: () -> ProviderError?) {
        val states = States()
        val fetcher = Scripted(error)
        val engine = SyncEngine(fetcher = fetcher, sink = { _, _ -> }, states = states, policy = RetryPolicy(Random(1)))
        var now = 1_000_000_000L

        /** Runs the area as soon as the previous pause is over and returns the new pause. */
        fun deferredDelay(): Long {
            val r = engine.runArea(SyncArea.WEIGHT, now)
            assertIs<AreaResult.Deferred>(r)
            val delay = r.untilMs - now
            now = r.untilMs + 1
            return delay
        }
    }

    @Test
    fun `consecutive rate-limited runs back off exponentially`() {
        val run = Run { ProviderError.RateLimited(null) }
        val delays = List(5) { run.deferredDelay() }
        assertTrue(
            delays.last() > 4 * delays.first(),
            "five consecutive rate-limited runs should back off further each time, delays=$delays",
        )
        assertEquals(delays.sorted(), delays, "each pause is longer than the one before")
    }

    @Test
    fun `the pause after repeated rate limits stops growing at the policy maximum`() {
        val run = Run { ProviderError.RateLimited(null) }
        val delays = List(16) { run.deferredDelay() }
        val sixHours = 6L * 3600 * 1000
        assertTrue(delays.max() <= sixHours * 12 / 10, "delays=$delays")
        assertTrue(delays.takeLast(3).all { it >= sixHours * 8 / 10 }, "delays=$delays")
    }

    @Test
    fun `a successful run ends the rate-limit streak`() {
        var limited = true
        val run = Run { if (limited) ProviderError.RateLimited(null) else null }
        repeat(4) { run.deferredDelay() }

        limited = false
        assertIs<AreaResult.Success>(run.engine.runArea(SyncArea.WEIGHT, run.now))

        limited = true
        assertTrue(run.deferredDelay() < 40_000L, "the first limit after a success waits the base time again")
    }

    @Test
    fun `a pause given by the service is respected and the next one is not shorter`() {
        var retryAfterS: Long? = 600L
        val run = Run { ProviderError.RateLimited(retryAfterS) }
        assertEquals(600_000L, run.deferredDelay())

        retryAfterS = null
        assertTrue(run.deferredDelay() >= 600_000L, "a limit right after a ten-minute pause must not fall back to 30 s")
    }

    @Test
    fun `server errors keep the short pause so an outage does not delay recovery`() {
        val run = Run { ProviderError.Server(503) }
        val delays = List(6) { run.deferredDelay() }
        assertTrue(delays.all { it < 40_000L }, "delays=$delays")
    }

    @Test
    fun `a server error after a rate limit does not inherit the long pause`() {
        var error: ProviderError = ProviderError.RateLimited(null)
        val run = Run { error }
        repeat(5) { run.deferredDelay() }

        error = ProviderError.Server(500)
        assertTrue(run.deferredDelay() < 40_000L)
        // ... and the limit streak starts again from the base time.
        error = ProviderError.RateLimited(null)
        assertTrue(run.deferredDelay() < 40_000L)
    }

    @Test
    fun `the attempt number is recovered from a jittered pause`() {
        val policy = RetryPolicy(Random(7))
        for (attempt in 1..10) {
            repeat(20) {
                assertEquals(attempt, policy.attemptOf(policy.backoff(attempt)), "attempt=$attempt")
            }
        }
        assertEquals(1, policy.attemptOf(0L))
    }

    @Test
    fun `areas lost to a short network drop are tried once more in the same run`() {
        val areas = listOf(SyncArea.SLEEP, SyncArea.HEART_RATE, SyncArea.STEPS_STRESS)
        fun run(vararg online: Boolean): Triple<List<Boolean>, Int, Int> {
            var asked = 0
            var pauses = 0
            val engine = Run { if (online.getOrElse(asked++) { true }) null else ProviderError.Network("offline") }.engine
            val results = engine.runAreas(areas, 1L) { pauses++ }
            return Triple(areas.map { results[it] is AreaResult.Success }, asked, pauses)
        }
        assertEquals(Triple(listOf(true, true, true), 5, 1), run(true, false, false), "the network came back")
        assertEquals(Triple(listOf(true, false, true), 5, 1), run(true, false, false, false, true), "only one more attempt")
        assertEquals(Triple(listOf(false, false, false), 3, 0), run(false, false, false), "no network at all")
        assertEquals(Triple(listOf(true, true, true), 3, 0), run())
        assertEquals(listOf(true, true, false, false), listOf("Network", "Partial:STEPS=Network", "Partial:STEPS=Forbidden", null).map(::lostToNetwork))
    }
}
