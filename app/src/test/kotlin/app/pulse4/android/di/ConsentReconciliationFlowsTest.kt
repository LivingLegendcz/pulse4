package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sync.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Both phones agree on what happened to a request: a withdrawn or replaced request leaves the guardian's inbox, a
 * decision that came too late is shown as not used, a revocation ends the permission whatever version the guardian
 * knew, a second parent is never left waiting for a request nobody sent, and a clock that runs ahead does not
 * silence the child.
 */
class ConsentReconciliationFlowsTest : ConsentWorld() {
    private val day = 24L * 3600 * 1000

    private fun twoParentsAsked(child: Party, mom: Party, dad: Party): Pair<String, String> {
        child.knows(mom, dad); mom.knows(child); dad.knows(child)
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        val lm = child.share.sendChildFamilyLinkRequest(mom.contact(), now).getOrThrow()
        val ld = child.share.sendChildFamilyLinkRequest(dad.contact(), now).getOrThrow()
        deliver(child, mom, now + 1); deliver(child, dad, now + 1)
        assertNotNull(mom.share.respondFamilyLink(lm.id, true, now + 2))
        assertNotNull(dad.share.respondFamilyLink(ld.id, true, now + 2))
        deliver(mom, child, now + 3); deliver(dad, child, now + 4)
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
        return lm.id to ld.id
    }

