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
    private fun hello(i: Int, sentAtMs: Long = 0) = StrangerMessage.Hello(address(i), pub(i), "Osoba $i", sentAtMs = sentAtMs)
    private val day = 24L * 3_600_000L
    private fun trace(i: Int, kind: String? = Kinds.PROJECTION_UPSERT) = StrangerMessage.Unknown(address(i), kind)

    @Test
    fun `invited requests, other hellos and traces are bounded apart and cannot push each other out`() {
        var list = PairingRequests()
        // A flood of unsigned messages from many addresses...
        repeat(30) { i -> list = list.record(trace(1_000 + i), t0 + i).first }
        assertEquals(PairingRequests.MAX_TRACES, list.requests.size)
        // ...and a flood of self-signed hellos from throw-away identities (anyone on the network can send those)...
        repeat(30) { i -> list = list.record(hello(2_000 + i), t0 + 50 + i).first }
        assertEquals(PairingRequests.MAX_UNINVITED, list.pending.size)
        assertEquals(address(2_029), list.pending.first().address, "of uninvited hellos the newest are kept")
        // ...leave room for every hello that carries the invitation from this phone's own code.
        repeat(PairingRequests.MAX_REQUESTS) { i ->
            val (next, change) = list.record(hello(i), t0 + 100 + i, invited = true)
            assertEquals(PairingRequests.Change.NEW_REQUEST, change)
            list = next
        }
        assertEquals(PairingRequests.MAX_REQUESTS, list.pending.count { it.invited })
        assertEquals(PairingRequests.MAX_UNINVITED, list.pending.count { !it.invited })
        assertEquals(PairingRequests.MAX_TRACES, list.traces.size)
        assertEquals(address(PairingRequests.MAX_REQUESTS - 1), list.pending.first().address, "invited first, newest first")

        // More floods afterwards change nothing about the invited requests.
        repeat(30) { i -> list = list.record(hello(3_000 + i), t0 + 500 + i).first }
        repeat(30) { i -> list = list.record(trace(4_000 + i), t0 + 600 + i).first }
        assertEquals((0 until PairingRequests.MAX_REQUESTS).map(::address).toSet(), list.pending.filter { it.invited }.map { it.address }.toSet())
    }

    @Test
    fun `a full list of invited requests keeps those who came first`() {
        var list = PairingRequests()
        repeat(PairingRequests.MAX_REQUESTS) { i -> list = list.record(hello(i), t0 + i, invited = true).first }

        // Somebody who holds the code floods it with more identities: the earlier (possibly genuine) requests stay.
        val (after, change) = list.record(hello(99), t0 + 1_000, invited = true)

        assertEquals(PairingRequests.Change.IGNORED, change)
        assertEquals(list, after)
        // Once the user handles one, the next request gets in.
        val freed = after.decline(address(0))
        assertEquals(PairingRequests.Change.NEW_REQUEST, freed.record(hello(99), t0 + 1_001, invited = true).second)
    }

    @Test
    fun `a hello that shows the invitation later joins the invited at the back of the queue`() {
        var list = PairingRequests().record(hello(50), t0).first
        assertEquals(false, list.pending.single().invited)
        repeat(PairingRequests.MAX_REQUESTS) { i -> list = list.record(hello(i), t0 + 10 + i, invited = true).first }

        // An early uninvited trace must not give a later invitation precedence over those already waiting.
        val (full, ignored) = list.record(hello(50), t0 + 2 * minute, invited = true)
        assertEquals(PairingRequests.Change.IGNORED, ignored)
        assertEquals(false, full.pending.single { it.address == address(50) }.invited)

        val (upgraded, change) = full.decline(address(0)).record(hello(50), t0 + 3 * minute, invited = true)
        assertEquals(PairingRequests.Change.UPDATED, change)
        assertTrue(upgraded.pending.single { it.address == address(50) }.invited)
        // Audit 2026-12-23 (10, finding 18): a later hello without a valid invitation drops the priority again.
        assertEquals(false, upgraded.record(hello(50), t0 + 5 * minute).first.pending.single { it.address == address(50) }.invited)
    }

    @Test
    fun `a hello that was already handled does not come back, a newer one from the same sender does`() {
        val asked = PairingRequests().record(hello(8, sentAtMs = 1_000), t0, invited = true).first

        // The user accepted it; later the contact was removed and a captured copy of the same hello is replayed.
        val paired = asked.paired(address(8), t0 + 1)
        assertEquals(PairingRequests.Change.IGNORED, paired.record(hello(8, sentAtMs = 1_000), t0 + day, invited = true).second)
        assertEquals(PairingRequests.Change.IGNORED, paired.record(hello(8, sentAtMs = 999), t0 + day, invited = true).second)
        // The sender really scans the code again: a new hello, a new request.
        assertEquals(PairingRequests.Change.NEW_REQUEST, paired.record(hello(8, sentAtMs = 1_001), t0 + day, invited = true).second)
        // Other senders are not affected.
        assertEquals(PairingRequests.Change.NEW_REQUEST, paired.record(hello(9, sentAtMs = 5), t0 + day).second)
    }

    @Test
    fun `a hello applied from a known contact is remembered as handled too`() {
        val known = PairingRequests().helloHandled(address(8), helloAtMs = 2_000, nowMs = t0)

        assertEquals(PairingRequests.Change.IGNORED, known.record(hello(8, sentAtMs = 2_000), t0 + 1).second)
        assertEquals(PairingRequests.Change.NEW_REQUEST, known.record(hello(8, sentAtMs = 2_001), t0 + 1).second)
        // An older mark never lowers a newer one.
        assertEquals(known, known.helloHandled(address(8), helloAtMs = 1_500, nowMs = t0 + 5))
    }

    @Test
    fun `the same hello sent again keeps the request alive, an older one is ignored`() {
        val asked = PairingRequests().record(hello(8, sentAtMs = 1_000), t0).first

        val (retried, change) = asked.record(hello(8, sentAtMs = 1_000), t0 + 2 * minute)
        assertEquals(PairingRequests.Change.UPDATED, change, "the sender's queue repeats the hello until it is answered")
        assertEquals(t0 + 2 * minute, retried.pending.single().lastSeenMs)
        assertEquals(PairingRequests.Change.IGNORED, retried.record(hello(8, sentAtMs = 999), t0 + 4 * minute).second)
    }

    @Test
    fun `requests and traces nobody touched for a month disappear and handled hellos are forgotten a little later`() {
        val list = PairingRequests()
            .record(hello(1, sentAtMs = 10), t0, invited = true).first
            .record(trace(2), t0).first
            .record(hello(3, sentAtMs = 10), t0 + 5 * day).first
            .record(hello(4, sentAtMs = 10), t0).first.paired(address(4), t0)

        val later = list.expire(t0 + PairingRequests.MAX_AGE_MS + day)
        assertEquals(listOf(address(3)), later.requests.map { it.address })
        assertEquals(listOf(address(4)), later.handled.map { it.address }, "kept while a copy of the hello could still be valid")
        assertTrue(list.expire(t0 + PairingRequests.HANDLED_KEEP_MS + 1).handled.isEmpty())
        // Recording a new message applies the same clean-up.
        val (next, _) = list.record(trace(7), t0 + PairingRequests.MAX_AGE_MS + day)
        assertEquals(setOf(address(3), address(7)), next.requests.map { it.address }.toSet())
        assertEquals(list, list.expire(t0 + day), "nothing to drop yet")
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
        val paired = declined.paired(address(3).uppercase(), t0 + 1)
        assertTrue(paired.declined.isEmpty(), "scanning the QR code of a declined sender clears the refusal")
        assertEquals(PairingRequests.Change.NEW_REQUEST, paired.record(hello(3), t0 + 2).second)
    }

    @Test
    fun `hiding a trace does not block the claimed address, whose owner may still say hello`() {
        val hidden = PairingRequests().record(trace(4), t0).first.dismiss(address(4), t0)

        assertTrue(hidden.requests.isEmpty())
        assertTrue(hidden.declined.isEmpty())
        assertEquals(PairingRequests.Change.NEW_REQUEST, hidden.record(hello(4), t0 + 1).second)
    }

    @Test
    fun `a hidden trace stays hidden while the same phone keeps sending`() {
        // The other phone retries for days; the card used to come back with its next message, so it could not be hidden.
        val hidden = PairingRequests().record(trace(4), t0).first.dismiss(address(4).uppercase(), t0)

        val (later, change) = hidden.record(trace(4, Kinds.FAMILY_LINK_REQUEST), t0 + 5 * minute)
        assertEquals(PairingRequests.Change.IGNORED, change)
        assertTrue(later.requests.isEmpty(), "the hidden trace came back: $later")
        // Somebody else's trace is not affected, and the list of hidden addresses is bounded.
        assertEquals(PairingRequests.Change.NEW_TRACE, hidden.record(trace(5), t0 + 5 * minute).second)
        var many = hidden
        repeat(PairingRequests.MAX_MUTED + 10) { i -> many = many.dismiss(address(100 + i), t0 + i) }
        assertEquals(PairingRequests.MAX_MUTED, many.muted.size)
        // The address is kept only as long as the other phone may plausibly go on sending.
        val after = t0 + PairingRequests.MUTED_KEEP_MS + 1
        assertTrue(hidden.expire(after).muted.isEmpty())
        assertEquals(PairingRequests.Change.NEW_TRACE, hidden.record(trace(4), after).second)
    }

    @Test
    fun `what a removed contact keeps sending leaves no trace but its request to pair again is shown`() {
        // The removed contact's phone does not know and goes on sharing; the user knows who that is and does not want a prompt.
        val list = PairingRequests().removed(address(7), t0)

        assertEquals(PairingRequests.Change.IGNORED, list.record(trace(7), t0 + minute).second)
        assertEquals(PairingRequests.Change.IGNORED, list.record(trace(7, Kinds.FAMILY_LINK_REQUEST), t0 + day).second)
        assertTrue(list.record(trace(7), t0 + day).first.requests.isEmpty())

        // A hello is signed with the key the address comes from: the former contact may ask to pair again.
        val (asked, change) = list.record(hello(7, sentAtMs = t0 + day), t0 + day)
        assertEquals(PairingRequests.Change.NEW_REQUEST, change)
        assertEquals(listOf(address(7)), asked.pending.map { it.address })
        // Pairing again ends the silence: a later removal starts from a clean state.
        assertTrue(asked.paired(address(7), t0 + 2 * day).muted.isEmpty())
        // A trace recorded before the removal (a race with the receive path) goes away with it.
        val raced = PairingRequests().record(trace(7), t0).first.removed(address(7), t0 + 1)
        assertTrue(raced.requests.isEmpty())
    }

    @Test
    fun `the stored list survives a round trip and a damaged value reads as empty`() {
        val list = PairingRequests().record(hello(1), t0).first.record(trace(2), t0 + 1).first.decline(address(9))
            .removed(address(8), t0 + 2).dismiss(address(7), t0 + 3)

        assertEquals(list, PairingRequests.decode(list.encode()))
        assertEquals(listOf(address(8), address(7)), PairingRequests.decode(list.encode()).muted.map { it.address })
        // A list stored before hidden addresses existed still reads.
        val older = """{"requests":[],"declined":["${address(9)}"],"handled":[]}"""
        assertEquals(PairingRequests(declined = listOf(address(9))), PairingRequests.decode(older))
        assertEquals(PairingRequests(), PairingRequests.decode("{broken"))
        assertEquals(PairingRequests(), PairingRequests.decode(null))
    }

    @Test
    fun `a later hello without a valid invitation drops the invited priority`() {
        // Audit 2026-12-23 (10, finding 18): the invitation was rotated; the old one no longer gives priority.
        val asked = PairingRequests().record(hello(7, sentAtMs = 1_000), t0, invited = true).first
        assertTrue(asked.pending.single().invited)
        val later = asked.record(hello(7, sentAtMs = 2_000), t0 + 2 * minute, invited = false).first
        assertEquals(false, later.pending.single().invited)
    }
}
