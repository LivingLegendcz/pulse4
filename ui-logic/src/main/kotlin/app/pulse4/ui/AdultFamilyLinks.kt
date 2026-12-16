package app.pulse4.ui

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus

/**
 * Family links without guardianship (review B-V08): a link made as "adult member", or a former guardian link after
 * the age release. They used to be listed nowhere, so nobody could end them.
 */
object AdultFamilyLinks {
    data class Row(val linkId: String, val otherId: String)

    /** Verified links of the adult profile in which [selfId] is one of the two parties, one row per other person. */
    fun rows(selfId: String, links: List<FamilyLink>): List<Row> = links
        .filter { it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.ADULT }
        .filter { selfId == it.parentId || selfId == it.childId }
        .map { Row(it.id, if (selfId == it.parentId) it.childId else it.parentId) }
        .sortedBy { it.otherId }
}
