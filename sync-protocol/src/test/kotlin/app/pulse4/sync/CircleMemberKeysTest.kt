package app.pulse4.sync

import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review H2-V01: an admin's membership update carries the members' public keys, so that members who only paired
 * with the admin can still share with each other. The keys are an addition: an older release ignores them, and keys
 * that cannot be used never make the update itself fail. A member reached that way may send circle traffic only.
 */
class CircleMemberKeysTest {
    private val alice = "a".repeat(32)
    private val bob = "b".repeat(32)
    private val carol = "c".repeat(32)
    private val group = Group("c1", "Běžci", alice, alice, setOf(alice, bob, carol), 3, admins = setOf(alice))
    private fun pub(seed: Int) = Base64.getEncoder().encodeToString(ByteArray(64) { (it + seed).toByte() })

    @Test
    fun `member keys travel next to the circle and a decoder that does not know them still reads the circle`() {
        val keys = mapOf(bob to MemberKey(pub(1), "Bob"), carol to MemberKey(pub(2), "Karel"))
        val payload = CircleWire.encode(group, CircleMerge.unchanged(group), keys)

        assertEquals(group, Wire.json.decodeFromString(Group.serializer(), payload))
        assertEquals(keys, CircleWire.readKeys(payload))
        assertIs<CircleWire.OpRead.Present>(CircleWire.readOp(payload))
        // without keys the payload stays exactly what the previous release sent
        assertEquals(CircleWire.encode(group, CircleMerge.unchanged(group)), CircleWire.encode(group, CircleMerge.unchanged(group), emptyMap()))
        assertTrue(CircleWire.readKeys(CircleWire.encode(group, null)).isEmpty())
    }

    @Test
    fun `keys that are not well formed are left out and names are cleaned`() {
        val payload = CircleWire.encode(group, CircleMerge.unchanged(group))
            .dropLast(1) + ""","keys":{
                "$bob":{"pub":"${pub(1)}","name":"  Bob\u0007 the runner with a much too long name for a pairing code  "},
                "$carol":{"pub":"${Base64.getEncoder().encodeToString(ByteArray(32))}"},
                "not-an-id":{"pub":"${pub(3)}"},
                "${"d".repeat(32)}":{"pub":"%%%"},
                "${"e".repeat(32)}":{"pub":"${pub(4)}","name":"   "},
                "${"f".repeat(32)}":"just a string"
            }}"""
        val keys = CircleWire.readKeys(payload)
        assertEquals(setOf(bob, "e".repeat(32)), keys.keys)
        val name = assertNotNull(keys.getValue(bob).name)
        assertEquals(CircleWire.MAX_NAME_LEN, name.length)
        assertTrue(name.startsWith("Bob the runner"), name)
        assertNull(keys.getValue("e".repeat(32)).name)
        assertTrue(CircleWire.readKeys(payload.replace(""""keys":{""", """"keys":[""").replace("}}", "]}")).isEmpty())
    }

    @Test
    fun `a passed-on name cannot turn the text around or break the line`() {
        // "Karel" written so that it reads as another name: right-to-left override, isolates, a line separator
        val tricky = "\u202Eanilorak\u202C \u2066x\u2069\u2028y\u200F"
        val keys = CircleWire.readKeys(CircleWire.encode(group, CircleMerge.unchanged(group), mapOf(bob to MemberKey(pub(1), tricky))))
        assertEquals("anilorak xy", keys.getValue(bob).name)
        // ordinary names, also with accents and emoji, stay as they are
        val plain = CircleWire.readKeys(CircleWire.encode(group, CircleMerge.unchanged(group), mapOf(bob to MemberKey(pub(1), "Žofie \uD83C\uDFC3"))))
        assertEquals("Žofie \uD83C\uDFC3", plain.getValue(bob).name)
    }

    @Test
    fun `too many keys are ignored as a whole and an update with unusable keys is still applied`() {
        val many = (0 until CircleWire.MAX_KEYS + 1).joinToString(",") { """"${it.toString(16).padStart(32, '0')}":{"pub":"${pub(it)}"}""" }
        val payload = CircleWire.encode(group, CircleMerge.unchanged(group)).dropLast(1) + ""","keys":{$many}}"""
        assertTrue(CircleWire.readKeys(payload).isEmpty())

        val store = MemReceiverStore(setOf(alice))
        val rx = Receiver(bob, store, BuiltInHandlers.all(), AckSink { _, _ -> })
        val garbage = CircleWire.encode(group, CircleMerge.unchanged(group)).dropLast(1) + ""","keys":"nonsense"}"""
        val msg = MessageBuilder(alice).build(bob, Kinds.MEMBERSHIP_UPDATE, "group", group.id, group.version, garbage, 10)
        assertIs<Outcome.Applied>(rx.receive(alice, Wire.encode(msg), 10))
        assertEquals(group, store.group("c1"))
    }

