package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.Settings
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ElapsedTallyPolicy
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.MajorityClaim
import app.pulse4.sharing.MajorityObjection
import app.pulse4.sharing.MajorityState
import app.pulse4.sharing.MajorityStatus
import app.pulse4.sharing.MinorityEndPolicy
import app.pulse4.sharing.SecondGuardianPrompt
import app.pulse4.sharing.SuccessionCheck
import app.pulse4.sharing.SuccessionDelivery
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sharing.SuccessionVeto
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.ui.BirthDatePolicy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** Guardian side: a succession a child's phone announced (`guardian.succession.notice`). */
@Serializable
internal data class SuccessionNotice(
    val succession: GuardianSuccession,
    val receivedAtMs: Long,
    val vetoedAtMs: Long? = null,
    /**
     * Audit 10 (4): the succession completed although this phone refused it, or before this phone had the notice
     * for the veto period ([GuardianSuccessionPolicy.guardianExpectsCompletion]). The guardian is told.
     */
    val unexpected: Boolean = false,
    /** When this phone learnt that the succession completed (its own clock). */
    val completedSeenAtMs: Long? = null,
    /**
     * Tenth audit, follow-up to finding 4: on the phone of the guardian that was replaced, when its supervision of
     * the child ended with the completion ([GuardianSuccessionPolicy.linksEndedForReplaced]); `null` = it did not:
     * no link of this phone ended with it, or the phone is the child's guardian by a newer link.
     */
    val linkEndedAtMs: Long? = null,
) {
    /**
     * Audit 10 (26): a notice is the notice of one child's succession. The id alone names nothing: any sender can
     * choose it, so a notice is kept, found, replaced and refused by the child that sent it together with the id.
     */
    fun isOf(childId: String, successionId: String): Boolean = succession.childId == childId && succession.id == successionId
}

/**
 * Which succession notices a guardian's phone keeps (ninth audit, finding 30). The list used to be the newest 32 of
 * everybody: any contact can send notices that name this phone as the proposed guardian, so a few dozen of them
 * pushed a child's real, waiting notice out, and with it the guardian's way to refuse. Now every sender has a small
 * share of its own, and when the list is full, what goes first is what matters least: notices of successions that
 * are over, then waiting ones of senders this phone is no guardian of, the oldest first.
 */
internal object SuccessionNoticeShelf {
    const val MAX_PER_CHILD = 6
    const val MAX_TOTAL = 32

    fun kept(list: List<SuccessionNotice>, linkedChildren: Set<String>): List<SuccessionNotice> {
        val drop = HashSet<SuccessionNotice>()
        for ((_, own) in list.groupBy { it.succession.childId }) drop += surplus(own, MAX_PER_CHILD, linkedChildren)
        val left = list.filterNot { it in drop }
        return left - surplus(left, MAX_TOTAL, linkedChildren).toSet()
    }

    /** What of [list] has to go so that [max] are left. */
    private fun surplus(list: List<SuccessionNotice>, max: Int, linkedChildren: Set<String>): List<SuccessionNotice> {
        if (list.size <= max) return emptyList()
        val order = list.withIndex().sortedWith(
            compareBy<IndexedValue<SuccessionNotice>> { rank(it.value, linkedChildren) }.thenBy { it.index },
        )
        return order.take(list.size - max).map { it.value }
    }

    private fun rank(n: SuccessionNotice, linkedChildren: Set<String>): Int = when {
        n.succession.status != SuccessionStatus.WAITING -> 0
        n.succession.childId !in linkedChildren -> 1
        else -> 2
    }
}

/** Guardian side: a child's announcement that its supervision ends by birth date (`guardian.age.majority`). */
@Serializable
internal data class MajorityNotice(
    val claim: MajorityClaim,
    val receivedAtMs: Long,
    val objectedAtMs: Long? = null,
    val releasedAtMs: Long? = null,
    /**
     * The release did not come the way the rule says (this phone never had the claim for the whole period, or its
     * objection arrived too late). The supervision is over on the child's phone all the same; the guardian is told.
     */
    val unexpected: Boolean = false,
)

/**
 * What an incoming family-continuity message asks of the person on this phone, for a system notification (review
 * H2-03 builds the notifier). The other party's identity comes with it.
 */
internal enum class FamilyNoticeKind {
    /** Guardian's phone: a child replaces a guardian; the person can refuse while the veto period runs. */
    SUCCESSION_TO_REVIEW,

    /** Child's phone: a guardian refused a replacement. */
    SUCCESSION_REFUSED,

    /** Guardian's phone: a child replaced a guardian over this phone's refusal, or before its person had the veto period. */
    SUCCESSION_COMPLETED_UNEXPECTED,

    /** Guardian's phone: a child's phone reports coming of age by the birth date; the person can object. */
    MAJORITY_TO_REVIEW,

    /** Guardian's phone: the supervision of a child ended by the birth date. */
    MAJORITY_RELEASED,

    /** Child's phone: a guardian objected to the end of the supervision. */
    MAJORITY_OBJECTED,
}

/** The succession may not start; [check] says why. */
internal class SuccessionRefusedException(val check: SuccessionCheck) : IllegalStateException(check.name)

/**
 * The waiting periods of a guardian succession and of the end of minority. A release build always uses the policy
 * values; a debug build can shorten both for a manual test on real phones (the debug command `family_window_minutes`
 * writes [DEBUG_KEY]). Only new successions and claims take the shorter period; the waiting ones keep theirs.
 */
internal data class FamilyWindows(
    val vetoMs: Long = GuardianSuccessionPolicy.VETO_WINDOW_MS,
    val objectionMs: Long = MinorityEndPolicy.OBJECTION_WINDOW_MS,
) {
    companion object {
        /** Debug builds only: one waiting period in milliseconds for both; blank or missing means the policy values. */
        const val DEBUG_KEY = "debug.familyWindowMs"

        fun of(debug: Boolean, getRaw: (String) -> String?): FamilyWindows {
            val override = if (debug) getRaw(DEBUG_KEY)?.trim()?.toLongOrNull()?.takeIf { it > 0 } else null
            return override?.let { FamilyWindows(vetoMs = it, objectionMs = it) } ?: FamilyWindows()
        }
    }
}

