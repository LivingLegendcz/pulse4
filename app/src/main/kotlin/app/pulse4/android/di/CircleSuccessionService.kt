package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** What the circle screen shows about who runs the circle (review B-13). */
internal sealed interface SuccessionView {
    /** Nothing to show. */
    data object None : SuccessionView

    /** This member may claim the circle; no admin was heard from for [silentDays] days (`null` = never). */
    data class MayClaim(val silentDays: Long?) : SuccessionView

    /** A claim is open. [byMe]: this device made it; [canKeep]: this device is an admin and can keep the role. */
    data class Claimed(val claim: AdminClaim, val byMe: Boolean, val canKeep: Boolean) : SuccessionView

    /** This device is the only admin of a circle with other members: it should name a co-admin. */
    data object NameCoAdmin : SuccessionView
}

/**
 * Review B-13: a circle survives losing its admin. A member claims a circle whose admins were silent for a month, the
 * admins can keep their role for two weeks, then the claimant's phone takes over by itself ([maintain]). The rules
 * and the messages are in [CircleSuccession]; this class makes the changes on this device and sends them.
 *
 * A sole admin of a circle with other members is asked to name a co-admin, so that it rarely comes to that.
 */
internal class CircleSuccessionService(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    private val isAdult: () -> Boolean,
    /** The copy a change of this device is built on (the parked copy on a minor's phone, see CircleConsentGate). */
    private val editBase: (String) -> Group?,
    /** Stores this device's own change with the change against the base (review B-03). */
    private val save: (updated: Group, base: Group) -> Unit,
    private val broadcast: (Group, Long) -> Boolean,
) {
    /** When this device last took a message from any admin of [g] (`null` = never). */
    fun lastHeardFromAdmins(g: Group): Long? = CircleSuccession.admins(g).mapNotNull { data.inbox().lastReceived(it) }.maxOrNull()

    @Suppress("ReturnCount")
    fun view(g: Group, self: String, nowMs: Long): SuccessionView {
        if (g.dissolved || self !in g.members) return SuccessionView.None
        CircleSuccession.openClaim(g)?.let {
            return SuccessionView.Claimed(it, byMe = it.claimantId == self, canKeep = CircleAdminPolicy.hasAuthority(g, self))
        }
        val heard = lastHeardFromAdmins(g)
        if (isAdult() && CircleSuccession.mayClaim(g, self, heard, nowMs)) {
            return SuccessionView.MayClaim(heard?.let { (nowMs - it) / DAY_MS })
        }
        val soleAdmin = CircleSuccession.admins(g) == setOf(self) && (g.activeMembers - self).size >= MIN_OTHERS_FOR_PROMPT
        return if (soleAdmin && g.id !in dismissed()) SuccessionView.NameCoAdmin else SuccessionView.None
    }

    /**
     * Whom the last admin [self] hands [g] to when it leaves for good (erasing all data): the confirmed member this
     * device heard from most recently, not one of its own children if anybody else is there; an invited member only
     * when nobody else is left. `null` when [self] can simply leave, or is alone.
     */
    fun successorFor(g: Group, self: String): String? {
        if (g.dissolved || CircleAdminPolicy.canLeaveDirectly(g, self)) return null
        val children = data.familyLinks().allNow().mapNotNullTo(HashSet()) { row -> row.childId.takeIf { row.parentId == self } }
        val confirmed = g.activeMembers - self
        val pool = (confirmed - children).ifEmpty { confirmed }.ifEmpty { g.members - self }
        return pool.maxWithOrNull(compareBy<String> { data.inbox().lastReceived(it) ?: Long.MIN_VALUE }.thenByDescending { it })
    }

    /** This member claims the circle [circleId]. */
    fun claim(circleId: String, self: String, nowMs: Long): Result<Group> = runCatchingCancellable {
        check(isAdult()) { "Správu kruhu může převzít jen dospělý člen." }
        val g = requireNotNull(editBase(circleId)) { "Kruh nenalezen." }
        val claimed = checkNotNull(CircleSuccession.claim(g, self, lastHeardFromAdmins(g), nowMs)) { "Správu kruhu teď převzít nelze." }
        g to claimed
    }.map { (base, claimed) -> send(claimed, base, nowMs) }

    /** This admin keeps its role: the open claim on [circleId] is over. */
    fun keep(circleId: String, self: String, nowMs: Long): Result<Group> = runCatchingCancellable {
        val g = requireNotNull(editBase(circleId)) { "Kruh nenalezen." }
        g to checkNotNull(CircleSuccession.keep(g, self)) { "Žádost o převzetí už neplatí." }
    }.map { (base, kept) -> send(kept, base, nowMs) }

    private fun send(updated: Group, base: Group, nowMs: Long): Group {
        save(updated, base)
        broadcast(updated, nowMs)
        return updated
    }

    /** The sole admin does not want to name a co-admin of [circleId] now; the prompt is not shown again. */
    fun dismissCoAdminPrompt(circleId: String) {
        settings.put(PROMPT_DISMISSED_KEY, json.encodeToString(IDS, (dismissed() + circleId).sorted()))
    }

    /** Takes over the circles this device claimed, once their time came (run with every share run). */
    fun maintain(self: String, groups: Collection<Group>, nowMs: Long) {
        if (!isAdult()) return
        val due = groups.filter { g ->
            CircleSuccession.openClaim(g)?.let { it.claimantId == self && nowMs >= CircleSuccession.takeoverDueAtMs(it) } == true
        }
        for (g in due) {
            val base = editBase(g.id)
            base?.let { CircleSuccession.takeOver(it, self, nowMs) }?.let { send(it, base, nowMs) }
        }
    }

    private fun dismissed(): Set<String> = settings.getRaw(PROMPT_DISMISSED_KEY)?.takeIf { it.isNotBlank() }?.let { raw ->
        runCatchingCancellable { json.decodeFromString(IDS, raw).toSet() }.getOrNull()
    }.orEmpty()

    companion object {
        /** Circle ids whose sole admin said "not now" to naming a co-admin (no person ids). */
        const val PROMPT_DISMISSED_KEY = "circles.coAdminPromptDismissed"
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** The prompt makes sense once there is somebody to choose from besides a single other member. */
        private const val MIN_OTHERS_FOR_PROMPT = 2
        private val IDS = ListSerializer(String.serializer())
        private val json = Json { ignoreUnknownKeys = true }
    }
}
