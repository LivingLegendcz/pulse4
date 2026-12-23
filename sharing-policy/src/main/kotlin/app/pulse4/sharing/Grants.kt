package app.pulse4.sharing

import app.pulse4.domain.Provider
import java.time.LocalDate
import kotlinx.serialization.Serializable

@Serializable
enum class Category { SLEEP, BODY_BATTERY, HEART_RATE, HRV, ACTIVITY, BODY_COMPOSITION }

/**
 * Pozitivní výčet sdílitelných polí. Výchozí stav je nesdílet nic a nová hodnota přidaná
 * do této množiny se nikomu sama nezveřejní – musí ji vlastník výslovně přidat do `ShareGrant.fields`.
 */
@Serializable
enum class Field(val category: Category) {
    SLEEP_DURATION(Category.SLEEP),
    SLEEP_SCORE(Category.SLEEP),
    SLEEP_STAGES(Category.SLEEP),
    BB_LAST(Category.BODY_BATTERY),
    BB_MIN_MAX(Category.BODY_BATTERY),
    BB_SERIES(Category.BODY_BATTERY),
    HR_DAILY(Category.HEART_RATE),
    HR_SERIES(Category.HEART_RATE),
    HRV_DAILY(Category.HRV),
    HRV_SERIES(Category.HRV),
    ACT_SUMMARY(Category.ACTIVITY),
    ACT_CHARTS(Category.ACTIVITY),
    ACT_ROUTE(Category.ACTIVITY),
    ACT_FULL_RECORD(Category.ACTIVITY),
    /** Přesný čas je samostatná volba: sám může prozradit citlivý kontext. */
    ACT_EXACT_TIME(Category.ACTIVITY),
    WEIGHT(Category.BODY_COMPOSITION),
    BODY_FAT(Category.BODY_COMPOSITION),
}

/**
 * Která pole katalogu aplikace opravdu umí naplnit. Pole bez výrobce se nesmí nabízet ke sdílení ani ke schválení
 * zákonným zástupcem: byl by to slib, který aplikace nesplní. Test prochází [Field.entries] a hlídá, že každé pole
 * je buď zde, nebo ho umí naplnit skladatel dne či aktivity.
 */
object FieldCatalogue {
    /** Fáze spánku se zatím neskládají; původní soubor FIT se nepřikládá (přenos příloh není zapojený). */
    val withoutProducer: Set<Field> = setOf(Field.SLEEP_STAGES, Field.ACT_FULL_RECORD)

    val grantable: Set<Field> = Field.entries.toSet() - withoutProducer

    /** Pole s časovou řadou během dne; jen s nimi se sdílí i přesný čas měření. */
    val series: Set<Field> = setOf(Field.BB_SERIES, Field.HR_SERIES, Field.HRV_SERIES)
}

/** Hotové volby z obrazovky sdílení. */
object Presets {
    val sleepDurationOnly = setOf(Field.SLEEP_DURATION)
    val sleepDurationAndScore = setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE)
    val sleepFull = setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE, Field.SLEEP_STAGES)
    val bodyBatteryLast = setOf(Field.BB_LAST)
    val bodyBatteryRange = setOf(Field.BB_LAST, Field.BB_MIN_MAX)
    val activitySummary = setOf(Field.ACT_SUMMARY)
}

@Serializable
enum class PlanRight { VIEW, COPY, PROPOSE, EDIT }

@Serializable
data class TimeScope(val kind: Kind, val from: String? = null, val to: String? = null) {
    @Serializable enum class Kind { ONCE, FROM, CONTINUOUS }

    fun covers(date: LocalDate): Boolean {
        val f = from?.let(LocalDate::parse)
        val t = to?.let(LocalDate::parse)
        return when (kind) {
            Kind.ONCE -> f != null && t != null && !date.isBefore(f) && !date.isAfter(t)
            Kind.FROM, Kind.CONTINUOUS -> f != null && !date.isBefore(f)
        }
    }

