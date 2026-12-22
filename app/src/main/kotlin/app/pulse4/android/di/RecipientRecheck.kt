package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Sixth audit (31): a member dropped from a circle got one more batch of the owner's data.
 *
 * A membership update that drops members is handled inside the receive transaction, which cannot take the plan lock
 * (the planner holds it while it writes; waiting for it inside a transaction would deadlock). It cancels what is
 * queued for the dropped members and narrows the grants, but a share plan that was computed before may still be
 * running: it enqueues its items for those members afterwards, and nothing cancelled them any more.
 *
 * So the grants are noted here ([note], inside the transaction) and checked again under the plan lock right after
 * the transaction commits ([run], from `drainPendingRevokes`, and at the start of every share run): no plan is
 * running then, and whatever is queued under a noted grant for somebody who is no recipient of it now is cancelled.
 * The note survives a restart. It holds grant ids only.
 */
internal class RecipientRecheck(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    private val outbox: OutboxManager,
    private val onCancelled: (eventId: String, recipient: String) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = SetSerializer(String.serializer())

    private fun pending(): Set<String> =
        settings.getRaw(KEY)?.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    /** The recipients of [grantIds] changed in a place that could not take the plan lock. */
    fun note(grantIds: Collection<String>) {
        if (grantIds.isEmpty()) return
        data.inTransaction {
            val before = pending()
            val after = before + grantIds
            if (after != before) settings.put(KEY, json.encodeToString(serializer, after))
        }
    }

    /**
     * Under the plan lock: cancels what is queued under a noted grant for somebody who is not among its effective
     * recipients ([MembershipPolicy.effectiveRecipients]). A removal request stays: it is what must still go out.
     * Returns the number of cancelled items.
     */
    fun run(grants: List<ShareGrant>, groups: Map<String, Group>): Int {
        val noted = pending()
        if (noted.isEmpty()) return 0
        val byId = grants.associateBy { it.id }
        val allowed = noted.associateWith { id ->
            byId[id]?.let { MembershipPolicy.effectiveRecipients(it, it.groupId?.let(groups::get)) }.orEmpty()
        }
        val cancelled = ArrayList<Pair<String, String>>()
        synchronized(outbox) {
            for (row in data.outbox().all()) {
                if (row.state !in CANCELLABLE || row.kind == Kinds.PROJECTION_REMOVE) continue
                val stale = parseGrantRefs(row.grantId).any { ref -> allowed[ref]?.let { row.recipient !in it } == true }
                if (!stale) continue
                data.outbox().update(row.copy(state = DeliveryState.CANCELLED.name))
                cancelled += row.eventId to row.recipient
            }
        }
        // Only what was checked is cleared: a note made meanwhile by a receive transaction stays for the next run.
        data.inTransaction {
            val left = pending() - noted
            settings.put(KEY, json.encodeToString(serializer, left))
        }
        cancelled.forEach { (eventId, recipient) -> onCancelled(eventId, recipient) }
        return cancelled.size
    }

    companion object {
        /** Settings key: JSON set of grant ids whose queued items have to be checked again (no person ids). */
        const val KEY = "consent.pendingRecipientChecks"
        private val CANCELLABLE = setOf(
            DeliveryState.QUEUED.name,
            DeliveryState.HANDED_TO_TRANSPORT.name,
            DeliveryState.STORED_IN_PROPAGATION.name,
            DeliveryState.FAILED_PERMANENT.name,
        )
    }
}
