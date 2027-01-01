package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.RecordingPoster
import app.pulse4.android.notify.withBuiltInSources
import app.pulse4.android.notify.withPlanProposals
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Group
import app.pulse4.sync.ContactServer
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.PlanOp
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import app.pulse4.ui.RequestSender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * H2-03 at the integration of batch 2: the requests and notices the other areas brought are announced by the system
 * notifier. Circle invitations a phone cannot verify (sixth audit 2), a member's claim to a circle (B-13), members
 * added to a child's circle (B-08), a sharing that waits for the owner's word about a member reached through an
 * admin (H2-V01), and proposals to the own training plan (H2-04). Real devices of [ConsentWorld] with the production
 * sources; only the Android notification is recorded.
 */
class RequestNotificationSourcesTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private inner class Notes(val party: Party) {
        val poster = RecordingPoster()
        var clock = now
        private val pairing = ContactPairingService(
            contactDao = { party.db.contacts() }, settings = party.settings, outbox = party.outbox,
            self = { PairingSelf(party.id, party.pubB64, party.name) }, registerKey = { it }, unregisterKey = {},
        )
        val servers = ContactServerService({ party.db }, party.settings, party.outbox, { party.id }, {}, { _, _, _, _ -> false })
        val notifier = IncomingRequestNotifier(party.settings, poster)
            .withBuiltInSources(pairing, servers, null, party.db, party.share, selfId = { party.id }, nowMs = { clock })
            .withPlanProposals(party.db, party.settings)

        fun sync(at: Long = clock): Notes = apply {
            clock = at
            notifier.reconcile()
        }

