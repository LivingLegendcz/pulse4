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
 *
 * Both paths end a guardian's power from the child's phone, so neither may rest on a notice that never arrived: the
 * periods run from the moment a guardian's phone confirmed it shows the notice ([SuccessionDelivery],
 * [MajorityState.heard]), the notices are repeated, and silence alone ends nothing quickly.
 *
 * Audit 10 (4, 27): neither may it rest on a period that only the child's phone saw passing. A period that ran out
 * while the phone could not hear the guardian proves nothing, so both paths end through one rule, [HearingPolicy].
 */
@Serializable
data class ElapsedTally(
    val accumulatedMs: Long = 0L,
    val lastWallMs: Long,
    /** `SystemClock.elapsedRealtime()` at the last sample; restarts at 0 after a reboot. */
    val lastRealtimeMs: Long,
)

object ElapsedTallyPolicy {
    fun start(wallMs: Long, realtimeMs: Long) = ElapsedTally(0L, wallMs, realtimeMs)

    /**
     * Adds the time since the last sample that the phone provably spent switched on. Both clocks have to agree: the
     * wall clock alone can be moved, the monotonic clock alone restarts at boot. Within one boot the smaller of the
     * two deltas counts. After a reboot only the time since that boot counts: how long the phone was off is unknown,
     * and any credit for it could be collected again with every restart (an earlier version gave an hour, which
     * turned a week into an afternoon of restarts with the clock moved ahead).
     *
     * The wall clock of the last sample is kept as it was read, not as the highest value ever seen: a clock that was
     * ahead for a moment costs that one sample and does not stop the count until the real time catches up.
     */
    fun advance(t: ElapsedTally, wallMs: Long, realtimeMs: Long): ElapsedTally {
        if (t.lastWallMs == NOT_SAMPLED_HERE) return ElapsedTally(t.accumulatedMs, wallMs, realtimeMs)
        val wallDelta = (wallMs - t.lastWallMs).coerceAtLeast(0L)
        val awake = if (realtimeMs >= t.lastRealtimeMs) realtimeMs - t.lastRealtimeMs else realtimeMs.coerceAtLeast(0L)
        return ElapsedTally(t.accumulatedMs + minOf(awake, wallDelta), wallMs, realtimeMs)
    }

    /**
     * The count as it continues on another phone (the identity moved there with a backup): what it reached stays, and
     * the first sample on the new phone adds nothing. That phone's time since boot and its clock say nothing about
     * the time this count saw; taken as they are, a second phone that has been on for a month with its clock a month
     * ahead would finish any waiting period at once.
     */
    fun movedToAnotherPhone(t: ElapsedTally): ElapsedTally = t.copy(lastWallMs = NOT_SAMPLED_HERE, lastRealtimeMs = NOT_SAMPLED_HERE)

    private const val NOT_SAMPLED_HERE = Long.MAX_VALUE
}

/**
 * What a child's phone knows about hearing from one party whose "no" counts in a waiting period. Times are the
 * phone's own count ([ElapsedTally.accumulatedMs]); [mark] is the party's receipt mark, a number that grows with every
 * message or ACK taken from that identity, so the phone's clock has no say in "did it say anything since".
 */
@Serializable
data class HearingWatch(
    val mark: Long = 0L,
    /** When the phone last took anything from the party (or began to watch it). */
    val heardAtMs: Long = 0L,
    /** The phone looked at the mark at least once after the party's period ended. */
    val sampledAfterPeriod: Boolean = false,
    /** When the phone first took something from the party that came after the end of the party's period. */
    val heardAfterPeriodAtMs: Long? = null,
)

/**
 * Audit 10 (4, 27), the one rule for both waiting periods of a child's phone (the veto period of a guardian
 * succession, the objection period of the end of minority): **the period of a party ends the decision only when the
 * phone took a message or an ACK from that party after the period ended.** Then whatever the party sent in time (its
 * veto, its objection) had its chance to arrive. A child that keeps its phone on but out of the guardian's reach
 * (airplane mode with the clock running, a blocked connection) lets the period run out and hears nothing: the phone
 * keeps waiting. A party that really vanished must not block for ever, so silence ends the wait as well, but only
 * after [SILENT_FACTOR] periods counted from the last thing the phone took from the party, the same length that
 * silence has to last when no guardian's phone ever confirmed the notice.
 */
object HearingPolicy {
    /** Silence of a party that once confirmed has to last this many periods ([GuardianSuccessionPolicy.UNINFORMED_FACTOR]). */
    const val SILENT_FACTOR: Long = 4L

    private const val MAX_SETTLE_MS: Long = 3_600_000L
    private const val SETTLE_DIVISOR: Long = 24L

