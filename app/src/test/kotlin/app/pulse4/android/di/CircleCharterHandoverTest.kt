package app.pulse4.android.di

import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.StoredCircleCharter
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.Group
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review I-01 with the sixth audit (2): the signed admin history of a circle when its admin changes its own key.
 * Without the hand-over the new identity is somebody no record names: it can sign nothing, and a circle it
 * administers alone has no admin anybody can verify any more.
 */
class CircleCharterHandoverTest {
    private fun keys(seed: Int) = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { (it + seed).toByte() })

    private val oldKeys = keys(1)
    private val newKeys = keys(101)
    private val founderKeys = keys(201)
    private val old = oldKeys.id
    private val new = newKeys.id
    private val founder = founderKeys.id
    private val member = "07e4".padEnd(32, '0')
    private val nonce = "0a".repeat(16)
    private val now = 1_800_000_000_000L
    private val crypto = CharterSignatures()
    private val change = IdentityChange(old, new, oldKeys.publicKeyB64, newKeys.publicKeyB64)
    private val signers = RemapSigners(old = oldKeys::sign, new = newKeys::sign)

    private fun signed(circleId: String, draft: CharterRecord, by: IdentityKeys): CharterRecord =
        draft.copy(sig = Base64.getEncoder().encodeToString(by.sign(draft.canonical(circleId))))

    private fun stored(circleId: String, charter: StoredCircleCharter): String = CircleCharterStore.encode(mapOf(circleId to charter))

    private fun handOver(raw: String?, vararg circles: Group): String? =
        CircleCharterHandover.apply(raw, circles.toList(), change, signers, crypto, now)

    private fun kept(raw: String?, circleId: String): StoredCircleCharter = CircleCharterStore.decode(raw).getValue(circleId)

    /** The circle as the remap leaves it: the new identity where the old one was. */
    private fun circle(id: String, admins: Set<String> = setOf(new), demotions: Map<String, Int> = emptyMap()) =
        Group(id, "Run", admins.first(), admins.first(), admins + member, 3L, admins = admins, demotions = demotions)

    @Test
    fun `the old key hands a circle it founded over to the new identity and gives the role up`() {
        val id = CircleIds.derive(old, nonce)
        val genesis = signed(id, CircleCharters.genesis(old, nonce, 5L), oldKeys)
        val raw = stored(id, StoredCircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(genesis), nonce))
        val after = circle(id)

        val next = assertNotNull(handOver(raw, after))

        val charter = kept(next, id)
        assertEquals(nonce, charter.nonce)
        assertEquals(
            listOf(CircleCharters.GENESIS to old, CircleCharters.ROLE to new, CircleCharters.ROLE to old),
            charter.records.map { it.type to it.subject },
        )
        assertEquals(setOf(old), charter.records.mapTo(HashSet()) { it.signer }, "only the old key could sign any of it")
        assertEquals(mapOf(old to oldKeys.publicKeyB64), charter.keys)
        // Anybody can check it from the founder onwards, with no trust in this phone.
        val view = CircleCharters.evaluate(id, charter.charter, crypto)
        assertEquals(setOf(new), view.admins)
        assertEquals(1 to 2, view.step(new) to view.step(old))
        assertTrue(CircleAdmissions.proves(id, new, charter.charter, crypto))
        assertFalse(CircleAdmissions.proves(id, old, charter.charter, crypto), "the retired key administers nothing any more")
        // The new identity is an admin the history proves: it signs the next change itself.
        val promoted = after.copy(admins = setOf(new, member))
        assertEquals(
            listOf(CharterRecord(CircleCharters.ROLE, member, 1, new, 1, atMs = now)),
            CircleCharters.missing(promoted, view, new, now),
        )
        assertNull(handOver(next, after), "done once")
    }

    @Test
    fun `a circle that was founded but never signed gets its first record from the founder's key`() {
        val id = CircleIds.derive(old, nonce)
        val raw = stored(id, StoredCircleCharter(nonce = nonce))

        val charter = kept(assertNotNull(handOver(raw, circle(id))), id)

        assertEquals(listOf(CircleCharters.GENESIS, CircleCharters.ROLE, CircleCharters.ROLE), charter.records.map { it.type })
        val view = CircleCharters.evaluate(id, charter.charter, crypto)
        assertEquals(old to setOf(new), view.founder to view.admins)
    }

    @Test
    fun `a co-admin hands over the role another admin signed, with the length it has in the circle`() {
        val id = CircleIds.derive(founder, nonce)
        val keysOf = mapOf(founder to founderKeys.publicKeyB64)
        val genesis = signed(id, CircleCharters.genesis(founder, nonce, 1L), founderKeys)
        fun role(step: Int) = signed(id, CharterRecord(CircleCharters.ROLE, old, step, founder, 1, atMs = step.toLong()), founderKeys)
        // Promoted, demoted and promoted again: the role of the old identity is 3 steps long.
        val raw = stored(id, StoredCircleCharter(keysOf, listOf(genesis, role(1), role(2), role(3))))
        val after = circle(id, admins = setOf(founder, new), demotions = mapOf(new to 1))

        val charter = kept(assertNotNull(handOver(raw, after)), id)

        val added = charter.records.drop(4)
        assertEquals(
            listOf(CharterRecord(CircleCharters.ROLE, new, 3, old, 3, atMs = now), CharterRecord(CircleCharters.ROLE, old, 4, old, 3, atMs = now)),
            added.map { it.copy(sig = "") },
        )
        val view = CircleCharters.evaluate(id, charter.charter, crypto)
        assertEquals(setOf(founder, new), view.admins)
        assertEquals(after.roleLength(new), view.step(new), "the history says what the copy of the circle says")
        assertEquals(emptyList(), CircleCharters.missing(after, view, new, now))
    }

    @Test
    fun `a role that rests on the old identity's own takeover is stated again under the new key`() {
        val id = CircleIds.derive(founder, nonce)
        val genesis = signed(id, CircleCharters.genesis(founder, nonce, 1L), founderKeys)
        val took = signed(id, CircleCharters.takeover(old, 1, 9L), oldKeys)
        val raw = stored(id, StoredCircleCharter(mapOf(founder to founderKeys.publicKeyB64, old to oldKeys.publicKeyB64), listOf(genesis, took)))
        // The copy after the remap: the founder lost the role in the takeover, the new identity holds it.
        val after = Group(id, "Run", founder, new, setOf(founder, new, member), 6L, admins = setOf(new), demotions = mapOf(founder to 1))

        val charter = kept(assertNotNull(handOver(raw, after)), id)

        val added = charter.records.drop(2).single()
        assertEquals(CircleCharters.takeover(new, 1, now), added.copy(sig = ""))
        assertTrue(crypto.verify(newKeys.publicKeyB64, added.canonical(id), added.sig), "nobody but the new identity can say that about itself")
        assertEquals(newKeys.publicKeyB64, charter.keys[new])
        // A takeover counts where the device's own copy of the circle agrees: that copy now knows the new identity only.
        val view = CircleCharters.evaluate(id, charter.charter, crypto) { r -> after.roleLength(r.subject) >= r.step }
        assertEquals(1, view.step(new))
        assertEquals(0, view.step(old), "the takeover of the old identity proves nothing to a copy that no longer names it")
        assertFalse(CircleAdmissions.proves(id, new, charter.charter, crypto), "to a phone that did not see it, a takeover stays unproven")
        assertNull(handOver(CircleCharterStore.encode(mapOf(id to charter)), after))
    }

    @Test
    fun `nothing is signed where the history does not show the old identity as an admin`() {
        val id = CircleIds.derive(founder, nonce)
        val genesis = signed(id, CircleCharters.genesis(founder, nonce, 1L), founderKeys)
        val keysOf = mapOf(founder to founderKeys.publicKeyB64)
        val after = circle(id, admins = setOf(founder, new))
        // Promoted by a co-admin on an older release: no record names the old identity.
        assertNull(handOver(stored(id, StoredCircleCharter(keysOf, listOf(genesis))), after))
        // Promoted and demoted in the history, an admin again only in the copy: the old key has no role to sign with.
        val gone = listOf(1, 2).map { signed(id, CharterRecord(CircleCharters.ROLE, old, it, founder, 1, atMs = 1L), founderKeys) }
        assertNull(handOver(stored(id, StoredCircleCharter(keysOf, listOf(genesis) + gone)), after))
        // No history is kept for the circle at all.
        assertNull(handOver(null, after))
        assertNull(handOver(stored("c1-" + "00".repeat(16), StoredCircleCharter(keysOf, listOf(genesis))), after))
    }

    @Test
    fun `circles the new identity does not administer and circles without a founder are left alone`() {
        val id = CircleIds.derive(old, nonce)
        val genesis = signed(id, CircleCharters.genesis(old, nonce, 5L), oldKeys)
        val raw = stored(id, StoredCircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(genesis), nonce))

        assertNull(handOver(raw, circle(id).copy(dissolved = true)), "a dissolved circle has no admin to hand over to")
        assertNull(handOver(raw, Group(id, "Run", member, member, setOf(member, new), 3L, admins = setOf(member))), "the new identity is a plain member")
        assertNull(handOver(stored("legacy", StoredCircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(genesis), nonce)), circle("legacy")))
        // Other circles keep their histories untouched next to the one that is handed over.
        val otherId = CircleIds.derive(founder, nonce)
        val otherCharter = StoredCircleCharter(mapOf(founder to founderKeys.publicKeyB64), listOf(signed(otherId, CircleCharters.genesis(founder, nonce, 1L), founderKeys)))
        val both = CircleCharterStore.encode(mapOf(id to CircleCharterStore.decode(raw).getValue(id), otherId to otherCharter))
        val next = CircleCharterStore.decode(assertNotNull(handOver(both, circle(id), circle(otherId, admins = setOf(founder)))))
        assertEquals(otherCharter, next.getValue(otherId))
        assertEquals(3, next.getValue(id).records.size)
    }

    @Test
    fun `without the keys of both identities nothing is signed`() {
        val id = CircleIds.derive(old, nonce)
        val genesis = signed(id, CircleCharters.genesis(old, nonce, 5L), oldKeys)
        val raw = stored(id, StoredCircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(genesis), nonce))
        fun with(change: IdentityChange) = CircleCharterHandover.apply(raw, listOf(circle(id)), change, signers, crypto, now)

        assertNull(with(IdentityChange(old, new)))
        assertNull(with(IdentityChange(old, new, founderKeys.publicKeyB64, newKeys.publicKeyB64)), "a key that is not the old identity's")
        assertNull(with(IdentityChange(old, new, oldKeys.publicKeyB64, founderKeys.publicKeyB64)), "a key that is not the new identity's")
    }

    @Test
    fun `a record signed with a wrong key proves nothing`() {
        // The caller passes the signers; a mix-up must never produce a history that passes.
        val id = CircleIds.derive(old, nonce)
        val genesis = signed(id, CircleCharters.genesis(old, nonce, 5L), oldKeys)
        val raw = stored(id, StoredCircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(genesis), nonce))
        val swapped = RemapSigners(old = newKeys::sign, new = oldKeys::sign)

        val next = CircleCharterHandover.apply(raw, listOf(circle(id)), change, swapped, crypto, now)

        val charter: CircleCharter = kept(next, id).charter
        assertEquals(setOf(old), CircleCharters.evaluate(id, charter, crypto).admins)
        assertFalse(CircleAdmissions.proves(id, new, charter, crypto))
    }
}
