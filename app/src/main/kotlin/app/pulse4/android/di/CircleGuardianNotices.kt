package app.pulse4.android.di

import app.pulse4.android.data.PendingRequestRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.RejectReason
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A member that joined a circle the guardian approved, with the name the child's phone knows it by. */
@Serializable
internal data class NoticedMember(val id: String, val name: String? = null)

/** Payload of [Kinds.CIRCLE_MEMBERS_NOTICE]: who joined [circleId] since the guardian approved it (review B-08). */
@Serializable
internal data class CircleMembersNotice(
    val schema: Int = 1,
    val circleId: String,
    val circleName: String,
    val added: List<NoticedMember>,
    val memberCount: Int,
    val sentAtMs: Long,
)

/** A notice as the guardian's phone keeps it until the guardian has seen it. */
internal data class StoredCircleNotice(val id: String, val childId: String, val notice: CircleMembersNotice)

/**
 * Review B-08 (rest): the guardian approves a circle with the members it then has. An admin may add members later
 * without a new approval, so the child's phone tells its guardians who joined ([onCircleChanged]). The guardian's
 * phone keeps one notice per child and circle until the guardian has seen it ([onNotice], [notices], [dismiss]);
 * it is shown next to the child's approvals, where the circle's approval can be revoked.
 */