    /**
     * After the phone heard the party again, it waits this little longer: the ACK of a repeated notice can arrive a
     * moment before the refusal that travels with it (an hour, less for the short periods of a debug build).
     */
    fun settleMs(periodMs: Long): Long = minOf(MAX_SETTLE_MS, periodMs / SETTLE_DIVISOR).coerceAtLeast(1L)

    /** The party is watched from now on: what it sent before does not count later. */
    fun start(countMs: Long, mark: Long): HearingWatch = HearingWatch(mark = mark, heardAtMs = countMs)

    /**
     * A look at the party's receipt [mark] at [countMs]; [periodEndMs] is the end of the party's period. A mark that
     * grew is something taken from the party since the last look. It counts as heard after the period only when the
     * look before was after the period's end too, so what arrived at an unknown moment around the end does not count.
     * A mark that went down (old receipts were pruned, the tables are another phone's) is only a new baseline.
     */
    fun sample(w: HearingWatch, countMs: Long, mark: Long, periodEndMs: Long): HearingWatch {
        var out = w
        if (mark < out.mark) out = out.copy(mark = mark)
        if (mark > out.mark) {
            val after = out.heardAfterPeriodAtMs ?: countMs.takeIf { out.sampledAfterPeriod }
            out = out.copy(mark = mark, heardAtMs = countMs, heardAfterPeriodAtMs = after)
        }
        return if (countMs >= periodEndMs && !out.sampledAfterPeriod) out.copy(sampledAfterPeriod = true) else out
    }

    /** The count at which the party no longer holds the decision back; never before the party's period ended. */
    fun freeAtMs(w: HearingWatch, periodEndMs: Long, periodMs: Long): Long =
        maxOf(periodEndMs, w.heardAfterPeriodAtMs?.let { it + settleMs(periodMs) } ?: (w.heardAtMs + SILENT_FACTOR * periodMs))

    /** The watch as it continues on another phone: that phone's receipts are its own, the party counts as heard now. */
    fun movedToAnotherPhone(countMs: Long, mark: Long): HearingWatch = start(countMs, mark)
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
    /** How many times the notice was repeated; a higher number makes the guardians' phones alert their people again. */
    val reminder: Int = 0,
    /** Child's phone only, never sent: what it knows about the notices it sent. */
    val delivery: SuccessionDelivery? = null,
    /**
     * Child's phone only, never sent: the time this phone saw passing since a guardian refused
     * ([GuardianSuccessionPolicy.refusedRecently]). Missing on a refusal stored by an older version.
     */
    val sinceRefusal: ElapsedTally? = null,
) {
    /** Wall-clock estimate shown to people; the rule itself uses [elapsed]. */
    val vetoUntilEstimateMs: Long get() = startedAtMs + vetoWindowMs
}

/**
 * What the child's phone knows about the notices of one succession. Times are the phone's own count
 * ([ElapsedTally.accumulatedMs]) since the succession started, not wall-clock times.
 */
@Serializable
data class SuccessionDelivery(
    /** Recipient -> ids of the notices sent to it, newest last. */
    val sent: Map<String, List<String>> = emptyMap(),
    /** When the replaced guardian's phone, or another guardian's, first confirmed that it shows the notice. */
    val informedAtMs: Long? = null,
    /** When the replaced guardian's phone last gave a sign of life without confirming the notice. */
    val oldAliveAtMs: Long? = null,
    /**
     * The receipt mark of the replaced guardian as last sampled: a number that grows with every message or ACK taken
     * from that identity. Not a time, so the phone's clock has no say in "did the old phone say anything since".
     */
    val oldReceiptMark: Long? = null,
    /** When the notice was last sent. */
    val remindedAtMs: Long = 0L,
    /**
     * Audit 10 (4): the guardians whose phone confirmed the notice, and what this phone took from each of them
     * since ([HearingPolicy]). Missing on a record stored by an older version.
     */
    val watch: Map<String, HearingWatch> = emptyMap(),
)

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

    /**
     * A guardian refused a replacement of this guardian a short time ago ([GuardianSuccessionPolicy.REFUSAL_COOLDOWN_MS]):
     * the phone was evidently not lost, and asking again and again would only wear the guardians down.
     */
    RECENTLY_REFUSED,

    /** A guardian answered the ordinary request to add the new identity as a guardian with "no". */
    REFUSED_AS_GUARDIAN,
    ;

    val ok: Boolean get() = this == OK
}

@Suppress("TooManyFunctions")
object GuardianSuccessionPolicy {
    /** N days in which the old key can veto: one week (chosen value, owner to confirm). */
    const val VETO_WINDOW_MS: Long = 7L * 24 * 3600 * 1000

