package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.Settings
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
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
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sharing.SuccessionVeto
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
)

/** Guardian side: a child's announcement that its supervision ends by birth date (`guardian.age.majority`). */
@Serializable
internal data class MajorityNotice(
    val claim: MajorityClaim,
    val receivedAtMs: Long,
    val objectedAtMs: Long? = null,
    val releasedAtMs: Long? = null,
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
    fun checkSuccession(oldGuardianId: String, newGuardianId: String): SuccessionCheck =
        GuardianSuccessionPolicy.canStart(consent.ageState(), selfId(), oldGuardianId, newGuardianId, consent.links(), successions())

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
                val check = GuardianSuccessionPolicy.canStart(consent.ageState(), self, oldGuardianId, newGuardianId, links, successions())
                if (!check.ok) throw SuccessionRefusedException(check)
                val linkId = successorLink(self, newContact, links, nowMs)
                val s = GuardianSuccessionPolicy.start(
                    id = newId(), childId = self, oldGuardianId = oldGuardianId, oldGuardianName = oldContact?.displayName.orEmpty(),
                    newGuardianId = newGuardianId, newGuardianName = newContact.displayName, newLinkId = linkId, nowMs = nowMs,
                    realtimeMs = realtime(), oldGuardianKeyB64 = oldContact?.publicKeyB64.orEmpty(), vetoWindowMs = windows().vetoMs,
                )
                saveSuccessions(successions() + s)
                announce(self, s, nowMs)
                started = s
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

    /** The succession as the guardians, the old and the new identity see it. */
    private fun announce(self: String, s: GuardianSuccession, nowMs: Long) {
        val payload = json.encodeToString(GuardianSuccession.serializer(), s.copy(elapsed = null))
        val version = if (s.status == SuccessionStatus.WAITING) 1L else 2L
        val recipients = LinkedHashSet<String>()
        guardianLinks(self).mapTo(recipients) { it.parentId }
        recipients += s.oldGuardianId
        recipients += s.newGuardianId
        recipients -= self
        recipients.forEach { r ->
            consent.emit(self, r, Kinds.GUARDIAN_SUCCESSION_NOTICE, OBJECT_SUCCESSION, s.id, version, payload, nowMs)
        }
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
        val ended = s.copy(status = status, vetoedBy = by, finishedAtMs = nowMs)
        saveSuccessions(successions().map { if (it.id == s.id) ended else it })
        withdrawSuccessorRequests(self, s, nowMs)
        announce(self, ended, nowMs)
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
                onIncoming(FamilyNoticeKind.SUCCESSION_REFUSED, author)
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
            if (all.none { it.status == SuccessionStatus.WAITING }) return@inTransaction
            val ticked = all.map { GuardianSuccessionPolicy.tick(it, nowMs, rt) }
            saveSuccessions(ticked)
            due += ticked.filter { it.status == SuccessionStatus.WAITING && GuardianSuccessionPolicy.remainingMs(it) == 0L }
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
        val sole = links.none { GuardianConsentPolicy.isGuardianLink(it, self) && it.parentId != s.oldGuardianId && it.parentId != s.newGuardianId }
        return Replacement(oldLink, newLink, newContact, newVerified, sole, GuardianSuccessionPolicy.canComplete(s, links, newVerified || parked))
    }

    private fun replace(self: String, s: GuardianSuccession, r: Replacement, nowMs: Long) {
        val oldKey = db.contacts().get(s.oldGuardianId)?.publicKeyB64 ?: s.oldGuardianKeyB64
        var before: List<GuardianSuccession> = emptyList()
        var successorVerified = false
        try {
            identity.applyGuardianSuccession(
                self, s.oldGuardianId, oldKey, r.newContact, nowMs,
                before = {
                    before = successions()
                    if (before.none { it.id == s.id && it.status == SuccessionStatus.WAITING }) throw SuccessionChanged()
                    if (!r.newVerified && r.sole) successorVerified = verifySuccessor(self, r.newLink, nowMs)
                },
                retire = { consent.retireReplacedGuardian(self, r.oldLink, nowMs) },
                after = {
                    // Written over the remapped copy: the record keeps naming the replaced identity.
                    val done = s.copy(status = SuccessionStatus.COMPLETED, finishedAtMs = nowMs, elapsed = before.first { it.id == s.id }.elapsed)
                    saveSuccessions(before.map { if (it.id == s.id) done else it })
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
        saveList(KEY_SUCCESSION_NOTICES, SuccessionNotice.serializer(), list.takeLast(MAX_RECORDS))

    /** Inbound `guardian.succession.notice` (old, new or co-guardian's phone). */
    fun onSuccessionNotice(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val s = runCatchingCancellable { json.decodeFromString(GuardianSuccession.serializer(), payload) }.getOrNull()
        val all = successionNotices()
        val existing = s?.let { n -> all.firstOrNull { it.succession.id == n.id } }
        // Once a notice is known, only the end of a waiting succession changes it.
        val settled = existing != null && (existing.succession.status != SuccessionStatus.WAITING || s.status == SuccessionStatus.WAITING)
        return when {
            s == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            s.childId != author || !concernsMe(self, s) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            settled -> HandlerResult.Stale
            else -> {
                saveNotices(all.filter { it.succession.id != s.id } + SuccessionNotice(s, existing?.receivedAtMs ?: nowMs, existing?.vetoedAtMs))
                if (s.status == SuccessionStatus.WAITING && self != s.newGuardianId) onIncoming(FamilyNoticeKind.SUCCESSION_TO_REVIEW, author)
                HandlerResult.Applied
            }
        }
    }

    /** This phone is a guardian (or asked to become one) of the child, or the old or the new identity of [s]. */
    private fun concernsMe(self: String, s: GuardianSuccession): Boolean =
        self == s.newGuardianId || self == s.oldGuardianId ||
            consent.links().any { it.parentId == self && it.childId == s.childId && it.status in LINKED }

    /** Guardian: "this is not my new phone" / "this must not happen". Not for the new identity itself. */
    fun vetoSuccession(successionId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val result = runCatchingCancellable {
            val self = selfId()
            inTransaction {
                val all = successionNotices()
                val n = requireNotNull(all.firstOrNull { it.succession.id == successionId }) { "Unknown succession" }
                check(n.succession.status == SuccessionStatus.WAITING) { "The succession is no longer waiting" }
                check(self != n.succession.newGuardianId) { "The new identity cannot refuse itself" }
                val veto = SuccessionVeto(successionId = successionId, childId = n.succession.childId, vetoedAtMs = nowMs)
                consent.emit(
                    self, n.succession.childId, Kinds.GUARDIAN_SUCCESSION_VETO, OBJECT_SUCCESSION, successionId, nowMs,
                    json.encodeToString(SuccessionVeto.serializer(), veto), nowMs,
                )
                saveNotices(all.map { if (it.succession.id == successionId) it.copy(vetoedAtMs = nowMs) else it })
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

    /** Announces majority, counts the objection period and ends the supervision when nobody objected. */
    private fun tickMajority(self: String, nowMs: Long) {
        val birth = birthDate() ?: return
        val today = today(nowMs)
        val rt = realtime()
        var changed = false
        inTransaction {
            val record = consent.age.current()
            if (record.state != AgeState.MINOR) return@inTransaction
            val guardians = consent.verifiedGuardianIds(self)
            val state = majority()?.let { MinorityEndPolicy.tick(it, nowMs, rt) }
            when {
                MinorityEndPolicy.canSelfRelease(state, record.state, birth, today, guardians) -> {
                    releaseByBirthDate(self, state, nowMs, rt)
                    changed = true
                }
                MinorityEndPolicy.canClaim(record.state, birth, today, state, record.source) -> {
                    val claimed = MinorityEndPolicy.claim(self, birth, today, nowMs, rt, windows().objectionMs)
                    saveMajority(claimed)
                    val payload = json.encodeToString(MajorityClaim.serializer(), claimed.claim)
                    guardians.forEach { g ->
                        consent.emit(self, g, Kinds.GUARDIAN_AGE_MAJORITY, OBJECT_MAJORITY, self, claimed.claim.claimedAtMs, payload, nowMs)
                    }
                    changed = true
                }
                state != null -> saveMajority(state)
            }
        }
        if (changed) onUrgent()
    }

    private fun releaseByBirthDate(self: String, state: MajorityState?, nowMs: Long, rt: Long) {
        consent.age.releaseByBirthDate(nowMs) ?: return
        val claim = (state?.claim ?: MajorityClaim(childId = self, claimedAtMs = nowMs, objectionWindowMs = 0L))
            .copy(status = MajorityStatus.RELEASED)
        consent.ageRelease.afterMajority(self, claim, nowMs)
        saveMajority(MajorityState(claim, state?.elapsed ?: app.pulse4.sharing.ElapsedTallyPolicy.start(nowMs, rt)))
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
                saveMajority(state.copy(objectedBy = author))
                onIncoming(FamilyNoticeKind.MAJORITY_OBJECTED, author)
                HandlerResult.Applied
            }
        }
    }

    // ------------------------------------------------------------------ guardian: majority notices

    fun majorityNotices(): List<MajorityNotice> = loadList(KEY_MAJORITY_NOTICES, MajorityNotice.serializer())

    private fun saveMajorityNotices(list: List<MajorityNotice>) =
        saveList(KEY_MAJORITY_NOTICES, MajorityNotice.serializer(), list.takeLast(MAX_RECORDS))

    /** Inbound `guardian.age.majority` (guardian's phone): a claim to keep an eye on, or the end of the supervision. */
    fun onMajority(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val claim = runCatchingCancellable { json.decodeFromString(MajorityClaim.serializer(), payload) }.getOrNull()
        return when {
            claim == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            claim.childId != author -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            claim.status == MajorityStatus.CLAIMED -> onMajorityClaim(self, claim, nowMs)
            else -> onMajorityRelease(self, claim, nowMs)
        }
    }

    private fun onMajorityClaim(self: String, claim: MajorityClaim, nowMs: Long): HandlerResult {
        val child = claim.childId
        val all = majorityNotices()
        val existing = all.firstOrNull { it.claim.childId == child }
        return when {
            consent.links().none { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, child) } -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            existing != null && existing.claim.claimedAtMs == claim.claimedAtMs -> HandlerResult.Stale
            else -> {
                saveMajorityNotices(all.filter { it.claim.childId != child } + MajorityNotice(claim, nowMs))
                onIncoming(FamilyNoticeKind.MAJORITY_TO_REVIEW, child)
                HandlerResult.Applied
            }
        }
    }

    private fun onMajorityRelease(self: String, claim: MajorityClaim, nowMs: Long): HandlerResult {
        val child = claim.childId
        val all = majorityNotices()
        val existing = all.firstOrNull { it.claim.childId == child }?.takeIf { it.claim.claimedAtMs == claim.claimedAtMs }
        return when {
            !MinorityEndPolicy.guardianAcceptsRelease(claim, child, existing?.objectedAtMs != null) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            !consent.ageRelease.onMajorityRelease(self, child) -> HandlerResult.Stale
            else -> {
                val notice = (existing ?: MajorityNotice(claim, nowMs)).copy(claim = claim, releasedAtMs = nowMs)
                saveMajorityNotices(all.filter { it.claim.childId != child } + notice)
                onIncoming(FamilyNoticeKind.MAJORITY_RELEASED, child)
                HandlerResult.Applied
            }
        }
    }

    /** Guardian: the birth date on the child's phone is wrong; the supervision goes on. */
    fun objectToMajority(childId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val result = runCatchingCancellable {
            val self = selfId()
            inTransaction {
                val all = majorityNotices()
                val n = requireNotNull(all.firstOrNull { it.claim.childId == childId }) { "No claim of this child" }
                check(n.claim.status == MajorityStatus.CLAIMED && n.releasedAtMs == null) { "Nothing to object to" }
                val objection = MajorityObjection(childId = childId, claimedAtMs = n.claim.claimedAtMs, objectedAtMs = nowMs)
                consent.emit(
                    self, childId, Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION, OBJECT_MAJORITY, childId, nowMs,
                    json.encodeToString(MajorityObjection.serializer(), objection), nowMs,
                )
                saveMajorityNotices(all.map { if (it.claim.childId == childId) it.copy(objectedAtMs = nowMs) else it })
            }
        }
        if (result.isSuccess) onUrgent() else settings.invalidate(setOf(KEY_MAJORITY_NOTICES))
        return result
    }

    // ------------------------------------------------------------------ maintenance

    /** From the share run (after the identity maintenance). */
    fun maintenance(self: String, nowMs: Long) {
        if (consent.ageState() != AgeState.MINOR) return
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
        private val GONE = setOf(FamilyLinkStatus.REJECTED, FamilyLinkStatus.REVOKED)
        private val LINKED = setOf(FamilyLinkStatus.VERIFIED, FamilyLinkStatus.PENDING)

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
