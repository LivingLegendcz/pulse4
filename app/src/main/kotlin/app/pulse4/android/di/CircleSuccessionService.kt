package app.pulse4.android.di

import app.pulse4.android.data.ReceivedTombstoneRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.CircleSuccessionCheck
import app.pulse4.sharing.ClaimOnAdminsDevice
import app.pulse4.sharing.Group
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.CircleWire
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Why a claim or a keep was not made; the screen says it in the user's language. */
internal enum class SuccessionRefusal { NOT_ADULT, NO_CIRCLE, NOT_NOW, CLAIM_OVER }

internal class SuccessionRefused(val reason: SuccessionRefusal) : IllegalStateException(reason.name)

/** A takeover this device made: the dates of its claim, when it took over, and when it last told the members. */
@Serializable
internal data class OwnTakeover(val claimedAtMs: Long, val effectiveAtMs: Long, val takenAtMs: Long, val announcedAtMs: Long)

/** What the circle screen shows about who runs the circle (review B-13). */
internal sealed interface SuccessionView {
    /** Nothing to show. */
    data object None : SuccessionView

    /** This member may claim the circle; no admin was heard from for [silentDays] days (`null` = never). */
    data class MayClaim(val silentDays: Long?) : SuccessionView

    /**
     * A claim is open. [byMe]: this device made it; [canKeep]: this device is an admin and can keep the role.
     *
     * [followsAtMs], on an admin's own phone (tenth audit, follow-up): `null` = the phone is there, which answers
     * the claim; the admin stays admin without doing anything and the claim ends by itself. Otherwise the
     * claimant's takeover found this phone away, and from that moment the phone follows it unless the admin keeps
     * the role.
     */
    data class Claimed(val claim: AdminClaim, val byMe: Boolean, val canKeep: Boolean, val followsAtMs: Long? = null) : SuccessionView

    /** This device is the only admin of a circle with other members: it should name a co-admin. */
    data object NameCoAdmin : SuccessionView
}