    @Test
    fun `an encoder never sends more keys than a receiver takes`() {
        val keys = (0 until CircleWire.MAX_KEYS + 10).associate { it.toString(16).padStart(32, '0') to MemberKey(pub(it)) }
        val sent = CircleWire.readKeys(CircleWire.encode(group, CircleMerge.unchanged(group), keys))
        assertEquals(CircleWire.MAX_KEYS, sent.size)
        assertEquals(keys.keys.sorted().take(CircleWire.MAX_KEYS), sent.keys.sorted())
    }

    /** A store where [members] are circle members reached through an admin's keys, [former] ones that left. */
    private class CircleStore(contacts: Set<String>, val members: Set<String>, val former: Set<String> = emptySet()) :
        ReceiverStore by MemReceiverStore(contacts) {
        override fun kindsFromCircleMember(identity: String, selfId: String): Set<String> = when (identity) {
            in members -> Kinds.circleScoped
            in former -> Kinds.circleCleanup
            else -> emptySet()
        }
    }

    private fun from(
        author: String,
        kind: String,
        objectType: String = "daily",
        payload: String = """{"d":1}""",
        version: Long = 1,
        objectId: String = "2026-12-01",
    ) = Wire.encode(MessageBuilder(author).build(bob, kind, objectType, objectId, version, payload, 10))

    @Test
    fun `a member reached through the admin's keys may send circle traffic but nothing else`() {
        val store = CircleStore(contacts = setOf(alice), members = setOf(carol))
        val rx = Receiver(bob, store, BuiltInHandlers.all() + (Kinds.FAMILY_LINK_REQUEST to KindHandler { _, _, _, _ -> HandlerResult.Applied }), AckSink { _, _ -> })

        val shared = rx.receive(carol, from(carol, Kinds.PROJECTION_UPSERT), 10)
        assertIs<Outcome.Applied>(shared)
        assertNotNull(shared.ack, "the member gets its acknowledgement")
        assertNotNull(store.objectVersion(carol, "daily", "2026-12-01"))

        val familyLink = rx.receive(carol, from(carol, Kinds.FAMILY_LINK_REQUEST, "family_link", "{}"), 11)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(familyLink).reason)
        assertNull(familyLink.ack)