    companion object {
        fun once(from: LocalDate, to: LocalDate) = TimeScope(Kind.ONCE, from.toString(), to.toString())
        fun from(date: LocalDate) = TimeScope(Kind.FROM, date.toString())
        /**
         * Průběžné sdílení od zadaného dne. Editory sem dávají den vytvoření mínus krátkou historii (7 dní u přímého
         * sdílení, 60 dní v kruhu); kdo je do grantu přidán později, dostane vše od tohoto dne.
         */
        fun continuousFrom(creationDate: LocalDate) = TimeScope(Kind.CONTINUOUS, creationDate.toString())
    }
}

@Serializable
data class ShareGrant(
    val id: String,
    val ownerId: String,
    /** Konkrétní kontakty; členství ve skupině samo příjemce nepřidává. */
    val recipients: Set<String>,
    val fields: Set<Field>,
    val planRights: Map<String, PlanRight> = emptyMap(),
    val scope: TimeScope,
    val groupId: String? = null,
    val createdAtMs: Long,
    val revokedAtMs: Long? = null,
    val sources: Set<Provider>? = null,
) {
    val active: Boolean get() = revokedAtMs == null
    fun allows(f: Field) = active && f in fields
    fun allowsProvider(provider: Provider): Boolean = active && (sources == null || provider in sources)
    fun planRight(planId: String): PlanRight? = if (active) planRights[planId] else null
}

@Serializable
data class AdminHandover(
    val targetMemberId: String,
    val initiatedBy: String,
    val initiatedAtMs: Long,
    val expiresAtMs: Long,
)

@Serializable
data class Group(
    val id: String,
    val name: String,
    val ownerId: String,
    val adminId: String,
    val members: Set<String>,
    val version: Long,
    val admins: Set<String> = emptySet(),
    val pendingAdminHandover: AdminHandover? = null,
    val dissolved: Boolean = false,
    /**
     * Members that are listed in [members] but have not confirmed their membership yet (a minor waiting for the
     * guardian's approval). They keep a seat in [members] so that older peers, which ignore this field, keep
     * working; newer peers share nothing with them until their device sends a signed accept.
     */
    val invited: Set<String> = emptySet(),
    /**
     * How many times each identity was removed from the circle or left it (review B-03). With membership it gives
     * every identity a causal length ([causalLength]); merging two copies keeps the longer one, so an edit built on
     * a copy from before a removal can never bring the removed member back, whatever the order of delivery. Older
     * peers ignore the field.
     */
    val removals: Map<String, Int> = emptyMap(),
    /**
     * How many times each identity lost the admin role: demoted, or removed or gone while an admin (review B-03). It
     * does for the admin role what [removals] does for membership ([roleLength]): a promotion or demotion is never
     * undone by a copy from before it. Older peers ignore the field.
     */
    val demotions: Map<String, Int> = emptyMap(),
    /** A member's claim to take over the circle after its admins went silent (review B-13, [CircleSuccession]). */
    val adminClaim: AdminClaim? = null,
) {
    /** Members that confirmed their membership (everyone except [invited]). */
    val activeMembers: Set<String> get() = if (invited.isEmpty()) members else members - invited

    /**
     * Odd while [identity] is a member, even after it was removed; grows with every add and every removal. The
     * arithmetic is [CircleHistory]'s, here and in the three functions below.
     */
    fun causalLength(identity: String): Int = CircleHistory.length(removals[identity] ?: 0, identity in members)

    /** [removals] after [ids] (where they are members) were removed once more. */
    fun removalsAfterRemoving(ids: Set<String>): Map<String, Int> = CircleHistory.afterEnding(removals, ids intersect members)

    /** Odd while [identity] is an admin, even otherwise; grows with every promotion and every loss of the role. */
    fun roleLength(identity: String): Int = CircleHistory.length(demotions[identity] ?: 0, identity in effectiveAdmins)

    /** [demotions] after [ids] (where they are admins) lost the role once more. */
    fun demotionsAfterLosing(ids: Set<String>): Map<String, Int> = CircleHistory.afterEnding(demotions, ids intersect effectiveAdmins)

    val effectiveAdmins: Set<String>
        get() = when {
            dissolved -> emptySet()
            admins.isNotEmpty() -> admins
            adminId.isNotBlank() -> setOf(adminId)
            else -> emptySet()
        }
}

