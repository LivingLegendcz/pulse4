package app.pulse4.domain

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SafeCallTest {
    @Test
    fun successIsReturned() {
        assertEquals(42, runCatchingCancellable { 42 }.getOrThrow())
    }

    @Test
    fun ordinaryFailureIsCaptured() {
        val r = runCatchingCancellable<Int> { error("boom") }
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun cancellationIsRethrown() {
        assertFailsWith<CancellationException> {
            runCatchingCancellable<Int> { throw CancellationException("cancelled") }
        }
    }

    @Test
    fun loggedVariantCapturesFailureAndRethrowsCancellation() {
        val logged = mutableListOf<String>()
        val previous = PLog.sink
        PLog.sink = PLog.Sink { _, tag, message, _ -> logged += "$tag:$message" }
        try {
            val r = runCatchingLogged("Test", "sync") { error("x") }
            assertTrue(r.isFailure)
            assertTrue(logged.any { it.startsWith("Test:") && "sync failed" in it })
            assertFailsWith<CancellationException> {
                runCatchingLogged("Test", "sync") { throw CancellationException() }
            }
        } finally {
            PLog.sink = previous
        }
    }
}
