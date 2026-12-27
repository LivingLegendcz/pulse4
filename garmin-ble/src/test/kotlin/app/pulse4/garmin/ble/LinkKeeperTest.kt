package app.pulse4.garmin.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Hodinky přes noc mimo dosah: ráno musí pulse4 čekat dřív, než Garmin Connect začne stahovat. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkKeeperTest {
    private val radio = MutableStateFlow(true)
    private val starts = ArrayList<Long>()
    private var awakeUntil = 0L

    private fun TestScope.keep(attempt: suspend (n: Int, linked: () -> Unit) -> Unit) = backgroundScope.launch {
        LinkKeeper(radio, { awakeUntil = maxOf(awakeUntil, currentTime + it) }, { currentTime }).keep({ true }, {}) { linked ->
            starts += currentTime
            attempt(starts.size, linked)
        }
    }

    @Test fun `after a night out of range the watch is awaited without a gap and heard from the first file`() = runTest {
        val inRange = CompletableDeferred<Unit>()
        val phoneSleptWhileLinking = CompletableDeferred<Boolean>()
        keep { n, linked ->
            if (n == 1) {
                linked()
                delay(HOUR)
                error("hodinky mimo dosah")
            }
            // Čekání má strop 30 minut, potom se přihlásí znovu.
            kotlinx.coroutines.withTimeoutOrNull(HOUR / 2) { inRange.await() } ?: error("nejsou v dosahu")
            linked()
            phoneSleptWhileLinking.complete(awakeUntil < currentTime + 10_000L)
            awaitCancellation()
        }
        delay(HOUR + 8 * HOUR)
        val waiting = starts.drop(1)
        assertEquals(HOUR + 500L, waiting.first(), "po odpojení se čeká skoro hned")
        assertTrue(waiting.zipWithNext().all { (a, b) -> b - a == HOUR / 2 + 500L }, "mezera v čekání nejvýš půl vteřiny")
        inRange.complete(Unit)
        assertEquals(false, phoneSleptWhileLinking.await(), "od spojení do poslechu telefon neusne")
    }

    @Test fun `switching bluetooth off ends a dead wait and switching it on starts at once`() = runTest {
        keep { _, _ -> awaitCancellation() }
        delay(60_001L)
        radio.value = false
        delay(8 * HOUR)
        assertEquals(1, starts.size, "vypnutý Bluetooth se nezkouší dokola")
        val on = currentTime
        radio.value = true
        delay(1L)
        assertEquals(on, starts.last())
    }

    @Test fun `short links are retried within seconds at first, a link that never holds lets the phone sleep`() = runTest {
        keep { _, linked ->
            linked()
            delay(1_000L)
            error("slabý signál")
        }
        fun gaps() = starts.zipWithNext { a, b -> b - a - 1_000L }
        delay(2 * 60_000L)
        assertTrue(gaps().max() <= 8_000L, "odstupy ${gaps()}")
        assertTrue(awakeUntil > currentTime)
        delay(HOUR / 4)
        assertEquals(80_000L, gaps().last())
        assertTrue(awakeUntil < HOUR / 10, "zařízení bez dat Garminu nesmí telefon držet vzhůru")
    }

    @Test fun `attempts that cannot start back off and let the phone sleep`() = runTest {
        keep { _, _ -> error("chybí oprávnění") }
        delay(HOUR)
        assertEquals(80_000L, starts.zipWithNext { a, b -> b - a }.last())
        assertTrue(awakeUntil < HOUR / 2)
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
