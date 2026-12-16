package app.pulse4.sharing

import java.time.LocalDate
import kotlinx.serialization.Serializable

/**
 * Review B-05: a guardian who loses the phone (and with it the identity) used to freeze a minor for ever: a new
 * guardian needed a `GUARDIAN_ADD` signed by the lost key, the child may not drop a verified link, dead links filled
 * the guardian cap, and nothing ever ended minority. This file holds the rules of the new, separate paths:
 *
 * - [GuardianSuccessionPolicy]: on the child's phone, a guardian's new identity (paired in person through the ordinary
 *   contact pairing) replaces the lost one after a veto period in which the old key, if it still exists, can refuse.
 *   It does not touch how `GUARDIAN_ADD` approvals are checked: with a co-guardian the new identity still needs that
 *   guardian's ordinary approval; with no other guardian it becomes the founding guardian once the old link is retired.
 * - [MinorityEndPolicy]: the birth date entered on the child's phone ends minority at 18, announced to the guardians,
 *   who can object or release at once.
 * - [ElapsedTally]: waiting periods on a child's phone count time the phone really saw passing, so moving the clock
 *   ahead does not shorten them.
 */
@Serializable
data class ElapsedTally(
    val accumulatedMs: Long = 0L,
    val lastWallMs: Long,
    /** `SystemClock.elapsedRealtime()` at the last sample; restarts at 0 after a reboot. */
    val lastRealtimeMs: Long,
)

object ElapsedTallyPolicy {
    /** After a reboot the off time is unknown; at most this much is credited on top of the time since boot. */
    const val REBOOT_GAP_CREDIT_MS: Long = 3_600_000L

    fun start(wallMs: Long, realtimeMs: Long) = ElapsedTally(0L, wallMs, realtimeMs)

    /**
     * Adds the time since the last sample. Both clocks have to agree: the wall clock alone can be moved, the
     * monotonic clock alone restarts at boot. Within one boot the smaller of the two deltas counts; after a reboot the
     * time since boot plus [REBOOT_GAP_CREDIT_MS], but never more than the wall clock says.
     */
    fun advance(t: ElapsedTally, wallMs: Long, realtimeMs: Long): ElapsedTally {
        val wallDelta = (wallMs - t.lastWallMs).coerceAtLeast(0L)
        val credit = if (realtimeMs >= t.lastRealtimeMs) {
            minOf(realtimeMs - t.lastRealtimeMs, wallDelta)
        } else {
            minOf(realtimeMs.coerceAtLeast(0L) + REBOOT_GAP_CREDIT_MS, wallDelta)
        }
        return ElapsedTally(t.accumulatedMs + credit, maxOf(wallMs, t.lastWallMs), realtimeMs)
    }
}

@Serializable
enum class SuccessionStatus { WAITING, COMPLETED, VETOED, CANCELLED }

/**
 * A child's record that [newGuardianId] (a new phone of the same person, paired in person) replaces
 * [oldGuardianId]. Kept on the child's phone; the guardians receive it as `guardian.succession.notice`.
 */
@Serializable
data class GuardianSuccession(
    val schema: Int = 1,
    val id: String,
    val childId: String,
    val oldGuardianId: String,
    val oldGuardianName: String,
    val newGuardianId: String,
    val newGuardianName: String,
    /** The child's family link to the new identity, created with the succession. */
    val newLinkId: String,
    /** Public key of the old identity, kept so that what it signed stays verifiable after its contact moved. */
    val oldGuardianKeyB64: String = "",
    val startedAtMs: Long,
    /** Length of the veto period; counted with [elapsed], not by the wall clock. */
    val vetoWindowMs: Long,
    val status: SuccessionStatus = SuccessionStatus.WAITING,
    val elapsed: ElapsedTally? = null,
    val vetoedBy: String? = null,
    val finishedAtMs: Long? = null,
) {
    /** Wall-clock estimate shown to people; the rule itself uses [elapsed]. */
    val vetoUntilEstimateMs: Long get() = startedAtMs + vetoWindowMs
}

/** Old guardian (or a co-guardian) → child: "this is not my new phone". Authenticated by the transport. */
@Serializable
data class SuccessionVeto(
    val schema: Int = 1,
    val successionId: String,
    val childId: String,
    val vetoedAtMs: Long,
)

