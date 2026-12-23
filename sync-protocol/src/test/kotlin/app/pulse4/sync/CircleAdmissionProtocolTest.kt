package app.pulse4.sync

import app.pulse4.sharing.CharterCrypto
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

/**
 * Sixth audit (2): the first `membership.update` for a circle a phone did not know was taken from any contact that
 * called itself admin in it, so whoever knew the id got in before the real admin, and the real admin was then
 * refused for good. Now the first copy passes [app.pulse4.sharing.CircleAdmissions]: real Ed25519 signatures here.
 */
class CircleAdmissionProtocolTest {
    /** A person with a real signing key; the identity is derived from the public key, as the transport does it. */
    private class Person(seedByte: Int) {
        private val seed = ByteArray(32) { seedByte.toByte() }
        private val edPub = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        val key: String = Base64.getEncoder().encodeToString(ByteArray(32) { (seedByte + 1).toByte() } + edPub)
        val id: String = Crypto.identityOf(key)!!
        fun sign(circleId: String, r: CharterRecord) =
            r.copy(sig = Base64.getEncoder().encodeToString(E2eeCrypto.signDetached(seed, r.canonical(circleId))))
    }

    private object Crypto : CharterCrypto {
        override fun identityOf(publicKeyB64: String): String? {
            val raw = runCatching { Base64.getDecoder().decode(publicKeyB64) }.getOrNull()?.takeIf { it.size == 64 } ?: return null
            return MessageDigest.getInstance("SHA-256").digest(raw).take(16).joinToString("") { "%02x".format(it) }
        }

        override fun verify(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean {
            val key = Base64.getDecoder().decode(publicKeyB64)
            val sig = runCatching { Base64.getDecoder().decode(signatureB64) }.getOrNull() ?: return false
            return E2eeCrypto.verifyDetached(key.copyOfRange(32, 64), message, sig)
        }
    }

    /** A store that can check signatures and remembers what it was asked about. */
    private class Store(
        contacts: Set<String>,
        private val circleOnly: Set<String> = emptySet(),
        private val answer: UncertainCircle? = null,
        val inner: MemReceiverStore = MemReceiverStore(contacts),
    ) : ReceiverStore by inner {
        val asked = ArrayList<Triple<String, String, Boolean>>()
        val invitations = ArrayList<Pair<Group, String>>()
        val authors = HashMap<String, String>()
        /** The signed history this device keeps for its circles (tenth audit, 35). */
        var kept: CircleCharter? = null
        override fun storedCharter(circleId: String): CircleCharter? = kept
        override val charterCrypto: CharterCrypto get() = Crypto
        override fun kindsFromCircleMember(identity: String, selfId: String) = if (identity in circleOnly) Kinds.circleScoped else emptySet()
        override fun putGroup(group: Group, author: String) { inner.putGroup(group); authors[group.id] = author }
        override fun groupAuthor(groupId: String) = authors[groupId]
        override fun uncertainCircle(group: Group, author: String, replacesStored: Boolean): UncertainCircle {
            asked += Triple(group.id, author, replacesStored)
            return answer ?: super.uncertainCircle(group, author, replacesStored)
        }
        override fun putInvitation(group: Group, author: String) { invitations += group to author }
    }

    private val founder = Person(1)
    private val bob = Person(2)
    private val mallory = Person(3)
    private val me = Person(4)
    private val nonce = "000102030405060708090a0b0c0d0e0f"
    private val circleId = CircleIds.derive(founder.id, nonce)
    private val genesis = founder.sign(circleId, CircleCharters.genesis(founder.id, nonce, 1L))
    private val bobAdmin = founder.sign(circleId, CharterRecord(CircleCharters.ROLE, bob.id, 1, founder.id, 1, atMs = 2L))
    private val charter = CircleCharter(mapOf(founder.id to founder.key), listOf(genesis, bobAdmin))
    private var seq = 0

    private fun receiver(store: ReceiverStore) =
        Receiver(me.id, store, BuiltInHandlers.all(), AckSink { _, _ -> }, builder = MessageBuilder(me.id) { "ack${seq++}" })

    private fun update(from: Person, g: Group, charter: CircleCharter? = null): ByteArray {
        val payload = CircleWire.encode(g, CircleMerge.unchanged(g), charter = charter)
        return Wire.encode(MessageBuilder(from.id) { "e${seq++}" }.build(me.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, nowMs = 10L))
    }

    private fun circle(admin: Person, vararg others: Person, id: String = circleId, version: Long = 1) =
        Group(id, "Běžci", admin.id, admin.id, setOf(admin.id, me.id) + others.map { it.id }, version)

    private fun assertRefused(o: Outcome) = assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(o).reason)

