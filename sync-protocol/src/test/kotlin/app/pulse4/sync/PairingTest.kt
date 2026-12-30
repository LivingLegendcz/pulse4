package app.pulse4.sync

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PairingTest {
    private val pub = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })
    private val ok = PairingPayload(pub, "Josef")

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

    @Test fun `the code survives a messenger and the address is not in it`() {
        val full = ok.copy(t = Pairing.newInvite(), mailbox = "ab".repeat(16), relay = "rns.example.cz:4242")
        val code = Pairing.encode(full)
        assertTrue(Regex("PULSE4:[A-Z2-7]+").matches(code), code)
        assertTrue(code.length <= 190, "${code.length}")
        // Wrapped, indented and in small letters it is still the same code.
        val pasted = "  " + code.lowercase().chunked(40).joinToString("\n ") + "\n"
        assertEquals(full, assertIs<PairingResult.Ok>(Pairing.parse(pasted)).payload)
    }

    @Test fun `the code carries an invitation and a damaged one does not spoil the code`() {
        val invite = Pairing.newInvite()
        assertTrue(Regex("[A-Za-z0-9_-]{11}").matches(invite), invite)
        assertTrue(Pairing.newInvite() != invite)
        assertEquals(ok.copy(t = invite), assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok.copy(t = invite)))).payload)
        for (none in listOf(null, "short", "has spaces and <tags> in it!")) {
            assertEquals(null, assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok.copy(t = none)))).payload.t)
        }

        assertTrue(Pairing.sameInvite(invite, invite))
        assertFalse(Pairing.sameInvite(invite, Pairing.newInvite()))
        assertFalse(Pairing.sameInvite(null, invite))
        assertFalse(Pairing.sameInvite(invite, null))
        assertFalse(Pairing.sameInvite(null, null), "no invitation on either side is not a match")
    }

    @Test fun `every refusal of a code says why without any text of its own`() {
        fun why(t: String) = assertIs<PairingResult.Invalid>(Pairing.parse(t)).error
        val code = Pairing.encode(ok)
        assertEquals(PairingError.TOO_LONG, why("x".repeat(2000)))
        for (text in listOf("", "nonsense", "PULSE4:", "PULSE4:18!", "https://example.org")) assertEquals(PairingError.UNREADABLE, why(text), text)
        assertEquals(PairingError.OLD_VERSION, why("""{"v":1,"pub":"$pub","addr":"${"a".repeat(32)}","name":"Josef"}"""))
        assertEquals(PairingError.UNSUPPORTED_VERSION, why("PULSE4:E" + code.substringAfter(':').drop(1)))
        // Cut at any place or one letter changed: the code says it is not whole instead of offering another key.
        for (cut in 10 until code.length - 1) assertIs<PairingResult.Invalid>(Pairing.parse(code.take(cut)), "$cut")
        assertEquals(PairingError.INCOMPLETE, why(code.dropLast(20)))
        assertEquals(PairingError.INCOMPLETE, why(code.replaceRange(30, 31, if (code[30] == 'A') "B" else "A")))
        assertEquals(PairingError.BAD_NAME, why(Pairing.encode(ok.copy(name = " "))))
    }

    @Test fun `a name in a code cannot pose as another line of the contact card`() {
        // The card shows the name above the key fingerprint; the name is whatever the other side typed.
        val forged = ok.copy(name = "Máma\nOtisk klíče: 1111 2222 3333\u0007")
        val parsed = assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(forged)))
        assertEquals("Máma Otisk klíče: 1111 2222 3333", parsed.payload.name)
        assertFalse(parsed.payload.name.any { it.isISOControl() })
        assertEquals(PairingError.BAD_NAME, assertIs<PairingResult.Invalid>(Pairing.parse(Pairing.encode(ok.copy(name = "\n\t ")))).error)
    }

    @Test fun `my own code can be scanned even when my name is longer than a code may carry`() {
        // The name in the settings has no limit, and every release refuses a code whose name is over 40 characters.
        val long = "Bartoloměj Schwarzenberg-Hohenzollernský mladší"
        assertTrue(long.length > 40)
        val code = Pairing.ownCode(pub, "  $long\n", Pairing.newInvite())

        val sent = assertIs<PairingResult.Ok>(Pairing.parse(code)).payload
        assertEquals("Bartoloměj Schwarzenberg-Hohenzollernský", sent.name, "one line, cut to what an older scanner accepts")
        assertTrue(sent.name.length <= 40)

        // A name made only of invisible characters would leave nothing to show: the code then names the key instead.
        val unnamed = assertIs<PairingResult.Ok>(Pairing.parse(Pairing.ownCode(pub, "\u200E\u200F", null)))
        assertEquals(Pairing.fingerprint(pub), unnamed.payload.name)
        assertEquals(null, unnamed.payload.t)
    }

    @Test fun `a code with a longer name still pairs and the name is cut`() {
        val parsed = assertIs<PairingResult.Ok>(Pairing.parse(Pairing.encode(ok.copy(name = "x".repeat(41) + "\nOtisk: 1111"))))
        assertEquals("x".repeat(40), parsed.payload.name)
    }

    @Test fun `a name cannot break the line or turn the text around with characters outside ASCII`() {
        // U+2028/U+2029/U+0085 break a line in the UI like a newline; U+202E reverses what follows the name.
        val breaks = ContactHello.cleanName("Máma\u2028Otisk:\u2029 1111\u0085 2222\u00A0 3333")
        assertEquals("Máma Otisk: 1111 2222 3333", breaks)
        assertEquals("Máma abc", ContactHello.cleanName("\u202EMáma\u2066 abc\u200F\u061C"))
        assertEquals("", ContactHello.cleanName("\u202E\u2028\u200E"))
        assertEquals(PairingError.BAD_NAME, assertIs<PairingResult.Invalid>(Pairing.parse(Pairing.encode(ok.copy(name = "\u202E\u2028")))).error)
        // Joiners inside an emoji stay, and a character outside the basic plane is never cut in half.
        assertEquals("A\uD83D\uDC69\u200D\uD83D\uDC67", ContactHello.cleanName("A\uD83D\uDC69\u200D\uD83D\uDC67"))
        val cut = ContactHello.cleanName("x".repeat(39) + "\uD83D\uDE00")
        assertEquals("x".repeat(39), cut)
        assertFalse(cut.last().isSurrogate())
    }

    @Test fun `address claimed in the code must match what the transport derives`() {
        assertTrue(Pairing.addressMatches("ABCD", "abcd")); assertFalse(Pairing.addressMatches("abcd", "abce"))
    }
}