    /**
     * While no guardian's phone confirmed the notice, the wait is this many times the veto period (four weeks). The
     * child's phone cannot tell a lost phone from one that is only out of reach, or from a notice that never left the
     * child's phone, so silence alone has to last much longer than a veto period a guardian is known to have had.
     */
    const val UNINFORMED_FACTOR: Long = 4L

    /** The notice is repeated this many times per veto period (daily for the default week). */
    const val REMINDERS_PER_WINDOW: Long = 7L

    /** After a guardian refused, the same guardian cannot be put up for replacement again for this long. */
    const val REFUSAL_COOLDOWN_MS: Long = 30L * 24 * 3600 * 1000

    /** How many notice ids per recipient the child's phone keeps an eye on. */
    const val MAX_SENT_IDS: Int = 4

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
        if (successions.any { it.oldGuardianId == oldGuardianId && refusedRecently(it) }) return SuccessionCheck.RECENTLY_REFUSED
        return SuccessionCheck.OK
    }

    /**
     * A guardian (not the proposed identity itself, which only declined) refused this replacement less than
     * [REFUSAL_COOLDOWN_MS] ago.
     *
     * Ninth audit (25): the pause used to be measured by the wall clock against the time of the refusal, so the child
     * ended it by moving the phone's date a month ahead, and asked again as often as it liked. It is counted like
     * the veto period now, by the time the phone really saw passing ([sinceRefusal], an [ElapsedTally]). A refusal
     * with no count (stored by an older version, or not sampled yet) is still recent: the count starts at the next
     * [tick], so such a pause lasts at most the whole period again and never less.
     */
    fun refusedRecently(s: GuardianSuccession): Boolean {
        val refused = s.status == SuccessionStatus.VETOED && s.vetoedBy != s.newGuardianId
        return refused && (s.sinceRefusal?.accumulatedMs ?: 0L) < REFUSAL_COOLDOWN_MS
    }

    /** [s] ended with a guardian's refusal (or otherwise): the count of the pause starts now. */
    fun ended(s: GuardianSuccession, status: SuccessionStatus, by: String?, nowMs: Long, realtimeMs: Long): GuardianSuccession {
        val ended = s.copy(status = status, vetoedBy = by, finishedAtMs = nowMs)
        return if (refusedRecently(ended)) ended.copy(sinceRefusal = ElapsedTallyPolicy.start(nowMs, realtimeMs)) else ended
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

    /** Samples the clocks of a waiting succession, and of a refused one while its pause lasts. */
    fun tick(s: GuardianSuccession, wallMs: Long, realtimeMs: Long): GuardianSuccession {
        fun sampled(t: ElapsedTally?) = t?.let { ElapsedTallyPolicy.advance(it, wallMs, realtimeMs) } ?: ElapsedTallyPolicy.start(wallMs, realtimeMs)
        return when {
            refusedRecently(s) -> s.copy(sinceRefusal = sampled(s.sinceRefusal))
            s.status == SuccessionStatus.WAITING -> s.copy(elapsed = sampled(s.elapsed))
            else -> s
        }
    }

    /**
     * The phone's own count at which the waiting of [s] ends. Once the replaced guardian's phone or another guardian's
     * confirmed the notice, that person has the whole veto period from then on. Until then the phone waits
     * [UNINFORMED_FACTOR] times as long, counted again from every sign of life of the replaced phone: a phone that
     * is in use but cannot show the notice (an older version of the app) is not a lost phone.
     */
    fun requiredMs(s: GuardianSuccession): Long {
        val informedAt = s.delivery?.informedAtMs
        return if (informedAt != null) informedAt + s.vetoWindowMs else (s.delivery?.oldAliveAtMs ?: 0L) + UNINFORMED_FACTOR * s.vetoWindowMs
    }

    /** Remaining waiting time as the phone counted it so far (the veto period, or the long wait of silence). */
    fun remainingMs(s: GuardianSuccession): Long = (requiredMs(s) - (s.elapsed?.accumulatedMs ?: 0L)).coerceAtLeast(0L)

    /**
     * The phone's own count at which [s] may complete (audit 10, finding 4). [requiredMs] used to be all: once a
     * guardian's phone confirmed the notice, the week ran on the child's phone alone, and a child that kept the
     * phone out of the guardian's reach for that week completed the replacement over a refusal sent in time. Now
     * every guardian whose phone confirmed ([SuccessionDelivery.watch], as far as it still is one of [informers])
     * has to be heard from after the veto period ended, or to be silent for [HearingPolicy.SILENT_FACTOR] periods
     * ([HearingPolicy.freeAtMs]). A record that says "confirmed" without saying by whom (an older version, or the
     * guardian who confirmed is no guardian any more) waits the long wait from the confirmation, or from the replaced
     * phone's last sign of life.
     */
    fun completableAtMs(s: GuardianSuccession, informers: Set<String>): Long {
        val d = s.delivery
        val informedAt = d?.informedAtMs ?: return requiredMs(s)
        val end = informedAt + s.vetoWindowMs
        val watched = d.watch.filterKeys { it in informers }.values
        return watched.maxOfOrNull { HearingPolicy.freeAtMs(it, end, s.vetoWindowMs) }
            ?: maxOf(end, (d.oldAliveAtMs ?: informedAt) + UNINFORMED_FACTOR * s.vetoWindowMs)
    }

    /** The veto period is over and [s] only waits to hear from a guardian's phone again; how long at most. */
    fun waitingToHearMs(s: GuardianSuccession, informers: Set<String>): Long =
        if (s.status != SuccessionStatus.WAITING || remainingMs(s) > 0L) 0L else (completableAtMs(s, informers) - counted(s)).coerceAtLeast(0L)

    /** A look at the receipt marks of the guardians whose phone confirmed ([markOf]: a guardian's newest receipt). */
    fun sampleHearing(s: GuardianSuccession, markOf: (String) -> Long): GuardianSuccession {
        val d = s.delivery
        val end = d?.informedAtMs?.let { it + s.vetoWindowMs }
        if (d == null || end == null) return s
        val watch = d.watch.mapValues { (party, w) -> HearingPolicy.sample(w, counted(s), markOf(party), end) }
        return if (watch == d.watch) s else s.copy(delivery = d.copy(watch = watch))
    }

    /** [s] as it continues on another phone ([markOf] reads that phone's receipts): every guardian counts as heard now. */
    fun hearingMovedToAnotherPhone(s: GuardianSuccession, markOf: (String) -> Long): GuardianSuccession {
        val d = s.delivery ?: return s
        return s.copy(delivery = d.copy(watch = d.watch.mapValues { (party, _) -> HearingPolicy.movedToAnotherPhone(counted(s), markOf(party)) }))
    }

    private fun counted(s: GuardianSuccession): Long = s.elapsed?.accumulatedMs ?: 0L

    /**
     * Whose confirmation of the notice starts the veto period: the replaced guardian and the other qualified guardians
     * ([GuardianConsentPolicy.verifiedGuardians] over the child's own consent [records]).
     *
     * Audit 10 (33): this used to be every parent of a VERIFIED link. A link can be VERIFIED and its parent still be
     * no guardian (no founding link and no approved `GUARDIAN_ADD`: the guardians refused it, or took the approval
     * back). The confirmation of such a phone, which may be the child's accomplice, started the one-week veto period
     * in place of the four weeks that silence has to last, so a guardian out of reach for a week lost the supervision
     * without having seen the notice. Such a phone still gets the notice and may refuse ([mayVeto]: refusing only
     * keeps things as they are), but its confirmation says nothing about what the guardians know.
     */
    fun informers(s: GuardianSuccession, links: List<FamilyLink>, records: List<ConsentRecord>): Set<String> =
        GuardianConsentPolicy.verifiedGuardians(s.childId, links, records) + s.oldGuardianId - s.newGuardianId

    /** The notice [eventId] went to [recipient]; the last [MAX_SENT_IDS] per recipient are kept. */
    fun noteSent(s: GuardianSuccession, recipient: String, eventId: String): GuardianSuccession {
        val d = s.delivery ?: SuccessionDelivery()
        val ids = (d.sent[recipient].orEmpty() + eventId).takeLast(MAX_SENT_IDS)
        return s.copy(delivery = d.copy(sent = d.sent + (recipient to ids), remindedAtMs = counted(s)))
    }

    /**
     * The phone of [party], which may veto, confirmed that it shows the notice; the first confirmation starts the
     * veto period. From its confirmation on the phone watches what it takes from that party ([receiptMark]: the
     * party's newest receipt now), see [completableAtMs].
     */
    fun noteInformed(s: GuardianSuccession, party: String, receiptMark: Long): GuardianSuccession {
        val d = s.delivery ?: SuccessionDelivery()
        val watch = if (party in d.watch) d.watch else d.watch + (party to HearingPolicy.start(counted(s), receiptMark))
        return s.copy(delivery = d.copy(informedAtMs = d.informedAtMs ?: counted(s), watch = watch))
    }

    /** The replaced guardian's phone gave a sign of life ([receiptMark]: its newest receipt, when that was the sign). */
    fun noteOldAlive(s: GuardianSuccession, receiptMark: Long? = null): GuardianSuccession {
        val d = s.delivery ?: SuccessionDelivery()
        return s.copy(delivery = d.copy(oldAliveAtMs = counted(s), oldReceiptMark = receiptMark ?: d.oldReceiptMark))
    }

    /** At the start: what the replaced guardian sent before does not count as a sign of life later. */
    fun withReceiptMark(s: GuardianSuccession, receiptMark: Long): GuardianSuccession =
        s.copy(delivery = (s.delivery ?: SuccessionDelivery()).copy(oldReceiptMark = receiptMark))

    /**
     * Is it time to send the notice of the waiting succession [s] again? Every [REMINDERS_PER_WINDOW]th of the period,
     * and once more right when the veto period ended: the answer to that last call is what shows that the phone can
     * still hear the guardian ([completableAtMs]).
     */
    fun reminderDue(s: GuardianSuccession): Boolean {
        if (s.status != SuccessionStatus.WAITING) return false
        val reminded = s.delivery?.remindedAtMs ?: 0L
        val end = s.delivery?.informedAtMs?.let { it + s.vetoWindowMs }
        val lastCall = end != null && counted(s) >= end && reminded < end
        return lastCall || counted(s) - reminded >= (s.vetoWindowMs / REMINDERS_PER_WINDOW).coerceAtLeast(1L)
    }

    /**
     * Who may end a waiting succession from outside: the replaced identity itself (its key still exists, so the phone
     * was not lost), any other guardian with a verified link, and the proposed identity, which may decline. The author
     * is authenticated by the transport.
     */
    fun mayVeto(s: GuardianSuccession, author: String, links: List<FamilyLink>): Boolean =
        s.status == SuccessionStatus.WAITING &&
            (author == s.oldGuardianId || author == s.newGuardianId || author in guardianLinkParents(s.childId, links))

    /**
     * May the waiting succession [s] complete now? The waiting period must have passed on the phone's own count and
     * the guardians who confirmed the notice must have been heard from since ([completableAtMs]; [records] are the
     * child's consent records, which say who is a guardian), the old link must still be the guardian link it
     * replaces, and the new identity's link must be accepted by its phone (VERIFIED, or PENDING with the acceptance
     * parked until a guardian approves it, see [newLinkAccepted]).
     */
    fun canComplete(s: GuardianSuccession, links: List<FamilyLink>, records: List<ConsentRecord>, newLinkAccepted: Boolean): Boolean =
        s.status == SuccessionStatus.WAITING &&
            counted(s) >= completableAtMs(s, informers(s, links, records)) &&
            newLinkAccepted &&
            s.oldGuardianId in guardianLinkParents(s.childId, links)

    /** A guardian accepts a completion when it held the waiting notice for this share of the veto period. */
    private const val HELD_NUMERATOR = 9L
    private const val HELD_DENOMINATOR = 10L

    /**
     * Guardian's phone: did the child's COMPLETED notice come the way the rule says (audit 10, finding 4)? It comes
     * from the child, this phone did not refuse, and it held the waiting notice for the veto period ([heldMs],
     * `null` when it never had it; [windowMs] is this phone's own period). The proposed identity itself only waited
     * to be accepted and has nothing to expect. A completion that came over this phone's refusal, or before its
     * person had the period, is shown to the guardian as one that broke the rule, like
     * [MinorityEndPolicy.guardianExpectsRelease].
     */
    fun guardianExpectsCompletion(s: GuardianSuccession, author: String, self: String, vetoed: Boolean, heldMs: Long?, windowMs: Long): Boolean =
        s.status == SuccessionStatus.COMPLETED && s.childId == author && !vetoed &&
            (self == s.newGuardianId || (heldMs != null && heldMs >= windowMs / HELD_DENOMINATOR * HELD_NUMERATOR))

    /**
     * Tenth audit, follow-up to finding 4, on the phone of the guardian that was replaced ([self]): which of its own
     * [links] end with the child's notice [done] that the succession completed. The child's phone retired the link;
     * the replaced phone used to keep showing it, as if it still supervised the child.
     *
     * A child cannot end a verified link by saying so, and a notice is only a message. So the link ends only when
     * - [done] is completed and names this phone as the replaced guardian;
     * - this phone held the same succession as a waiting one ([known], since [knownSinceMs] by its own clock): the
     *   completion of a succession it never saw waiting ends nothing, whoever sends it;
     * - the link is the one that succession was about: this phone had verified it before it first took the waiting
     *   notice, and it is not younger than the succession itself. A completion that turns up late, or that
     *   somebody sends again, after this phone became the child's guardian anew leaves the new link alone.
     *
     * The sender is the caller's to check: a notice is kept under the child that sent it.
     */
    fun linksEndedForReplaced(
        done: GuardianSuccession, known: GuardianSuccession?, knownSinceMs: Long?, self: String, links: List<FamilyLink>,
    ): List<FamilyLink> {
        val replacedHere = done.status == SuccessionStatus.COMPLETED && done.oldGuardianId == self
        val sawItWaiting = known != null && known.status == SuccessionStatus.WAITING && sameSuccession(known, done)
        if (!replacedHere || !sawItWaiting || knownSinceMs == null) return emptyList()
        return links.filter {
            it.parentId == self && it.childId == done.childId && it.status == FamilyLinkStatus.VERIFIED &&
                (it.verifiedAtMs ?: it.createdAtMs) <= knownSinceMs && it.createdAtMs <= done.startedAtMs
        }
    }

    /** One succession of one child: the id is the child's choice, so the child, the replaced guardian and the start count too. */
    private fun sameSuccession(a: GuardianSuccession, b: GuardianSuccession): Boolean =
        a.id == b.id && a.childId == b.childId && a.oldGuardianId == b.oldGuardianId && a.startedAtMs == b.startedAtMs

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
enum class MajorityStatus {
    CLAIMED,
    RELEASED,

    /** The child's phone took the claim back (its clock was wrong when it made it). */
    WITHDRAWN,
}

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
    /** How many times the claim was repeated; a higher number makes a guardian's phone alert its person again. */
    val reminder: Int = 0,
)