    @Test
    fun `a co-member who knows the circle id cannot get in before the real admin`() {
        val store = Store(setOf(founder.id, mallory.id), answer = UncertainCircle.ASK)
        val r = receiver(store)
        // Mallory is a contact, knows the id and the whole signed history, and names herself admin in her own copy.
        // The most she gets is a question to the user; nothing of hers is stored.
        assertIs<Outcome.Applied>(r.receive(mallory.id, update(mallory, circle(mallory, version = 100_000), charter), 20))
        assertIs<Outcome.Applied>(r.receive(mallory.id, update(mallory, circle(mallory)), 21))
        assertNull(store.group(circleId))
        assertEquals(listOf(mallory.id, mallory.id), store.invitations.map { it.second })
        // The real admin's copy arrives later and is taken as it is: nobody is asked about it, and what waits does
        // not stand in its way.
        assertIs<Outcome.Applied>(r.receive(founder.id, update(founder, circle(founder, mallory), charter), 22))
        assertEquals(founder.id, store.group(circleId)?.adminId)
        assertEquals(founder.id, store.groupAuthor(circleId))
        assertTrue(store.asked.none { it.second == founder.id })
        // The squatter's later copy is not stored either; whether the user is asked again is the store's business.
        assertIs<Outcome.Applied>(r.receive(mallory.id, update(mallory, circle(mallory, version = 5), charter), 23))
        assertEquals(Triple(circleId, mallory.id, true), store.asked.last())
        assertEquals(founder.id, store.group(circleId)?.adminId)

        // A store without a user to ask takes nothing from her and still takes the real admin.
        val firm = Store(setOf(founder.id, mallory.id))
        val quiet = receiver(firm)
        assertRefused(quiet.receive(mallory.id, update(mallory, circle(mallory), charter), 20))
        assertIs<Outcome.Applied>(quiet.receive(founder.id, update(founder, circle(founder, mallory), charter), 22))
        assertRefused(quiet.receive(mallory.id, update(mallory, circle(mallory, version = 5), charter), 23))
        assertEquals(founder.id, firm.group(circleId)?.adminId)
    }

    @Test
    fun `an admin the founder promoted is taken, also when only its key was passed on`() {
        val store = Store(setOf(founder.id), circleOnly = setOf(bob.id))
        val g = circle(founder, bob).copy(admins = setOf(founder.id, bob.id))
        assertIs<Outcome.Applied>(receiver(store).receive(bob.id, update(bob, g, charter), 20))
        assertEquals(bob.id, store.groupAuthor(circleId))
        assertTrue(store.asked.isEmpty())
    }

    @Test
    fun `a founder-bound circle without a history that proves the sender is never taken as it is`() {
        // An admin on an older release sends no history; so does somebody who made the circle up.
        val cut = CircleCharter(charter.keys, listOf(bobAdmin))
        for (shown in listOf(null, cut)) {
            val store = Store(setOf(founder.id), answer = UncertainCircle.ASK)
            assertIs<Outcome.Applied>(receiver(store).receive(founder.id, update(founder, circle(founder), shown), 20))
            assertNull(store.group(circleId))
            assertEquals(listOf(Triple(circleId, founder.id, false)), store.asked)
            assertEquals(1, store.invitations.size)
        }
        val firm = Store(setOf(founder.id))
        assertRefused(receiver(firm).receive(founder.id, update(founder, circle(founder)), 20))
        assertNull(firm.group(circleId))
    }

    @Test
    fun `a circle older than the history is handed to the store to decide`() {
        val legacy = circle(founder, id = "circle-runners")
        val silent = Store(setOf(founder.id), answer = UncertainCircle.REFUSE)
        assertRefused(receiver(silent).receive(founder.id, update(founder, legacy), 20))
        assertEquals(listOf(Triple("circle-runners", founder.id, false)), silent.asked)

        val asking = Store(setOf(founder.id), answer = UncertainCircle.ASK)
        assertIs<Outcome.Applied>(receiver(asking).receive(founder.id, update(founder, legacy), 20))
        assertNull(asking.group("circle-runners"))
        assertEquals(listOf(legacy to founder.id), asking.invitations)

    }

    @Test
    fun `a member whose key was only passed on cannot bring a circle nothing proves`() {
        // Review H2-V01 lets a circle member that is no contact send circle messages. It must not be able to
        // introduce an unproven circle: the store is not even asked.
        val store = Store(setOf(founder.id), circleOnly = setOf(mallory.id), answer = UncertainCircle.TAKE)
        assertRefused(receiver(store).receive(mallory.id, update(mallory, circle(mallory, id = "circle-runners")), 20))
        assertTrue(store.asked.isEmpty())
        assertNull(store.group("circle-runners"))
    }

    @Test
    fun `another version of a known circle is offered to the store instead of being dropped`() {
        val legacy = circle(mallory, id = "circle-runners")
        val store = Store(setOf(founder.id, mallory.id), answer = UncertainCircle.ASK)
        store.putGroup(legacy, mallory.id)
        // The real admin's copy: it has no say in the stored (squatted) copy.
        val real = circle(founder, bob, id = "circle-runners", version = 3)
        assertIs<Outcome.Applied>(receiver(store).receive(founder.id, update(founder, real), 20))
        assertEquals(listOf(Triple("circle-runners", founder.id, true)), store.asked)
        assertEquals(listOf(real to founder.id), store.invitations)
        assertEquals(legacy, store.group("circle-runners"), "the stored copy is not touched")

        // A store that keeps to its copy refuses, as before.
        val firm = Store(setOf(founder.id, mallory.id))
        firm.putGroup(legacy, mallory.id)
        assertRefused(receiver(firm).receive(founder.id, update(founder, real), 20))
        assertEquals(legacy, firm.group("circle-runners"))
    }

