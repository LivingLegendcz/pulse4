package app.pulse4.android.ui

import app.pulse4.android.di.OnboardingState
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Věková brána v UI (zbytek „age gate maps read errors to UNKNOWN“): chyba čtení nesmí ukázat úvodní volbu věku
 * a tok se po ní musí číst dál, dokud se stav nepřečte.
 */
class OnboardingReadTest {
    /** Zdroj, jehož prvních [failures] čtení selže (zamčená databáze), pak vydá [states]. */
    private fun flaky(failures: Int, vararg states: OnboardingState): Flow<OnboardingState> {
        var reads = 0
        return flow {
            if (reads++ < failures) throw IOException("database is locked")
            states.forEach { emit(it) }
        }
    }

    @Test
    fun `a read error before the first value is reported as unreadable, never as age not declared`() = runBlocking {
        val reads = OnboardingReads.of(flaky(failures = 2, OnboardingState.MINOR_WAITING_FOR_GUARDIAN), retryDelayMs = { 0L }).take(3).toList()

        assertEquals(
            listOf(
                OnboardingRead(null, unreadable = true),
                OnboardingRead(null, unreadable = true),
                OnboardingRead(OnboardingState.MINOR_WAITING_FOR_GUARDIAN, unreadable = false),
            ),
            reads,
        )
        assertFalse(reads.any { it.state == OnboardingState.UNKNOWN }, "a read error must not open the first-run age screen")
    }

    @Test
    fun `an error after a known state keeps that state and the gate recovers`() = runBlocking {
        var reads = 0
        val source = flow {
            reads++
            emit(OnboardingState.MINOR_WAITING_FOR_GUARDIAN)
            if (reads == 1) throw IOException("disk I/O error")
        }

        val seen = OnboardingReads.of(source, retryDelayMs = { 0L }).take(3).toList()

        assertEquals(
            listOf(
                OnboardingRead(OnboardingState.MINOR_WAITING_FOR_GUARDIAN, unreadable = false),
                OnboardingRead(OnboardingState.MINOR_WAITING_FOR_GUARDIAN, unreadable = true),
                OnboardingRead(OnboardingState.MINOR_WAITING_FOR_GUARDIAN, unreadable = false),
            ),
            seen,
        )
    }

    @Test
    fun `a successful read starts the retry delays from the shortest one again`() = runBlocking {
        var reads = 0
        // Three failed reads, a value, and the source fails again later (the database was locked for a moment).
        val source = flow {
            val n = reads++
            if (n != 3) throw IOException("database is locked")
            emit(OnboardingState.ADULT)
            throw IOException("database is locked")
        }
        val askedDelays = ArrayList<Long>()

        OnboardingReads.of(source, retryDelayMs = { attempt -> askedDelays += attempt; 0L }).take(7).toList()

        assertEquals(listOf(0L, 1L, 2L, 0L, 1L), askedDelays.take(5), "the count restarts after the value")
    }

    @Test
    fun `retry delay grows and is capped`() {
        assertEquals(1_000L, OnboardingReads.retryDelayMs(0))
        assertEquals(2_000L, OnboardingReads.retryDelayMs(1))
        assertEquals(30_000L, OnboardingReads.retryDelayMs(40))
    }
}