@Suppress("TooManyFunctions")
object CircleAdminPolicy {
    /**
     * [group] without [memberId]: removed from members and admins, any handover by or to it dropped, and the
     * legacy [Group.adminId] moved to a remaining admin. A removed identity keeps no admin power anywhere (audit
     * 2026-12: a contact deleted from members but left in `admins` could re-add itself on other devices).
     */
    fun withoutMember(group: Group, memberId: String): Group {
        val remainingAdmins = group.effectiveAdmins - memberId
        val nextAdminId = if (group.adminId == memberId) remainingAdmins.firstOrNull().orEmpty() else group.adminId
        return group.copy(
            members = group.members - memberId,
            admins = if (group.admins.isNotEmpty()) group.admins - memberId else group.admins,
            adminId = nextAdminId,
            pendingAdminHandover = group.pendingAdminHandover?.takeUnless {
                it.initiatedBy == memberId || it.targetMemberId == memberId
            },
            invited = group.invited - memberId,
            version = group.version + 1,
            removals = group.removalsAfterRemoving(setOf(memberId)),
            demotions = group.demotionsAfterLosing(setOf(memberId)),
        )
    }

    /**
     * [group] with [memberId] added by the admin [actorId]; `null` when the actor has no authority, the circle is
     * dissolved or the member is already listed. A member the admin knows to be waiting for a guardian is added as
     * [Group.invited] ([asInvited]).
     */
    @Suppress("ComplexCondition")
    fun addMember(group: Group, actorId: String, memberId: String, asInvited: Boolean = false): Group? {
        val refused = group.dissolved || !hasAuthority(group, actorId) || memberId.isBlank() || memberId in group.members
        // Tenth audit (5): a membership that ended for good is not started again (the add would lose every join).
        if (refused || !CircleHistory.mayReturn(group.removals[memberId] ?: 0)) return null
        return group.copy(
            members = group.members + memberId,
            invited = if (asInvited) group.invited + memberId else group.invited,
            version = group.version + 1,
        )
    }

    /**
     * [group] without [memberId], removed by the admin [actorId]; `null` when the actor has no authority (a
     * non-admin member can change nothing: the other devices would reject the update), the circle is dissolved,
     * the target is not a member, or the actor targets itself (leaving is [leaveCircle]).
     */
    @Suppress("ComplexCondition")
    fun removeMember(group: Group, actorId: String, memberId: String): Group? {
        if (group.dissolved || !hasAuthority(group, actorId) || memberId == actorId || memberId !in group.members) return null
        return withoutMember(group, memberId)
    }

    /** The handover offer of [group] that [targetId] can still accept at [nowMs]; `null` when none or expired. */
    fun openHandoverFor(group: Group, targetId: String, nowMs: Long): AdminHandover? =
        group.pendingAdminHandover?.takeIf {
            !group.dissolved && it.targetMemberId == targetId && nowMs <= it.expiresAtMs &&
                it.initiatedBy in group.effectiveAdmins && targetId in group.members
        }

    /** [group] without a handover offer that has expired (an admin's next edit cleans it up). */
    fun withoutExpiredHandover(group: Group, nowMs: Long): Group =
        if (isHandoverExpired(group, nowMs)) group.copy(pendingAdminHandover = null) else group

    /** Is the handover offer of [group] past its expiry (shown to the initiator as "offer expired")? */
    fun isHandoverExpired(group: Group, nowMs: Long): Boolean =
        group.pendingAdminHandover?.let { nowMs > it.expiresAtMs } ?: false