/** Guardian → child: the birth date is wrong, supervision continues. Authenticated by the transport. */
@Serializable
data class MajorityObjection(
    val schema: Int = 1,
    val childId: String,
    val claimedAtMs: Long,
    val objectedAtMs: Long,
)

/**
 * The child's own state of the claim (settings `age.majority`). [heard] and [remindedAtMs] are the phone's own count
 * ([ElapsedTally.accumulatedMs]) since the claim, not wall-clock times.
 */
@Serializable
data class MajorityState(
    val claim: MajorityClaim,
    val elapsed: ElapsedTally,
    val objectedBy: String? = null,
    /** Guardian -> when that guardian's phone confirmed that it shows the claim. */
    val heard: Map<String, Long> = emptyMap(),
    /** Guardian -> ids of the claims sent to it, newest last. */
    val sent: Map<String, List<String>> = emptyMap(),
    /** When the claim was last sent. */
    val remindedAtMs: Long = 0L,
    /**
     * Audit 10 (27): what this phone took from each guardian since that guardian's phone confirmed the claim
     * ([HearingPolicy]). Missing on a record stored by an older version.
     */
    val watch: Map<String, HearingWatch> = emptyMap(),
)

/**
 * The end of minority by the birth date stored on the child's phone. The rule (review B-05, hardened in the batch 2
 * review) is: **the date entered before the supervision began says when the phone may ask; the supervision ends by
 * itself only after every guardian's phone confirmed that it shows the claim, and the objection period then passed
 * for each of them without an objection.** In detail:
 *
 * - The date cannot be edited once a guardian link was ever verified (`BirthDatePolicy.canCorrect`), does not travel
 *   in a backup and is dropped when a minor's identity moves to another phone, so a supervised minor has no way to
 *   change it. A minor locked by a guardian link accepted as an adult ([AgeSource.LINK_ACCEPTED]) is never released
 *   by a date.
 * - A guardian's silence counts only when that guardian's phone has the claim ([MajorityState.heard]): a phone that
 *   is switched off, out of reach or runs a version without this message never lets the period run. The claim is
 *   repeated ([REMINDER_EVERY_MS]) so the guardian is alerted more than once.
 * - A guardian's phone refuses a claim dated in its own future ([guardianAcceptsClaim]), so a claim made with the
 *   clock moved ahead never counts as heard. A release that comes before that phone held the claim for the period,
 *   or after its objection, is shown to the guardian as one that broke the rule ([guardianExpectsRelease]).
 * - The period of a guardian ends the supervision only when the child's phone heard from that guardian's phone again
 *   after the period (audit 10, finding 27; [HearingPolicy]): an objection sent in time then had its chance to arrive.
 *   A guardian who confirmed and then vanished holds the end back for [HearingPolicy.SILENT_FACTOR] periods.
 * - Any objection is final for the date: after it only a guardian's signed release ends the supervision.
 * - With no guardian and no supervision ever, the date decides at once (the same as entering it at first start).
 *   A minor whose guardians all left waits the period without anybody to object.
 *
 * A guardian can always end the supervision at once with the ordinary signed release.
 */