enum class SuccessionCheck {
    OK,
    NOT_A_MINOR,

    /** The replaced identity is not a guardian of this child. */
    NOT_A_GUARDIAN,

    /** The new identity is the child or the old guardian. */
    INVALID_SUCCESSOR,

    /**
     * The new identity was a guardian of this child and its link was removed. Coming back is the ordinary
     * `GUARDIAN_ADD` path with its own checks; a succession never brings a removed guardian back.
     */
    PREVIOUSLY_REMOVED,

    /** Another succession of the same guardian is waiting. */
    ALREADY_WAITING,
    ;

    val ok: Boolean get() = this == OK
}

@Suppress("TooManyFunctions")
object GuardianSuccessionPolicy {
    /** N days in which the old key can veto: one week (chosen value, owner to confirm). */
    const val VETO_WINDOW_MS: Long = 7L * 24 * 3600 * 1000

    /** Guardians whose link is VERIFIED (qualified or not); the succession replaces any of them. */
    private fun guardianLinkParents(childId: String, links: List<FamilyLink>): Set<String> =
        links.filter { GuardianConsentPolicy.isGuardianLink(it, childId) }.mapTo(LinkedHashSet()) { it.parentId }

    /**
     * May the child start replacing [oldGuardianId] by [newGuardianId]? The new identity may already be a guardian:
     * then the succession only retires the old link (a phone replaced earlier by an ordinary `GUARDIAN_ADD` left a
     * dead identity behind that still took a slot).
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun canStart(
        ageState: AgeState,
        childId: String,
        oldGuardianId: String,
        newGuardianId: String,
        links: List<FamilyLink>,
        successions: List<GuardianSuccession>,
    ): SuccessionCheck {
        if (ageState != AgeState.MINOR) return SuccessionCheck.NOT_A_MINOR
        val guardians = guardianLinkParents(childId, links)
        if (oldGuardianId !in guardians) return SuccessionCheck.NOT_A_GUARDIAN
        if (newGuardianId == childId || newGuardianId == oldGuardianId) return SuccessionCheck.INVALID_SUCCESSOR
        val removedBefore = links.any {
            it.childId == childId && it.parentId == newGuardianId && it.status == FamilyLinkStatus.REVOKED && it.verifiedAtMs != null
        }
        if (removedBefore && newGuardianId !in guardians) return SuccessionCheck.PREVIOUSLY_REMOVED
        if (successions.any { it.status == SuccessionStatus.WAITING && it.oldGuardianId == oldGuardianId }) {
            return SuccessionCheck.ALREADY_WAITING
        }
        return SuccessionCheck.OK
    }

    fun start(
        id: String,
        childId: String,
        oldGuardianId: String,
        oldGuardianName: String,
        newGuardianId: String,
        newGuardianName: String,
        newLinkId: String,
        nowMs: Long,
        realtimeMs: Long,
        oldGuardianKeyB64: String = "",
        /** [VETO_WINDOW_MS]; only a debug build passes a shorter one, for a manual test on real phones. */
        vetoWindowMs: Long = VETO_WINDOW_MS,
    ): GuardianSuccession {
        require(vetoWindowMs > 0) { "The veto period must be positive" }
        return GuardianSuccession(
            id = id, childId = childId, oldGuardianId = oldGuardianId, oldGuardianName = oldGuardianName,
            newGuardianId = newGuardianId, newGuardianName = newGuardianName, newLinkId = newLinkId,
            oldGuardianKeyB64 = oldGuardianKeyB64, startedAtMs = nowMs, vetoWindowMs = vetoWindowMs,
            elapsed = ElapsedTallyPolicy.start(nowMs, realtimeMs),
        )
    }

    /** Samples the clocks of a waiting succession. */
    fun tick(s: GuardianSuccession, wallMs: Long, realtimeMs: Long): GuardianSuccession {
        if (s.status != SuccessionStatus.WAITING) return s
        val tally = s.elapsed?.let { ElapsedTallyPolicy.advance(it, wallMs, realtimeMs) } ?: ElapsedTallyPolicy.start(wallMs, realtimeMs)
        return s.copy(elapsed = tally)
    }

    /** Remaining veto time as the phone counted it so far. */
    fun remainingMs(s: GuardianSuccession): Long = (s.vetoWindowMs - (s.elapsed?.accumulatedMs ?: 0L)).coerceAtLeast(0L)

    /**
     * Who may veto: the replaced identity itself (its key still exists, so the phone was not lost) or any other
     * guardian with a verified link. The author is authenticated by the transport.
     */
    fun mayVeto(s: GuardianSuccession, author: String, links: List<FamilyLink>): Boolean =
        s.status == SuccessionStatus.WAITING &&
            (author == s.oldGuardianId || (author != s.newGuardianId && author in guardianLinkParents(s.childId, links)))

    /**
     * May the waiting succession [s] complete now? The veto period must have passed on the phone's own count, the
     * old link must still be the guardian link it replaces, and the new identity's link must be accepted by its
     * phone (VERIFIED, or PENDING with the acceptance parked until a guardian approves it, see [newLinkAccepted]).
     */
    fun canComplete(s: GuardianSuccession, links: List<FamilyLink>, newLinkAccepted: Boolean): Boolean =
        s.status == SuccessionStatus.WAITING &&
            remainingMs(s) == 0L &&
            newLinkAccepted &&
            s.oldGuardianId in guardianLinkParents(s.childId, links)

    /**
     * The links after the completion: the old guardian's link is retired (REVOKED). It no longer counts towards
     * [GuardianConsentPolicy.MAX_GUARDIANS] and the founder rule then picks the earliest remaining link.
     */
    fun retireOld(s: GuardianSuccession, links: List<FamilyLink>): List<FamilyLink> = links.map {
        if (GuardianConsentPolicy.isGuardianLink(it, s.childId) && it.parentId == s.oldGuardianId) {
            it.copy(status = FamilyLinkStatus.REVOKED, version = it.version + 1)
        } else {
            it
        }
    }

    /**
     * Guardian cap with successions: a guardian being replaced does not take a slot from its successor, so a family
     * that replaced phones never runs into [GuardianConsentPolicy.MAX_GUARDIANS] because of dead identities.
     */
    fun slotsLeft(childId: String, links: List<FamilyLink>, records: List<ConsentRecord>, successions: List<GuardianSuccession>): Int {
        val replaced = successions.filter { it.status == SuccessionStatus.WAITING }.mapTo(HashSet()) { it.oldGuardianId }
        val live = GuardianConsentPolicy.verifiedGuardians(childId, links, records) - replaced
        return (GuardianConsentPolicy.MAX_GUARDIANS - live.size).coerceAtLeast(0)
    }
}