        val stranger = rx.receive("d".repeat(32), from("d".repeat(32), Kinds.PROJECTION_UPSERT), 12)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(stranger).reason)

        // a refusal of the member's own broken message is answered, so that it does not retry for ever
        val broken = rx.receive(carol, from(carol, Kinds.PROJECTION_UPSERT, "secret", version = 2), 13)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(broken).reason)
        assertNotNull(broken.ack)
    }

    @Test
    fun `a member that left may still take back what it shared but send nothing new`() {
        val store = CircleStore(contacts = setOf(alice), members = emptySet(), former = setOf(carol))
        val rx = Receiver(bob, store, BuiltInHandlers.all(), AckSink { _, _ -> })
        store.putObject(carol, "daily", "2026-12-01", 1, "{}")

        val upsert = rx.receive(carol, from(carol, Kinds.PROJECTION_UPSERT, version = 2), 10)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(upsert).reason)
        assertIs<Outcome.Applied>(rx.receive(carol, from(carol, Kinds.PROJECTION_REMOVE, payload = "{}", version = 3), 11))
        assertEquals(3L, store.objectVersion(carol, "daily", "2026-12-01"))
    }

    /** The handlers the app adds for the two kinds; here they only say that the message got through the gate. */
    private val appHandlers = mapOf(
        Kinds.CAPABILITIES to KindHandler { _, _, _, _ -> HandlerResult.Applied },
        Kinds.IDENTITY_ROTATE to KindHandler { _, _, _, _ -> HandlerResult.Applied },
    )

    @Test
    fun `a member reached through the admin's keys may say what its app understands and that its key changed`() {
        // Review I-09 and I-01 with H2-V01: without the first a message of a kind the member does not know is refused
        // for good, without the second the member under its new key is somebody new and what it shared is lost.
        val store = CircleStore(contacts = setOf(alice), members = setOf(carol))
        val rx = Receiver(bob, store, BuiltInHandlers.all() + appHandlers, AckSink { _, _ -> })

        val capabilities = rx.receive(carol, from(carol, Kinds.CAPABILITIES, "capabilities", """{"wire":1,"kinds":["ack"]}"""), 10)
        assertNotNull(assertIs<Outcome.Applied>(capabilities).ack)
        val rotation = rx.receive(carol, from(carol, Kinds.IDENTITY_ROTATE, "identity", "{}"), 11)
        assertNotNull(assertIs<Outcome.Applied>(rotation).ack)

        // Still nothing that needs a contact paired in person.
        for (kind in listOf(Kinds.FAMILY_LINK_REQUEST, Kinds.GUARDIAN_CONSENT_REQUEST, Kinds.CONTACT_HELLO, Kinds.GUARDIAN_AGE_RELEASE)) {
            val refused = rx.receive(carol, from(carol, kind, "x", "{}"), 12)
            assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(refused).reason, kind)
        }
    }

    @Test
    fun `a training plan shared with the circle passes between members that never paired, while they share it`() {
        // Review H2-04 with H2-V01: the copy of the plan, a proposal to change it and the owner's answer. What each
        // of them may do is the handler's business (the right the owner gave, whose plan it is); here only the gate.
        val seen = ArrayList<String>()
        val planHandlers = listOf(Kinds.PLAN_REVISION, Kinds.PLAN_PROPOSAL, Kinds.PLAN_DECISION).associateWith { kind ->
            KindHandler { _, _, _, _ -> seen += kind; HandlerResult.Applied }
        }
        val store = CircleStore(contacts = setOf(alice), members = setOf(carol))
        val rx = Receiver(bob, store, BuiltInHandlers.all() + planHandlers, AckSink { _, _ -> })
        for (kind in planHandlers.keys) assertNotNull(assertIs<Outcome.Applied>(rx.receive(carol, from(carol, kind, "plan", "{}"), 10)).ack, kind)
        assertEquals(planHandlers.keys.toList(), seen)

        // After the member left the circle only the clean-up is taken: the removal of its copy, no new plan.
        val after = CircleStore(contacts = setOf(alice), members = emptySet(), former = setOf(carol))
        val later = Receiver(bob, after, BuiltInHandlers.all() + planHandlers, AckSink { _, _ -> })
        after.putObject(carol, "plan", "plan-1", 1, "{}")
        for (kind in planHandlers.keys) {
            val refused = later.receive(carol, from(carol, kind, "plan", "{}", version = 2), 11)
            assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(refused).reason, kind)
            assertNull(refused.ack, "a stranger gets no answer")
        }
        assertIs<Outcome.Applied>(later.receive(carol, from(carol, Kinds.PROJECTION_REMOVE, "plan", "{}", version = 3, objectId = "plan-1"), 12))
        assertEquals(3, seen.size, "nothing reached a handler after the member left")
    }

    @Test
    fun `a member that left may still say that its key changed but not what its app understands`() {
        // The removals of what it shared come from the new key afterwards; without the change they would be refused.
        val store = CircleStore(contacts = setOf(alice), members = emptySet(), former = setOf(carol))
        val rx = Receiver(bob, store, BuiltInHandlers.all() + appHandlers, AckSink { _, _ -> })

        assertIs<Outcome.Applied>(rx.receive(carol, from(carol, Kinds.IDENTITY_ROTATE, "identity", "{}"), 10))
        val capabilities = rx.receive(carol, from(carol, Kinds.CAPABILITIES, "capabilities", """{"wire":1,"kinds":["ack"]}"""), 11)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(capabilities).reason)
        assertEquals(setOf(Kinds.ACK, Kinds.PROJECTION_REMOVE, Kinds.IDENTITY_ROTATE), Kinds.circleCleanup)
    }

    @Test
    fun `what a member without a pairing may send never includes family or consent traffic`() {
        val needPairing = Kinds.circleScoped.filter { it.startsWith("guardian.") || it.startsWith("family.") || it.startsWith("contact.") }
        assertEquals(emptyList(), needPairing)
        assertTrue(Kinds.circleScoped.containsAll(Kinds.circleCleanup))
    }
}