    /**
     * [group] after [actorId] was made to leave by its guardian. A plain member is just dropped. An admin leaves
     * like [leaveCircle]; a sole admin with other members hands the circle to a successor first (the first
     * confirmed member in list order) instead of dissolving it for everyone. Only when nobody else is left the
     * circle is dissolved.
     */
    @Suppress("ReturnCount")
    fun forcedLeave(group: Group, actorId: String): Group? {
        if (group.dissolved || actorId !in group.members) return null
        leaveCircle(group, actorId)?.let { return it }
        val others = (group.members - actorId).filterTo(LinkedHashSet()) { mayBeAdmin(group, it) }
        val successor = (others - group.invited).firstOrNull() ?: others.firstOrNull() ?: return dissolveCircle(group, actorId)
        return leaveWithSuccessor(group, actorId, successor)
    }

    /**
     * [group] after [actorId] left and handed its admin role to the member [successorId] (review B-10; used by the
     * in-app erasure of a sole admin too, review B-13): the circle goes on instead of being dissolved for everybody.
     */
    @Suppress("ComplexCondition")
    fun leaveWithSuccessor(group: Group, actorId: String, successorId: String): Group? {
        val refused = group.dissolved || actorId !in group.members || successorId == actorId || successorId !in group.members
        if (refused || !mayBeAdmin(group, successorId)) return null
        val admins = group.effectiveAdmins - actorId + successorId
        return group.copy(
            adminId = if (group.adminId in admins) group.adminId else successorId,
            members = group.members - actorId,
            admins = admins,
            pendingAdminHandover = null,
            invited = group.invited - actorId - successorId,
            version = group.version + 1,
            removals = group.removalsAfterRemoving(setOf(actorId)),
            demotions = group.demotionsAfterLosing(setOf(actorId)),
        )
    }

    /** Admin power on a stored group: listed as admin AND still a member (a removed identity has none). */
    fun hasAuthority(group: Group, identity: String): Boolean =
        identity in group.effectiveAdmins && identity in group.members

    /**
     * May [identity] hold the admin role of [group] (again)? Not once its role ended for good ([CircleHistory]):
     * every join would take the role away again, so no policy gives it.
     */
    fun mayBeAdmin(group: Group, identity: String): Boolean = CircleHistory.mayReturn(group.demotions[identity] ?: 0)

    /**
     * Upper bound on how far one membership message may move a circle's version. Honest peers bump it by one per
     * change; an unbounded jump (e.g. to `Long.MAX_VALUE - 1`) would make every later legitimate update stale.
     */
    const val MAX_VERSION_STEP: Long = 100_000L

    /**
     * Audit 2026-12 (2): may a membership update from [author] at a version not above the stored one still replace
     * the stored copy? Yes when the stored copy was written by [storedAuthor], [author] is a current admin of it, and
     * the update removes [storedAuthor] from the circle. A removed admin can otherwise race its own removal with a
     * large version step and make the honest admin's removal (and every later +1 update) stale on that device.
     * The rule only ever removes an identity, so a reordered legitimate update fails safe.
     */
    fun removalSupersedes(stored: Group, storedAuthor: String?, incoming: Group, author: String): Boolean =
        !storedAuthor.isNullOrBlank() &&
            storedAuthor != author &&
            incoming.id == stored.id &&
            incoming.version <= stored.version &&
            stored.version - incoming.version <= MAX_VERSION_STEP &&
            hasAuthority(stored, author) &&
            hasAuthority(incoming, author) &&
            storedAuthor in stored.members &&
            storedAuthor !in incoming.members &&
            storedAuthor !in incoming.effectiveAdmins

    fun promoteAdmin(group: Group, actorId: String, targetMemberId: String): Group? {
        if (group.dissolved) return null
        val currentAdmins = group.effectiveAdmins
        if (actorId !in currentAdmins || targetMemberId !in group.members || targetMemberId in group.invited) return null
        if (!mayBeAdmin(group, targetMemberId)) return null
        return group.copy(
            admins = currentAdmins + targetMemberId,
            version = group.version + 1,
        )
    }

