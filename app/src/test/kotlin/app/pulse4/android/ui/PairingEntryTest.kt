package app.pulse4.android.ui

import androidx.compose.runtime.saveable.SaverScope
import app.pulse4.android.R
import app.pulse4.android.di.PairingOutcome
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingError
import app.pulse4.sync.PairingPayload
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Follow-up of H2-01: what the user entered in the pairing dialog (the scanned or pasted code, the contact waiting for
 * the fingerprint check, the ticked check box) must survive a screen rotation. The dialog used to keep it in plain
 * `remember`, so turning the phone while comparing the fingerprint with the other person threw the scan away.
 */
class PairingEntryTest {
    private val pub = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })
    private val otherPub = Base64.getEncoder().encodeToString(ByteArray(64) { (it + 1).toByte() })

    private fun code(name: String = "Jana", key: String = pub) =
        Pairing.encode(PairingPayload(Pairing.FORMAT, key, "ab".repeat(16), name, "0123456789abcdefghijkl"))

    /** What `rememberSaveable` does on rotation: save through the saver, build a fresh object from the saved value. */
    private fun rotated(entry: PairingEntry): PairingEntry {
        val saved = with(PairingEntry.Saver) { SaverScope { true }.save(entry) }
        return assertNotNull(PairingEntry.Saver.restore(assertNotNull(saved)))
    }

    @Test fun `a checked code and the confirmed fingerprint survive a screen rotation`() {
        val entry = PairingEntry()
        entry.paste = code()
        assertNull(entry.check(entry.paste))
        entry.verified = true

        val back = rotated(entry)

        assertEquals(entry.paste, back.paste)
        assertEquals(entry.code, back.code)
        assertTrue(back.verified)
        val contact = assertNotNull(back.pending)
        assertEquals("Jana", contact.payload.name)
        assertEquals(pub, contact.payload.pub)
        assertEquals("0123456789abcdefghijkl", contact.payload.t)
        assertEquals(Pairing.fingerprint(pub), contact.fingerprint)
    }

    @Test fun `text that was typed but not checked yet survives a rotation without a waiting contact`() {
        val entry = PairingEntry()
        entry.edit("{\"v\":1,")

        val back = rotated(entry)

        assertEquals("{\"v\":1,", back.paste)
        assertNull(back.code)
        assertNull(back.pending)
        assertFalse(back.verified)
    }

    @Test fun `saved state is checked again by the same rules as a scan`() {
        // The saved state holds the code text, not a parsed contact: text that is not a valid code restores no contact.
        val back = assertNotNull(PairingEntry.Saver.restore(arrayListOf<Any?>("x", """{"v":1,"pub":"AAAA"}""", true)))

        assertNull(back.pending)
    }

    @Test fun `a new valid code withdraws the fingerprint confirmation of the previous one`() {
        val entry = PairingEntry()
        assertNull(entry.check(code()))
        entry.verified = true

        assertNull(entry.check(code(name = "Petr", key = otherPub)))

        assertFalse(entry.verified, "the confirmation belonged to the other key")
        assertEquals(Pairing.fingerprint(otherPub), entry.pending?.fingerprint)
    }

    @Test fun `text that is not a code says why and keeps the contact checked before`() {
        val entry = PairingEntry()
        assertNull(entry.check(code()))
        entry.verified = true

        assertEquals(PairingError.UNREADABLE, entry.check("https://example.org/not-a-code"))
        assertEquals(PairingError.TOO_LONG, entry.check("x".repeat(Pairing.MAX_CHARS + 1)))

        assertEquals("Jana", entry.pending?.payload?.name)
        assertTrue(entry.verified)
    }

    @Test fun `editing the text drops the contact checked from the earlier text`() {
        val entry = PairingEntry()
        entry.paste = code()
        assertNull(entry.check(entry.paste))
        entry.verified = true

        entry.edit(entry.paste + " ")

        assertNull(entry.pending, "the card must never show a contact other than the one in the field")
        assertFalse(entry.verified)
    }

    @Test fun `after saving the next contact starts from an empty field`() {
        val entry = PairingEntry()
        entry.paste = code()
        assertNull(entry.check(entry.paste))
        entry.verified = true

        entry.clear()

        assertEquals("", entry.paste)
        assertNull(entry.pending)
        assertFalse(entry.verified)
        // Nothing to save is a valid saved state too (an empty list is not written at all).
        assertNull(with(AddressSetSaver) { SaverScope { true }.save(emptySet()) })
    }

    @Test fun `ticked requests and chosen circle members survive a rotation`() {
        val chosen = setOf("aa".repeat(16), "bb".repeat(16))
        val saved = assertNotNull(with(AddressSetSaver) { SaverScope { true }.save(chosen) })

        assertEquals(chosen, AddressSetSaver.restore(saved))
    }

    @Test fun `a contact that was not saved always tells the user and a saved one says nothing`() {
        // null = saving threw (transport or database); the dialog used to let the exception crash the app.
        assertEquals(R.string.pairing_save_failed, pairingFailureText(null))
        assertEquals(R.string.pairing_address_mismatch, pairingFailureText(PairingOutcome.AddressMismatch))
        assertEquals(R.string.pairing_own_code, pairingFailureText(PairingOutcome.OwnCode))
        assertNull(pairingFailureText(PairingOutcome.Saved("ab".repeat(16), "Jana")))
        assertNull(pairingFailureText(PairingOutcome.NoLongerPending))
    }
}