/**
 * Review B-13: a circle survives losing its admin. A member claims a circle whose admins were silent for a month, the
 * admins can keep their role for two weeks, then the claimant's phone takes over by itself ([maintain]). The rules
 * and the messages are in [CircleSuccession]; this class makes the changes on this device and sends them.
 *
 * Every other phone judges the claim and the takeover by what it saw itself, so not all follow at once. The phone
 * that took over therefore names its claim with every update and repeats the circle to the members for some weeks
 * ([takeoverBasis], [afterTakeover]); a member's phone passes a claim on to the admins ([passOn]); and an admin
 * whose "keep" came too late for this phone gets the circle back.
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
    /** Sends [payload], a membership update about the circle, to one member (a claim passed on to an admin). */
    private val sendTo: (recipient: String, group: Group, payload: String, nowMs: Long) -> Unit = { _, _, _, _ -> },
) {
    /** When this device last took a message from any admin of [g] (`null` = never). */
    fun lastHeardFromAdmins(g: Group): Long? = CircleSuccession.admins(g).mapNotNull { data.inbox().lastReceived(it) }.maxOrNull()

    @Suppress("ReturnCount")
    fun view(g: Group, self: String, nowMs: Long): SuccessionView {
        if (g.dissolved || self !in g.members) return SuccessionView.None
        CircleSuccession.openClaim(g)?.takeIf { answeredBy(g, it) == null }?.let {
            // Tenth audit, follow-up: on an admin's own phone a claim that its being there answered is over when
            // the wait is, also before the next share run says so to everybody ([keepByBeingThere]).
            val own = onOwnPhone(g, it, self, nowMs)
            if (own?.state != ClaimOnAdminsDevice.OVER) {
                val canKeep = CircleAdminPolicy.hasAuthority(g, self)
                return SuccessionView.Claimed(it, byMe = it.claimantId == self, canKeep = canKeep, followsAtMs = own?.followsAtMs)
            }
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
     * device heard from most recently. A member the user paired with in person comes before one whose key only an
     * admin passed on (the user never checked who that is); an invited member is taken only when nobody else is
     * left. Never somebody this device knows as a child (any family link names it): an admin must be an adult.
     * `null` when [self] can simply leave, or nobody is left to take the circle (it is then dissolved).
     */
    fun successorFor(g: Group, self: String): String? {
        if (g.dissolved || CircleAdminPolicy.canLeaveDirectly(g, self)) return null
        val children = data.familyLinks().allNow().mapTo(HashSet()) { it.childId }
        val adults = g.members - self - children
        val confirmed = adults - g.invited
        val paired = confirmed.filterTo(HashSet()) { data.contacts().get(it) != null }
        val pool = paired.ifEmpty { confirmed }.ifEmpty { adults }
        return pool.maxWithOrNull(compareBy<String> { data.inbox().lastReceived(it) ?: Long.MIN_VALUE }.thenByDescending { it })
    }

    /**
     * Tenth audit (6, 7): the admin of [g] this device took a message from since it began to hold the open [claim]
     * (`null` = none, or the device does not know since when it holds the claim). A claim rests on the admins'
     * silence; once one of them is heard from, it leads to no takeover on this device, whether or not the admin
     * tapped "keep" and whatever claim the admin's own phone showed. The same measure as the receiver's
     * ([app.pulse4.sharing.CircleSuccessionCheck.heardSince]) and as the month of silence before a claim.
     */
    private fun answeredBy(g: Group, claim: AdminClaim): String? {
        val seen = data.inbox().tombstoneVersion(claim.claimantId, BuiltInHandlers.CLAIM_SEEN_TYPE, BuiltInHandlers.claimKey(g.id, claim))
            ?: return null
        return CircleSuccession.admins(g).map { it to (data.inbox().lastReceived(it) ?: Long.MIN_VALUE) }
            .filter { it.second >= seen }.maxByOrNull { it.second }?.first
    }

    /**
     * Ends the claims on this device that an admin has answered by being there ([answeredBy]): the copy then says
     * so, the claimant's phone does not take over, and nobody is shown a takeover that will not come. Nothing is
     * sent: every device judges that by what it heard itself.
     */
    private fun endAnswered(groups: Collection<Group>) {
        for (g in groups.filter { CircleSuccession.openClaim(it) != null }) {
            val base = editBase(g.id)
            val open = base?.let { CircleSuccession.openClaim(it) }
            val by = open?.let { answeredBy(base, it) }
            if (base != null && open != null && by != null) save(base.copy(adminClaim = open.copy(keptBy = by)), base)
        }
    }

    /** Where an open claim stands on this phone, the phone of an admin of the circle. */
    private class OnOwnPhone(val state: ClaimOnAdminsDevice, val followsAtMs: Long?, val seenAtMs: Long?)

    /**
     * Tenth audit, follow-up: where the open [claim] of [g] stands on this phone when [self] is an admin of the
     * circle (`null` = it is none). The phone's own record of when it was there decides, as on the receiving side
     * ([app.pulse4.sync.ReceiverStore.lastThereBefore], [BuiltInHandlers.TAKEOVER_CROSSED_TYPE]).
     */
    private fun onOwnPhone(g: Group, claim: AdminClaim, self: String, nowMs: Long): OnOwnPhone? {
        if (self !in CircleSuccession.admins(g)) return null
        val key = BuiltInHandlers.claimKey(g.id, claim)
        val seen = data.inbox().tombstoneVersion(claim.claimantId, BuiltInHandlers.CLAIM_SEEN_TYPE, key)
        val crossed = data.inbox().tombstoneVersion(claim.claimantId, BuiltInHandlers.TAKEOVER_CROSSED_TYPE, key)
        val state = CircleSuccessionCheck.onAdminsDevice(seen, crossed, nowMs) { data.inbox().lastThereBefore(it) }
        return OnOwnPhone(state, CircleSuccessionCheck.followsAtMs(seen, crossed), seen)
    }

    /**
     * Tenth audit, follow-up: on an admin's own phone, the claims that its being there answered, once the wait is
     * over. The admin keeps the role, and every phone is told so, as if the admin had tapped "keep": the claim ends
     * everywhere, and a claimant whose phone took over without having heard this one gives the circle back. The
     * phone used to do nothing by itself: the claim stayed, and when the claimant sent a takeover anyway, this
     * phone followed it while the members' phones refused it.
     *
     * A claim the phone holds without knowing since when (a copy from a backup) counts from now.
     */
    private fun keepByBeingThere(self: String, groups: Collection<Group>, nowMs: Long) {
        groups.filter { CircleSuccession.openClaim(it) != null && self in CircleSuccession.admins(it) }
            .mapNotNull { editBase(it.id) }
            .forEach { base -> keepWhenAnswered(base, self, nowMs) }
    }

    private fun keepWhenAnswered(base: Group, self: String, nowMs: Long) {
        val open = CircleSuccession.openClaim(base) ?: return
        val own = onOwnPhone(base, open, self, nowMs) ?: return
        if (own.seenAtMs == null) mark(open.claimantId, BuiltInHandlers.CLAIM_SEEN_TYPE, BuiltInHandlers.claimKey(base.id, open), nowMs)
        if (own.state == ClaimOnAdminsDevice.OVER) CircleSuccession.keep(base, self)?.let { send(it, base, nowMs) }
    }

    /** This member claims the circle [circleId]. */
    fun claim(circleId: String, self: String, nowMs: Long): Result<Group> = runCatchingCancellable {
        if (!isAdult()) throw SuccessionRefused(SuccessionRefusal.NOT_ADULT)
        val g = editBase(circleId) ?: throw SuccessionRefused(SuccessionRefusal.NO_CIRCLE)
        val claimed = CircleSuccession.claim(g, self, lastHeardFromAdmins(g), nowMs) ?: throw SuccessionRefused(SuccessionRefusal.NOT_NOW)
        g to claimed
    }.map { (base, claimed) ->
        // This phone holds its own claim from now on (it decides whether the claim makes way for another one).
        claimed.adminClaim?.let { mark(self, BuiltInHandlers.CLAIM_SEEN_TYPE, BuiltInHandlers.claimKey(base.id, it), nowMs) }
        send(claimed, base, nowMs)
    }

    /** This admin keeps its role: the open claim on [circleId] is over. */
    fun keep(circleId: String, self: String, nowMs: Long): Result<Group> = runCatchingCancellable {
        val g = editBase(circleId) ?: throw SuccessionRefused(SuccessionRefusal.NO_CIRCLE)
        g to (CircleSuccession.keep(g, self) ?: throw SuccessionRefused(SuccessionRefusal.CLAIM_OVER))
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

    /**
     * Takes over the circles this device claimed, once their time came, and looks after the ones it took over (run
     * with every share run, under the plan lock). On an admin's own phone it first ends the claims that the phone
     * answered by being there ([keepByBeingThere]).
     */
    fun maintain(self: String, groups: Collection<Group>, nowMs: Long) {
        keepByBeingThere(self, groups, nowMs)
        if (!isAdult()) return
        endAnswered(groups)
        val due = groups.filter { g ->
            CircleSuccession.openClaim(g)?.let { it.claimantId == self && nowMs >= CircleSuccession.takeoverDueAtMs(it) } == true
        }
        for (g in due) {
            val base = editBase(g.id) ?: continue
            val claim = CircleSuccession.openClaim(base)?.takeIf { answeredBy(base, it) == null } ?: continue
            val taken = CircleSuccession.takeOver(base, self, nowMs) ?: continue
            // Noted first: the very message that tells the members names the claim already.
            putOwnTakeovers(ownTakeovers() + (g.id to OwnTakeover(claim.claimedAtMs, claim.effectiveAtMs, nowMs, nowMs)))
            // Ninth audit (1, 6): whom this takeover replaces. Only they can still keep the role and get the circle
            // back. Kept as marks by identity, so that they follow an admin that changes its key.
            val key = BuiltInHandlers.claimKey(g.id, claim)
            CircleSuccession.replacedBy(base, self).forEach { mark(it, BuiltInHandlers.TAKEOVER_REPLACED_TYPE, key, nowMs) }
            send(taken, base, nowMs)
        }
        afterTakeover(self, nowMs)
    }

    /**
     * The claim on which this device took [g] over, for as long as it is an admin of it: named with every update
     * it sends ([CircleWire.TAKEOVER_KEY]), so that a phone that did not follow the takeover can do so later.
     */
    fun takeoverBasis(g: Group, self: String): AdminClaim? =
        ownTakeovers()[g.id]?.takeIf { CircleAdminPolicy.hasAuthority(g, self) }?.let { AdminClaim(self, it.claimedAtMs, it.effectiveAtMs) }

    /**
     * The circles this device took over. An admin whose "keep" arrived only after the takeover gets the circle
     * back ([CircleSuccession.giveBack]); otherwise the circle is repeated to the members every
     * [CircleSuccession.ANNOUNCE_EVERY_MS] for [CircleSuccession.ANNOUNCE_FOR_MS], because every phone follows the
     * takeover only once the admins had their time by its own clock.
     */
    private fun afterTakeover(self: String, nowMs: Long) {
        val notes = ownTakeovers()
        if (notes.isEmpty()) return
        val left = notes.toMutableMap()
        for ((id, note) in notes) {
            val g = editBase(id)?.takeIf { !it.dissolved && CircleAdminPolicy.hasAuthority(it, self) }
            if (g == null) {
                left.remove(id)
                continue
            }
            val age = nowMs - note.takenAtMs
            val claim = AdminClaim(self, note.claimedAtMs, note.effectiveAtMs)
            val keptBy = if (age <= CircleSuccession.GIVE_BACK_MS) marked(g, claim, BuiltInHandlers.KEPT_LATE_TYPE) else emptySet()
            val back = CircleSuccession.giveBack(g, self, keptBy, replaced = marked(g, claim, BuiltInHandlers.TAKEOVER_REPLACED_TYPE))
            if (back != null) {
                left.remove(id)
                putOwnTakeovers(left)
                send(back, g, nowMs)
            } else if (age <= CircleSuccession.ANNOUNCE_FOR_MS && nowMs - note.announcedAtMs >= CircleSuccession.ANNOUNCE_EVERY_MS) {
                if (broadcast(g, nowMs)) left[id] = note.copy(announcedAtMs = nowMs)
            }
        }
        if (left != notes) putOwnTakeovers(left)
    }

    /**
     * The members of [g] that carry a mark of [type] about [claim]: the ones whose "keep" reached this device after
     * it had taken over ([BuiltInHandlers.KEPT_LATE_TYPE], written by the receiver), or the admins its takeover
     * replaced ([BuiltInHandlers.TAKEOVER_REPLACED_TYPE], written by [maintain]). A takeover from before the second
     * kind of mark was written has none, and gives nothing back.
     */
    private fun marked(g: Group, claim: AdminClaim, type: String): Set<String> {
        val key = BuiltInHandlers.claimKey(g.id, claim)
        return (g.members - claim.claimantId).filterTo(HashSet()) { data.inbox().tombstoneVersion(it, type, key) != null }
    }

    private fun mark(author: String, type: String, key: String, nowMs: Long) =
        data.inbox().putTombstone(ReceivedTombstoneRow(author, type, key, nowMs, nowMs))

    /**
     * A member's phone stored a claim that its claimant [author] sent ([after] replaced [before]): it passes the
     * claim on to the admins. A claimant with a changed app could otherwise send its claim to the members only, and
     * the admins would never see what they can keep their role against. Runs inside the receive transaction.
     */
    fun passOn(self: String, before: Group?, after: Group?, author: String, nowMs: Long) {
        val claim = after?.let { CircleSuccession.openClaim(it) }?.takeIf { it.claimantId == author && author != self } ?: return
        if (before == null || claim.sameAs(before.adminClaim) || self !in after.activeMembers) return
        val admins = CircleSuccession.admins(after) - self
        if (self in CircleSuccession.admins(after) || admins.isEmpty()) return
        val payload = CircleWire.encode(after, CircleMerge.between(before, after))
        admins.forEach { sendTo(it, after, payload, nowMs) }
    }

    private fun ownTakeovers(): Map<String, OwnTakeover> = settings.getRaw(TAKEOVERS_KEY)?.takeIf { it.isNotBlank() }?.let { raw ->
        runCatchingCancellable { json.decodeFromString(TAKEOVERS, raw) }.getOrNull()
    }.orEmpty()

    private fun putOwnTakeovers(notes: Map<String, OwnTakeover>) = settings.put(TAKEOVERS_KEY, json.encodeToString(TAKEOVERS, notes))

    private fun dismissed(): Set<String> = settings.getRaw(PROMPT_DISMISSED_KEY)?.takeIf { it.isNotBlank() }?.let { raw ->
        runCatchingCancellable { json.decodeFromString(IDS, raw).toSet() }.getOrNull()
    }.orEmpty()

    companion object {
        /** Circle ids whose sole admin said "not now" to naming a co-admin (no person ids). */
        const val PROMPT_DISMISSED_KEY = "circles.coAdminPromptDismissed"

        /** Circle id -> the dates of the takeover this device made there ([OwnTakeover]; no person ids). */
        const val TAKEOVERS_KEY = "circles.ownTakeovers"
        private val TAKEOVERS = MapSerializer(String.serializer(), OwnTakeover.serializer())
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** The prompt makes sense once there is somebody to choose from besides a single other member. */
        private const val MIN_OTHERS_FOR_PROMPT = 2
        private val IDS = ListSerializer(String.serializer())
        private val json = Json { ignoreUnknownKeys = true }
    }
}
