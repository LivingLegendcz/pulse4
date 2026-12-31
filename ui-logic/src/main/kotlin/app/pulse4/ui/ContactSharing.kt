package app.pulse4.ui

import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import java.time.LocalDate

/** Sdílení z pohledu jednoho kontaktu: co mu posílám já. Co posílá on, říkají jen přijatá data. */
object ContactSharing {
    /** Sdílení, kterými něco posílám kontaktu [contact], přímá i přes kruhy, jejichž je opravdu členem. */
    fun grantsTo(grants: List<ShareGrant>, groups: Map<String, Group>, contact: String): List<ShareGrant> =
        grants.filter { contact in MembershipPolicy.effectiveRecipients(it, it.groupId?.let(groups::get)) }

    /** Zatím prázdné přímé sdílení jen pro [contact]; co se bude posílat, vybere uživatel v editoru. */
    fun newGrant(id: String, ownerId: String, contact: String, today: LocalDate, nowMs: Long): ShareGrant = ShareGrant(
        id = id,
        ownerId = ownerId,
        recipients = setOf(contact),
        fields = emptySet(),
        scope = GrantEditor.preservedGlobalScope(emptyList(), today),
        createdAtMs = nowMs,
    )

    /** Společné přímé sdílení bez [contact]; `null`, když patří kruhu nebo jen jemu, a musí se tedy odvolat celé. */
    fun without(grant: ShareGrant, contact: String): ShareGrant? =
        grant.takeIf { it.groupId == null && contact in it.recipients && it.recipients.size > 1 }?.copy(recipients = grant.recipients - contact)
}