    fun demoteAdmin(group: Group, actorId: String, targetMemberId: String): Group? {
        if (group.dissolved) return null
        val currentAdmins = group.effectiveAdmins
        if (actorId !in currentAdmins || targetMemberId !in currentAdmins) return null
        val remaining = currentAdmins - targetMemberId
        if (remaining.isEmpty()) return null
        val nextAdminId = if (targetMemberId == group.adminId) remaining.first() else group.adminId
        val nextHandover = group.pendingAdminHandover?.takeUnless {
            it.initiatedBy == targetMemberId || it.targetMemberId == targetMemberId
        }
        return group.copy(
            adminId = nextAdminId,
            admins = remaining,
            pendingAdminHandover = nextHandover,
            version = group.version + 1,
            demotions = group.demotionsAfterLosing(setOf(targetMemberId)),
        )
    }

    fun initiateHandover(
        group: Group,
        actorId: String,
        targetMemberId: String,
        nowMs: Long,
        ttlMs: Long = 7L * 24 * 3600 * 1000,
    ): Group? {
        if (group.dissolved) return null
        if (actorId !in group.effectiveAdmins || targetMemberId !in group.members || targetMemberId == actorId) return null
        if (targetMemberId in group.invited || !mayBeAdmin(group, targetMemberId)) return null
        return group.copy(
            pendingAdminHandover = AdminHandover(
                targetMemberId = targetMemberId,
                initiatedBy = actorId,
                initiatedAtMs = nowMs,
                expiresAtMs = nowMs + ttlMs,
            ),
            version = group.version + 1,
        )
    }

    fun acceptHandover(
        group: Group,
        actorId: String,
        nowMs: Long,
        removeInitiator: Boolean = true,
    ): Group? {
        if (group.dissolved) return null
        val handover = group.pendingAdminHandover ?: return null
        if (handover.targetMemberId != actorId || nowMs > handover.expiresAtMs) return null
        if (handover.initiatedBy !in group.effectiveAdmins) return null
        if (actorId !in group.members || !mayBeAdmin(group, actorId)) return null
        val baseAdmins = group.effectiveAdmins + actorId
        val newAdmins = if (removeInitiator) baseAdmins - handover.initiatedBy else baseAdmins
        if (newAdmins.isEmpty()) return null
        val newMembers = if (removeInitiator) group.members - handover.initiatedBy else group.members
        val newAdminId = if (group.adminId in newAdmins) group.adminId else actorId
        return group.copy(
            adminId = newAdminId,
            admins = newAdmins,
            members = newMembers,
            pendingAdminHandover = null,
            invited = (group.invited intersect newMembers) - newAdmins,
            version = group.version + 1,
            removals = group.removalsAfterRemoving(group.members - newMembers),
            demotions = group.demotionsAfterLosing(group.effectiveAdmins - newAdmins),
        )
    }

    fun canLeaveDirectly(group: Group, actorId: String): Boolean {
        val remainingMembers = group.members - actorId
        val remainingAdmins = group.effectiveAdmins - actorId
        return !(remainingMembers.isNotEmpty() && remainingAdmins.isEmpty())
    }

    fun leaveCircle(group: Group, actorId: String): Group? {
        if (group.dissolved || actorId !in group.members) return null
        if (!canLeaveDirectly(group, actorId)) return null
        val remainingMembers = group.members - actorId
        if (remainingMembers.isEmpty()) {
            return group.copy(
                members = emptySet(),
                admins = emptySet(),
                pendingAdminHandover = null,
                dissolved = true,
                invited = emptySet(),
                version = group.version + 1,
            )
        }
        val remainingAdmins = group.effectiveAdmins - actorId
        val nextAdminId = if (group.adminId == actorId) remainingAdmins.first() else group.adminId
        val nextHandover = group.pendingAdminHandover?.takeUnless {
            it.initiatedBy == actorId || it.targetMemberId == actorId
        }
        return group.copy(
            adminId = nextAdminId,
            members = remainingMembers,
            admins = remainingAdmins,
            pendingAdminHandover = nextHandover,
            invited = group.invited - actorId,
            version = group.version + 1,
            removals = group.removalsAfterRemoving(setOf(actorId)),
            demotions = group.demotionsAfterLosing(setOf(actorId)),
        )
    }

