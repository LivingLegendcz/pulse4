package app.pulse4.android.notify

import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.android.di.FamilyContinuityService
import app.pulse4.android.di.FamilyNoticeKind
import app.pulse4.android.di.IdentityService
import app.pulse4.android.di.MajorityNotice
import app.pulse4.android.di.SuccessionNotice
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.IdentityAliases
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sharing.MajorityState
import app.pulse4.sharing.MajorityStatus
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind

private const val DAY_MS = 24L * 3600 * 1000

/**
 * Jak dlouho zůstává vidět vyřízená zpráva o náhradě zástupce nebo o konci dohledu: karta v Nastavení → Rodina
 * i oznámení, které na ni vede.
 */
internal const val FAMILY_NOTICE_RECENT_MS = 30L * DAY_MS

/** Jak dlouho se drží oznámení o kontaktu, který přešel na nový klíč (v aplikaci k němu žádná karta není). */
internal const val CONTACT_ROTATION_RECENT_MS = 7L * DAY_MS

/**
 * Klíče nastavení, ze kterých se zprávy skládají (náhrady a plnoletost na telefonu dítěte i zástupce, věk uživatele,
 * dřívější identity kontaktů): jejich změna je důvod oznámení srovnat.
 */
internal val FAMILY_NOTICE_SETTING_KEYS: List<String> =
    FamilyContinuityService.REMAPPED_KEYS + IdentityAliasStore.KEY + AgeProfileManager.KEY_AGE_V2

/** Druh oznámení pro zprávu, kterou hlásí `FamilyContinuityService(onIncoming = …)`. */
internal val FamilyNoticeKind.requestKind: RequestKind
    get() = when (this) {
        FamilyNoticeKind.SUCCESSION_TO_REVIEW -> RequestKind.GUARDIAN_SUCCESSION
        FamilyNoticeKind.SUCCESSION_REFUSED -> RequestKind.GUARDIAN_SUCCESSION_REFUSED
        FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED -> RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED
        FamilyNoticeKind.MAJORITY_TO_REVIEW -> RequestKind.MAJORITY_CLAIM
        FamilyNoticeKind.MAJORITY_RELEASED -> RequestKind.MAJORITY_RELEASED
        FamilyNoticeKind.MAJORITY_OBJECTED -> RequestKind.MAJORITY_OBJECTED
    }

/** Zpráva, kterou oznámení daného druhu nese; `null` u druhů, které nejsou rodinnou zprávou. */
internal val RequestKind.familyNotice: FamilyNoticeKind?
    get() = FamilyNoticeKind.entries.firstOrNull { it.requestKind == this }

/**
 * Review B-05 / I-01 × H2-03: co z uloženého stavu má být právě ohlášeno. Čisté funkce nad stavem, který služby
 * zapisují uvnitř přijímací transakce; oznámení se z nich skládá až po jejím potvrzení (samo vystavení oznámení uvnitř
 * transakce by čekalo na zámek oznamovače, který drží vlákno čekající na databázi).
 *
 * Značka žádosti nese i pořadí připomenutí: dítě čekající náhradu i ohlášenou plnoletost opakuje a každé opakování má
 * zástupce upozornit znovu (lhůta k odmítnutí běží, jen když o ní zástupce ví).
 */
internal object FamilyNoticeRequests {
    /** Telefon zástupce: náhrady, které může odmítnout, ohlášená plnoletost, proti které může vznést námitku, a konec dohledu. */
    fun guardianSide(
        self: String,
        successions: List<SuccessionNotice>,
        majority: List<MajorityNotice>,
        name: (String) -> String?,
        nowMs: Long,
    ): List<IncomingRequest> {
        // Audit 10 (26): značku náhrady volí telefon, který ji ohlásil, takže dvě zprávy různých odesílatelů mohou
        // nést stejnou. Oznámení by pak splynula v jedno a to cizí by zakrylo zprávu vlastního dítěte. Kde značka
        // sama nestačí, nese oznámení i odesílatele.
        val sharedIds = successions.groupBy { it.succession.id }.filterValues { n -> n.distinctBy { it.succession.childId }.size > 1 }.keys
        val toReview = successions
            // Navrhovaný nový zástupce se neupozorňuje: čeká na něj žádost o propojení (stejně jako `takeNotice`).
            .filter { it.succession.status == SuccessionStatus.WAITING && it.vetoedAtMs == null && it.succession.newGuardianId != self }
            .map {
                val s = it.succession
                val id = if (s.id in sharedIds) "${s.id}@${s.childId}" else s.id
                IncomingRequest(RequestKind.GUARDIAN_SUCCESSION, "$id#${s.reminder}", from = name(s.childId))
            }
        val claims = majority
            .filter { it.claim.status == MajorityStatus.CLAIMED && it.releasedAtMs == null && it.objectedAtMs == null }
            .map { IncomingRequest(RequestKind.MAJORITY_CLAIM, "${it.claim.childId}@${it.claim.claimedAtMs}#${it.claim.reminder}", from = name(it.claim.childId)) }
        val released = majority
            .filter { n -> n.releasedAtMs?.let { recent(it, nowMs, FAMILY_NOTICE_RECENT_MS) } == true }
            .map { IncomingRequest(RequestKind.MAJORITY_RELEASED, "${it.claim.childId}@${it.claim.claimedAtMs}", from = name(it.claim.childId)) }
        // Audit 10 (4): náhrada dokončená přes odmítnutí tohoto telefonu, nebo dřív, než měl oznámení po celou lhůtu.
        val unexpected = successions
            .filter { n -> n.unexpected && recent(n.completedSeenAtMs ?: n.receivedAtMs, nowMs, FAMILY_NOTICE_RECENT_MS) }
            .map {
                val s = it.succession
                IncomingRequest(RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED, "${s.id}@${s.childId}", from = name(s.childId))
            }
        return toReview + unexpected + claims + released
    }

