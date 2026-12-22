package app.pulse4.android.reticulum

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Odložené zastavení sítě mostu, když ji nikdo nepotřebuje (úspora baterie na pozadí). */
class BridgeNetworkUsageTest {

    /** Ruční plánovač: úlohy se spustí až voláním [runDue]. */
    private class ManualScheduler : BridgeNetworkUsage.Scheduler {
        val tasks = ArrayList<Pair<() -> Unit, BooleanArray>>()
        var lastDelayMs = -1L
        override fun schedule(delayMs: Long, task: () -> Unit): BridgeNetworkUsage.Cancellable {
            lastDelayMs = delayMs
            val cancelled = BooleanArray(1)
            tasks += task to cancelled
            return BridgeNetworkUsage.Cancellable { cancelled[0] = true }
        }
        fun runDue() {
            val due = tasks.toList()
            tasks.clear()
            due.filterNot { it.second[0] }.forEach { it.first() }
        }
    }

    private val scheduler = ManualScheduler()
    private var stops = 0
    private var mayStop = true
    private val usage = BridgeNetworkUsage(GRACE, scheduler, canStopWhenIdle = { mayStop }) { stops++ }

    @Test
    fun `network stays up when stopping would lose delivery`() {
        mayStop = false
        usage.use { }
        scheduler.runDue()
        assertEquals(0, stops, "contacts without a mailbox: keep the connection")
        mayStop = true
        usage.use { }
        scheduler.runDue()
        assertEquals(1, stops, "the next idle moment stops it once a mailbox is set")
    }

    @Test
    fun `network stops after the grace period once the last user leaves`() {
        usage.acquire()
        usage.acquire()
        usage.release()
        assertFalse(usage.isStopPending(), "one user is still working")
        usage.release()
        assertTrue(usage.isStopPending())
        assertEquals(GRACE, scheduler.lastDelayMs)
        scheduler.runDue()
        assertEquals(1, stops)
        assertFalse(usage.isStopPending())
    }

    @Test
    fun `a new user within the grace period keeps the network running`() {
        usage.use { }
        usage.acquire()
        scheduler.runDue()
        assertEquals(0, stops)
        usage.release()
        scheduler.runDue()
        assertEquals(1, stops)
    }

    @Test
    fun `a stray start without any user is stopped again`() {
        usage.onStarted()
        scheduler.runDue()
        assertEquals(1, stops)
    }

    @Test
    fun `a start while someone uses the network schedules nothing`() {
        usage.acquire()
        usage.onStarted()
        assertFalse(usage.isStopPending())
        scheduler.runDue()
        assertEquals(0, stops)
    }

    @Test
    fun `an outdated stop task does nothing`() {
        usage.use { }
        val stale = scheduler.tasks.single().first
        usage.acquire()
        usage.release()
        stale()
        assertEquals(0, stops, "the stop planned before the latest user left must not fire")
        scheduler.runDue()
        assertEquals(1, stops)
    }

    @Test
    fun `release without acquire never goes negative`() {
        usage.release()
        usage.acquire()
        assertEquals(1, usage.activeUsers())
    }

    @Test
    fun `an exception inside use still releases the network`() {
        runCatching { usage.use { error("boom") } }
        assertEquals(0, usage.activeUsers())
        assertTrue(usage.isStopPending())
    }

    private companion object {
        const val GRACE = 30_000L
    }
}