    fun dissolveCircle(group: Group, actorId: String): Group? {
        if (group.dissolved || actorId !in group.effectiveAdmins) return null
        return group.copy(
            members = emptySet(),
            admins = emptySet(),
            pendingAdminHandover = null,
            dissolved = true,
            invited = emptySet(),
            version = group.version + 1,
        )
    }
}

object MembershipPolicy {
    /**
     * Přidání člena sdílení nerozšiřuje: vlastník dat musí rozšíření příjemců sám potvrdit.
     * Vrací členy, kterým grant zatím nic neposílá a kteří čekají na jeho potvrzení.
     */
    fun awaitingConsent(grant: ShareGrant, group: Group): Set<String> =
        group.activeMembers - grant.recipients - grant.ownerId

    /**
     * Review H2-V01: [awaitingConsent] limited to members this device can reach ([reachable]: paired, or the key
     * passed on by an admin). A member that cannot get anything yet is not offered; it is named as unpaired.
     */
    fun awaitingConsent(grant: ShareGrant, group: Group, reachable: Set<String>): Set<String> =
        awaitingConsent(grant, group).filterTo(LinkedHashSet()) { it in reachable }

    /**
     * Review H2-V01: whom sharing "to the circle" is set up for now: the members other than [selfId] that this
     * device can reach. The others are told they are not paired yet and are offered once they can be reached.
     */
    fun reachableTargets(group: Group, selfId: String, reachable: Set<String>): Set<String> =
        (group.members - selfId).filterTo(LinkedHashSet()) { it in reachable }

    /** Skutečný seznam příjemců: potvrzení ∩ aktuální členové (odebraný člen přestane dostávat data). */
    fun effectiveRecipients(grant: ShareGrant, group: Group?): Set<String> {
        if (!grant.active) return emptySet()
        val base = grant.recipients - grant.ownerId
        if (grant.groupId != null) {
            if (group == null || group.id != grant.groupId || group.dissolved) return emptySet()
            // Audit 2026-12 (2): an owner who left or was removed from the circle shares nothing through it
            // (covers every path that drops self from members: leave, handover with removal, admin removal).
            if (grant.ownerId !in group.members) return emptySet()
            // An invited member (a minor whose guardian has not approved yet) gets nothing until it accepts.
            return base.intersect(group.activeMembers)
        }
        return base
    }

    /**
     * Členové kruhu, se kterými tento telefon není spárovaný. Šifrování i příjem jsou vázané na spárovaný kontakt,
     * takže takovému členovi nejde nic poslat a jeho data se nepřijmou, dokud se oba nespárují.
     */
    fun unpairedMembers(group: Group, selfId: String, pairedIds: Set<String>): List<String> =
        if (group.dissolved) emptyList() else (group.members - selfId).filter { it !in pairedIds }.sorted()

    /**
     * Review A-04 (a member added back): the members of [updated] that came back after a removal this device had not
     * seen in [previous], so may have lost what this device shared with them while they were out (a phone drops what
     * a member it no longer shares a circle with sent it). When [selfId] itself came back: every other member, who may
     * have dropped what this device shared. The removal counts of the history ([Group.removals]) show a return even
     * when the removal itself never reached this device.
     */
    fun returnedMembers(previous: Group, updated: Group, selfId: String): Set<String> {
        if (updated.dissolved || previous.id != updated.id) return emptySet()
        val active = updated.activeMembers
        fun cameBack(id: String): Boolean {
            val removals = updated.removals[id] ?: 0
            return id in active && removals > 0 && (id !in previous.activeMembers || removals > (previous.removals[id] ?: 0))
        }
        return if (cameBack(selfId)) active - selfId else active.filterTo(HashSet()) { it != selfId && cameBack(it) }
    }
}
