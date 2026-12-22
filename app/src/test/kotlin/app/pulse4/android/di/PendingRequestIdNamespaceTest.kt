package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 2026-12 (8): žádost o rodinnou vazbu se ukládá mezi čekající žádosti pod svým id. To id volí odesílatel, takže
 * nesmí padnout do jmenného prostoru ostatních čekajících řádků, včetně těch, které přidala dávka 1 (návrh změny
 * kruhu čekající na zástupce a sdílení, které se má po schválení nahradit).
 */
class PendingRequestIdNamespaceTest : ConsentWorld() {
    private fun linkRequest(from: Party, to: Party, id: String): Outcome {
        val link = FamilyLink(
            id = id, parentId = from.id, childId = to.id, status = FamilyLinkStatus.PENDING,
            childAgeProfile = AgeProfile.MINOR, createdAtMs = now, initiatorId = from.id,
        )
        val payload = Wire.json.encodeToString(FamilyLink.serializer(), link)
        val msg = MessageBuilder(from.id).build(to.id, Kinds.FAMILY_LINK_REQUEST, "family_link", link.id, link.version, payload, now)
        return to.receiver.receive(from.id, Wire.encode(msg), now)
    }

    @Test
    fun `a family link request cannot take an id from the namespace of other waiting rows`() {
        val child = Party("child", 1); val parent = Party("parent", 2)
        child.knows(parent); parent.knows(child)
        val reserved = listOf(
            "circle-invite-c1", "circle-invite-snap-r1", "circle-proposal-r1", "grant-replace-r1", "gadd-await-l1", "handover-c1",
        )
        for (id in reserved) {
            val out = linkRequest(parent, child, id)
            assertTrue(out is Outcome.Rejected, "$id was taken: $out")
            assertNull(child.db.pendingRequests().get(id), id)
            assertTrue(child.share.familyLinks().none { it.id == id }, id)
        }
        // The same request under an ordinary id is taken, so the refusals above are about the id alone.
        val ok = linkRequest(parent, child, "link-1")
        assertTrue(ok is Outcome.Applied, "$ok")
        assertEquals("FAMILY_LINK_REQUEST", child.db.pendingRequests().get("link-1")!!.kind)
    }
}