@Suppress("TooManyFunctions")
object MinorityEndPolicy {
    const val ADULT_AGE_YEARS = 18L

    /** Guardians get 30 days to object before the child's phone ends the supervision itself (chosen value, owner to confirm). */
    const val OBJECTION_WINDOW_MS: Long = 30L * 24 * 3600 * 1000

    /** The claim is sent again this often while it waits (weekly; four times per period when the period is shorter). */
    const val REMINDER_EVERY_MS: Long = 7L * 24 * 3600 * 1000
    private const val REMINDERS_PER_WINDOW = 4L

    /** How far the clocks of a child's and a guardian's phone may disagree about "now". */
    const val CLOCK_TOLERANCE_MS: Long = 24L * 3600 * 1000

    /** How many claim ids per guardian the child's phone keeps an eye on. */
    const val MAX_SENT_IDS: Int = 4

    /** A guardian accepts the release when it held the claim for this share of the period (clocks are never exact). */
    private const val HELD_NUMERATOR = 9L
    private const val HELD_DENOMINATOR = 10L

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

    /**
     * A waiting claim no longer holds: by today's date the child is not of age (the clock was ahead when the claim was
     * made), or the claim is dated in the phone's own future. The phone takes it back and may claim again later.
     * A claim a guardian objected to is never taken back: the objection would go with it.
     */
    fun mustWithdraw(state: MajorityState, birthDate: LocalDate?, today: LocalDate, nowMs: Long): Boolean =
        state.claim.status == MajorityStatus.CLAIMED && state.objectedBy == null &&
            (birthDate == null || !isOfAge(birthDate, today) || state.claim.claimedAtMs > nowMs + CLOCK_TOLERANCE_MS)

