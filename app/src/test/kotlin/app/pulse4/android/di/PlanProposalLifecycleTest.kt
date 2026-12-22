package app.pulse4.android.di

import app.pulse4.android.R
import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.ui.PlanMessages
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import app.pulse4.training.OutgoingProposals
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanPublication
import app.pulse4.training.PlanRejection
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanService
import app.pulse4.training.ProposalRetention
import app.pulse4.training.ProposalStatus
import app.pulse4.training.SubmitResult
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Životní cyklus návrhů a kopií plánu, když se mění právo (šestý audit, nálezy 6, 22 a 23): odvolané sdílení, snížené
 * právo, odebrání z kruhu a smazaný kontakt. Telefony mají vlastní databáze a zprávy jdou skutečnou frontou a příjmem.
 */
class PlanProposalLifecycleTest {
    private val now = System.currentTimeMillis()
    private val today = LocalDate.now()
    private val plan = "plan-josef"
    private val dayMs = 24L * 3600 * 1000

    private fun PlanPhone.store() = RoomPlanStore(phone.db)
    private fun PlanPhone.outgoingIds(nowMs: Long) = collaboration.outgoing(nowMs).map { it.proposal.proposal.id }
    private fun PlanPhone.head(): PlanRevision = assertNotNull(store().head(plan))
    private fun PlanPhone.decisionRows(recipient: String) =
        phone.db.inbox().allSentNow().filter { it.recipient == recipient && it.objectKey.startsWith(PlanPublication.DECISION_KEY_PREFIX) }

    /** Vlastník s plánem o jednom tréninku, sdíleným s Evou; Eva má kopii. Vrací ID sdílení. */
    private fun shared(josef: PlanPhone, eva: PlanPhone, right: PlanRight): String {
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
        val grant = josef.sharing.shareWith(plan, setOf("eva"), right, today, now).getOrThrow()
        assertTrue(deliver(josef, eva, now).all { it is Outcome.Applied })
        return grant.id
    }

