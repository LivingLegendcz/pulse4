package app.pulse4.sync

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** H2-01: omezený seznam žádostí o spárování a stop neznámých odesílatelů v telefonu. */
class PairingRequestListTest {
    private val t0 = 1_765_000_000_000L
    private val minute = PairingRequests.REPEAT_WINDOW_MS

    private fun address(i: Int) = "%032x".format(i)
    private fun pub(i: Int) = Base64.getEncoder().encodeToString(ByteArray(64) { (it + i).toByte() })
    private fun hello(i: Int) = StrangerMessage.Hello(address(i), pub(i), "Osoba $i")
    private fun trace(i: Int, kind: String? = Kinds.PROJECTION_UPSERT) = StrangerMessage.Unknown(address(i), kind)

    @Test
    fun `hellos outrank traces of unknown senders and the list stays bounded`() {
        var list = PairingRequests()
        // A flood of unsigned messages from many addresses...
        repeat(30) { i -> list = list.record(trace(1_000 + i), t0 + i).first }
        assertEquals(PairingRequests.MAX_TRACES, list.requests.size)
        // ...does not push out a real hello, and hellos fill the list before traces do.
        repeat(PairingRequests.MAX_REQUESTS) { i ->
            val (next, change) = list.record(hello(i), t0 + 100 + i)
            assertEquals(PairingRequests.Change.NEW_REQUEST, change)
            list = next
        }
        assertEquals(PairingRequests.MAX_REQUESTS, list.requests.size)
        assertTrue(list.requests.all { it.verified })
        assertEquals(PairingRequests.Change.IGNORED, list.record(trace(5_000), t0 + 500).second, "no room left for a trace")
        assertEquals(list.pending.first().address, address(PairingRequests.MAX_REQUESTS - 1), "newest first")
    }

    @Test
    fun `a trace confirmed later by a hello becomes a request and keeps what is waiting`() {
        val (afterTrace, first) = PairingRequests().record(trace(7, Kinds.FAMILY_LINK_REQUEST), t0)
        assertEquals(PairingRequests.Change.NEW_TRACE, first)
        val (again, second) = afterTrace.record(trace(7, Kinds.FAMILY_LINK_REQUEST), t0 + minute)
        assertEquals(PairingRequests.Change.UPDATED, second)

        val (confirmed, change) = again.record(hello(7), t0 + minute + 1)

        assertEquals(PairingRequests.Change.NEW_REQUEST, change)
        val request = confirmed.requests.single()
        assertEquals(pub(7), request.pub)
        assertEquals("Osoba 7", request.name)
        assertEquals(listOf(Kinds.FAMILY_LINK_REQUEST), request.kinds)
        assertEquals(3, request.count)
        assertEquals(t0, request.firstSeenMs)
        assertEquals(Pairing.fingerprint(pub(7)), request.fingerprint)
        assertEquals(PairingRequests.Change.UPDATED, confirmed.record(hello(7), t0 + 3 * minute).second, "a repeated hello is no new request")
    }

    @Test
    fun `the same message repeated within a minute is not written again`() {
        val (list, _) = PairingRequests().record(hello(5), t0)

        assertEquals(PairingRequests.Change.IGNORED, list.record(hello(5), t0 + minute - 1).second)
        assertEquals(PairingRequests.Change.IGNORED, list.record(trace(5, null), t0 + 1).second, "a trace without a kind adds nothing")
        val (withKind, change) = list.record(trace(5, Kinds.PLAN_PROPOSAL), t0 + 2)
        assertEquals(PairingRequests.Change.UPDATED, change, "a new kind of waiting message is news")
        assertEquals(listOf(Kinds.PLAN_PROPOSAL), withKind.pending.single().kinds)
        assertEquals(PairingRequests.Change.UPDATED, list.record(hello(5), t0 + minute).second)
    }

    @Test
    fun `a declined sender is not offered again until it is paired by QR code`() {
        val list = PairingRequests().record(hello(3), t0).first

        val declined = list.decline(address(3))

        assertTrue(declined.requests.isEmpty())
        assertEquals(PairingRequests.Change.IGNORED, declined.record(hello(3), t0 + 1).second)
        assertEquals(PairingRequests.Change.IGNORED, declined.record(trace(3), t0 + 1).second)
        val paired = declined.paired(address(3).uppercase())
        assertTrue(paired.declined.isEmpty(), "scanning the QR code of a declined sender clears the refusal")
        assertEquals(PairingRequests.Change.NEW_REQUEST, paired.record(hello(3), t0 + 2).second)
    }

    @Test
    fun `hiding a trace does not block the claimed address, whose owner may still say hello`() {
        val hidden = PairingRequests().record(trace(4), t0).first.dismiss(address(4))

        assertTrue(hidden.requests.isEmpty())
        assertTrue(hidden.declined.isEmpty())
        assertEquals(PairingRequests.Change.NEW_REQUEST, hidden.record(hello(4), t0 + 1).second)
    }

    @Test
    fun `the stored list survives a round trip and a damaged value reads as empty`() {
        val list = PairingRequests().record(hello(1), t0).first.record(trace(2), t0 + 1).first.decline(address(9))

        assertEquals(list, PairingRequests.decode(list.encode()))
        assertEquals(PairingRequests(), PairingRequests.decode("{broken"))
        assertEquals(PairingRequests(), PairingRequests.decode(null))
    }
}
