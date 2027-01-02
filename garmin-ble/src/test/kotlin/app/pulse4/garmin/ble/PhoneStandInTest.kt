package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneStandInTest {
    private val others = MutableStateFlow(0)
    private val happened = ArrayList<String>()
    private var absent = true

    private fun standIn(hold: suspend () -> Unit = { awaitCancellation() }) = PhoneStandIn(
        others,
        absent = { happened += "dotaz"; absent },
        hold = {
            happened += "drží"
            try { hold() } finally { happened += "pustil" }
        },
        onError = { happened += "chyba" },
    )

    @Test fun `it leaves at once when the other app returns and comes back after a long silence`() = runTest {
        backgroundScope.launch { standIn().run() }
        advanceTimeBy(PhoneStandIn.SETTLE_MS + 1)
        assertEquals(listOf("dotaz", "drží"), happened)
        others.value++
        advanceTimeBy(1)
        assertEquals("pustil", happened.last())
        others.value++
        advanceTimeBy(PhoneStandIn.RECHECK_MS)
        assertEquals(3, happened.size, "jiná aplikace mluvila, hodinek se na nic neptat")
        advanceTimeBy(PhoneStandIn.RECHECK_MS)
        assertEquals(listOf("dotaz", "drží"), happened.drop(3))
    }

    @Test fun `a silent other app is left alone`() = runTest {
        absent = false
        backgroundScope.launch { standIn().run() }
        advanceTimeBy(PhoneStandIn.SETTLE_MS + PhoneStandIn.RECHECK_MS + 1)
        assertEquals(listOf("dotaz", "dotaz"), happened)
    }

    @Test fun `a lost session is opened again soon`() = runTest {
        backgroundScope.launch { standIn { throw GarminProtocolException("konec") }.run() }
        advanceTimeBy(PhoneStandIn.SETTLE_MS + PhoneStandIn.RETRY_MS + 1)
        assertEquals(List(2) { listOf("dotaz", "drží", "pustil", "chyba") }.flatten(), happened)
    }

    @Test fun `the session passes the search for the phone and asks for no files`() = runTest {
        fun sync(w: FakeGarminWatch) = GarminDirectSync(
            w, GfdiSessionConfig(clientId = 5, hostCapabilities = HostCapabilities.STAND_IN), InMemorySyncLedger(),
            object : GarminDataSink {
                override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
                override suspend fun observations(items: List<MetricObservation>) = Unit
            }, "acc",
        )
        assertFalse(sync(FakeGarminWatch(emptyList(), gfdiHeldByOtherClient = true)).isFree())
        assertTrue(sync(FakeGarminWatch(emptyList(), reliableTransport = true)).isFree())
        val w = FakeGarminWatch(emptyList(), reliableTransport = true)
        backgroundScope.launch { sync(w).standIn({ happened += "spojeno" }, { happened += "telefon $it" }, {}) }
        advanceTimeBy(20_000)
        w.pushUnsolicited(GfdiMessage(GfdiId.FIND_MY_PHONE_REQUEST, byteArrayOf(30)))
        w.pushUnsolicited(GfdiMessage(GfdiId.FIND_MY_PHONE_CANCEL, ByteArray(0)))
        advanceTimeBy(1_000)
        assertEquals(listOf("spojeno", "telefon 30", "telefon null"), happened)
        assertEquals(0, w.downloadsStarted)
        assertTrue(w.hostCapabilities!![1].toInt() and 1 == 1, "schopnost 8 = hledání telefonu")
        assertEquals(emptyList(), w.violations)
    }
}