    /** The claim [eventId] went to [guardian]; the last [MAX_SENT_IDS] per guardian are kept. */
    fun noteSent(state: MajorityState, guardian: String, eventId: String): MajorityState {
        val ids = (state.sent[guardian].orEmpty() + eventId).takeLast(MAX_SENT_IDS)
        return state.copy(sent = state.sent + (guardian to ids), remindedAtMs = state.elapsed.accumulatedMs)
    }

    /**
     * [guardian]'s phone confirmed that it shows the claim; its objection period runs from the first confirmation,
     * and from then on the phone watches what it takes from that guardian ([receiptMark]: its newest receipt now).
     */
    fun noteHeard(state: MajorityState, guardian: String, receiptMark: Long): MajorityState {
        if (guardian in state.heard) return state
        val at = state.elapsed.accumulatedMs
        return state.copy(heard = state.heard + (guardian to at), watch = state.watch + (guardian to HearingPolicy.start(at, receiptMark)))
    }

    /**
     * A look at the receipt marks of the guardians whose phone confirmed ([markOf]: a guardian's newest receipt). A
     * guardian confirmed on a record of an older version is watched from this look on.
     */
    fun sampleHearing(state: MajorityState, markOf: (String) -> Long): MajorityState {
        val now = state.elapsed.accumulatedMs
        val watch = state.heard.mapValues { (g, heardAt) ->
            val w = state.watch[g] ?: HearingPolicy.start(now, markOf(g))
            HearingPolicy.sample(w, now, markOf(g), heardAt + state.claim.objectionWindowMs)
        }
        return if (watch == state.watch) state else state.copy(watch = watch)
    }

