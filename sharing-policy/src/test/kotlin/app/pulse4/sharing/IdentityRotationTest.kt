package app.pulse4.sharing

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review I-01: a key rotation signed by the old key, and the guardian approval it carries to a ward. */
class IdentityRotationTest {
    private val now = Fx.NOW

    /** Fake key pairs: the "public key" is base64 text, signatures are HMACs keyed by it, the id is derived from it. */
    private fun key(name: String) = Base64.getEncoder().encodeToString("key-of-$name".toByteArray())
    private fun idOf(keyB64: String): String? = "id:" + String(Base64.getDecoder().decode(keyB64)).removePrefix("key-of-")
    private fun sign(keyB64: String, bytes: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyB64.toByteArray(), "HmacSHA256"))
        return mac.doFinal(bytes).joinToString("") { "%02x".format(it) }
    }
    private val verify: KeySignatureVerifier = { k, bytes, sig -> sign(k, bytes) == sig }

    private val oldKey = key("anna-old")
    private val newKey = key("anna-new")
    private val oldId = idOf(oldKey)!!
    private val newId = idOf(newKey)!!

    private fun signedRotation(
        unsigned: IdentityRotation = IdentityRotationPolicy.unsigned(oldId, oldKey, newId, newKey, now),
        oldSigner: String = oldKey,
        newSigner: String = newKey,
    ): IdentityRotation {
        val bytes = IdentityRotationCanonical.bytes(unsigned)
        return unsigned.copy(oldSignatureHex = sign(oldSigner, bytes), newSignatureHex = sign(newSigner, bytes))
    }

    private fun check(r: IdentityRotation, sender: String = oldId, stored: String? = oldKey, nowMs: Long = now) =
        IdentityRotationPolicy.verify(r, sender, stored, ::idOf, verify, nowMs)

    @Test
    fun `a contact that holds the old key accepts the rotation signed by both keys`() {
        assertEquals(RotationCheck.OK, check(signedRotation()))
    }

    @Test
    fun `only the old identity itself can announce its rotation`() {
        assertEquals(RotationCheck.NOT_FROM_OLD_IDENTITY, check(signedRotation(), sender = idOf(key("mallory"))!!))
    }

    @Test
    fun `a rotation of a key this phone does not hold for the contact is refused`() {
        assertEquals(RotationCheck.UNKNOWN_OLD_IDENTITY, check(signedRotation(), stored = null))
        assertEquals(RotationCheck.OLD_KEY_MISMATCH, check(signedRotation(), stored = key("someone-else")))
    }

    @Test
    fun `the new identity has to prove its key so nobody can name a stranger's key as successor`() {
        val r = signedRotation(newSigner = key("mallory"))
        assertEquals(RotationCheck.BAD_NEW_SIGNATURE, check(r))
    }

    @Test
    fun `a changed record no longer carries the old key's signature`() {
        val r = signedRotation().copy(issuedAtMs = now + 1)
        assertEquals(RotationCheck.BAD_OLD_SIGNATURE, check(r))
    }

    @Test
    fun `ids that do not derive from the keys and records from the far future are refused`() {
        val wrongId = signedRotation(IdentityRotationPolicy.unsigned(oldId, oldKey, "id:someone", newKey, now))
        assertEquals(RotationCheck.KEY_ID_MISMATCH, check(wrongId))
        val future = signedRotation(IdentityRotationPolicy.unsigned(oldId, oldKey, newId, newKey, now + 3 * IdentityRotationPolicy.MAX_CLOCK_SKEW_MS))
        assertEquals(RotationCheck.ISSUED_IN_FUTURE, check(future))
        val same = signedRotation(IdentityRotationPolicy.unsigned(oldId, oldKey, oldId, oldKey, now))
        assertEquals(RotationCheck.SAME_IDENTITY, check(same))
    }

    @Test
    fun `aliases follow successive changes and keep each retired key`() {
        val aliases = IdentityAliases(
            listOf(
                IdentityAlias("a", "b", "key-a", IdentityChangeKind.SIGNED_ROTATION, 1L),
                IdentityAlias("b", "c", "key-b", IdentityChangeKind.IN_PERSON, 2L),
            ),
        )
        assertEquals("c", aliases.current("a"))
        assertEquals("c", aliases.current("c"))
        assertEquals(listOf("b", "a"), aliases.formerIds("c"))
        assertEquals("key-a", aliases.retiredKey("a"))
        assertNull(aliases.retiredKey("c"))
        val cyclic = IdentityAliases(
            listOf(
                IdentityAlias("x", "y", "k", IdentityChangeKind.IN_PERSON, 1L),
                IdentityAlias("y", "x", "k", IdentityChangeKind.IN_PERSON, 2L),
            ),
        )
        assertTrue(cyclic.current("x") in setOf("x", "y"), "a cycle ends instead of looping")
    }

    @Test
    fun `only a signed rotation moves guardian consent`() {
        assertTrue(IdentityRotationPolicy.consentMoves(IdentityChangeKind.SIGNED_ROTATION))
        assertFalse(IdentityRotationPolicy.consentMoves(IdentityChangeKind.IN_PERSON))
        assertFalse(IdentityRotationPolicy.consentMoves(IdentityChangeKind.GUARDIAN_SUCCESSION))
    }

    // ---- guardian carry-over (the rotating guardian's ward)

    /** Guardian2 (qualified through an approved GUARDIAN_ADD, not the founder) rotates to a new identity. */
    private val g2Rotation = IdentityRotation(
        oldId = Fx.GUARDIAN2, oldPublicKeyB64 = key("g2-old"), newId = "guardian2-new", newPublicKeyB64 = key("g2-new"),
        issuedAtMs = now,
    )
    private val links = listOf(Fx.founderLink, Fx.secondLink)
    private val records = listOf(Fx.addApproved)

    private fun carryOver(rotation: IdentityRotation = g2Rotation, signer: String = Fx.GUARDIAN2, childId: String = Fx.CHILD): GuardianCarryOver {
        val req = IdentityRotationPolicy.carryOverRequest("carry-1", Fx.nonce(77), rotation, childId, "Guardian 2", now, now)
        return GuardianCarryOver(req, Fx.decide(req, signer = signer, guardianId = rotation.oldId))
    }

    @Test
    fun `a rotated guardian stays a qualified guardian through its own carried over approval`() {
        val carry = carryOver()
        assertEquals(
            ConsentCheck.OK,
            IdentityRotationPolicy.verifyCarryOver(Fx.CHILD, g2Rotation, carry, links, records, Fx.keys.resolver),
        )
        // After the remap the link names the new identity; the stored approval qualifies it the ordinary way.
        val remapped = listOf(Fx.founderLink, Fx.secondLink.copy(parentId = "guardian2-new"))
        val stored = records + ConsentRecord(carry.request, ConsentStatus.APPROVED, carry.decision)
        assertEquals(setOf(Fx.GUARDIAN, "guardian2-new"), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, remapped, stored))
        // Without it the remapped co-guardian would have lost its qualification.
        assertEquals(setOf(Fx.GUARDIAN), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, remapped, records))
    }

    @Test
    fun `a carried over approval must come from a current guardian and name exactly the new key`() {
        val stranger = g2Rotation.copy(oldId = Fx.STRANGER)
        assertEquals(
            ConsentCheck.NOT_A_GUARDIAN,
            IdentityRotationPolicy.verifyCarryOver(Fx.CHILD, stranger, carryOver(stranger, signer = Fx.STRANGER), links, records, Fx.keys.resolver),
        )
        val otherKey = g2Rotation.copy(newPublicKeyB64 = key("someone-else"))
        assertEquals(
            ConsentCheck.ID_MISMATCH,
            IdentityRotationPolicy.verifyCarryOver(Fx.CHILD, otherKey, carryOver(), links, records, Fx.keys.resolver),
        )
        val forged = carryOver(signer = Fx.STRANGER)
        assertEquals(
            ConsentCheck.BAD_SIGNATURE,
            IdentityRotationPolicy.verifyCarryOver(Fx.CHILD, g2Rotation, forged, links, records, Fx.keys.resolver),
        )
    }

    @Test
    fun `a guardian whose approval was revoked cannot carry a qualification over`() {
        // Guardian2's link was removed earlier: its GUARDIAN_ADD record is REVOKED, so it is no guardian any more.
        val revoked = listOf(ConsentRecord(Fx.addApproved.request, ConsentStatus.REVOKED, Fx.addApproved.decision))
        assertEquals(
            ConsentCheck.NOT_A_GUARDIAN,
            IdentityRotationPolicy.verifyCarryOver(Fx.CHILD, g2Rotation, carryOver(), links, revoked, Fx.keys.resolver),
        )
    }
}