    @Test
    fun `a proven admin adds back a device whose old copy never heard of it`() {
        // This device was removed while the founder was the admin; the founder then made bob an admin and left.
        val store = Store(setOf(founder.id), circleOnly = setOf(bob.id))
        val old = Group(circleId, "Běžci", founder.id, founder.id, setOf(founder.id), 4, removals = mapOf(me.id to 1))
        store.putGroup(old, founder.id)
        val now = Group(circleId, "Běžci", founder.id, bob.id, setOf(bob.id, me.id), 9, admins = setOf(bob.id), removals = mapOf(founder.id to 1))
        assertIs<Outcome.Applied>(receiver(store).receive(bob.id, update(bob, now, charter), 20))
        val kept = store.group(circleId)!!
        assertEquals(setOf(bob.id, me.id), kept.members)
        assertEquals(1, kept.removals[me.id], "what the old copy knew about removals is kept")
        // Without the history the same message is refused: bob has no say in the stored copy.
        val plain = Store(setOf(founder.id), circleOnly = setOf(bob.id))
        plain.putGroup(old, founder.id)
        assertRefused(receiver(plain).receive(bob.id, update(bob, now), 20))
    }

    /** Tenth audit, finding 35. */
    @Test
    fun `a former admin cannot put its own copy on the phone of a member that was removed`() {
        // This device saw the founder demote bob, and was removed later. Bob is still a contact.
        val old = Group(
            circleId, "Běžci", founder.id, founder.id, setOf(founder.id, bob.id), 6, admins = setOf(founder.id),
            removals = mapOf(me.id to 1), demotions = mapOf(bob.id to 1),
        )
        // Bob's copy names bob the admin again, with the history as it was before the demotion: genesis and promotion.
        val bobs = Group(circleId, "Běžci", founder.id, bob.id, setOf(bob.id, me.id), 9, admins = setOf(bob.id), removals = mapOf(founder.id to 1))
        val store = Store(setOf(founder.id, bob.id))
        store.putGroup(old, founder.id)
        assertRefused(receiver(store).receive(bob.id, update(bob, bobs, charter), 20))
        assertEquals(old, store.group(circleId), "the copy this device keeps is not replaced")
        assertTrue(store.asked.isEmpty() && store.invitations.isEmpty(), "and the user is not asked to switch to bob's")

        // The same when the copy never listed bob, but the history the device keeps holds the record of his demotion.
        val demotion = founder.sign(circleId, CharterRecord(CircleCharters.ROLE, bob.id, 2, founder.id, 1, atMs = 3L))
        val quiet = Store(setOf(founder.id, bob.id))
        quiet.putGroup(old.copy(demotions = emptyMap()), founder.id)
        quiet.kept = CircleCharter(charter.keys, charter.records + demotion)
        assertRefused(receiver(quiet).receive(bob.id, update(bob, bobs, charter), 20))
        assertEquals(founder.id, quiet.group(circleId)?.adminId)

        // An admin that got the role again after that proves it with the later record, and adds the device back.
        val again = founder.sign(circleId, CharterRecord(CircleCharters.ROLE, bob.id, 3, founder.id, 1, atMs = 4L))
        val renewed = bobs.copy(demotions = mapOf(bob.id to 1))
        val full = CircleCharter(charter.keys, charter.records + demotion + again)
        for (s in listOf(store, quiet)) {
            assertIs<Outcome.Applied>(receiver(s).receive(bob.id, update(bob, renewed, full), 30))
            assertEquals(setOf(bob.id, me.id), s.group(circleId)?.members)
            assertEquals(setOf(bob.id), s.group(circleId)?.effectiveAdmins)
        }
    }

    @Test
    fun `a broken history does not break an ordinary update`() {
        val store = Store(setOf(founder.id))
        val g = circle(founder)
        assertIs<Outcome.Applied>(receiver(store).receive(founder.id, update(founder, g, charter), 20))
        val next = g.copy(name = "Běžci 2", version = 2)
        val payload = CircleWire.encode(next, CircleMerge.between(g, next)).replace(""""op"""", """"charter":[1,2,3],"op"""")
        val msg = MessageBuilder(founder.id) { "x1" }.build(me.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, 2, payload, nowMs = 30L)
        assertIs<Outcome.Applied>(receiver(store).receive(founder.id, Wire.encode(msg), 31))
        assertEquals("Běžci 2", store.group(circleId)?.name)
        assertNull(CircleWire.readCharter(payload))
        assertEquals(charter, CircleWire.readCharter(CircleWire.encode(g, null, charter = charter)))
    }
}