    @Test
    fun `two parents asked at once - the first is asked to approve the second, who then becomes a guardian`() {
        val child = Party("child", 1); val mom = Party("mom", 2); val dad = Party("dad", 3)
        twoParentsAsked(child, mom, dad)
        deliver(child, mom, now + 6)
        val ask = mom.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.GUARDIAN_ADD }
        assertEquals(dad.id, ask.subjectId)
        assertTrue(mom.share.decideConsent(ask.requestId, true, now + 7).isSuccess)
        deliver(mom, child, now + 8)
        assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `a request to the existing guardian that expired is made again by itself, a rejected one is not`() {
        val child = Party("child", 1); val mom = Party("mom", 2); val dad = Party("dad", 3)
        twoParentsAsked(child, mom, dad)
        fun adds() = child.share.consent.items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.GUARDIAN_ADD }
        val first = adds().single()
        child.share.consent.maintenance(child.id, first.expiresAtMs + 1)
        assertEquals(ConsentStatus.EXPIRED, adds().single { it.requestId == first.requestId }.status)
        val second = adds().single { it.status == ConsentStatus.PENDING }
        deliver(child, mom, first.expiresAtMs + 2)
        assertTrue(mom.share.decideConsent(second.requestId, false, first.expiresAtMs + 3).isSuccess)
        deliver(mom, child, first.expiresAtMs + 4)
        child.share.consent.maintenance(child.id, first.expiresAtMs + 5)
        assertTrue(adds().none { it.status == ConsentStatus.PENDING }, "a refusal is not answered with the same request again")
        // "Požádat znovu" still works
        assertTrue(child.share.requestGuardianAdd(dad.contact(), first.expiresAtMs + 6).isSuccess)
    }

    @Test
    fun `the child's cancel of a link it never verified is taken by the parent who had accepted it`() {
        val child = Party("child", 1); val mom = Party("mom", 2); val dad = Party("dad", 3)
        val (_, ld) = twoParentsAsked(child, mom, dad)
        assertTrue(child.share.revokeFamilyLink(ld, now + 10).isSuccess)
        assertTrue(deliver(child, dad, now + 11).all { it is Outcome.Applied })
        assertEquals(FamilyLinkStatus.REVOKED, dad.share.familyLinks().single { it.id == ld }.status)
    }

    @Test
    fun `a verified guardian link is still not removable by the child's message`() {
        val child = Party("child", 1); val mom = Party("mom", 2)
        val l = link(child, mom)
        val forged = child.share.familyLinks().single { it.id == l.id }.copy(status = FamilyLinkStatus.REVOKED, verifiedAtMs = null)
        requestApproval(child, grant(child, "g1"))
        deliver(child, mom, now + 5)
        val msg = app.pulse4.sync.MessageBuilder(child.id).build(
            mom.id, app.pulse4.sync.Kinds.FAMILY_LINK_REVOKE, "family_link", forged.id, forged.version + 1,
            app.pulse4.sync.Wire.json.encodeToString(app.pulse4.sharing.FamilyLink.serializer(), forged.copy(version = forged.version + 1)), now + 6,
        )
        assertTrue(mom.receiver.receive(child.id, app.pulse4.sync.Wire.encode(msg), now + 6) is Outcome.Rejected)
        assertEquals(FamilyLinkStatus.VERIFIED, mom.share.familyLinks().single { it.id == l.id }.status)
    }

    @Test
    fun `an adult who accepts a parent's link asks at once for approval of what it already shares`() {
        val kid = Party("kid", 1); val parent = Party("parent", 2); val friend = Party("friend", 3)
        kid.knows(parent, friend); parent.knows(kid)
        assertTrue(kid.share.declareAge(AgeState.ADULT, now)); assertTrue(parent.share.declareAge(AgeState.ADULT, now))
        kid.share.saveGrantWithPolicy(grant(kid, "g1")).getOrThrow()
        kid.share.saveAndBroadcastGroup(Group("mine", "Parta", kid.id, kid.id, setOf(kid.id, friend.id), 1L))
        val l = parent.share.sendFamilyLinkRequest(kid.id, AgeProfile.MINOR, now + 2)
        deliver(parent, kid, now + 3)
        assertNotNull(kid.share.respondFamilyLink(l.id, true, now + 4))
        assertEquals(AgeState.MINOR, kid.share.ageState())
        val asked = kid.share.consent.items(ConsentRole.CHILD_OUT).filter { it.status == ConsentStatus.PENDING }
        assertEquals(setOf(ConsentSubject.SHARE_GRANT to "g1", ConsentSubject.CIRCLE_MEMBERSHIP to "mine"), asked.map { it.subject to it.subjectId }.toSet())
        approveAll(kid, parent, now + 5)
        assertEquals(listOf("g1"), kid.share.effectiveGrants(now + 10).map { it.id })
        assertEquals(ConsentUiState.APPROVED, kid.share.consent.circleStates(listOf("mine"), kid.id, now + 10)["mine"])
    }

    @Test
    fun `a withdrawn request leaves the guardian's inbox`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        deliver(child, guardian, now + 1)
        val reqId = child.share.consent.items(ConsentRole.CHILD_OUT).single { it.subject == ConsentSubject.SHARE_GRANT }.requestId
        assertTrue(child.share.consent.withdrawRequest(reqId))
        deliver(child, guardian, now + 2)
        assertTrue(guardian.share.pendingGuardianInboxNow().isEmpty())
        assertTrue(guardian.share.decideConsent(reqId, true, now + 3).isFailure)
        assertEquals(ConsentStatus.SUPERSEDED, guardian.share.consent.item(reqId)!!.status)
    }

    @Test
    fun `an approval that crosses the withdrawal is corrected on the guardian's phone`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        deliver(child, guardian, now + 1)
        val reqId = child.share.consent.items(ConsentRole.CHILD_OUT).single { it.subject == ConsentSubject.SHARE_GRANT }.requestId
        // the guardian approves before the withdrawal arrives
        assertTrue(guardian.share.decideConsent(reqId, true, now + 2).isSuccess)
        assertTrue(child.share.consent.withdrawRequest(reqId))
        deliver(guardian, child, now + 3)
        deliver(child, guardian, now + 4)
        assertEquals(ConsentStatus.SUPERSEDED, guardian.share.consent.item(reqId)!!.status)
        assertFalse(child.share.effectiveGrants(now + 5).any { it.id == "g1" })
    }

    @Test
    fun `a decision that reaches the child after the request expired is shown as not used`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        deliver(child, guardian, now + 1)
        val item = guardian.share.pendingGuardianInboxNow().single()
        assertTrue(guardian.share.decideConsent(item.requestId, true, item.expiresAtMs - 10).isSuccess)
        val late = item.request.expiresAtMs + 1000
        assertTrue(deliver(guardian, child, late).all { it is Outcome.Rejected })
        guardian.share.expireStaleConsents(late + 1)
        assertEquals(ConsentStatus.EXPIRED, guardian.share.consent.item(item.requestId)!!.status)
    }

    @Test
    fun `a guardian's revocation ends the permission also when the other guardian approved a newer version meanwhile`() {
        val child = Party("child", 1); val mom = Party("mom", 2); val dad = Party("dad", 3)
        link(child, mom)
        child.knows(dad); dad.knows(child)
        val ld = child.share.sendChildFamilyLinkRequest(dad.contact(), now + 1).getOrThrow()
        deliver(child, dad, now + 2); approveAll(child, mom, now + 2)
        assertNotNull(dad.share.respondFamilyLink(ld.id, true, now + 5))
        deliver(dad, child, now + 6)
        assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())

        val g1 = grant(child, "g1")
        requestApproval(child, g1)
        deliver(child, mom, now + 10); deliver(child, dad, now + 10)
        val v1 = mom.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.SHARE_GRANT }
        assertTrue(mom.share.decideConsent(v1.requestId, true, now + 11).isSuccess)
        deliver(mom, child, now + 12); deliver(child, dad, now + 13)
        // the child widens the grant; dad approves v2; mom has not heard of it yet
        requestApproval(child, g1.copy(fields = g1.fields + Field.WEIGHT))
        deliver(child, dad, now + 20)
        val v2 = dad.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.SHARE_GRANT }
        assertTrue(dad.share.decideConsent(v2.requestId, true, now + 21).isSuccess)
        deliver(dad, child, now + 22)
        assertEquals(listOf("g1"), child.share.effectiveGrants(now + 23).map { it.id })

        assertTrue(mom.share.revokeConsent(child.id, v1.permissionId, now + 30).isSuccess)
        mom.outbox.due(now + 31).filter { it.recipient == child.id && it.kind == app.pulse4.sync.Kinds.GUARDIAN_CONSENT_REVOKED }.forEach {
            assertTrue(child.receiver.receive(mom.id, it.wire, now + 31) is Outcome.Applied)
        }
        child.share.drainPendingRevokes(now + 32)
        assertTrue(child.share.effectiveGrants(now + 33).isEmpty(), "the wider sharing stops")
        assertFalse(child.share.grants().single { it.id == "g1" }.active)
        // mom's phone learns which version ended
        deliver(child, mom, now + 34)
        assertEquals(ConsentStatus.REVOKED, mom.share.consent.item(v2.requestId)?.status)
    }

    @Test
    fun `a request from a child whose clock runs days ahead still reaches the guardian and expires on the guardian's clock`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        val childClock = now + 3 * day
        assertTrue(child.share.requestGuardianConsent(grant(child, "g1"), childClock).isSuccess)
        assertTrue(deliver(child, guardian, now + 10).all { it is Outcome.Applied })
        val item = guardian.share.pendingGuardianInboxNow().single()
        assertTrue(item.expiresAtMs <= now + 10 + 7 * day, "time to decide is counted on the guardian's clock")
        assertTrue(guardian.share.decideConsent(item.requestId, true, now + 20).isSuccess)
        assertTrue(deliver(guardian, child, childClock + 30).all { it is Outcome.Applied })
    }

    @Test
    fun `a request the guardian's phone refuses is hinted to the child and not re-sent at every run`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        val reqId = child.share.consent.items(ConsentRole.CHILD_OUT).single { it.subject == ConsentSubject.SHARE_GRANT }.requestId
        // the guardian's clock is far ahead: for it the request has expired
        assertTrue(deliver(child, guardian, now + 8 * day).all { it is Outcome.Rejected })
        assertEquals(setOf(reqId), child.share.consentRequestsRefused())
        assertEquals(0, child.share.consent.reemitPendingRequests(child.id, now + 60_000), "not again within the pause")
        assertEquals(1, child.share.consent.reemitPendingRequests(child.id, now + 2 * 3600_000L))
    }
}