    /** The claim as it continues on another phone ([markOf] reads that phone's receipts): every guardian counts as heard now. */
    fun hearingMovedToAnotherPhone(state: MajorityState, markOf: (String) -> Long): MajorityState =
        state.copy(watch = state.heard.mapValues { (g, _) -> HearingPolicy.movedToAnotherPhone(state.elapsed.accumulatedMs, markOf(g)) })

    /** Guardians whose phone has not confirmed the claim; while there is one, the period does not run out. */
    fun waitingFor(state: MajorityState, guardians: Set<String>): Set<String> = guardians - state.heard.keys

    /**
     * Is it time to send the waiting claim again? Every [REMINDER_EVERY_MS], and once more right when a guardian's
     * objection period ended: the answer to that last call shows that the phone can still hear that guardian.
     */
    fun reminderDue(state: MajorityState): Boolean {
        if (state.claim.status != MajorityStatus.CLAIMED || state.objectedBy != null) return false
        val every = minOf(REMINDER_EVERY_MS, state.claim.objectionWindowMs / REMINDERS_PER_WINDOW).coerceAtLeast(1L)
        val now = state.elapsed.accumulatedMs
        val lastCall = state.heard.values.any { val end = it + state.claim.objectionWindowMs; now >= end && state.remindedAtMs < end }
        return lastCall || now - state.remindedAtMs >= every
    }