    @Test
    fun `stopping the share closes the open proposal, the author learns why and it cannot be accepted any more`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        val grantId = shared(josef, eva, PlanRight.PROPOSE)
        val proposal = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)
        assertEquals(ProposalStatus.PENDING, josef.store().proposal(proposal.id)?.second)

        josef.sharing.stop(grantId, now + 2)

        assertEquals(ProposalStatus.REJECTED, josef.store().proposal(proposal.id)?.second, "návrh člověka bez práva nesmí zůstat ke schválení")
        assertEquals(emptyList(), josef.phone.db.plans().openProposalsNow())
        assertEquals(SubmitResult.Rejected(PlanRejection.ALREADY_DECIDED), josef.decide(proposal.id, accept = true, nowMs = now + 3))
        assertEquals("2026-12-20", josef.head().workouts.single().date, "plán se po odvolání práva nezměnil")

        deliver(josef, eva, now + 3)
        val answered = eva.collaboration.outgoing().single()
        assertEquals(OutgoingStatus.REJECTED, answered.status)
        assertEquals(PlanRejection.RIGHT_WITHDRAWN.name, answered.decision?.reason)
        assertEquals(R.string.plans_status_rejected_right, PlanMessages.outgoing(answered.status, answered.decision))
        assertEquals(emptyList(), eva.collaboration.sharedPlans(), "kopie plánu je po zastavení sdílení pryč")
    }

    @Test
    fun `accepting right after the revocation, before the planner ran, is refused and closes the proposal`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        val grantId = shared(josef, eva, PlanRight.PROPOSE)
        val proposal = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)

        // Jen odvolání grantu; plánovač, který by návrh uklidil, ještě neběžel (vlastník ťukne na „Přijmout“ hned).
        assertNotNull(josef.phone.share.revoke(grantId, now + 2))
        val result = OwnPlanEditor.decide(josef.phone.db, josef.service, proposal.id, accept = true, self = "josef", nowMs = now + 2)

        assertEquals(SubmitResult.Rejected(PlanRejection.RIGHT_WITHDRAWN), result)
        assertEquals(listOf("a"), josef.head().workouts.map { it.id }, "trénink nesmazal člověk, který už plán měnit nesmí")
        assertEquals(ProposalStatus.REJECTED, josef.store().proposal(proposal.id)?.second)
        assertEquals(PlanRejection.RIGHT_WITHDRAWN, josef.store().rejections(plan)[proposal.id])
    }

    @Test
    fun `lowering the right to view only closes the collaborator's open proposals`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        val grantId = shared(josef, eva, PlanRight.EDIT)
        // Návrh ze staré verze plánu, který se dostal do konfliktu, čeká u vlastníka stejně jako čekající návrh.
        val seen = eva.plan("josef")
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now + 1, PlanOp.Replace(unit("a", "2026-12-22"))))
        val stale = eva.collaboration.propose(seen, listOf(PlanOp.Replace(unit("a", "2026-12-24"))), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)
        assertEquals(ProposalStatus.CONFLICT, josef.store().proposal(stale.id)?.second)

        josef.sharing.changeRight(grantId, plan, PlanRight.VIEW, now + 2).getOrThrow()

        assertEquals(ProposalStatus.REJECTED, josef.store().proposal(stale.id)?.second)
        deliver(josef, eva, now + 2)
        assertEquals(PlanRight.VIEW, eva.plan("josef").right)
        assertEquals(PlanRejection.RIGHT_WITHDRAWN.name, eva.collaboration.outgoing().single().decision?.reason)
    }

    @Test
    fun `plan copy still waiting in the queue is cancelled when the share stops and never reaches the viewer`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
        val grant = josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now).getOrThrow()
        val queued = josef.phone.openTo("eva").single { it.kind == Kinds.PLAN_REVISION }
        assertEquals(grant.id, queued.grantId, "kopie plánu nese grant, který ji dovoluje")
        // Zpráva jednou selhala natrvalo; „zkusit znovu“ by ji vrátilo do fronty (audit 6).
        josef.phone.outbox.onTransportResult(queued.eventId, TransportResult.Rejected("no path"), now)

        josef.sharing.stop(grant.id, now + 1)
        josef.phone.outbox.requeuePermanentFailures(now + 2)

        assertEquals(DeliveryState.CANCELLED.name, josef.phone.rowsTo("eva").single { it.eventId == queued.eventId }.state)
        assertTrue(josef.phone.openTo("eva").none { it.kind == Kinds.PLAN_REVISION }, "po odvolání nesmí kopie plánu čekat ve frontě")
        deliver(josef, eva, now + 3)
        assertEquals(emptyList(), eva.collaboration.sharedPlans())
        assertEquals(0, josef.phone.share.planAndEnqueue(now + 4))
    }

    @Test
    fun `member removed from the circle loses the queued copy and the delivered one is taken back`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva", "tom"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        val tom = PlanPhone(phones.phone("tom", "josef"))
        val circle = Group("grp", "Oddíl", "josef", "josef", setOf("josef", "eva", "tom"), 1)
        josef.phone.share.saveGroup(circle)
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
        josef.sharing.shareWithCircle(plan, "grp", PlanRight.PROPOSE, today, now).getOrThrow()
        deliver(josef, tom, now)
        assertEquals(1, tom.collaboration.sharedPlans().size)
        val proposal = tom.collaboration.propose(tom.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        deliver(tom, josef, now + 1)

        // Eva kopii ještě nedostala (čeká ve frontě), Tom ji má a čeká mu u vlastníka návrh.
        josef.phone.share.removeMemberFromGroup(circle, "eva").getOrThrow()
        josef.phone.share.removeMemberFromGroup(assertNotNull(josef.phone.share.groups()["grp"]), "tom").getOrThrow()
        josef.phone.share.flushPlanNotifications(now + 2)

        assertTrue(josef.phone.openTo("eva").none { it.kind == Kinds.PLAN_REVISION }, "odebrané člence nesmí kopie plánu zůstat ve frontě")
        deliver(josef, eva, now + 3)
        assertEquals(emptyList(), eva.collaboration.sharedPlans())
        assertEquals(ProposalStatus.REJECTED, josef.store().proposal(proposal.id)?.second, "návrh odebraného člena se nedá přijmout")
        deliver(josef, tom, now + 3)
        assertEquals(emptyList(), tom.collaboration.sharedPlans(), "Tomova kopie plánu se odebrala")
        assertEquals(PlanRejection.RIGHT_WITHDRAWN.name, tom.collaboration.outgoing().single().decision?.reason)
    }

    @Test
    fun `deleting a contact takes the plan copy back even from a share with more people and forgets the proposals both ways`() =
        SharePhones().use { phones ->
            val josef = PlanPhone(phones.phone("josef", "eva", "tom"))
            val eva = PlanPhone(phones.phone("eva", "josef"))
            val tom = PlanPhone(phones.phone("tom", "josef"))
            assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
            // Jedno sdílení pro oba: po smazání Evy se grant jen zúží, takže ho nikdo neodvolá.
            josef.sharing.shareWith(plan, setOf("eva", "tom"), PlanRight.PROPOSE, today, now).getOrThrow()
            deliver(josef, eva, now)
            deliver(josef, tom, now)
            val fromEva = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
            deliver(eva, josef, now + 1)
            josef.phone.share.flushPlanNotifications(now + 1)
            deliver(josef, eva, now + 1)
            assertTrue(josef.decisionRows("eva").isNotEmpty())
            // A Josefův návrh do Evina plánu.
            val evas = unit("e", "2026-12-25").let { it.copy(athleteId = "eva", workout = it.workout.copy(ownerId = "eva")) }
            assertIs<SubmitResult.Accepted>(eva.edit("plan-eva", now + 2, PlanOp.Add(evas)))
            eva.sharing.shareWith("plan-eva", setOf("josef"), PlanRight.PROPOSE, today, now + 2).getOrThrow()
            deliver(eva, josef, now + 2)
            josef.collaboration.propose(josef.plan("eva"), listOf(PlanOp.Remove("e")), null, now + 3).getOrThrow()
            assertEquals(1, josef.collaboration.outgoing().size)

            josef.phone.share.deleteContact("eva", now + 4).getOrThrow()

            assertNull(josef.store().proposal(fromEva.id), "návrh smazaného kontaktu nezůstává vlastníkovi ke schválení")
            assertEquals(emptyList(), josef.phone.db.plans().openProposalsNow())
            assertEquals(emptyList(), josef.collaboration.outgoing(), "vlastní návrh do plánu smazaného kontaktu mizí s ním")
            assertEquals(emptyList(), josef.decisionRows("eva"))
            assertEquals(emptyList(), josef.collaboration.sharedPlans(), "Evin plán je pryč s ostatními přijatými daty")
            val removal = josef.phone.openTo("eva").single { it.kind == Kinds.PROJECTION_REMOVE && it.objectType == PlanPublication.PLAN_OBJECT }
            assertEquals(plan, removal.objectId)
            assertTrue(josef.phone.droppedKeys.isEmpty(), "bez klíče by žádost o odebrání nešla zašifrovat")

            assertTrue(deliver(josef, eva, now + 5).all { it is Outcome.Applied })
            assertEquals(emptyList(), eva.collaboration.sharedPlans(), "Eva o kopii Josefova plánu přišla")
            assertEquals(1, tom.collaboration.sharedPlans().size, "Tom plán dál má")
            assertEquals(0, josef.phone.share.planAndEnqueue(now + 6), "odebrání je potvrzené a nic dalšího se neposílá")
        }

    @Test
    fun `answer to a proposal the author has hidden is confirmed but not stored`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        shared(josef, eva, PlanRight.PROPOSE)
        val proposal = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)
        josef.phone.share.flushPlanNotifications(now + 1)
        deliver(josef, eva, now + 1)
        assertEquals(OutgoingStatus.PENDING, eva.collaboration.outgoing().single().status)

        // Čekající návrh jde skrýt (odpověď nemusí nikdy přijít); s ním mizí i uložená odpověď.
        eva.collaboration.dismiss(proposal.id)
        assertEquals(emptyList(), eva.collaboration.outgoing())
        assertNull(eva.phone.db.inbox().received("josef", PlanPublication.DECISION_OBJECT, proposal.id))

        assertIs<SubmitResult.Accepted>(josef.decide(proposal.id, accept = true, nowMs = now + 2))
        assertTrue(deliver(josef, eva, now + 2).all { it is Outcome.Applied }, "vlastníkovi se odpověď potvrdí, aby ji neposílal znovu")
        assertNull(eva.phone.db.inbox().received("josef", PlanPublication.DECISION_OBJECT, proposal.id), "odpověď na skrytý návrh se neukládá")
        assertEquals(emptyList(), eva.collaboration.outgoing(), "skrytý návrh se nevrátil")
        assertEquals(0, eva.phone.db.plans().updateOutgoing(PlanCollaboration.rowId(proposal.id), "{}"), "úprava skrytého řádku ho nevytvoří")
        assertEquals("2026-12-21", eva.plan("josef").plan.workouts.single().date, "přijatá změna je v kopii plánu vidět")
    }

    @Test
    fun `decided proposals are deleted after the retention time together with the record of the sent answer`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        shared(josef, eva, PlanRight.PROPOSE)
        val declined = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        val open = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-23"))), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)
        assertEquals(SubmitResult.Rejected(PlanRejection.DECLINED), josef.decide(declined.id, accept = false, nowMs = now + 2))
        deliver(josef, eva, now + 2)
        assertEquals(2, josef.decisionRows("eva").size)

        val soon = now + ProposalRetention.KEEP_DECIDED_MS - 60_000
        josef.phone.share.flushPlanNotifications(soon)
        assertNotNull(josef.store().proposal(declined.id), "vyřízený návrh se drží po dobu uchování")

        val later = now + 2 + ProposalRetention.KEEP_DECIDED_MS + 60_000
        assertEquals(0, josef.phone.share.flushPlanNotifications(later), "úklid nic neposílá")
        assertNull(josef.store().proposal(declined.id))
        assertEquals(listOf(PlanPublication.decisionKey(open.id)), josef.decisionRows("eva").map { it.objectKey }, "evidence odpovědi mizí s návrhem")
        assertEquals(ProposalStatus.PENDING, josef.store().proposal(open.id)?.second, "čekající návrh se nemaže nikdy")
        assertEquals(0, josef.phone.share.planAndEnqueue(later + 1))
    }

    @Test
    fun `collaborator cannot keep more than the allowed number of open proposals at the owner`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        shared(josef, eva, PlanRight.PROPOSE)
        val seen = eva.plan("josef")
        repeat(app.pulse4.training.PlanService.MAX_OPEN_PER_AUTHOR + 1) { i ->
            eva.collaboration.propose(seen, listOf(PlanOp.Replace(unit("a", "2026-12-%02d".format(1 + i % 19)))), "n$i", now + 1).getOrThrow()
        }
        val outcomes = deliver(eva, josef, now + 1)

        assertEquals(app.pulse4.training.PlanService.MAX_OPEN_PER_AUTHOR, outcomes.count { it is Outcome.Applied })
        assertIs<Outcome.Rejected>(outcomes.last(), "limit se hlídá tam, kde návrh přijde")
        assertEquals(app.pulse4.training.PlanService.MAX_OPEN_PER_AUTHOR, josef.phone.db.plans().openProposalsNow().size)
        assertEquals(1, eva.collaboration.outgoing().count { it.status == OutgoingStatus.REFUSED }, "autor vidí, který návrh vlastník nepřijal")
    }

    /**
     * Vyřízený návrh vlastník po čase maže a příjem si doručené zprávy pamatuje půl roku. Stará zpráva s návrhem,
     * kterou někdo doručí znovu, až obojí zmizí, se proto pozná podle svého stáří, ne podle uloženého návrhu.
     */
    @Test
    fun `proposal message delivered again after its record is gone does not come back for approval`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        shared(josef, eva, PlanRight.PROPOSE)
        val declined = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        val wire = eva.phone.outbox.due(now + 1, recipient = "josef").single { it.kind == Kinds.PLAN_PROPOSAL }.wire
        deliver(eva, josef, now + 1)
        assertEquals(SubmitResult.Rejected(PlanRejection.DECLINED), josef.decide(declined.id, accept = false, nowMs = now + 2))
        deliver(josef, eva, now + 2)

        // O půl roku později: Eva poslala další návrh (záznam o posledním přijetí od kontaktu se nemaže), úklid databáze
        // zahodil záznam o přijetí první zprávy a plánovač smazal dávno vyřízený návrh.
        val later = now + DbMaintenance.RECEIPT_RETENTION_MS + dayMs
        val fresh = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-23"))), null, later - 1_000).getOrThrow()
        deliver(eva, josef, later - 1_000)
        DbMaintenance.run(josef.phone.db, later)
        josef.phone.share.flushPlanNotifications(later)
        assertNull(josef.store().proposal(declined.id))

        assertIs<Outcome.Rejected>(josef.receiver.receive("eva", wire, later), "prastará zpráva s návrhem se už nepřijímá")
        assertEquals(listOf(fresh.id), josef.phone.db.plans().openProposalsNow().map { it.id }, "zamítnutý návrh se nevrátil ke schválení")
        assertTrue(
            PlanService.MAX_PROPOSAL_AGE_MS + PlanService.MAX_PROPOSAL_AHEAD_MS < DbMaintenance.RECEIPT_RETENTION_MS,
            "návrh musí zestárnout dřív, než příjem zapomene, že jeho zprávu už viděl",
        )
    }

    @Test
    fun `author's finished proposal leaves the list a month after the answer was first seen, together with the answer`() =
        SharePhones().use { phones ->
            val josef = PlanPhone(phones.phone("josef", "eva"))
            val eva = PlanPhone(phones.phone("eva", "josef"))
            shared(josef, eva, PlanRight.PROPOSE)
            val first = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), null, now + 1).getOrThrow()
            val second = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Add(unit("b", "2026-12-24"))), null, now + 2).getOrThrow()
            deliver(eva, josef, now + 2)
            // Vlastník na první návrh odpoví až po čtyřiceti dnech; druhý nechá čekat.
            val answered = now + 40 * dayMs
            assertIs<SubmitResult.Accepted>(josef.decide(first.id, accept = true, nowMs = answered))
            deliver(josef, eva, answered)
            val seen = eva.collaboration.outgoing(answered).associateBy { it.proposal.proposal.id }
            assertEquals(OutgoingStatus.ACCEPTED, seen.getValue(first.id).status)
            assertEquals(OutgoingStatus.PENDING, seen.getValue(second.id).status)

            assertEquals(listOf(second.id, first.id), eva.outgoingIds(answered + OutgoingProposals.KEEP_FINISHED_MS - 1), "odpověď je vidět celý měsíc")
            assertEquals(listOf(second.id), eva.outgoingIds(answered + OutgoingProposals.KEEP_FINISHED_MS))
            assertNull(eva.phone.db.plans().proposal(PlanCollaboration.rowId(first.id)))
            assertNull(eva.phone.db.inbox().received("josef", PlanPublication.DECISION_OBJECT, first.id), "s návrhem mizí i uložená odpověď")

            // Návrh bez rozhodnutí se drží půl roku od vytvoření.
            assertEquals(listOf(second.id), eva.outgoingIds(now + 2 + OutgoingProposals.KEEP_UNANSWERED_MS - 1))
            assertEquals(emptyList(), eva.outgoingIds(now + 2 + OutgoingProposals.KEEP_UNANSWERED_MS))
            assertEquals(emptyList(), eva.phone.db.plans().outgoingProposalsNow())
        }

    @Test
    fun `hide finished removes every answered proposal at once and keeps the waiting ones`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        shared(josef, eva, PlanRight.PROPOSE)
        val accepted = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), null, now + 1).getOrThrow()
        val declined = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Add(unit("b", "2026-12-24"))), null, now + 2).getOrThrow()
        val waiting = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Add(unit("c", "2026-12-25"))), null, now + 3).getOrThrow()
        val unsent = eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Add(unit("d", "2026-12-26"))), null, now + 4).getOrThrow()
        // Poslední návrh zatím neodešel; ostatní vlastník dostal.
        for (item in eva.phone.outbox.due(now + 4, recipient = "josef").filter { it.objectId != unsent.id }) {
            eva.phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, now + 4)
            josef.receiver.receive("eva", item.wire, now + 4).ack?.let { eva.receiver.receive("josef", Wire.encode(it), now + 4) }
        }
        assertIs<SubmitResult.Accepted>(josef.decide(accepted.id, accept = true, nowMs = now + 5))
        assertEquals(SubmitResult.Rejected(PlanRejection.DECLINED), josef.decide(declined.id, accept = false, nowMs = now + 6))
        deliver(josef, eva, now + 6)
        assertEquals(4, eva.collaboration.outgoing(now + 7).size)

        assertEquals(2, eva.collaboration.dismissFinished(now + 7))

        assertEquals(listOf(unsent.id, waiting.id), eva.outgoingIds(now + 8))
        assertNotNull(eva.phone.db.inbox().received("josef", PlanPublication.DECISION_OBJECT, waiting.id), "odpověď „čeká“ u čekajícího návrhu zůstává")
        assertNull(eva.phone.db.inbox().received("josef", PlanPublication.DECISION_OBJECT, accepted.id))
    }

    @Test
    fun `older app that orders plan copies by revision number is not sent the same revision in every cycle`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = phones.phone("eva", "josef")
        // Příjem kopie plánu, jak ho dělala verze aplikace před A-02: řadí podle čísla revize v obsahu, ne podle obálky.
        val oldRevisionHandler = KindHandler { env, payload, store, _ ->
            val rev = Wire.json.decodeFromString(PlanRevision.serializer(), payload)
            val cur = store.objectVersion(env.author, "plan", rev.planId)
            if (cur != null && rev.revision <= cur) return@KindHandler HandlerResult.Stale
            store.putObject(env.author, "plan", rev.planId, rev.revision, payload)
            HandlerResult.Applied
        }
        val oldEva = Receiver(
            selfId = "eva",
            store = RoomReceiverStore(eva.db),
            handlers = BuiltInHandlers.all() + mapOf(Kinds.PLAN_REVISION to oldRevisionHandler),
            ackSink = AckSink { from, ack -> eva.outbox.onAck(from, ack) },
        )
        fun deliverToOld(nowMs: Long): List<Outcome> = josef.phone.outbox.due(nowMs, recipient = "eva").map { item ->
            josef.phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, nowMs)
            oldEva.receive("josef", item.wire, nowMs).also { it.ack?.let { ack -> josef.receiver.receive("eva", Wire.encode(ack), nowMs) } }
        }
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
        val grant = josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now).getOrThrow()
        assertTrue(deliverToOld(now).single() is Outcome.Applied)

        // Jiné právo, stejná revize plánu: starší aplikace odpoví „mám novější“, ať je verze obálky jakákoli.
        josef.sharing.changeRight(grant.id, plan, PlanRight.COPY, now + 1_000).getOrThrow()
        var sent = 0
        val minuteMs = 60_000L
        for (cycle in 1..30) {
            val at = now + 1_000 + cycle * minuteMs
            sent += deliverToOld(at).size
            josef.phone.share.planAndEnqueue(at + 1)
        }
        assertTrue(sent <= 2, "stejná revize odešla $sent× místo nejvýš dvakrát (původní verze a jeden pokus s verzí podle hodin)")

        // Nová revize plánu starší aplikaci dorazí.
        val later = now + 40 * minuteMs
        assertIs<SubmitResult.Accepted>(josef.edit(plan, later, PlanOp.Replace(unit("a", "2026-12-22"))))
        assertTrue(deliverToOld(later).single() is Outcome.Applied)
        val stored = assertNotNull(eva.db.inbox().received("josef", "plan", plan))
        assertEquals("2026-12-22", Wire.json.decodeFromString(PlanRevision.serializer(), stored.payload).workouts.single().date)
        assertEquals(0, josef.phone.share.planAndEnqueue(later + 1))
    }
}