    /** Telefon dítěte: zástupce náhradu odmítl, nebo nesouhlasí s koncem dohledu. */
    fun childSide(
        successions: List<GuardianSuccession>,
        majority: MajorityState?,
        minor: Boolean,
        name: (String) -> String?,
        nowMs: Long,
    ): List<IncomingRequest> {
        val refused = successions
            .filter { s -> s.status == SuccessionStatus.VETOED && recent(s.finishedAtMs ?: 0L, nowMs, FAMILY_NOTICE_RECENT_MS) }
            .map { s ->
                val by = s.vetoedBy
                val who = by?.let(name) ?: when (by) {
                    s.oldGuardianId -> s.oldGuardianName
                    s.newGuardianId -> s.newGuardianName
                    else -> null
                }
                IncomingRequest(RequestKind.GUARDIAN_SUCCESSION_REFUSED, s.id, from = who?.takeIf { it.isNotBlank() })
            }
        // Námitka platí, dokud dohled trvá (stejně jako karta): po uvolnění zástupcem už není co hlásit.
        val objected = majority?.takeIf { minor && it.claim.status == MajorityStatus.CLAIMED }?.let { m ->
            m.objectedBy?.let { by -> IncomingRequest(RequestKind.MAJORITY_OBJECTED, "${m.claim.claimedAtMs}:$by", from = name(by)) }
        }
        return refused + listOfNotNull(objected)
    }

    /**
     * Kontakty a členové společných kruhů, kteří podepsaně přešli na nový klíč a tento telefon je následoval. Změny
     * potvrzené osobně na tomto telefonu (nová identita kontaktu, náhrada zástupce) a vlastní rotace se neohlašují:
     * uživatel je udělal sám.
     */
    fun rotations(aliases: IdentityAliases, sender: (String) -> NoticeSender, nowMs: Long): List<IncomingRequest> =
        aliases.entries
            .filter { it.kind == IdentityChangeKind.SIGNED_ROTATION && recent(it.atMs, nowMs, CONTACT_ROTATION_RECENT_MS) }
            .map {
                val who = sender(aliases.current(it.newId))
                IncomingRequest(RequestKind.CONTACT_KEY_CHANGED, "${it.newId}@${it.atMs}", from = who.name, fromCircleMember = who.circleMember)
            }

    /** Budoucí čas (posunuté hodiny) se bere jako právě teď: zpráva se ohlásí a časem zestárne. */
    private fun recent(atMs: Long, nowMs: Long, windowMs: Long): Boolean = nowMs - atMs < windowMs
}

/**
 * Zapojí zprávy o náhradě zástupce, o konci dohledu podle data narození (review B-05) a o kontaktu, který přešel na
 * nový klíč (I-01), mezi oznámení. Služby se čtou líně: vznikají až po oznamovači.
 */
internal fun IncomingRequestNotifier.withFamilyNotices(
    family: () -> FamilyContinuityService,
    identity: () -> IdentityService,
    db: AppDatabase,
    selfId: () -> String,
    ageState: () -> AgeState,
    nowMs: () -> Long = System::currentTimeMillis,
): IncomingRequestNotifier = apply {
    val names = { db.contacts().allNow().associate { it.identity to it.displayName.takeIf { n -> n.isNotBlank() } } }
    registerSource(
        setOf(RequestKind.GUARDIAN_SUCCESSION, RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED, RequestKind.MAJORITY_CLAIM, RequestKind.MAJORITY_RELEASED),
    ) {
        val known = names()
        val fc = family()
        FamilyNoticeRequests.guardianSide(selfId(), fc.successionNotices(), fc.majorityNotices(), known::get, nowMs())
    }
    registerSource(setOf(RequestKind.GUARDIAN_SUCCESSION_REFUSED, RequestKind.MAJORITY_OBJECTED)) {
        val known = names()
        val fc = family()
        FamilyNoticeRequests.childSide(fc.successions(), fc.majority(), ageState() == AgeState.MINOR, known::get, nowMs())
    }
    registerSource(setOf(RequestKind.CONTACT_KEY_CHANGED)) {
        // Review H2-V01: also a member of a shared circle whose key an admin passed on. The name that came with it is
        // the member's own choice, so the notice says where it is from and does not call the member a contact.
        val contacts = names()
        val passedOn = NoticeSender.passedOnNames(db)
        FamilyNoticeRequests.rotations(identity().aliases(), { NoticeSender.of(it, contacts, passedOn) }, nowMs())
    }
}