    /**
     * Time left until the supervision may end, or `null` while a guardian's phone has not confirmed the claim. Every
     * guardian gets the whole period from the moment its phone had the claim; with no guardian the period runs from
     * the claim.
     */
    fun remainingMs(state: MajorityState, guardians: Set<String>): Long? {
        if (waitingFor(state, guardians).isNotEmpty()) return null
        val from = guardians.maxOfOrNull { state.heard.getValue(it) } ?: 0L
        return (from + state.claim.objectionWindowMs - state.elapsed.accumulatedMs).coerceAtLeast(0L)
    }

    /**
     * The phone's own count at which the supervision may end, or `null` while a guardian's phone has not confirmed
     * the claim (audit 10, finding 27). [remainingMs] used to be all: after each guardian's first confirmation the
     * period ran on the child's phone alone, and a child that kept the phone out of the guardians' reach ended the
     * supervision over an objection sent in time. Now every guardian has to be heard from after its period ended, or
     * to be silent for [HearingPolicy.SILENT_FACTOR] periods ([HearingPolicy.freeAtMs]). A guardian not watched yet
     * (a record of an older version, before the first [sampleHearing]) holds the end back.
     */
    fun releasableAtMs(state: MajorityState, guardians: Set<String>): Long? {
        if (waitingFor(state, guardians).isNotEmpty()) return null
        val window = state.claim.objectionWindowMs
        return guardians.maxOfOrNull { g ->
            val end = state.heard.getValue(g) + window
            state.watch[g]?.let { HearingPolicy.freeAtMs(it, end, window) } ?: Long.MAX_VALUE
        } ?: window
    }

    /** The objection period is over and the phone only waits to hear from a guardian's phone again; how long at most. */
    fun waitingToHearMs(state: MajorityState, guardians: Set<String>): Long {
        val at = releasableAtMs(state, guardians)
        return if (at == null || remainingMs(state, guardians) != 0L) 0L else (at - state.elapsed.accumulatedMs).coerceAtLeast(0L)
    }

    /**
     * Child: may the supervision end now without a guardian's release? See the rule at [MinorityEndPolicy].
     * [everSupervised]: a guardian link was verified on this phone at some time (the safe default is `true`).
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun canSelfRelease(
        state: MajorityState?,
        ageState: AgeState,
        birthDate: LocalDate?,
        today: LocalDate,
        guardians: Set<String>,
        source: AgeSource? = null,
        everSupervised: Boolean = true,
    ): Boolean {
        if (ageState != AgeState.MINOR || source == AgeSource.LINK_ACCEPTED) return false
        if (birthDate == null || !isOfAge(birthDate, today)) return false
        if (guardians.isEmpty() && !everSupervised) return true
        if (state == null || state.objectedBy != null || state.claim.status != MajorityStatus.CLAIMED) return false
        val at = releasableAtMs(state, guardians) ?: return false
        return state.elapsed.accumulatedMs >= at
    }

    /** Child: is [author] allowed to object (one of the guardians the claim went to)? */
    fun mayObject(state: MajorityState?, objection: MajorityObjection, author: String, guardians: Set<String>): Boolean =
        state != null && state.claim.status == MajorityStatus.CLAIMED && author in guardians &&
            objection.childId == state.claim.childId && objection.claimedAtMs == state.claim.claimedAtMs

    /**
     * Guardian: is the child's claim believable at all? It comes from the child itself and is not dated in this
     * phone's future: a claim made with the child's clock moved ahead is refused, and a refused claim never counts
     * as heard on the child's phone.
     */
    fun guardianAcceptsClaim(claim: MajorityClaim, author: String, nowMs: Long): Boolean =
        claim.status == MajorityStatus.CLAIMED && claim.childId == author && claim.claimedAtMs <= nowMs + CLOCK_TOLERANCE_MS

    /**
     * Guardian: did the child's RELEASED notice come the way the rule says? It comes from the child itself, this
     * guardian did not object, and this phone held the claim for the objection period ([heldMs], `null` when it never
     * got the claim; [windowMs] is this phone's own period, not the one the child's message names).
     *
     * The guardian's phone follows a release in any case: the supervision on the child's phone is over, and a
     * guardian's phone that kept showing it would promise a control that no longer exists. A release that did not
     * come as expected (an objection that arrived too late, a phone that never had the claim) is shown to the
     * guardian as such.
     */
    fun guardianExpectsRelease(claim: MajorityClaim, author: String, objected: Boolean, heldMs: Long?, windowMs: Long): Boolean =
        claim.status == MajorityStatus.RELEASED && claim.childId == author && !objected &&
            heldMs != null && heldMs >= windowMs / HELD_DENOMINATOR * HELD_NUMERATOR

    /** The age record after the child's phone ended the supervision by birth date. */
    fun releasedRecord(nowMs: Long): AgeProfileRecord = AgeProfileRecord(AgeState.ADULT, AgeSource.BIRTH_DATE_MAJORITY, nowMs)
}
