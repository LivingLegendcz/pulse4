package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.sharing.AgeProfile
import app.pulse4.sync.AckSink
import app.pulse4.sync.Introduction
import app.pulse4.sync.Introduction.Step
import app.pulse4.sync.Kinds
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingPayload
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Alice introduces Bob and Carol to each other, over real databases, outbox and receiver. */
class IntroductionServiceTest {
    private val phones = SharePhones()
    private val t = System.currentTimeMillis()
    private var clock = t

    @AfterTest
    fun tearDown() = phones.close()

    private fun pub(name: String) = Base64.getEncoder().encodeToString(name.toByteArray().copyOf(64))

    private inner class Side(val phone: SharePhone) {
        var adult = true
        var children = emptySet<String>()
        var outdated = emptySet<String>()
        val sentTo = ArrayList<Pair<String, Introduction>>()
        val service = IntroductionService(
            { phone.db }, phone.settings, phone.outbox, { phone.self }, { adult }, { children }, { if (it in outdated) false else null },
            { Pairing.encode(PairingPayload(pub(phone.self), phone.self, relay = "${phone.self}.example.org:4242")) },
            { pub, name, _ ->
                val id = String(Base64.getDecoder().decode(pub)).trimEnd('\u0000')
                phone.db.contacts().upsert(ContactRow(id, name, pub, Pairing.fingerprint(pub), -clock))
                PairingOutcome.Saved(id, name)
            },
            { error("nothing can be scheduled right now") },
        )
        private val receiver = Receiver(phone.self, RoomReceiverStore(phone.db), service.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) })

        fun knows(vararg names: String) = apply {
            names.forEach { phone.db.contacts().upsert(ContactRow(it, it, pub(it), Pairing.fingerprint(pub(it)), 1)) }
        }

        fun mail(vararg others: Side) {
            clock++
            for (other in others) {
                for (item in phone.outbox.due(clock, recipient = other.phone.self)) {
                    sentTo += other.phone.self to assertNotNull(Introduction.parse(assertNotNull(Wire.decode(item.wire)).payload))
                    phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, clock)
                    other.receiver.receive(phone.self, item.wire, clock)
                    other.service.maintain(clock)
                }
            }
        }

        /** What a changed app of this phone could send. */
        fun forge(other: Side, message: Introduction) {
            clock++
            val wire = app.pulse4.sync.MessageBuilder(phone.self).build(
                recipient = other.phone.self, kind = Kinds.CONTACT_INTRODUCTION, objectType = Introduction.OBJECT_TYPE, objectId = message.ref,
                objectVersion = clock, payload = message.encode(), nowMs = clock, expiresAtMs = clock + 1000,
            )
            other.receiver.receive(phone.self, Wire.encode(wire), clock)
            other.service.maintain(clock)
        }

        fun contact(name: String) = phone.db.contacts().get(name)
        val state get() = service.state.value
    }

    private val alice = Side(phones.phone("alice")).knows("bob", "carol")
    private val bob = Side(phones.phone("bob")).knows("alice")
    private val carol = Side(phones.phone("carol")).knows("alice")

    private fun asked(): String {
        assertTrue(alice.service.start("bob", "carol", clock))
        alice.mail(bob, carol)
        return alice.state.mine.single().ref
    }

    @Test
    fun `both get each other only after both agreed and the contact waits for the check code`() {
        val ref = asked()
        assertEquals(listOf("carol", "bob"), listOf(bob, carol).map { it.state.waiting.single().name })
        assertTrue(alice.sentTo.all { it.second.step == Step.ASK && it.second.code == null }, "the question carries only a name")
        assertFalse(alice.service.start("carol", "bob", clock), "one question at a time")

        bob.service.agree(ref, clock)
        bob.mail(alice)
        alice.mail(bob, carol)
        assertEquals(2, alice.sentTo.size, "one consent moves nothing")
        assertNull(bob.contact("carol"))

        carol.service.agree(ref, clock)
        carol.mail(alice)
        assertTrue(alice.state.mine.single().run { done && codes.isEmpty() })
        alice.mail(bob, carol)
        for ((side, other) in listOf(bob to "carol", carol to "bob")) {
            val row = assertNotNull(side.contact(other))
            assertEquals(pub(other), row.publicKeyB64)
            assertTrue(row.unchecked)
            assertEquals(IntroductionService.Origin("alice", "$other.example.org:4242"), side.state.origins[other])
            assertTrue(side.state.asked.isEmpty())
        }
        assertTrue(bob.service.introducible(bob.phone.db.contacts().allNow()).none { it.identity == "carol" }, "an unchecked contact is not passed on")

        bob.service.confirm("carol", clock)
        assertFalse(assertNotNull(bob.contact("carol")).unchecked)
        bob.service.maintain(clock)
        assertEquals("carol.example.org:4242", bob.state.origins["carol"]?.run { relay.takeIf { checked } }, "her server is still to be sorted out")
        bob.phone.db.contacts().delete("carol")
        bob.service.maintain(clock)
        assertTrue(bob.state.origins.isEmpty())
    }

    @Test
    fun `a refusal is told to nobody and cannot be asked around`() {
        val ref = asked()
        bob.service.decline(ref)
        carol.service.agree(ref, clock)
        bob.mail(alice)
        carol.mail(alice)
        assertTrue(bob.sentTo.isEmpty())
        assertFalse(alice.state.mine.single().done)

        alice.service.cancel(ref, clock)
        alice.mail(bob, carol)
        assertTrue(carol.state.asked.isEmpty())
        val again = asked()
        assertTrue(bob.state.waiting.isEmpty(), "Bob is not asked about the same person again")
        assertEquals(again, carol.state.waiting.single().ref)

        clock += Introduction.TTL_MS
        listOf(alice, bob, carol).forEach { it.service.maintain(clock) }
        assertEquals(listOf(IntroductionService.State(), IntroductionService.State(), IntroductionService.State()), listOf(alice, bob, carol).map { it.state })
    }

    @Test
    fun `a child's phone stays silent and children and old versions are not offered`() {
        bob.adult = false
        val ref = asked()
        assertEquals(IntroductionService.State(), bob.state)
        assertTrue(bob.phone.db.outbox().openRows().none { it.kind == Kinds.CONTACT_INTRODUCTION })
        assertFalse(bob.service.start("alice", "carol", clock))
        alice.service.cancel(ref, clock)

        alice.children = setOf("bob")
        assertEquals(listOf("carol"), alice.service.introducible(alice.phone.db.contacts().allNow()).map { it.identity })
        assertFalse(alice.service.start("bob", "carol", clock))
        alice.children = emptySet()
        alice.outdated = setOf("carol")
        assertFalse(alice.service.start("bob", "carol", clock))
    }

    @Test
    fun `nobody gets in without consent or with a foreign key`() {
        val ref = asked()
        val card = { name: String -> Introduction(Step.CARD, ref, code = Pairing.encode(PairingPayload(pub(name), "carol"))) }
        alice.forge(bob, card("mallory"))
        assertNull(bob.contact("mallory"), "Bob has not agreed yet")

        carol.forge(alice, Introduction(Step.AGREE, ref, code = Pairing.encode(PairingPayload(pub("mallory"), "carol"))))
        assertTrue(alice.state.mine.single().codes.isEmpty(), "a contact can only pass on its own key")

        bob.service.agree(ref, clock)
        carol.knows("bob")
        bob.knows("carol")
        carol.forge(bob, card("mallory"))
        assertNull(bob.contact("mallory"), "only the one who asked can deliver the contact")

        // The introducer herself can cheat; the contact then never counts as checked.
        alice.forge(bob, card("mallory"))
        assertTrue(assertNotNull(bob.contact("mallory")).unchecked)
    }

    @Test
    fun `a known contact is left as it was and an unchecked one does not become family`() {
        val ref = asked()
        bob.service.agree(ref, clock)
        bob.knows("carol")
        alice.forge(bob, Introduction(Step.CARD, ref, code = Pairing.encode(PairingPayload(pub("carol"), "x"))))
        assertEquals("carol" to 1L, assertNotNull(bob.contact("carol")).run { displayName to verifiedAtMs })
        assertTrue(bob.state.asked.isEmpty())

        val stranger = ContactRow("dave", "dave", pub("dave"), "FP", -t).also { bob.phone.db.contacts().upsert(it) }
        val share = bob.phone.share
        assertEquals(UNCHECKED_CONTACT, runCatching { share.sendFamilyLinkRequest("dave", AgeProfile.ADULT) }.exceptionOrNull()?.message)
        assertEquals(UNCHECKED_CONTACT, share.sendChildFamilyLinkRequest(stranger, t).exceptionOrNull()?.message)
        assertEquals(UNCHECKED_CONTACT, share.requestGuardianAdd(stranger, t).exceptionOrNull()?.message)
        assertTrue(share.familyLinks().isEmpty())
    }

    @Test
    fun `answers survive a restart and follow a contact to a new identity`() {
        val ref = asked()
        bob.service.agree(ref, clock)
        val again = Side(phones.restarted(bob.phone))
        assertEquals(IntroductionService.Answer.AGREED, again.state.asked.single().answer)

        val raw = assertNotNull(bob.phone.settings.getRaw(IntroductionService.KEY))
        val moved = assertNotNull(IntroductionService.remap(raw, "alice", "alice2", own = false))
        assertEquals("alice2", Wire.json.decodeFromString<IntroductionService.State>(moved).asked.single().by)
        val hers = alice.phone.settings.getRaw(IntroductionService.KEY)
        assertTrue(Wire.json.decodeFromString<IntroductionService.State>(assertNotNull(IntroductionService.remap(hers, "bob", "b2", own = false))).mine.isEmpty())
        assertTrue(Wire.json.decodeFromString<IntroductionService.State>(assertNotNull(IntroductionService.remap(raw, "bob", "b2", own = true))).asked.isEmpty())
        assertNull(IntroductionService.remap(raw, "nobody", "other", own = false))
    }
}