/**
 * Review B-05: a minor with one guardian depends on one phone. The child's phone suggests a second guardian until
 * there is one, the user dismissed the hint, or the hint was snoozed.
 */
object SecondGuardianPrompt {
    const val SNOOZE_MS: Long = 30L * 24 * 3600 * 1000

    @Suppress("ReturnCount")
    fun shouldShow(
        ageState: AgeState,
        childId: String,
        links: List<FamilyLink>,
        records: List<ConsentRecord>,
        dismissed: Boolean,
        snoozedUntilMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (ageState != AgeState.MINOR || dismissed) return false
        if (snoozedUntilMs != null && nowMs < snoozedUntilMs) return false
        return GuardianConsentPolicy.verifiedGuardians(childId, links, records).size == 1
    }
}

@Serializable
enum class MajorityStatus { CLAIMED, RELEASED }

/**
 * Child → guardians: by the birth date entered on the child's phone the child is of age. With [status] CLAIMED the
 * guardians have [objectionWindowMs] to object; with RELEASED the child's phone ended the supervision itself.
 *
 * The birth date itself never leaves the phone (privacy policy, section 8): the claim says only "of age by the stored
 * date". The guardians know the child's age and object when the claim is wrong.
 */
@Serializable
data class MajorityClaim(
    val schema: Int = 1,
    val childId: String,
    val claimedAtMs: Long,
    val objectionWindowMs: Long,
    val status: MajorityStatus = MajorityStatus.CLAIMED,
)

/** Guardian → child: the birth date is wrong, supervision continues. Authenticated by the transport. */
@Serializable
data class MajorityObjection(
    val schema: Int = 1,
    val childId: String,
    val claimedAtMs: Long,
    val objectedAtMs: Long,
)

/** The child's own state of the claim (settings `age.majority`). */
@Serializable
data class MajorityState(
    val claim: MajorityClaim,
    val elapsed: ElapsedTally,
    val objectedBy: String? = null,
)

