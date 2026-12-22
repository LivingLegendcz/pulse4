package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 2026-12 (8): žádost o rodinnou vazbu se ukládá mezi čekající žádosti pod svým id. To id volí odesílatel, takže
 * nesmí padnout do jmenného prostoru ostatních čekajících řádků, včetně těch, které přidala dávka 1 (návrh změny
 * kruhu čekající na zástupce a sdílení, které se má po schválení nahradit) a dávka 2 (pozvánka do kruhu, která čeká
 * na dospělého, a oznámení zástupci o nových členech kruhu dítěte).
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
            "circle-join-c1|someone", "circle-members-kid-c1",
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

    @Test
    fun `every id the app itself gives a waiting row is in the reserved namespace`() {
        // The ids as the code builds them, not as this test spells them: a row kind that gets a new id form has to be
        // added here and to RESERVED_PENDING_PREFIXES together.
        val child = Party("child", 1)
        val own = listOf(
            child.share.consent.inviteId("c1"),
            child.share.consent.circleSnapshotId("r1"),
            CircleConsentGate.proposalId("r1"),
            CircleInvitations.rowId("c1", "someone"),
            CircleGuardianNotices.rowId("kid", "c1"),
            "grant-replace-r1", "gadd-await-l1", "handover-c1",
        )
        for (id in own) assertTrue(RESERVED_PENDING_PREFIXES.any { id.startsWith(it) }, "$id is not reserved")
        // And no kind of waiting row is written anywhere else: the list above is complete while this holds.
        // (Entities.kt declares the row, IdentityBackup.kt restores rows another phone wrote under these same ids.)
        val sources = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val builds = Regex("""\bPendingRequestRow\(""")
        val writers = sources.walkTopDown().filter { it.isFile && it.extension == "kt" && builds.containsMatchIn(it.readText()) }
            .map { it.name }.toSortedSet()
        assertEquals(
            sortedSetOf(
                "CircleConsentGate.kt", "CircleGuardianNotices.kt", "CircleInvitations.kt", "Entities.kt", "GuardianConsentService.kt",
                "IdentityBackup.kt", "Services.kt",
            ),
            writers,
            "a new place writes pending_request rows: reserve its id prefix and name the file here",
        )
    }
}