/**
 * Review B-05: what keeps a minor's family working when a guardian's phone is gone and when the minor comes of age.
 *
 * - Guardian succession (child's phone): a guardian's new identity, paired in person through the ordinary contact
 *   pairing, replaces the old one after [GuardianSuccessionPolicy.VETO_WINDOW_MS] counted by the phone itself. The old
 *   key and every other guardian get a notice and can refuse. A separate path: the checks of `GUARDIAN_ADD` (including
 *   a guardian whose link was removed) stay as they are; next to another guardian the successor still needs that
 *   guardian's ordinary approval, and a removed guardian never comes back through it.
 * - Ghost guardians: the replaced identity is retired at the end, so it stops taking a slot of the guardian cap, and the
 *   successor's acceptance waits even when the family is at the cap.
 * - The second-guardian hint for a minor with one guardian.
 * - End of minority by the birth date entered on the phone ([MinorityEndPolicy]); the date itself never leaves the
 *   phone.
 *
 * Both paths take power from a guardian on the word of the child's phone, so the notices are followed up: the phone
 * watches what each guardian's phone answered ([observeSuccession], [observeClaim]), repeats the notice while it
 * waits, and the waiting periods run from the moment a guardian's phone confirmed that it shows the notice.
 *
 * Everything that changes state runs inside one database transaction; the handlers run inside the receiver's.
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal class FamilyContinuityService(
    private val db: AppDatabase,
    private val settings: Settings,
    private val share: ShareService,
    private val identity: IdentityService,
    private val selfId: () -> String,
    /** `SystemClock.elapsedRealtime()`: waiting periods count time the phone really saw passing. */
    private val realtime: () -> Long,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val onUrgent: () -> Unit = {},
    /**
     * An incoming message asks something of the person ([FamilyNoticeKind], the other party). Runs inside the
     * receiver's transaction after the state is saved: it may post a notification, nothing else.
     */
    private val onIncoming: (FamilyNoticeKind, String) -> Unit = { _, _ -> },
    /** The waiting periods for new successions and claims; the policy values except in a debug build. */
    private val windows: () -> FamilyWindows = { FamilyWindows() },
) {
    private val json = Wire.json
    private val consent get() = share.consent

    private fun <T> loadList(key: String, serializer: KSerializer<T>): List<T> =
        settings.getRaw(key)?.takeIf { it.isNotBlank() }
            ?.let { runCatchingCancellable { json.decodeFromString(ListSerializer(serializer), it) }.getOrNull() }
            .orEmpty()

    private fun <T> saveList(key: String, serializer: KSerializer<T>, list: List<T>) =
        settings.put(key, json.encodeToString(ListSerializer(serializer), list))

    private fun inTransaction(block: () -> Unit) = db.runInTransaction { block() }

    // ------------------------------------------------------------------ child: guardian succession

    fun successions(): List<GuardianSuccession> = loadList(KEY_SUCCESSIONS, GuardianSuccession.serializer())

    private fun saveSuccessions(list: List<GuardianSuccession>) =
        saveList(KEY_SUCCESSIONS, GuardianSuccession.serializer(), list.takeLast(MAX_RECORDS))

    /** Verified guardian links of this child (qualified or not): the guardians a succession can replace. */
    fun guardianLinks(self: String = selfId()): List<FamilyLink> =
        consent.links().filter { GuardianConsentPolicy.isGuardianLink(it, self) }

    /** For the screen: may [newGuardianId] replace [oldGuardianId] now? */
    fun checkSuccession(oldGuardianId: String, newGuardianId: String): SuccessionCheck {
        val check = GuardianSuccessionPolicy.canStart(consent.ageState(), selfId(), oldGuardianId, newGuardianId, consent.links(), successions())
        return if (check.ok && refusedAsGuardian(newGuardianId) != null) SuccessionCheck.REFUSED_AS_GUARDIAN else check
    }

    /**
     * The guardian who refused [candidate] as a further guardian in the newest decided `GUARDIAN_ADD` request, or
     * `null`. While the successor's acceptance waits, the ordinary request to add it goes to the guardians as well (it
     * is what a guardian's phone with an older version of the app shows): a "no" there is a "no" to the succession.
     */
    private fun refusedAsGuardian(candidate: String): String? =
        consent.items(ConsentRole.CHILD_OUT)
            .filter { it.subject == ConsentSubject.GUARDIAN_ADD && it.subjectId == candidate && it.status in DECIDED }
            .maxByOrNull { it.permissionVersion }
            ?.takeIf { it.status == ConsentStatus.REJECTED }
            ?.let { it.decision?.guardianId.orEmpty() }

    /**
     * Starts replacing [oldGuardianId] by [newGuardianId]. The new identity must be a contact paired in person. Its link
     * request goes out at once (unless it already is a guardian); the guardians, the old identity included, are told.
     */
    fun startSuccession(oldGuardianId: String, newGuardianId: String, nowMs: Long = System.currentTimeMillis()): Result<GuardianSuccession> {
        val result = runCatchingCancellable {
            val self = selfId()
            val newContact = db.contacts().get(newGuardianId)?.takeIf { it.verifiedAtMs > 0 && contactEd25519Key(it) != null }
            requireNotNull(newContact) { "The new identity has to be paired in person first" }
            val oldContact = db.contacts().get(oldGuardianId)
            var started: GuardianSuccession? = null
            inTransaction {
                val links = consent.links()
                val check = checkSuccession(oldGuardianId, newGuardianId)
                if (!check.ok) throw SuccessionRefusedException(check)
                val linkId = successorLink(self, newContact, links, nowMs)
                val s = GuardianSuccessionPolicy.start(
                    id = newId(), childId = self, oldGuardianId = oldGuardianId, oldGuardianName = oldContact?.displayName.orEmpty(),
                    newGuardianId = newGuardianId, newGuardianName = newContact.displayName, newLinkId = linkId, nowMs = nowMs,
                    realtimeMs = realtime(), oldGuardianKeyB64 = oldContact?.publicKeyB64.orEmpty(), vetoWindowMs = windows().vetoMs,
                )
                // What the old phone sent before the start is no sign of life later on.
                val marked = GuardianSuccessionPolicy.withReceiptMark(s, db.inbox().lastReceiptMark(oldGuardianId) ?: 0L)
                val announced = announce(self, marked, nowMs)
                saveSuccessions(successions() + announced)
                started = announced
            }
            requireNotNull(started)
        }
        if (result.isSuccess) onUrgent() else settings.invalidate(setOf(KEY_SUCCESSIONS))
        return result
    }

    /** The successor's link: its guardian link, an open request of this phone, or a new request. */
    private fun successorLink(self: String, newContact: ContactRow, links: List<FamilyLink>, nowMs: Long): String {
        val existing = links.firstOrNull { GuardianConsentPolicy.isGuardianLink(it, self) && it.parentId == newContact.identity }
            ?: links.firstOrNull {
                it.childId == self && it.parentId == newContact.identity && it.status == FamilyLinkStatus.PENDING && it.initiator == self
            }
        if (existing != null) return existing.id
        // Not through sendChildFamilyLinkRequest: the guardian cap and the GUARDIAN_ADD request wait for the end.
        val link = FamilyLinkPolicy.createChildRequest(newId(), newContact.identity, self, nowMs)
        consent.putLink(link)
        consent.emitFamilyLinkRequest(self, link, nowMs)
        return link.id
    }

    /**
     * Sends the succession as the guardians, the old and the new identity see it, and returns it with the sent notices
     * noted. A waiting succession is announced again and again ([GuardianSuccessionPolicy.reminderDue]); the earlier
     * copy for the same phone is taken out of the queue, so a phone that is gone does not collect them.
     */
    private fun announce(self: String, s: GuardianSuccession, nowMs: Long): GuardianSuccession {
        val waiting = s.status == SuccessionStatus.WAITING
        val payload = json.encodeToString(GuardianSuccession.serializer(), s.copy(elapsed = null, delivery = null, sinceRefusal = null))
        val version = if (waiting) FIRST_NOTICE_VERSION + s.reminder else END_NOTICE_VERSION
        val recipients = LinkedHashSet<String>()
        guardianLinks(self).mapTo(recipients) { it.parentId }
        recipients += s.oldGuardianId
        recipients += s.newGuardianId
        recipients -= self
        // Whatever still waits in the queue for this succession is out of date now, whoever it was for.
        s.delivery?.sent?.values?.forEach(::cancelOpen)
        // Audit 10 (4): the replaced identity is told about the completion as well. It is no contact any more, but
        // its key is kept for this farewell ([replace]); a phone that still exists learns that it was replaced, and
        // shows it as unexpected when it had refused.
        var noted = s
        recipients.forEach { r ->
            val eventId = consent.emit(self, r, Kinds.GUARDIAN_SUCCESSION_NOTICE, OBJECT_SUCCESSION, s.id, version, payload, nowMs)
            if (waiting) noted = GuardianSuccessionPolicy.noteSent(noted, r, eventId)
        }
        return noted
    }

    /** Notices that were repeated or are over leave the queue; what the other phone already answered stays as it is. */
    private fun cancelOpen(eventIds: List<String>) = eventIds.forEach { id ->
        val row = db.outbox().find(id) ?: return@forEach
        if (row.state in OPEN_NOTICE_STATES) db.outbox().update(row.copy(state = DeliveryState.CANCELLED.name, lastError = SUPERSEDED_NOTICE))
    }

    /**
     * What the phones answered to the notices of the waiting succession [s]. A confirmation from the replaced guardian
     * or another guardian starts the veto period; any other answer of the replaced guardian's phone, or a message
     * from it, shows that the phone is in use and not lost.
     */
    private fun observeSuccession(s: GuardianSuccession, links: List<FamilyLink>, records: List<ConsentRecord>): GuardianSuccession {
        val delivery = s.delivery ?: return s
        val informers = GuardianSuccessionPolicy.informers(s, links, records)
        // Audit 10 (4): what the phone took from the guardians who confirmed, looked at before this run's answers.
        var out = GuardianSuccessionPolicy.sampleHearing(s, ::receiptMark)
        val open = LinkedHashMap<String, List<String>>()
        for ((recipient, ids) in delivery.sent) {
            val answers = ids.associateWith { answerOf(db.outbox().find(it)) }
            if (recipient in informers && NoticeAnswer.SHOWN in answers.values) {
                out = GuardianSuccessionPolicy.noteInformed(out, recipient, receiptMark(recipient))
            }
            if (recipient == s.oldGuardianId && NoticeAnswer.REFUSED in answers.values) out = GuardianSuccessionPolicy.noteOldAlive(out)
            val waiting = ids.filter { answers[it] == NoticeAnswer.NONE }
            if (waiting.isNotEmpty()) open[recipient] = waiting
        }
        out = out.copy(delivery = (out.delivery ?: delivery).copy(sent = open))
        // Any message or ACK of the replaced identity since the last look, counted by receipts and not by a clock.
        val mark = db.inbox().lastReceiptMark(s.oldGuardianId) ?: 0L
        return if (mark > (delivery.oldReceiptMark ?: 0L)) GuardianSuccessionPolicy.noteOldAlive(out, mark) else out
    }

    /** The newest receipt of [identity]: grows with every message or ACK this phone takes from it. */
    private fun receiptMark(identity: String): Long = db.inbox().lastReceiptMark(identity) ?: 0L

    /**
     * Reports an incoming message to [onIncoming]. The hook runs inside the receive transaction, so its failure must
     * never undo what the message did: an exception from a notifier would otherwise roll back a guardian's refusal or
     * objection and answer it with a rejection, which the guardian's phone does not send again.
     */
    private fun tell(kind: FamilyNoticeKind, other: String) {
        runCatchingCancellable { onIncoming(kind, other) }.onFailure { e -> PLog.w(TAG, e) { "Notice hook failed for $kind" } }
    }

    /** The child stops a waiting succession (wrong person picked, the old phone turned up). */
    fun cancelSuccession(id: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        var done = false
        inTransaction {
            val s = successions().firstOrNull { it.id == id && it.status == SuccessionStatus.WAITING } ?: return@inTransaction
            end(selfId(), s, SuccessionStatus.CANCELLED, null, nowMs)
            done = true
        }
        if (done) onUrgent()
        return done
    }

    /** Ends a waiting succession without the replacement; a link request made for it is withdrawn. */
    private fun end(self: String, s: GuardianSuccession, status: SuccessionStatus, by: String?, nowMs: Long) {
        val ended = GuardianSuccessionPolicy.ended(s, status, by, nowMs, realtime())
        saveSuccessions(successions().map { if (it.id == s.id) ended else it })
        withdrawSuccessorRequests(self, s, nowMs)
        announce(self, ended, nowMs)
    }

    /**
     * A phone that is no longer a minor's replaces nobody: waiting successions end and their link requests are
     * withdrawn, so that a late acceptance cannot put the adult back under a guardian (sixth audit, finding 1, for the
     * requests this service made).
     */
    private fun cancelSuccessionsOfAdult(self: String, nowMs: Long) {
        if (successions().none { it.status == SuccessionStatus.WAITING }) return
        inTransaction {
            successions().filter { it.status == SuccessionStatus.WAITING }.forEach { end(self, it, SuccessionStatus.CANCELLED, null, nowMs) }
        }
        onUrgent()
    }

    private fun withdrawSuccessorRequests(self: String, s: GuardianSuccession, nowMs: Long) {
        val link = consent.links().firstOrNull { it.id == s.newLinkId }
        if (link != null && link.status == FamilyLinkStatus.PENDING && link.initiator == self) {
            consent.revokeFamilyLink(link.id, nowMs).onFailure { e -> PLog.w(TAG, e) { "Successor link not withdrawn" } }
        }
        consent.items(ConsentRole.CHILD_OUT)
            .filter { it.subject == ConsentSubject.GUARDIAN_ADD && it.subjectId == s.newGuardianId && it.status == ConsentStatus.PENDING }
            .forEach { consent.withdrawRequest(it.requestId) }
    }

    /** Inbound `guardian.succession.veto` (child's phone): the old key or another guardian refuses. */
    fun onSuccessionVeto(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val veto = runCatchingCancellable { json.decodeFromString(SuccessionVeto.serializer(), payload) }.getOrNull()
        val s = veto?.takeIf { it.childId == self }?.let { v -> successions().firstOrNull { it.id == v.successionId } }
        return when {
            veto == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            s == null -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            s.status != SuccessionStatus.WAITING -> HandlerResult.Stale
            !GuardianSuccessionPolicy.mayVeto(s, author, consent.links()) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            else -> {
                end(self, s, SuccessionStatus.VETOED, author, nowMs)
                tell(FamilyNoticeKind.SUCCESSION_REFUSED, author)
                HandlerResult.Applied
            }
        }
    }

    /** From the share run: counts the veto periods and completes what is due. */
    private fun tickSuccessions(self: String, nowMs: Long) {
        val rt = realtime()
        val due = ArrayList<GuardianSuccession>()
        inTransaction {
            val all = successions()
            // A refused replacement is sampled too while its pause lasts (ninth audit, 25).
            if (all.none { it.status == SuccessionStatus.WAITING || GuardianSuccessionPolicy.refusedRecently(it) }) return@inTransaction
            val links = consent.links()
            // Audit 10 (33): only the replaced guardian and the qualified guardians start the veto period.
            val records = consent.verifiedChildRecords(self)
            all.filter { it.status == SuccessionStatus.WAITING }.forEach { s ->
                refusedAsGuardian(s.newGuardianId)?.let { by -> end(self, s, SuccessionStatus.VETOED, by.ifEmpty { null }, nowMs) }
            }
            val ticked = successions().map { s ->
                if (s.status != SuccessionStatus.WAITING) return@map GuardianSuccessionPolicy.tick(s, nowMs, rt)
                val seen = observeSuccession(GuardianSuccessionPolicy.tick(s, nowMs, rt), links, records)
                // While it waits the notice goes out again, so that a guardian is alerted more than once.
                if (GuardianSuccessionPolicy.reminderDue(seen)) announce(self, seen.copy(reminder = seen.reminder + 1), nowMs) else seen
            }
            saveSuccessions(ticked)
            // Audit 10 (4): due only when the guardians who confirmed were heard from after the veto period.
            due += ticked.filter { GuardianSuccessionPolicy.canComplete(it, links, records, newLinkAccepted = true) }
        }
        due.forEach { s ->
            runCatchingCancellable { complete(self, s.id, nowMs) }
                .onFailure { e -> PLog.w(TAG, e) { "Guardian succession not completed; retried at the next run" } }
        }
    }

    private class SuccessionChanged : RuntimeException()

    /**
     * The veto period is over. The successor's phone has to have accepted the link; with no other guardian it becomes
     * the founding guardian, next to other guardians it keeps waiting for their ordinary approval. Then the old
     * identity is replaced in every relationship and its link retired, all in one transaction.
     */
    private fun complete(self: String, id: String, nowMs: Long) {
        val s = successions().firstOrNull { it.id == id && it.status == SuccessionStatus.WAITING } ?: return
        val due = dueReplacement(self, s)
        when {
            due == null ->
                // The old guardian left by itself, the new identity refused the link or was removed: nothing to replace.
                inTransaction { successions().firstOrNull { it.id == id && it.status == SuccessionStatus.WAITING }?.let { end(self, it, SuccessionStatus.CANCELLED, null, nowMs) } }
            due.ready -> replace(self, s, due, nowMs)
        }
    }

    /** What the completion of [s] replaces, `null` when there is nothing left to replace. */
    private class Replacement(
        val oldLink: FamilyLink,
        val newLink: FamilyLink,
        val newContact: ContactRow,
        val newVerified: Boolean,
        /** No other guardian: the successor becomes the founding guardian. */
        val sole: Boolean,
        /** The veto period passed and the successor's phone accepted the link. */
        val ready: Boolean,
    )

    private fun dueReplacement(self: String, s: GuardianSuccession): Replacement? {
        val links = consent.links()
        val oldLink = links.firstOrNull { GuardianConsentPolicy.isGuardianLink(it, self) && it.parentId == s.oldGuardianId }
        val newLink = links.firstOrNull { it.id == s.newLinkId }?.takeIf { it.status !in GONE }
        val newContact = db.contacts().get(s.newGuardianId)
        if (oldLink == null || newLink == null || newContact == null) return null
        val newVerified = GuardianConsentPolicy.isGuardianLink(newLink, self)
        val parked = newLink.status == FamilyLinkStatus.PENDING && consent.isAcceptanceParked(newLink.id)
        val others = links.filter { GuardianConsentPolicy.isGuardianLink(it, self) && it.parentId != s.oldGuardianId && it.parentId != s.newGuardianId }
            .mapTo(HashSet()) { it.parentId }
        val sole = others.isEmpty()
        // Silence replaces a guardian only when nobody else could vouch for the new identity: there is no other guardian,
        // or each of them is being replaced as well (a family that lost all its phones). Next to a guardian who can
        // answer, the replacement waits for that guardian's ordinary approval of the new identity, however long it
        // takes. At the guardian cap the ordinary request cannot go out before the dead identity frees its slot, so
        // there the veto period alone decides, as before.
        val beingReplaced = successions().filter { it.status == SuccessionStatus.WAITING && it.id != s.id }.mapTo(HashSet()) { it.oldGuardianId }
        val atCap = consent.verifiedGuardianIds(self).size >= GuardianConsentPolicy.MAX_GUARDIANS
        val bySilence = (others - beingReplaced).isEmpty() || atCap
        val accepted = newVerified || (parked && bySilence)
        return Replacement(oldLink, newLink, newContact, newVerified, sole, GuardianSuccessionPolicy.canComplete(s, links, consent.verifiedChildRecords(self), accepted))
    }

    private fun replace(self: String, s: GuardianSuccession, r: Replacement, nowMs: Long) {
        val oldContact = db.contacts().get(s.oldGuardianId)
        val oldKey = oldContact?.publicKeyB64 ?: s.oldGuardianKeyB64
        var before: List<GuardianSuccession> = emptyList()
        var successorVerified = false
        try {
            identity.applyGuardianSuccession(
                self, s.oldGuardianId, oldKey, r.newContact, nowMs,
                before = {
                    before = successions()
                    if (before.none { it.id == s.id && it.status == SuccessionStatus.WAITING }) throw SuccessionChanged()
                    // A guardian who answered the ordinary request to add the successor with "no" refused the succession too.
                    if (refusedAsGuardian(s.newGuardianId) != null) throw SuccessionChanged()
                    if (!r.newVerified && r.sole) successorVerified = verifySuccessor(self, r.newLink, nowMs)
                },
                retire = { consent.retireReplacedGuardian(self, r.oldLink, nowMs) },
                after = {
                    // Written over the remapped copy: the record keeps naming the replaced identity.
                    val waited = before.first { it.id == s.id }
                    val done = s.copy(
                        status = SuccessionStatus.COMPLETED, finishedAtMs = nowMs, elapsed = waited.elapsed, reminder = waited.reminder, delivery = waited.delivery,
                    )
                    saveSuccessions(before.map { if (it.id == s.id) done else it })
                    // The replaced identity's key stays until the notice of the end reached it (or two weeks passed).
                    share.keepKeyForFarewell(oldContact, s.oldGuardianId, nowMs)
                    announce(self, done, nowMs)
                },
            )
        } catch (_: SuccessionChanged) {
            settings.invalidate(setOf(KEY_SUCCESSIONS))
            return
        }
        consent.finalizeAwaitingLinks(self, nowMs)
        if (successorVerified) consent.syncApprovedConsentsToGuardian(self, s.newGuardianId, nowMs)
        share.requestFullSharePlan()
        onUrgent()
        PLog.i(TAG) { "Guardian succession completed" }
    }

    /** With no other guardian, the successor's parked acceptance makes it the founding guardian; `true` when it did. */
    private fun verifySuccessor(self: String, newLink: FamilyLink, nowMs: Long): Boolean {
        if (!consent.isAcceptanceParked(newLink.id)) throw SuccessionChanged()
        val verified = consent.verifySuccessorLink(self, newLink.id, nowMs) != null
        check(verified) { "Successor link not verified" }
        return true
    }

    // ------------------------------------------------------------------ guardian: succession notices

    fun successionNotices(): List<SuccessionNotice> = loadList(KEY_SUCCESSION_NOTICES, SuccessionNotice.serializer())

    private fun saveNotices(list: List<SuccessionNotice>) =
        saveList(KEY_SUCCESSION_NOTICES, SuccessionNotice.serializer(), SuccessionNoticeShelf.kept(list, linkedChildren(selfId())))

    /** The children this phone is a guardian of, or was asked to become one of. */
    private fun linkedChildren(self: String): Set<String> =
        consent.links().filter { it.parentId == self && it.status in LINKED }.mapTo(HashSet()) { it.childId }

    /**
     * Inbound `guardian.succession.notice` (old, new or co-guardian's phone). A waiting succession is announced again
     * and again: every repetition alerts the person once more, until this phone refused or the succession ended.
     */
    fun onSuccessionNotice(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val s = runCatchingCancellable { json.decodeFromString(GuardianSuccession.serializer(), payload) }.getOrNull()
            ?.copy(elapsed = null, delivery = null, sinceRefusal = null)
        val all = successionNotices()
        // Ninth audit (3): a notice belongs to the child that sent it. The one kept under an id used to be looked up
        // by the id alone, so anybody who knew the id of a waiting succession (the proposed guardian, a co-guardian)
        // could send a notice of its own with that id and an end state: it replaced the child's waiting notice,
        // and the guardian could no longer refuse a replacement whose veto period was already running.
        // Audit 10 (26): the answer to that was to refuse an id that another sender already used, and then whoever
        // sent first owned the id: the same peer sent its own notice ahead of the child's, and the child's real one
        // was refused. A notice is now kept under the child and the id together ([SuccessionNotice.isOf]): each
        // sender has its own notices, and nobody's notice replaces, hides or blocks another sender's.
        val existing = s?.let { n -> all.firstOrNull { it.isOf(author, n.id) } }
        return when {
            s == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            s.childId != author || !concernsMe(self, s) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            existing != null && !changes(existing.succession, s) -> HandlerResult.Stale
            else -> {
                saveNotices(all.filter { it !== existing } + takeNotice(self, s, existing, nowMs))
                HandlerResult.Applied
            }
        }
    }

    /** Once a notice is known, only a repetition (a higher [GuardianSuccession.reminder]) or the end of a waiting succession changes it. */
    private fun changes(known: GuardianSuccession, s: GuardianSuccession): Boolean {
        if (known.status != SuccessionStatus.WAITING) return false
        return s.status != SuccessionStatus.WAITING || s.reminder > known.reminder
    }

    /** The notice as this phone keeps it; a waiting one alerts the person, or is declined when this phone is a minor's. */
    private fun takeNotice(self: String, s: GuardianSuccession, existing: SuccessionNotice?, nowMs: Long): SuccessionNotice {
        val notice = SuccessionNotice(s, existing?.receivedAtMs ?: nowMs, existing?.vetoedAtMs)
        val open = s.status == SuccessionStatus.WAITING && notice.vetoedAtMs == null
        return when {
            s.status == SuccessionStatus.COMPLETED -> completedNotice(self, notice, existing, nowMs)
            // Audit 10 (4): the child's phone still waits although this phone refused: the refusal has not arrived
            // (yet), so it goes out again with every repetition of the notice.
            s.status == SuccessionStatus.WAITING && existing?.vetoedAtMs != null -> notice.also { emitVeto(self, s, nowMs) }
            !open -> notice
            self != s.newGuardianId -> notice.also { tell(FamilyNoticeKind.SUCCESSION_TO_REVIEW, s.childId) }
            // A minor is nobody's guardian: its phone declines by itself (the age is only what that phone says).
            consent.ageState() == AgeState.MINOR -> notice.copy(vetoedAtMs = nowMs).also { emitVeto(self, s, nowMs) }
            else -> notice
        }
    }

    /**
     * Audit 10 (4): the child's phone completed the succession. A guardian whose refusal did not count, or who never
     * had the veto period, is told that it did not go by the rule.
     *
     * Follow-up: on the phone of the guardian that was replaced, the link to the child ends with it. The phone used
     * to keep it, and went on listing the child as one it supervises. Which link ends, and that only the completion
     * of a succession this phone saw waiting ends one, is the rule of
     * [GuardianSuccessionPolicy.linksEndedForReplaced]; the notice and what the guardian decided stay as they are,
     * and so does the mark of a completion that broke the rule.
     */
    private fun completedNotice(self: String, notice: SuccessionNotice, existing: SuccessionNotice?, nowMs: Long): SuccessionNotice {
        val s = notice.succession
        val expected = GuardianSuccessionPolicy.guardianExpectsCompletion(
            s, s.childId, self, vetoed = existing?.vetoedAtMs != null, heldMs = existing?.let { nowMs - it.receivedAtMs }, windowMs = windows().vetoMs,
        )
        if (!expected) tell(FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED, s.childId)
        val over = GuardianSuccessionPolicy.linksEndedForReplaced(s, existing?.succession, existing?.receivedAtMs, self, consent.links())
            .map { consent.endReplacedGuardianLink(self, it, nowMs) }
            .any { it }
        return notice.copy(unexpected = !expected, completedSeenAtMs = nowMs, linkEndedAtMs = nowMs.takeIf { over })
    }

    private fun emitVeto(self: String, s: GuardianSuccession, nowMs: Long) {
        val veto = SuccessionVeto(successionId = s.id, childId = s.childId, vetoedAtMs = nowMs)
        consent.emit(
            self, s.childId, Kinds.GUARDIAN_SUCCESSION_VETO, OBJECT_SUCCESSION, s.id, nowMs,
            json.encodeToString(SuccessionVeto.serializer(), veto), nowMs,
        )
    }

    /** This phone is a guardian (or asked to become one) of the child, or the old or the new identity of [s]. */
    private fun concernsMe(self: String, s: GuardianSuccession): Boolean =
        self == s.newGuardianId || self == s.oldGuardianId ||
            consent.links().any { it.parentId == self && it.childId == s.childId && it.status in LINKED }

    /**
     * Guardian: "this is not my new phone" / "this must not happen"; the proposed identity: "not me". The notice is
     * named by the child that sent it and its id (audit 10, finding 26): the refusal goes to that child and marks
     * that notice only, whatever other senders keep under the same id.
     */
    fun vetoSuccession(childId: String, successionId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val result = runCatchingCancellable {
            val self = selfId()
            inTransaction {
                val all = successionNotices()
                val n = requireNotNull(all.firstOrNull { it.isOf(childId, successionId) }) { "Unknown succession" }
                check(n.succession.status == SuccessionStatus.WAITING) { "The succession is no longer waiting" }
                check(n.vetoedAtMs == null) { "Already refused" }
                emitVeto(self, n.succession, nowMs)
                saveNotices(all.map { if (it.isOf(childId, successionId)) it.copy(vetoedAtMs = nowMs) else it })
            }
        }
        if (result.isSuccess) onUrgent() else settings.invalidate(setOf(KEY_SUCCESSION_NOTICES))
        return result
    }

    // ------------------------------------------------------------------ child: second guardian

    fun secondGuardianPromptVisible(nowMs: Long = System.currentTimeMillis()): Boolean {
        val self = selfId()
        return SecondGuardianPrompt.shouldShow(
            consent.ageState(), self, consent.links(), consent.verifiedChildRecords(self),
            dismissed = settings.getRaw(KEY_PROMPT_DISMISSED) == "1",
            snoozedUntilMs = settings.getRaw(KEY_PROMPT_SNOOZED_UNTIL)?.toLongOrNull(),
            nowMs = nowMs,
        )
    }

    fun snoozeSecondGuardianPrompt(nowMs: Long = System.currentTimeMillis()) =
        settings.put(KEY_PROMPT_SNOOZED_UNTIL, (nowMs + SecondGuardianPrompt.SNOOZE_MS).toString())

    fun dismissSecondGuardianPrompt() = settings.put(KEY_PROMPT_DISMISSED, "1")

    // ------------------------------------------------------------------ child: end of minority

    fun majority(): MajorityState? =
        settings.getRaw(KEY_MAJORITY)?.takeIf { it.isNotBlank() }
            ?.let { runCatchingCancellable { json.decodeFromString(MajorityState.serializer(), it) }.getOrNull() }

    private fun saveMajority(state: MajorityState) = settings.put(KEY_MAJORITY, json.encodeToString(MajorityState.serializer(), state))

    private fun today(nowMs: Long): LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone()).toLocalDate()

    /** The stored birth date (never sent anywhere), or `null`. */
    fun birthDate(): LocalDate? = BirthDatePolicy.fromStored(settings.getRaw(KEY_BIRTH_DATE))

    /** Verified guardians of this child: the phones whose people may object to the end of the supervision. */
    fun majorityGuardians(self: String = selfId()): Set<String> = consent.verifiedGuardianIds(self)

    /**
     * Announces majority, follows what the guardians' phones answered, repeats the claim, counts the objection period
     * and ends the supervision when the rule of [MinorityEndPolicy] allows it.
     */
    private fun tickMajority(self: String, nowMs: Long) {
        val birth = birthDate()
        if (birth == null && majority() == null) return
        val today = today(nowMs)
        val rt = realtime()
        var changed = false
        inTransaction {
            val record = consent.age.current()
            if (record.state != AgeState.MINOR) return@inTransaction
            val guardians = majorityGuardians(self)
            var state = majority()?.let { MinorityEndPolicy.tick(it, nowMs, rt) }
            if (state != null && MinorityEndPolicy.mustWithdraw(state, birth, today, nowMs)) {
                withdrawClaim(self, state, nowMs)
                state = null
                changed = true
            }
            state = state?.let(::observeClaim)?.let { MinorityEndPolicy.sampleHearing(it, ::receiptMark) }
            when {
                MinorityEndPolicy.canSelfRelease(
                    state, record.state, birth, today, guardians, record.source, consent.age.guardianLinkEverVerified(),
                ) -> {
                    releaseByBirthDate(self, state, nowMs, rt)
                    changed = true
                }
                birth != null && MinorityEndPolicy.canClaim(record.state, birth, today, state, record.source) -> {
                    val claimed = MinorityEndPolicy.claim(self, birth, today, nowMs, rt, windows().objectionMs)
                    saveMajority(sendClaim(self, claimed, guardians, nowMs))
                    changed = true
                }
                state != null -> saveMajority(repeatClaim(self, state, guardians, nowMs))
            }
        }
        if (changed) onUrgent()
    }

    /** Sends the claim to [recipients]; the earlier copy for the same phone leaves the queue. */
    private fun sendClaim(self: String, state: MajorityState, recipients: Set<String>, nowMs: Long): MajorityState {
        val payload = json.encodeToString(MajorityClaim.serializer(), state.claim)
        var noted = state
        recipients.forEach { g ->
            cancelOpen(state.sent[g].orEmpty())
            val eventId = consent.emit(self, g, Kinds.GUARDIAN_AGE_MAJORITY, OBJECT_MAJORITY, self, state.claim.claimedAtMs, payload, nowMs)
            noted = MinorityEndPolicy.noteSent(noted, g, eventId)
        }
        return noted
    }

    /** A guardian who joined since the claim gets it now; everybody gets it again when a reminder is due. */
    private fun repeatClaim(self: String, state: MajorityState, guardians: Set<String>, nowMs: Long): MajorityState {
        val unsent = guardians.filterTo(LinkedHashSet()) { it !in state.sent && it !in state.heard }
        return when {
            state.claim.status != MajorityStatus.CLAIMED || state.objectedBy != null -> state
            MinorityEndPolicy.reminderDue(state) && guardians.isNotEmpty() ->
                sendClaim(self, state.copy(claim = state.claim.copy(reminder = state.claim.reminder + 1)), guardians, nowMs)
            unsent.isEmpty() -> state
            else -> sendClaim(self, state, unsent, nowMs)
        }
    }

    /**
     * What the guardians' phones answered: a phone that took the claim has it on its screen from now on. A guardian
     * whose phone refused it (an older version of the app) stays listed with nothing open, so the claim goes to it
     * again with the next reminder and not with every run.
     */
    private fun observeClaim(state: MajorityState): MajorityState {
        var out = state
        val open = LinkedHashMap<String, List<String>>()
        for ((guardian, ids) in state.sent) {
            val kept = ArrayList<String>()
            for (id in ids) {
                when (answerOf(db.outbox().find(id))) {
                    NoticeAnswer.SHOWN -> out = MinorityEndPolicy.noteHeard(out, guardian, receiptMark(guardian))
                    NoticeAnswer.NONE -> kept += id
                    NoticeAnswer.REFUSED, NoticeAnswer.GONE -> Unit
                }
            }
            open[guardian] = kept
        }
        return out.copy(sent = open)
    }

    /** The claim was made with a wrong clock: the guardians who got it are told and the phone may claim again later. */
    private fun withdrawClaim(self: String, state: MajorityState, nowMs: Long) {
        state.sent.values.forEach(::cancelOpen)
        val withdrawn = state.claim.copy(status = MajorityStatus.WITHDRAWN)
        val payload = json.encodeToString(MajorityClaim.serializer(), withdrawn)
        (state.sent.keys + state.heard.keys).forEach { g ->
            consent.emit(self, g, Kinds.GUARDIAN_AGE_MAJORITY, OBJECT_MAJORITY, self, state.claim.claimedAtMs + 1, payload, nowMs)
        }
        settings.put(KEY_MAJORITY, "")
        PLog.i(TAG) { "Majority claim withdrawn: by today's date the phone's user is not of age" }
    }

    private fun releaseByBirthDate(self: String, state: MajorityState?, nowMs: Long, rt: Long) {
        consent.age.releaseByBirthDate(nowMs) ?: return
        state?.sent?.values?.forEach(::cancelOpen)
        val claim = (state?.claim ?: MajorityClaim(childId = self, claimedAtMs = nowMs, objectionWindowMs = 0L))
            .copy(status = MajorityStatus.RELEASED)
        consent.ageRelease.afterMajority(self, claim, nowMs)
        saveMajority(MajorityState(claim, state?.elapsed ?: app.pulse4.sharing.ElapsedTallyPolicy.start(nowMs, rt), heard = state?.heard.orEmpty()))
        // An adult replaces no guardian: what this service asked for as a minor is withdrawn at once. The user's own
        // open requests for a guardian and the parked acceptances were withdrawn by the release itself (sixth security
        // audit, finding 1: [AgeReleaseEffects], the one path of both kinds of release, before the guardian links
        // became links between adults, so the guardians could still be told).
        successions().filter { it.status == SuccessionStatus.WAITING }.forEach { end(self, it, SuccessionStatus.CANCELLED, null, nowMs) }
        PLog.i(TAG) { "Supervision ended by the stored birth date" }
    }

    /** Inbound `guardian.age.majority.objection` (child's phone). */
    fun onMajorityObjection(self: String, author: String, payload: String): HandlerResult {
        val objection = runCatchingCancellable { json.decodeFromString(MajorityObjection.serializer(), payload) }.getOrNull()
        val state = majority()
        return when {
            objection == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            consent.ageState() != AgeState.MINOR -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            !MinorityEndPolicy.mayObject(state, objection, author, consent.verifiedGuardianIds(self)) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            state == null || state.objectedBy != null -> HandlerResult.Stale
            else -> {
                state.sent.values.forEach(::cancelOpen)
                saveMajority(state.copy(objectedBy = author, sent = emptyMap()))
                tell(FamilyNoticeKind.MAJORITY_OBJECTED, author)
                HandlerResult.Applied
            }
        }
    }

    // ------------------------------------------------------------------ guardian: majority notices

    fun majorityNotices(): List<MajorityNotice> = loadList(KEY_MAJORITY_NOTICES, MajorityNotice.serializer())

    private fun saveMajorityNotices(list: List<MajorityNotice>) =
        saveList(KEY_MAJORITY_NOTICES, MajorityNotice.serializer(), list.takeLast(MAX_RECORDS))

    /** Inbound `guardian.age.majority` (guardian's phone): a claim to keep an eye on, its withdrawal, or the end of the supervision. */
    fun onMajority(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val claim = runCatchingCancellable { json.decodeFromString(MajorityClaim.serializer(), payload) }.getOrNull()
        return when {
            claim == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            claim.childId != author -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            claim.status == MajorityStatus.CLAIMED -> onMajorityClaim(self, claim, nowMs)
            claim.status == MajorityStatus.WITHDRAWN -> onMajorityWithdrawn(claim)
            else -> onMajorityRelease(self, claim, nowMs)
        }
    }

    @Suppress("ReturnCount")
    private fun onMajorityClaim(self: String, claim: MajorityClaim, nowMs: Long): HandlerResult {
        val child = claim.childId
        val all = majorityNotices()
        val existing = all.firstOrNull { it.claim.childId == child }
        val guardian = consent.links().any { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, child) }
        // A claim dated in this phone's future was made with the child's clock moved ahead: it is not taken at all.
        if (!guardian || !MinorityEndPolicy.guardianAcceptsClaim(claim, child, nowMs)) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        val same = existing?.takeIf { it.claim.claimedAtMs == claim.claimedAtMs }
        if (same != null && (same.releasedAtMs != null || claim.reminder <= same.claim.reminder)) return HandlerResult.Stale
        // The time this phone first had the claim stays: the release is believed only after the whole period from then.
        val notice = same?.copy(claim = claim) ?: MajorityNotice(claim, nowMs, objectedAtMs = existing?.objectedAtMs?.let { nowMs })
        saveMajorityNotices(all.filter { it.claim.childId != child } + notice)
        when {
            // An objection is final for the date: a new claim of the same child is answered with it again. Audit 10
            // (27): so is a repetition of the claim, which shows that the objection has not arrived on the child's phone.
            notice.objectedAtMs != null -> emitObjection(self, claim, nowMs)
            notice.objectedAtMs == null -> tell(FamilyNoticeKind.MAJORITY_TO_REVIEW, child)
        }
        return HandlerResult.Applied
    }

    private fun onMajorityWithdrawn(claim: MajorityClaim): HandlerResult {
        val all = majorityNotices()
        val existing = all.firstOrNull { it.claim.childId == claim.childId && it.claim.claimedAtMs == claim.claimedAtMs && it.releasedAtMs == null }
            ?: return HandlerResult.Stale
        // An objection is kept: it answers the next claim of this child as well.
        val left = if (existing.objectedAtMs != null) existing.copy(claim = claim) else null
        saveMajorityNotices(all.filter { it.claim.childId != claim.childId } + listOfNotNull(left))
        return HandlerResult.Applied
    }

    /**
     * The child's phone ended the supervision. This phone follows in any case (a guardian's phone that kept showing a
     * supervision that is over would promise a control that does not exist), and says so when the release did not
     * come the way the rule says ([MinorityEndPolicy.guardianExpectsRelease]).
     */
    private fun onMajorityRelease(self: String, claim: MajorityClaim, nowMs: Long): HandlerResult {
        val child = claim.childId
        val all = majorityNotices()
        val existing = all.firstOrNull { it.claim.childId == child }
        val same = existing?.takeIf { it.claim.claimedAtMs == claim.claimedAtMs }
        val expected = MinorityEndPolicy.guardianExpectsRelease(
            claim, child, existing?.objectedAtMs != null, same?.let { nowMs - it.receivedAtMs }, windows().objectionMs,
        )
        if (!consent.ageRelease.onMajorityRelease(self, child)) return HandlerResult.Stale
        val notice = (same ?: MajorityNotice(claim, nowMs, objectedAtMs = existing?.objectedAtMs))
            .copy(claim = claim, releasedAtMs = nowMs, unexpected = !expected)
        saveMajorityNotices(all.filter { it.claim.childId != child } + notice)
        tell(FamilyNoticeKind.MAJORITY_RELEASED, child)
        return HandlerResult.Applied
    }

    private fun emitObjection(self: String, claim: MajorityClaim, nowMs: Long) {
        val objection = MajorityObjection(childId = claim.childId, claimedAtMs = claim.claimedAtMs, objectedAtMs = nowMs)
        consent.emit(
            self, claim.childId, Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION, OBJECT_MAJORITY, claim.childId, nowMs,
            json.encodeToString(MajorityObjection.serializer(), objection), nowMs,
        )
    }

    /** Guardian: the birth date on the child's phone is wrong; the supervision goes on. */
    fun objectToMajority(childId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val result = runCatchingCancellable {
            val self = selfId()
            inTransaction {
                val all = majorityNotices()
                val n = requireNotNull(all.firstOrNull { it.claim.childId == childId }) { "No claim of this child" }
                check(n.claim.status == MajorityStatus.CLAIMED && n.releasedAtMs == null && n.objectedAtMs == null) { "Nothing to object to" }
                emitObjection(self, n.claim, nowMs)
                saveMajorityNotices(all.map { if (it.claim.childId == childId) it.copy(objectedAtMs = nowMs) else it })
            }
        }
        if (result.isSuccess) onUrgent() else settings.invalidate(setOf(KEY_MAJORITY_NOTICES))
        return result
    }

    // ------------------------------------------------------------------ maintenance

    /** From the share run (after the identity maintenance). */
    fun maintenance(self: String, nowMs: Long) {
        if (consent.ageState() != AgeState.MINOR) {
            runCatchingCancellable { cancelSuccessionsOfAdult(self, nowMs) }.onFailure { e -> PLog.w(TAG, e) { "Successions of an adult not cancelled" } }
            return
        }
        runCatchingCancellable { tickSuccessions(self, nowMs) }.onFailure { e -> PLog.w(TAG, e) { "Succession tick failed" } }
        runCatchingCancellable { tickMajority(self, nowMs) }.onFailure { e -> PLog.w(TAG, e) { "Majority tick failed" } }
    }

    internal companion object {
        private const val TAG = "FamilyContinuity"
        const val KEY_SUCCESSIONS = "guardian.successions"
        const val KEY_SUCCESSION_NOTICES = "guardian.successionNotices"
        const val KEY_MAJORITY = "age.majority"
        const val KEY_MAJORITY_NOTICES = "guardian.majorityNotices"
        const val KEY_PROMPT_DISMISSED = "guardian.secondPrompt.dismissed"
        const val KEY_PROMPT_SNOOZED_UNTIL = "guardian.secondPrompt.snoozedUntil"

        /** Settings that name identities; the identity remap rewrites them ([IdentityRemap]). */
        val REMAPPED_KEYS = listOf(KEY_SUCCESSIONS, KEY_SUCCESSION_NOTICES, KEY_MAJORITY, KEY_MAJORITY_NOTICES)

        const val OBJECT_SUCCESSION = "guardian_succession"
        const val OBJECT_MAJORITY = "age_majority"
        private const val MAX_RECORDS = 32

        /** Object versions of the notices of one succession: the first notice, its repetitions, then the end. */
        private const val FIRST_NOTICE_VERSION = 1L
        private const val END_NOTICE_VERSION = Long.MAX_VALUE
        private const val SUPERSEDED_NOTICE = "notice repeated or over"
        private val OPEN_NOTICE_STATES = setOf(
            DeliveryState.QUEUED.name, DeliveryState.HANDED_TO_TRANSPORT.name, DeliveryState.STORED_IN_PROPAGATION.name,
        )
        private val DECIDED = setOf(ConsentStatus.APPROVED, ConsentStatus.REJECTED)

        /** What the other phone answered to a notice, as far as the outbox knows. */
        private enum class NoticeAnswer {
            /** No answer yet (on its way, or taken out of the queue by this phone). */
            NONE,

            /** The other phone applied it: its person can see it. */
            SHOWN,

            /** The other phone answered but does not show it (an older version of the app, or it refused). */
            REFUSED,

            /** The row is gone; nothing more will be learnt from it. */
            GONE,
        }

        private fun answerOf(row: app.pulse4.android.data.OutboxRow?): NoticeAnswer = when {
            row == null -> NoticeAnswer.GONE
            row.state == DeliveryState.ACKED.name -> NoticeAnswer.SHOWN
            row.state == DeliveryState.REJECTED_BY_PEER.name || row.state == DeliveryState.EXPIRED_NEEDS_SNAPSHOT.name -> NoticeAnswer.REFUSED
            row.state == DeliveryState.CANCELLED.name && row.lastError == RejectReason.NOT_PERMITTED.name -> NoticeAnswer.REFUSED
            else -> NoticeAnswer.NONE
        }
        private val GONE = setOf(FamilyLinkStatus.REJECTED, FamilyLinkStatus.REVOKED)
        private val LINKED = setOf(FamilyLinkStatus.VERIFIED, FamilyLinkStatus.PENDING)

        /**
         * Review G-01 with B-05: the identity was taken over from a backup (inside the restore's transaction). The
         * waiting periods count time one phone saw passing, and that count does not travel: the first sample on this
         * phone adds nothing ([ElapsedTallyPolicy.movedToAnotherPhone]). What the other phone knew about the replaced
         * guardian's last sign of life is bound to that phone's tables, so the guardian counts as heard from now and
         * the mark is read from this phone's own table.
         */
        fun restartCountsAfterTakeover(db: AppDatabase) {
            val settings = db.settings()
            val successions = ListSerializer(GuardianSuccession.serializer())
            settings.get(KEY_SUCCESSIONS)?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatchingCancellable { Wire.json.decodeFromString(successions, raw) }.getOrNull() }
                ?.map {
                    when {
                        it.status == SuccessionStatus.WAITING -> movedToThisPhone(db, it)
                        // The pause after a refusal keeps what it reached and goes on by this phone's clocks.
                        else -> it.copy(sinceRefusal = it.sinceRefusal?.let(ElapsedTallyPolicy::movedToAnotherPhone))
                    }
                }
                ?.let { settings.put(SettingRow(KEY_SUCCESSIONS, Wire.json.encodeToString(successions, it))) }
            settings.get(KEY_MAJORITY)?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatchingCancellable { Wire.json.decodeFromString(MajorityState.serializer(), raw) }.getOrNull() }
                ?.let { it.copy(elapsed = ElapsedTallyPolicy.movedToAnotherPhone(it.elapsed)) }
                ?.let { moved -> MinorityEndPolicy.hearingMovedToAnotherPhone(moved) { g -> db.inbox().lastReceiptMark(g) ?: 0L } }
                ?.let { settings.put(SettingRow(KEY_MAJORITY, Wire.json.encodeToString(MajorityState.serializer(), it))) }
        }

        private fun movedToThisPhone(db: AppDatabase, s: GuardianSuccession): GuardianSuccession {
            val elapsed = s.elapsed?.let(ElapsedTallyPolicy::movedToAnotherPhone)
            val delivery = (s.delivery ?: SuccessionDelivery()).copy(
                oldAliveAtMs = elapsed?.accumulatedMs ?: 0L,
                oldReceiptMark = db.inbox().lastReceiptMark(s.oldGuardianId) ?: 0L,
            )
            return GuardianSuccessionPolicy.hearingMovedToAnotherPhone(s.copy(elapsed = elapsed, delivery = delivery)) { g ->
                db.inbox().lastReceiptMark(g) ?: 0L
            }
        }

        /** For the consent service: [parentId] is the successor of a waiting succession on this phone. */
        fun isWaitingSuccessor(getRaw: (String) -> String?, parentId: String): Boolean =
            getRaw(KEY_SUCCESSIONS)?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(GuardianSuccession.serializer()), raw) }.getOrNull()
                }
                .orEmpty()
                .any { it.status == SuccessionStatus.WAITING && it.newGuardianId == parentId }
    }
}