internal class CircleGuardianNotices(
    private val c: GuardianConsentService,
    private val data: PulseDataAccess,
    /** The name this device knows a circle member by (a contact, or a key an admin passed on). */
    private val memberName: (String) -> String?,
) {
    /** Child side: [updated] replaced [previous] on this device (a received update or the child's own change). */
    fun onCircleChanged(self: String, previous: Group?, updated: Group, nowMs: Long) {
        val added = joinedSinceApproval(self, previous, updated)
        val guardians = if (added.isEmpty()) emptyList() else guardianLinks(self).map { it.parentId }.distinct()
        if (guardians.isEmpty()) return
        val notice = CircleMembersNotice(
            circleId = updated.id,
            circleName = clean(updated.name, MAX_NAME_CHARS),
            added = added.take(MAX_ADDED).map { NoticedMember(it, memberName(it)?.let { n -> clean(n, MAX_NAME_CHARS) }?.ifEmpty { null }) },
            memberCount = updated.activeMembers.size,
            sentAtMs = nowMs,
        )
        val payload = rowJson.encodeToString(CircleMembersNotice.serializer(), notice)
        guardians.forEach { c.emit(self, it, Kinds.CIRCLE_MEMBERS_NOTICE, OBJECT_TYPE, updated.id, updated.version, payload, nowMs) }
    }

    /**
     * Who takes part in [updated] and did not in [previous], while this minor device stays a member of both copies,
     * leaving out the members the newest approval listed (the guardian saw them when approving).
     */
    private fun joinedSinceApproval(self: String, previous: Group?, updated: Group): List<String> = when {
        c.age.state == AgeState.ADULT || previous == null || updated.dissolved -> emptyList()
        self !in previous.activeMembers || self !in updated.activeMembers -> emptyList()
        else -> (updated.activeMembers - previous.activeMembers - self - approvedMembers(updated.id)).sorted()
    }

    /** The members the newest approval of [circleId] listed: the guardian saw them when approving. */
    private fun approvedMembers(circleId: String): Set<String> = c.items(ConsentRole.CHILD_OUT)
        .filter { it.subject == ConsentSubject.CIRCLE_MEMBERSHIP && it.subjectId == circleId && it.status == ConsentStatus.APPROVED }
        .maxByOrNull { it.permissionVersion }?.request?.circleMemberIds.orEmpty()

    /** The verified guardian links of the minor [childId]. */
    private fun guardianLinks(childId: String) =
        c.links().filter { it.childId == childId && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR }

    /** Guardian side: the child [author] says members joined one of its circles. Runs inside the receive transaction. */
    fun onNotice(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val notice = runCatchingCancellable { rowJson.decodeFromString(CircleMembersNotice.serializer(), payload) }.getOrNull()
            ?.takeIf { wellFormed(it) }
        return when {
            notice == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            guardianLinks(author).none { it.parentId == self } -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            else -> keep(self, author, notice, nowMs)
        }
    }

    /**
     * Keeps [notice] as the one unseen notice of [author] about its circle: members of an unseen earlier notice stay
     * listed with the new ones. A child that has many unseen notices already gets no more ([MAX_UNSEEN]).
     */
    private fun keep(self: String, author: String, notice: CircleMembersNotice, nowMs: Long): HandlerResult {
        val id = rowId(author, notice.circleId)
        val unseen = data.pendingRequests().get(id)?.takeIf { it.kind == KIND && it.status == UNSEEN }?.let(::decodeRow)
        val full = unseen == null && unseenIn(data.pendingRequests().allNow(), author).size >= MAX_UNSEEN
        if (!full) {
            val merged = unseen?.let { old ->
                notice.copy(added = (notice.added + old.added).distinctBy { it.id }.take(MAX_ADDED), sentAtMs = maxOf(old.sentAtMs, notice.sentAtMs))
            } ?: notice
            data.pendingRequests().upsert(
                PendingRequestRow(id, KIND, author, self, UNSEEN, nowMs, rowJson.encodeToString(CircleMembersNotice.serializer(), merged)),
            )
        }
        return if (full) HandlerResult.Stale else HandlerResult.Applied
    }

    /** The notices the guardian has not seen yet, newest first ([childId] `null` = of every child). */
    fun notices(childId: String? = null): List<StoredCircleNotice> = unseenIn(data.pendingRequests().allNow(), childId)

    /** The guardian has seen the notice [id]. */
    fun dismiss(id: String) {
        data.pendingRequests().get(id)?.takeIf { it.kind == KIND }?.let { data.pendingRequests().upsert(it.copy(status = SEEN)) }
    }

    private fun wellFormed(n: CircleMembersNotice): Boolean =
        n.schema >= 1 && n.circleId.isNotBlank() && n.circleId.length <= MAX_ID_CHARS && n.circleName.length <= MAX_NAME_CHARS &&
            n.added.isNotEmpty() && n.added.size <= MAX_ADDED && n.memberCount in 1..MAX_MEMBERS &&
            n.added.all { it.id.isNotBlank() && it.id.length <= MAX_ID_CHARS && (it.name?.length ?: 0) <= MAX_NAME_CHARS }

    private fun clean(raw: String, max: Int): String = raw.replace(Regex("[\\p{Cntrl}\\s]+"), " ").trim().take(max)

    companion object {
        /** pending_request kind of a stored notice (fromId = the child, toId = this guardian; the JSON names members). */
        const val KIND = "CIRCLE_MEMBERS_NOTICE"
        const val UNSEEN = "UNSEEN"
        const val SEEN = "SEEN"
        private const val OBJECT_TYPE = "circle_members"
        private const val MAX_ADDED = 64
        private const val MAX_NAME_CHARS = 64
        private const val MAX_ID_CHARS = 128
        private const val MAX_MEMBERS = 4096
        private const val MAX_UNSEEN = 32

        private val rowJson = Json { ignoreUnknownKeys = true }

        fun rowId(childId: String, circleId: String) = "circle-members-$childId-$circleId"

        /** The id of a notice row after the child [oldId] became [newId] (review I-01): the id names the child. */
        fun rowIdAfter(id: String, oldId: String, newId: String): String {
            val prefix = rowId(oldId, "")
            return if (id.startsWith(prefix)) rowId(newId, id.removePrefix(prefix)) else id
        }

        private fun decodeRow(row: PendingRequestRow): CircleMembersNotice? =
            runCatchingCancellable { rowJson.decodeFromString(CircleMembersNotice.serializer(), row.json) }.getOrNull()

        /** The unseen notices among [rows] (for the screen, which already observes the table), newest first. */
        fun unseenIn(rows: List<PendingRequestRow>, childId: String? = null): List<StoredCircleNotice> = rows
            .filter { it.kind == KIND && it.status == UNSEEN && (childId == null || it.fromId == childId) }
            .sortedByDescending { it.createdAtMs }
            .mapNotNull { row -> decodeRow(row)?.let { StoredCircleNotice(row.id, row.fromId, it) } }
    }
}
