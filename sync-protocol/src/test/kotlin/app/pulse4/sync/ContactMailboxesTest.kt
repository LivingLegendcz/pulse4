package app.pulse4.sync

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class ContactMailboxesTest {
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val pub = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })

    @Test fun `list keeps its order and an empty list is a valid message`() {
        assertEquals(listOf(b, a), ContactMailboxes.parse(ContactMailboxes(listOf(b, a)).encode())?.mailboxes)
        assertEquals(emptyList(), ContactMailboxes.parse(ContactMailboxes(emptyList()).encode())?.mailboxes)
    }

    @Test fun `duplicates and surplus addresses are dropped`() {
        val many = (0..9).map { it.toString().repeat(32) }
        assertEquals(many.take(ContactMailboxes.MAX), ContactMailboxes.parse(ContactMailboxes(listOf(many[0]) + many).encode())?.mailboxes)
    }

    @Test fun `malformed message is refused as a whole`() {
        assertNull(ContactMailboxes.parse("nonsense"))
        assertNull(ContactMailboxes.parse(ContactMailboxes(listOf(a, "../etc")).encode()))
    }

    @Test fun `pairing code carries the mailbox and codes without it stay valid`() {
        val withMailbox = PairingPayload(1, pub, a, "Josef", mailbox = b.uppercase())
        assertEquals(b, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(withMailbox))).payload.mailbox)

        val old = """{"v":1,"pub":"$pub","addr":"$a","name":"Josef"}"""
        assertNull(assertIs<PairingResult.Ok>(Pairing.parse(old)).payload.mailbox)
        assertFalse("mailbox" in Pairing.encode(PairingPayload(1, pub, a, "Josef")), "a code without a mailbox must look like before")
    }

    @Test fun `broken mailbox address does not prevent pairing`() {
        val ok = assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(PairingPayload(1, pub, a, "Josef", mailbox = "xyz"))))
        assertNull(ok.payload.mailbox)
    }
}
