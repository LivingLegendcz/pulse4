package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.Outcome
import app.pulse4.ui.AdultFamilyLinks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * After an age release the former guardian has no power over the adult's sharing, on either phone. Links between
 * adults (released children, "adult member" links) are visible and either side can end them.
 */
class AgeReleaseAndAdultLinksTest : ConsentWorld() {

    @Test
    fun `after the age release a revocation from the former guardian changes nothing`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        approveAll(child, guardian, now + 10)
        val perm = guardian.share.consent.items(ConsentRole.GUARDIAN_IN).single { it.status == ConsentStatus.APPROVED }.permissionId
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        // the revocation is already on its way when the release arrives
        assertTrue(guardian.share.revokeConsent(child.id, perm, now + 21).isSuccess)
        val outs = deliver(guardian, child, now + 22)
        child.share.drainPendingRevokes(now + 23)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(outs.any { it is Outcome.Stale }, "$outs")
        assertTrue(child.share.grants().single { it.id == "g1" }.active)
        assertEquals(listOf("g1"), child.share.effectiveGrants(now + 30).map { it.id })
    }

    @Test
    fun `the release ends the supervision on the guardian's phone too and nothing is left to decide or revoke`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        deliver(child, guardian, now + 5)
        assertEquals(1, guardian.share.pendingGuardianInboxNow().size)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        assertTrue(deliver(child, guardian, now + 22).all { it is Outcome.Applied })

        val atGuardian = guardian.share.familyLinks().single { it.id == l.id }
        assertEquals(FamilyLinkStatus.VERIFIED, atGuardian.status)
        assertEquals(AgeProfile.ADULT, atGuardian.childAgeProfile)
        assertTrue(guardian.share.pendingGuardianInboxNow().isEmpty())
        assertTrue(guardian.share.releaseAge(child.id, now + 30).isFailure, "there is no supervised child to release again")
        assertEquals(listOf(child.id), AdultFamilyLinks.rows(guardian.id, guardian.share.familyLinks()).map { it.otherId })
        assertEquals(listOf(guardian.id), AdultFamilyLinks.rows(child.id, child.share.familyLinks()).map { it.otherId })
    }

    @Test
    fun `a released notice is believed only with a guardian's signature`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        val forged = app.pulse4.sharing.GuardianAgeRelease(
            guardianId = guardian.id, childId = child.id, linkId = l.id, nonce = "00".repeat(16), issuedAtMs = now,
            expiresAtMs = now + 1000, signatureHex = "ab".repeat(64),
        )
        val msg = app.pulse4.sync.MessageBuilder(child.id).build(
            guardian.id, app.pulse4.sync.Kinds.GUARDIAN_AGE_RELEASED, "age_release", forged.nonce, now,
            app.pulse4.sync.Wire.json.encodeToString(app.pulse4.sharing.GuardianAgeRelease.serializer(), forged), now,
        )
        val out = guardian.receiver.receive(child.id, app.pulse4.sync.Wire.encode(msg), now)
        assertTrue(out is Outcome.Rejected, "$out")
        assertEquals(AgeProfile.MINOR, guardian.share.familyLinks().single { it.id == l.id }.childAgeProfile)
    }

    @Test
    fun `a release signed by a contact that never was the child's guardian changes nothing (audit 9, finding 2)`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val friend = Party("friend", 3)
        val l = link(child, guardian)
        guardian.knows(friend); child.knows(friend)
        val unsigned = app.pulse4.sharing.GuardianAgeRelease(
            guardianId = friend.id, childId = child.id, linkId = l.id, nonce = "0a".repeat(16), issuedAtMs = now,
            expiresAtMs = now + 60_000, signatureHex = "",
        )
        val sig = app.pulse4.sync.E2eeCrypto.signDetached(friend.priv, app.pulse4.sharing.ConsentCanonical.ageRelease(unsigned))
        val signed = unsigned.copy(signatureHex = sig.joinToString("") { "%02x".format(it) })
        val msg = app.pulse4.sync.MessageBuilder(child.id).build(
            guardian.id, app.pulse4.sync.Kinds.GUARDIAN_AGE_RELEASED, "age_release", signed.nonce, now,
            app.pulse4.sync.Wire.json.encodeToString(app.pulse4.sharing.GuardianAgeRelease.serializer(), signed), now,
        )
        val out = guardian.receiver.receive(child.id, app.pulse4.sync.Wire.encode(msg), now)
        assertTrue(out is Outcome.Rejected, "$out")
        assertEquals(AgeProfile.MINOR, guardian.share.familyLinks().single { it.id == l.id }.childAgeProfile)
    }

    @Test
    fun `the guardian's own release of an earlier link does not end the current supervision`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        // what the child would keep from a release under an earlier link with the same guardian
        val unsigned = app.pulse4.sharing.GuardianAgeRelease(
            guardianId = guardian.id, childId = child.id, linkId = "earlier-link", nonce = "0b".repeat(16),
            issuedAtMs = now - 1000, expiresAtMs = now + 60_000, signatureHex = "",
        )
        val sig = app.pulse4.sync.E2eeCrypto.signDetached(guardian.priv, app.pulse4.sharing.ConsentCanonical.ageRelease(unsigned))
        val old = unsigned.copy(signatureHex = sig.joinToString("") { "%02x".format(it) })
        fun send(r: app.pulse4.sharing.GuardianAgeRelease, at: Long): Outcome = guardian.receiver.receive(
            child.id,
            app.pulse4.sync.Wire.encode(
                app.pulse4.sync.MessageBuilder(child.id).build(
                    guardian.id, app.pulse4.sync.Kinds.GUARDIAN_AGE_RELEASED, "age_release", r.nonce, at,
                    app.pulse4.sync.Wire.json.encodeToString(app.pulse4.sharing.GuardianAgeRelease.serializer(), r), at,
                ),
            ),
            at,
        )
        assertTrue(send(old, now + 5) is Outcome.Rejected)
        assertEquals(AgeProfile.MINOR, guardian.share.familyLinks().single { it.id == l.id }.childAgeProfile)
        // the same release naming the current link is believed
        val current = unsigned.copy(linkId = l.id, nonce = "0c".repeat(16))
        val sig2 = app.pulse4.sync.E2eeCrypto.signDetached(guardian.priv, app.pulse4.sharing.ConsentCanonical.ageRelease(current))
        assertTrue(send(current.copy(signatureHex = sig2.joinToString("") { "%02x".format(it) }), now + 6) is Outcome.Applied)
        assertEquals(AgeProfile.ADULT, guardian.share.familyLinks().single { it.id == l.id }.childAgeProfile)
    }

    @Test
    fun `after the age release ending the old link keeps the adult's sharing and circles`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        approveAll(child, guardian, now + 10)
        val circle = Group("mine", "Moje parta", child.id, child.id, setOf(child.id, "friend-1", "friend-2"), 1L, admins = setOf(child.id))
        child.share.saveAndBroadcastGroup(circle)
        child.share.requestCircleMembership(circle, MembershipAction.CREATE, now + 12).getOrThrow()
        approveAll(child, guardian, now + 13)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        // the parent cleans up before the child's notice arrives: its link is still a guardian link
        val linkId = guardian.share.familyLinks().single { it.childId == child.id && it.status == FamilyLinkStatus.VERIFIED }.id
        assertTrue(guardian.share.revokeFamilyLink(linkId, now + 30).isSuccess)
        deliver(guardian, child, now + 31)
        child.share.drainPendingRevokes(now + 32)
        assertTrue(child.share.grants().single { it.id == "g1" }.active)
        assertFalse(child.share.groups().getValue("mine").dissolved)
        assertEquals(FamilyLinkStatus.REVOKED, child.share.familyLinks().single { it.id == linkId }.status)
    }

    @Test
    fun `the released adult ends the old link itself and may delete the contact`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        deliver(child, guardian, now + 22)
        assertTrue(child.share.revokeFamilyLink(l.id, now + 30).isSuccess)
        assertTrue(deliver(child, guardian, now + 31).all { it is Outcome.Applied })
        assertEquals(FamilyLinkStatus.REVOKED, guardian.share.familyLinks().single { it.id == l.id }.status)
        assertTrue(child.share.deleteContact(guardian.id, now + 40).isSuccess)
    }

    @Test
    fun `an adult family member ends the link from its side and may delete the contact`() {
        val member = Party("member", 1); val head = Party("head", 2)
        member.knows(head); head.knows(member)
        assertTrue(member.share.declareAge(AgeState.ADULT, now)); assertTrue(head.share.declareAge(AgeState.ADULT, now))
        val l = head.share.sendFamilyLinkRequest(member.id, AgeProfile.ADULT, now + 1)
        deliver(head, member, now + 2)
        assertNotNull(member.share.respondFamilyLink(l.id, true, now + 3))
        deliver(member, head, now + 4)
        assertEquals(listOf(head.id), AdultFamilyLinks.rows(member.id, member.share.familyLinks()).map { it.otherId })
        assertEquals(listOf(member.id), AdultFamilyLinks.rows(head.id, head.share.familyLinks()).map { it.otherId })

        assertTrue(member.share.revokeFamilyLink(l.id, now + 10).isSuccess)
        assertTrue(deliver(member, head, now + 11).all { it is Outcome.Applied })
        assertEquals(FamilyLinkStatus.REVOKED, head.share.familyLinks().single { it.id == l.id }.status)
        assertTrue(AdultFamilyLinks.rows(head.id, head.share.familyLinks()).isEmpty())
        assertTrue(member.share.deleteContact(head.id, now + 20).isSuccess)
    }

    @Test
    fun `a minor still cannot end its guardian link or delete the guardian`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        assertTrue(child.share.revokeFamilyLink(l.id, now + 10).isFailure)
        assertTrue(child.share.deleteContact(guardian.id, now + 11).isFailure)
    }

    @Test
    fun `a circle change that waited for the guardian is simply stored once the child is released`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3); val coach = Party("coach", 4)
        link(child, guardian); child.knows(admin, coach)
        val v1 = joinApproved(child, guardian, admin, setOf(coach.id))
        val v2 = app.pulse4.sharing.CircleAdminPolicy.promoteAdmin(v1, admin.id, coach.id)!!
        membership(admin, child, v2, now + 10)
        assertEquals(1L, child.group("c1")!!.version)
        assertTrue(guardian.share.releaseAge(child.id, now + 20).isSuccess)
        deliver(guardian, child, now + 21)
        assertEquals(v2, child.group("c1"))
        assertTrue(child.share.circleInvites().isEmpty())
    }

    @Test
    fun `a parent's device drops what hangs on a child link when either side ends it`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        assertTrue(guardian.endedChildLinks.isEmpty())
        // the parent ends the link on its own phone
        assertTrue(guardian.share.revokeFamilyLink(guardian.share.familyLinks().single { it.id == l.id }.id, now + 10).isSuccess)
        assertEquals(listOf(child.id), guardian.endedChildLinks.toList())
        assertTrue(child.endedChildLinks.isEmpty(), "the child's phone has no child of its own to clean up")

        // the other side ends it: an adult member leaves a link, the parent learns it from the message
        val member = Party("member", 3); val parent = Party("parent", 4)
        member.knows(parent); parent.knows(member)
        assertTrue(member.share.declareAge(AgeState.ADULT, now)); assertTrue(parent.share.declareAge(AgeState.ADULT, now))
        val l2 = parent.share.sendFamilyLinkRequest(member.id, AgeProfile.ADULT, now + 1)
        deliver(parent, member, now + 2)
        assertNotNull(member.share.respondFamilyLink(l2.id, true, now + 3))
        deliver(member, parent, now + 4)
        assertTrue(member.share.revokeFamilyLink(l2.id, now + 20).isSuccess)
        deliver(member, parent, now + 21)
        assertEquals(listOf(member.id), parent.endedChildLinks.toList())
    }
}
