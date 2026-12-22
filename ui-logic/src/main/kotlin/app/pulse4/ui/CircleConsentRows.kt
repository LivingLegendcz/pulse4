package app.pulse4.ui

import app.pulse4.sharing.Group

/**
 * Rows of the "circles and parental consent" card on a minor's device: one row per circle, whatever the device holds
 * of it (the stored copy, a copy that waits for the guardian, or both).
 */
object CircleConsentRows {
    enum class Kind {
        /** A member; nothing waits. */
        MEMBER,

        /** A member; a change of the circle (a new admin, another name) waits for the guardian. */
        CHANGE_WAITING,

        /** Not a member yet: an invitation waits for the guardian. */
        INVITATION,

        /** The guardian took the membership back; only a new invitation from the admin brings the child in again. */
        LEFT,
    }

    data class Waiting(val group: Group, val fromId: String)

    data class Row(
        /** The copy to show and to ask about: the waiting one when there is one. */
        val group: Group,
        val kind: Kind,
        /** Who invited (only for [Kind.INVITATION]). */
        val inviterId: String?,
    ) {
        /** May the child ask its guardian about this row? */
        val canAsk: Boolean get() = kind != Kind.LEFT
    }

    /**
     * [stored]: the circles saved on the device; [waiting]: copies parked for the guardian; [revokedIds]: circles
     * whose last approval the guardian revoked. A stored circle the child is no longer in is listed only when the
     * guardian took it away, so that the child sees why it disappeared.
     */
    fun build(selfId: String, stored: List<Group>, waiting: List<Waiting>, revokedIds: Set<String>): List<Row> {
        val parked = waiting.associateBy { it.group.id }
        val fromStored = stored.filter { !it.dissolved }.mapNotNull { g ->
            val head = parked[g.id]
            val member = selfId in g.members
            when {
                head != null && member -> Row(head.group, Kind.CHANGE_WAITING, null)
                head != null -> Row(head.group, Kind.INVITATION, head.fromId)
                member -> Row(g, Kind.MEMBER, null)
                g.id in revokedIds -> Row(g, Kind.LEFT, null)
                else -> null
            }
        }
        val known = stored.filter { !it.dissolved }.mapTo(HashSet()) { it.id }
        val onlyInvited = waiting.filter { it.group.id !in known }.map { Row(it.group, Kind.INVITATION, it.fromId) }
        return fromStored + onlyInvited
    }
}
