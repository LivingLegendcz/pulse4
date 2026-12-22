package app.pulse4.sync

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PairingTest {
    private val pub = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })
    private val ok = PairingPayload(1, pub, "a".repeat(32), "Josef")

    @Test fun `roundtrip and fingerprint is stable and grouped`() {
        val r = assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok)))
        assertEquals(ok, r.payload)
        assertEquals(r.fingerprint, Pairing.fingerprint(pub))
        assertTrue(Regex("([0-9a-f]{4} ){5}[0-9a-f]{4}").matches(r.fingerprint), r.fingerprint)
        assertTrue(Pairing.fingerprint(Base64.getEncoder().encodeToString(ByteArray(64) { 1 })) != r.fingerprint)

        // 32-bajtový klíč je odmítnut (Audit M-13: vyžaduje se plný 64B Reticulum klíč X25519 + Ed25519).
        val pub32 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val ok32 = ok.copy(pub = pub32)
        assertIs<PairingResult.Invalid>(Pairing.parse(Pairing.encode(ok32)))
    }

    @Test fun `malformed, oversized, wrong version, short key and bad address are refused`() {
        fun bad(t: String) = assertIs<PairingResult.Invalid>(Pairing.parse(t))
        bad("nonsense"); bad("x".repeat(2000))
        bad(Pairing.encode(ok.copy(v = 2)))
        bad(Pairing.encode(ok.copy(pub = Base64.getEncoder().encodeToString(ByteArray(10)))))
        bad(Pairing.encode(ok.copy(addr = "xyz")))
        bad(Pairing.encode(ok.copy(name = " ")))
    }

    @Test fun `the code carries an invitation that older versions ignore and a damaged one does not spoil the code`() {
        val invite = Pairing.newInvite()
        assertTrue(Regex("[A-Za-z0-9_-]{22}").matches(invite), invite)
        assertTrue(Pairing.newInvite() != invite)
        val withInvite = ok.copy(t = invite)
        assertEquals(withInvite, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(withInvite))).payload)

        // A release that does not know the field reads the same code as before (unknown keys are ignored).
        @kotlinx.serialization.Serializable
        data class OldPayload(val v: Int, val pub: String, val addr: String, val name: String)
        val old = Wire.json.decodeFromString(OldPayload.serializer(), Pairing.encode(withInvite))
        assertEquals(OldPayload(1, pub, "a".repeat(32), "Josef"), old)
        // A code without the field (an older release) parses with no invitation.
        assertEquals(null, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok))).payload.t)
        assertTrue("\"t\"" !in Pairing.encode(ok), "no empty field in the code")

        assertEquals(null, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok.copy(t = "short")))).payload.t)
        assertEquals(null, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok.copy(t = "has spaces and <tags> in it!")))).payload.t)

        assertTrue(Pairing.sameInvite(invite, invite))
        assertFalse(Pairing.sameInvite(invite, Pairing.newInvite()))
        assertFalse(Pairing.sameInvite(null, invite))
        assertFalse(Pairing.sameInvite(invite, null))
        assertFalse(Pairing.sameInvite(null, null), "no invitation on either side is not a match")
    }

    @Test fun `every refusal of a code says why without any text of its own`() {
        fun why(t: String) = assertIs<PairingResult.Invalid>(Pairing.parse(t)).error
        assertEquals(PairingError.TOO_LONG, why("x".repeat(2000)))
        assertEquals(PairingError.UNREADABLE, why("nonsense"))
        assertEquals(PairingError.UNSUPPORTED_VERSION, why(Pairing.encode(ok.copy(v = 2))))
        assertEquals(PairingError.BAD_KEY, why(Pairing.encode(ok.copy(pub = Base64.getEncoder().encodeToString(ByteArray(10))))))
        assertEquals(PairingError.BAD_ADDRESS, why(Pairing.encode(ok.copy(addr = "xyz"))))
        assertEquals(PairingError.BAD_NAME, why(Pairing.encode(ok.copy(name = " "))))
    }

    @Test fun `address claimed in the code must match what the transport derives`() {
        assertTrue(Pairing.addressMatches("ABCD", "abcd")); assertFalse(Pairing.addressMatches("abcd", "abce"))
    }
}