object MinorityEndPolicy {
    const val ADULT_AGE_YEARS = 18L

    /** Guardians get 30 days to object before the child's phone ends the supervision itself (chosen value, owner to confirm). */
    const val OBJECTION_WINDOW_MS: Long = 30L * 24 * 3600 * 1000

    fun majorityDate(birthDate: LocalDate): LocalDate = birthDate.plusYears(ADULT_AGE_YEARS)

    fun isOfAge(birthDate: LocalDate, today: LocalDate): Boolean = !today.isBefore(majorityDate(birthDate))

    /**
     * May the child's phone announce majority now (a MINOR, with a birth date, of age today, nothing claimed yet)?
     * An adult who accepted a guardian link on purpose ([AgeSource.LINK_ACCEPTED], review B-14) was of age already;
     * the birth date does not end what that person chose.
     */
    fun canClaim(ageState: AgeState, birthDate: LocalDate?, today: LocalDate, existing: MajorityState?, source: AgeSource? = null): Boolean =
        ageState == AgeState.MINOR && source != AgeSource.LINK_ACCEPTED && birthDate != null && isOfAge(birthDate, today) && existing == null

    /**
     * The claim the child's phone sends; [birthDate] is only checked, it is not part of the claim. [objectionWindowMs] is
     * [OBJECTION_WINDOW_MS]; only a debug build passes a shorter one, for a manual test on real phones.
     */
    fun claim(
        childId: String,
        birthDate: LocalDate,
        today: LocalDate,
        nowMs: Long,
        realtimeMs: Long,
        objectionWindowMs: Long = OBJECTION_WINDOW_MS,
    ): MajorityState {
        require(isOfAge(birthDate, today)) { "Not of age yet" }
        require(objectionWindowMs > 0) { "The objection period must be positive" }
        return MajorityState(
            claim = MajorityClaim(childId = childId, claimedAtMs = nowMs, objectionWindowMs = objectionWindowMs),
            elapsed = ElapsedTallyPolicy.start(nowMs, realtimeMs),
        )
    }

    fun tick(state: MajorityState, wallMs: Long, realtimeMs: Long): MajorityState =
        state.copy(elapsed = ElapsedTallyPolicy.advance(state.elapsed, wallMs, realtimeMs))

    fun remainingMs(state: MajorityState): Long = (state.claim.objectionWindowMs - state.elapsed.accumulatedMs).coerceAtLeast(0L)

    /**
     * Child: may the supervision end now without a guardian's release? Only when no guardian objected and the
     * objection period passed on the phone's own count. With no verified guardian left nobody can object, so the
     * birth date alone decides.
     */
    @Suppress("ReturnCount")
    fun canSelfRelease(state: MajorityState?, ageState: AgeState, birthDate: LocalDate?, today: LocalDate, guardians: Set<String>): Boolean {
        if (ageState != AgeState.MINOR || birthDate == null || !isOfAge(birthDate, today)) return false
        if (guardians.isEmpty()) return true
        if (state == null || state.objectedBy != null || state.claim.status != MajorityStatus.CLAIMED) return false
        return remainingMs(state) == 0L
    }

    /** Child: is [author] allowed to object (one of the guardians the claim went to)? */
    fun mayObject(state: MajorityState?, objection: MajorityObjection, author: String, guardians: Set<String>): Boolean =
        state != null && state.claim.status == MajorityStatus.CLAIMED && author in guardians &&
            objection.childId == state.claim.childId && objection.claimedAtMs == state.claim.claimedAtMs

    /**
     * Guardian: does the child's RELEASED notice hold? It comes from the child itself and this guardian did not object
     * to the claim. The guardian's phone cannot check the date (it never sees it); the guardian could object for
     * [OBJECTION_WINDOW_MS] after the claim, and any guardian can still release earlier with a signed release.
     */
    fun guardianAcceptsRelease(claim: MajorityClaim, author: String, objected: Boolean): Boolean =
        claim.status == MajorityStatus.RELEASED && claim.childId == author && !objected

    /** The age record after the child's phone ended the supervision by birth date. */
    fun releasedRecord(nowMs: Long): AgeProfileRecord = AgeProfileRecord(AgeState.ADULT, AgeSource.BIRTH_DATE_MAJORITY, nowMs)
}
