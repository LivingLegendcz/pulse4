package app.pulse4.android.work

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One step of the in-process exchange with contacts (plan new projections, pump the Reticulum transport).
 * The step is shared by the visible UI and the opt-in live delivery service; imports are not part of it.
 */
class ExchangeLoopTest {

    private class FakeEnv(
        var manual: Boolean = false,
        var enqueued: Int = 0,
        var due: Boolean = false,
        var propagationNode: Boolean = false,
        var failOn: String? = null,
    ) : ExchangeLoop.Env {
        val calls = mutableListOf<String>()
        var pumpWindowMs: Long? = null
        private var clock = 1_000L

        private fun step(name: String) {
            calls += name
            if (failOn == name) error("boom in $name")
        }

        override fun nowMs(): Long = clock++
        override fun manualNetwork(): Boolean = manual
        override fun ensureBridgeStarted() = step("bridge")
        override fun planAndEnqueue(nowMs: Long): Int {
            step("plan")
            return enqueued
        }
        override fun hasDue(nowMs: Long): Boolean {
            step("due")
            return due
        }
        override fun hasPropagationNode(): Boolean = propagationNode
        override fun pump(nowMs: Long, windowMs: Long) {
            step("pump")
            pumpWindowMs = windowMs
        }
        override fun flushPlanNotifications(nowMs: Long) = step("flush")
    }

    @Test
    fun `manual network mode exchanges nothing automatically`() {
        val env = FakeEnv(manual = true, enqueued = 3, due = true)
        assertEquals(ExchangeLoop.TickOutcome.SKIPPED_MANUAL_NETWORK, ExchangeLoop.tick(env))
        assertTrue(env.calls.isEmpty(), "nothing may be planned or pumped: ${env.calls}")
    }

    @Test
    fun `newly planned items are pumped with the long window and plan notifications are flushed`() {
        val env = FakeEnv(enqueued = 2)
        assertEquals(ExchangeLoop.TickOutcome.PUMPED, ExchangeLoop.tick(env))
        assertEquals(listOf("bridge", "plan", "pump", "flush"), env.calls)
        assertEquals(10_000L, env.pumpWindowMs)
    }

    @Test
    fun `items already waiting in the outbox are pumped even when nothing new was planned`() {
        val env = FakeEnv(enqueued = 0, due = true)
        assertEquals(ExchangeLoop.TickOutcome.PUMPED, ExchangeLoop.tick(env))
        assertEquals(listOf("bridge", "plan", "due", "pump", "flush"), env.calls)
        assertEquals(10_000L, env.pumpWindowMs)
    }

    @Test
    fun `with only a propagation node the mailbox is checked in a short window`() {
        val env = FakeEnv(propagationNode = true)
        assertEquals(ExchangeLoop.TickOutcome.PUMPED, ExchangeLoop.tick(env))
        assertEquals(3_000L, env.pumpWindowMs)
    }

    @Test
    fun `nothing to send and no propagation node means no pump at all`() {
        val env = FakeEnv()
        assertEquals(ExchangeLoop.TickOutcome.IDLE, ExchangeLoop.tick(env))
        assertFalse("pump" in env.calls)
        assertFalse("flush" in env.calls)
    }

    @Test
    fun `a failing transport does not break the loop`() {
        for (failing in listOf("bridge", "plan", "pump", "flush")) {
            val env = FakeEnv(enqueued = 1, failOn = failing)
            assertEquals(ExchangeLoop.TickOutcome.FAILED, ExchangeLoop.tick(env), "failure in $failing")
        }
    }

    @Test
    fun `a request is not accepted while nothing hosts the loop so the caller hands it to WorkManager`() {
        assertFalse(ExchangeLoop.isHostActive(ExchangeLoop.Host.UI))
        assertFalse(ExchangeLoop.isHostActive(ExchangeLoop.Host.LIVE_SERVICE))
        assertFalse(ExchangeLoop.signal())
        assertFalse(ExchangeLoop.hasFreshHeartbeat(System.currentTimeMillis()))
    }
}