        fun visible(kind: RequestKind): List<IncomingRequest> = poster.visible.values.filter { it.kind == kind }
    }

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    @Test
    fun `an invitation the phone cannot verify is announced with the circle's name and goes when it is answered`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        alice.knows(bob, carol); bob.knows(alice); carol.knows(alice)
        // A circle from before the signed history: an adult is asked before the phone takes it.
        val g = Group("c1", "Fotbal", alice.id, alice.id, setOf(alice.id, bob.id, carol.id), 1L, admins = setOf(alice.id))
        alice.share.saveAndBroadcastGroup(g)
        deliver(alice, bob, now); deliver(alice, carol, now)
        val bobNotes = Notes(bob).sync()
        val invitation = bob.share.circleInvitations().single()
        val shown = bobNotes.visible(RequestKind.CIRCLE_INVITATION).single()
        assertEquals(invitation.id, shown.key)
        assertEquals("alice" to "Fotbal", shown.from to shown.subject)
        assertEquals("groups", shown.kind.route, "the invitation is answered on the circles screen")

        bob.share.acceptCircleInvitation(invitation.id, now + 1).getOrThrow()
        assertTrue(bobNotes.sync().visible(RequestKind.CIRCLE_INVITATION).isEmpty(), "an accepted invitation asks for nothing")

        val carolNotes = Notes(carol).sync()
        assertEquals(1, carolNotes.visible(RequestKind.CIRCLE_INVITATION).size)
        assertTrue(carol.share.declineCircleInvitation(carol.share.circleInvitations().single().id, now + 2))
        assertTrue(carolNotes.sync().visible(RequestKind.CIRCLE_INVITATION).isEmpty())
        // The admin's phone repeats the circle: a declined invitation is not announced again.
        alice.share.planAndEnqueue(now + 3)
        deliver(alice, carol, now + 3)
        assertEquals(1, carolNotes.sync().poster.posted.count { it.startsWith("CIRCLE_INVITATION:") })
    }

    @Test
    fun `a contact's offer of another server is announced until it is answered`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4)
        bob.knows(alice)
        val notes = Notes(bob)
        fun offer(ref: Long) = MessageBuilder(alice.id).build(
            bob.id, Kinds.CONTACT_SERVER, ContactServer.OBJECT_TYPE, ContactServer.OBJECT_ID, ref,
            ContactServer(ContactServer.Step.OFFER, "new.example.org:4965", ref).encode(), nowMs = now,
        ).let { notes.servers.handlers().getValue(Kinds.CONTACT_SERVER).handle(it.envelope, it.payload, RoomReceiverStore(bob.db), now) }
        offer(5)
        notes.servers.afterReceive(now)
        assertEquals("alice", notes.sync().visible(RequestKind.CONTACT_SERVER).single().from)
        notes.servers.dismiss(alice.id, now)
        assertTrue(notes.sync().visible(RequestKind.CONTACT_SERVER).isEmpty())
    }

    @Test
    fun `a circle founded with a signed history is taken without a question and without a notification`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4)
        alice.knows(bob); bob.knows(alice)
        val circle = alice.share.newCircle("Běh", setOf(bob.id))
        alice.share.saveAndBroadcastGroup(circle)
        assertTrue(deliver(alice, bob, now).any { it is Outcome.Applied })
        assertEquals(circle.id, bob.group(circle.id)?.id)
        assertTrue(Notes(bob).sync().visible(RequestKind.CIRCLE_INVITATION).isEmpty())
    }

    @Test
    fun `an admin is told that a member claims the circle, and only an admin who can still keep it`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        listOf(alice, bob, carol).forEach { p -> p.knows(*listOf(alice, bob, carol).filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", alice.id, alice.id, setOf(alice.id, bob.id, carol.id), 1L, admins = setOf(alice.id))
        alice.share.saveAndBroadcastGroup(g)
        settle(now, alice, bob, carol)
        val aliceNotes = Notes(alice).sync()
        val bobNotes = Notes(bob).sync()
        val carolNotes = Notes(carol).sync()
        assertTrue(aliceNotes.visible(RequestKind.ADMIN_CLAIM).isEmpty())

        // A month without a word from alice: bob claims the circle. Alice's phone comes back and takes the claim.
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, alice, bob, carol)
        val claim = alice.group("c1")!!.adminClaim!!
        val shown = aliceNotes.sync(later).visible(RequestKind.ADMIN_CLAIM).single()
        assertEquals("c1@${claim.claimedAtMs}", shown.key)
        assertEquals("bob" to "Fotbal", shown.from to shown.subject)
        assertTrue(bobNotes.sync(later).visible(RequestKind.ADMIN_CLAIM).isEmpty(), "the claimant knows about its own claim")
        assertTrue(carolNotes.sync(later).visible(RequestKind.ADMIN_CLAIM).isEmpty(), "a plain member has no role to keep")

        // Alice keeps the role: the claim is over and so is its notification.
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        assertTrue(aliceNotes.sync(later + day).visible(RequestKind.ADMIN_CLAIM).isEmpty())
        assertEquals(1, aliceNotes.poster.posted.count { it.startsWith("ADMIN_CLAIM:") })
    }

    /** Tenth audit, follow-up to 6 and 7: the phone of an admin that is there answers the claim, and the claim ends by itself. */
    @Test
    fun `an admin whose phone is there is told of the claim until it ends by itself, without doing anything`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        listOf(alice, bob, carol).forEach { p -> p.knows(*listOf(alice, bob, carol).filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", alice.id, alice.id, setOf(alice.id, bob.id, carol.id), 1L, admins = setOf(alice.id))
        alice.share.saveAndBroadcastGroup(g)
        settle(now, alice, bob, carol)
        // alice's phone is on every day, as the transport notes it after an exchange
        for (d in 0..60) app.pulse4.android.data.OwnPresence.note(alice.db, now + d * day)
        val aliceNotes = Notes(alice).sync()
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, alice, bob, carol)
        assertEquals(1, aliceNotes.sync(later).visible(RequestKind.ADMIN_CLAIM).size, "she is told that bob claims the circle")
        assertEquals(1, aliceNotes.sync(later + 13 * day).visible(RequestKind.ADMIN_CLAIM).size, "for the two weeks the others wait")
        // It used to stay until she tapped "keep", and her phone followed a takeover that came meanwhile.
        assertTrue(aliceNotes.sync(later + 14 * day + 1).visible(RequestKind.ADMIN_CLAIM).isEmpty(), "then the claim is over, and so is its notification")
        assertEquals(1, aliceNotes.poster.posted.count { it.startsWith("ADMIN_CLAIM:") })
    }

    @Test
    fun `a guardian is told who joined the child's circle, again when more join, until the guardian has seen it`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val m = Party("m", 4); val n = Party("n", 5); val p = Party("p", 6)
        link(child, guardian); child.knows(admin, m, n)
        val v1 = joinApproved(child, guardian, admin, setOf(m.id))
        val notes = Notes(guardian).sync()
        assertTrue(notes.visible(RequestKind.CHILD_CIRCLE_MEMBERS).isEmpty(), "the guardian saw the members when approving")

        val v2 = v1.copy(members = v1.members + n.id, version = 2)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        deliver(child, guardian, now + 11)
        val first = notes.sync(now + 11).visible(RequestKind.CHILD_CIRCLE_MEMBERS).single()
        assertEquals("child" to "Fotbal", first.from to first.subject)
        assertEquals("settings/5", first.kind.route, "the notice is shown next to the child's approvals in Settings, Family")

        // More members before the guardian looked: one card lists them all, and the guardian is alerted again.
        val v3 = v2.copy(members = v2.members + p.id, version = 3)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 12))
        deliver(child, guardian, now + 13)
        val second = notes.sync(now + 13).visible(RequestKind.CHILD_CIRCLE_MEMBERS).single()
        assertTrue(second.tag != first.tag, "a later notice is a new one")
        assertEquals(listOf(first.tag, second.tag), notes.poster.alerted.filter { it.startsWith("CHILD_CIRCLE_MEMBERS:") })

        guardian.share.guardianNotices.dismiss(guardian.share.guardianNotices.notices(child.id).single().id)
        assertTrue(notes.sync(now + 14).visible(RequestKind.CHILD_CIRCLE_MEMBERS).isEmpty())
    }

    @Test
    fun `a claim of a member this admin never paired with is announced under a name marked as passed on (ninth audit, 11)`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val dave = adult("dave", 6)
        // Bob and Dave paired with Alice only; Alice's updates pass their keys on.
        alice.knows(bob, dave); bob.knows(alice); dave.knows(alice)
        val circle = alice.share.newCircle("Fotbal", setOf(bob.id, dave.id))
        alice.share.saveAndBroadcastGroup(circle)
        settle(now, alice, bob, dave)
        alice.share.promoteCircleAdmin(circle.id, dave.id).getOrThrow()
        settle(now + 1, alice, bob, dave)
        assertTrue(bob.id in dave.share.circleKeys.byIdentity(), "precondition: the admin passed Bob's key on to Dave")
        assertTrue(dave.db.contacts().get(bob.id) == null, "precondition: Dave never paired with Bob")
        val daveNotes = Notes(dave).sync()

        val later = now + 31 * day
        bob.share.succession.claim(circle.id, bob.id, later).getOrThrow()
        settle(later, alice, bob, dave)
        val shown = daveNotes.sync(later).visible(RequestKind.ADMIN_CLAIM).single()
        // Bob chose the name "bob" himself when he paired with Alice; on Dave's phone it could be anybody's name.
        assertEquals("bob" to true, shown.from to shown.fromCircleMember)
        // Alice paired with Bob: for her it is her own contact's name.
        val forAlice = Notes(alice).sync(later).visible(RequestKind.ADMIN_CLAIM).single()
        assertEquals("bob" to false, forAlice.from to forAlice.fromCircleMember)
    }

    @Test
    fun `sharing to a circle waits for the owner's word about a member reached only through the admin`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5); val dan = adult("dan", 6)
        // Bob, Carol and Dan paired with the admin only.
        alice.knows(bob, carol, dan); bob.knows(alice); carol.knows(alice); dan.knows(alice)
        val circle = alice.share.newCircle("Běh", setOf(bob.id))
        alice.share.saveAndBroadcastGroup(circle)
        settle(now, alice, bob)
        bob.share.saveGrantWithPolicy(grant(bob, "g-run", recipients = setOf(alice.id), groupId = circle.id)).getOrThrow()
        val notes = Notes(bob).sync()
        assertTrue(notes.visible(RequestKind.CIRCLE_MEMBER).isEmpty())

        // The admin adds Carol and passes her key on: Bob can reach her, so his sharing asks about her.
        alice.share.addMemberToGroup(circle.id, carol.id).getOrThrow()
        settle(now + 1, alice, bob, carol)
        assertTrue(carol.id in bob.share.circleKeys.byIdentity(), "precondition: the admin passed Carol's key on")
        assertTrue(bob.db.contacts().get(carol.id) == null, "precondition: Bob never paired with Carol")
        val shown = notes.sync(now + 1).visible(RequestKind.CIRCLE_MEMBER).single()
        assertEquals("g-run:${carol.id}", shown.key)
        // Ninth audit (11): named as she paired with the admin, and marked so: Bob never gave her that name.
        assertEquals(listOf(RequestSender("carol", circleMember = true)), shown.senders)
        assertEquals(null to "Běh", shown.from to shown.subject)

        // A member nobody gave Bob a key for cannot get anything yet: Bob is not asked about it.
        val withStranger = bob.group(circle.id)!!
        assertTrue(dan.id !in withStranger.members)
        bob.db.grants().upsertGroup(
            app.pulse4.android.data.GroupRow(
                circle.id, withStranger.version,
                Wire.json.encodeToString(Group.serializer(), withStranger.copy(members = withStranger.members + dan.id)),
            ),
        )
        assertEquals(listOf("g-run:${carol.id}"), notes.sync(now + 2).visible(RequestKind.CIRCLE_MEMBER).map { it.key })

        // Bob confirms Carol: nothing waits any more.
        val current = bob.share.grants().single { it.id == "g-run" }
        bob.share.saveGrantWithPolicy(current.copy(recipients = current.recipients + carol.id)).getOrThrow()
        assertTrue(notes.sync(now + 3).visible(RequestKind.CIRCLE_MEMBER).isEmpty())
    }

    @Test
    fun `a proposal to the own plan is announced under its author's name and goes once it is decided`() {
        val owner = adult("owner", 3); val eva = adult("eva", 4)
        owner.knows(eva)
        owner.settings.put(Settings.KEY_OWN_PLAN_ID, "p1")
        fun row(id: String, planId: String, status: String) = ProposalRow(
            id, planId, status,
            Wire.json.encodeToString(ChangeProposal.serializer(), ChangeProposal(id, planId, 1, eva.id, listOf(PlanOp.Remove("sw1")), 0)),
        )
        owner.db.plans().putProposal(row("c1", "p1", "PENDING"))
        owner.db.plans().putProposal(row("c2", "p2", "PENDING"))
        owner.db.plans().putProposal(ProposalRow("out:c3", "p9", PlanCollaboration.OUTGOING, "{}"))
        val notes = Notes(owner).sync()
        val shown = notes.visible(RequestKind.PLAN_PROPOSAL).single()
        assertEquals("c1" to "eva", shown.key to shown.from)
        assertEquals(null, shown.subject, "a plan has no name")
        assertEquals("training", shown.kind.route)

        owner.db.plans().putProposal(row("c1", "p1", "ACCEPTED"))
        assertTrue(notes.sync().visible(RequestKind.PLAN_PROPOSAL).isEmpty())
        assertEquals(listOf("PLAN_PROPOSAL:c1"), notes.poster.posted)
    }

    @Test
    fun `a proposal from a circle member the owner never paired with is announced as a circle member's, under the name the admin passed on`() {
        val owner = adult("owner", 3); val eva = adult("eva", 4); val ivo = adult("ivo", 5); val nobody = adult("nobody", 6)
        // A plan shared with a circle reaches members only the admin paired with, and they may propose (H2-V01).
        owner.settings.put(
            CircleMemberKeys.KEY,
            CircleMemberKeys.encode(
                listOf(
                    CircleMemberKey(eva.id, eva.pubB64, "Eva", vouchedBy = "admin", circleId = "c1"),
                    CircleMemberKey(ivo.id, ivo.pubB64, "", vouchedBy = "admin", circleId = "c1"),
                ),
            ),
        )
        owner.settings.put(Settings.KEY_OWN_PLAN_ID, "p1")
        fun propose(id: String, author: Party) = owner.db.plans().putProposal(
            ProposalRow(id, "p1", "PENDING", Wire.json.encodeToString(ChangeProposal.serializer(), ChangeProposal(id, "p1", 1, author.id, listOf(PlanOp.Remove("sw1")), 0))),
        )
        propose("c1", eva); propose("c2", ivo); propose("c3", nobody)
        val notes = Notes(owner).sync()
        val shown = notes.visible(RequestKind.PLAN_PROPOSAL).associateBy { it.key }
        assertEquals("Eva" to true, shown.getValue("c1").let { it.from to it.fromCircleMember }, "the name the admin passed on, marked as such")
        assertEquals(null to true, shown.getValue("c2").let { it.from to it.fromCircleMember }, "a member without a name is still a circle member")
        assertEquals(null to false, shown.getValue("c3").let { it.from to it.fromCircleMember }, "an identity the phone does not know at all")

        // Once the owner pairs with her she is a contact, under the name the owner has for her.
        owner.knows(eva)
        propose("c4", eva)
        assertEquals("eva" to false, notes.sync().visible(RequestKind.PLAN_PROPOSAL).single { it.key == "c4" }.let { it.from to it.fromCircleMember })
    }

    @Test
    fun `the share service says that plan requests may have changed after every flush of the plan messages`() {
        var told = 0
        val db = Party("solo", 9).db
        val settings = Settings(db)
        val share = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = app.pulse4.sync.OutboxManager(app.pulse4.android.data.RoomOutboxStore(db)),
            sentLedger = app.pulse4.android.data.RoomSentLedger(db),
            recordSent = { _, _, _, _ -> },
            selfIdProvider = { "self" },
            onPlanRequestsChanged = { told++ },
        )
        share.flushPlanNotifications(now)
        share.flushPlanNotifications(now + 1)
        assertEquals(2, told, "the notifier is asked to compare after each flush (exchange loop, worker, the owner's decision)")
    }
}
