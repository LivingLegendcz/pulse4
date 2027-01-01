package app.pulse4.android.notify

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.Settings
import app.pulse4.android.di.CircleSharingService
import app.pulse4.android.di.ConsentRole
import app.pulse4.android.di.ContactPairingService
import app.pulse4.android.di.ContactServerService
import app.pulse4.android.di.IntroductionService
import app.pulse4.android.di.PlanRequests
import app.pulse4.android.di.PraiseService
import app.pulse4.android.di.ShareService
import app.pulse4.android.di.SuccessionView
import app.pulse4.android.di.asAsked
import app.pulse4.android.ui.consentBundleKey
import app.pulse4.android.ui.consentBundles
import app.pulse4.android.ui.recentAnswers
import app.pulse4.android.ui.title
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import app.pulse4.ui.RequestSender

private const val HOUR_MS = 3_600_000L
private const val SHORT_ID = 8

/** Typ řádku `pending_request` s příchozí žádostí o rodinné propojení. */
internal const val FAMILY_LINK_ROW = "FAMILY_LINK_REQUEST"

/**
 * Kdo za žádostí nebo zprávou stojí, jak ho smí oznámení pojmenovat (review H2-V01). Kontakt má jméno, pod kterým ho
 * má uživatel uložený. Člen společného kruhu, se kterým telefon spárovaný není, má jen jméno, které předal správce
 * kruhu: oznámení ho ukáže s poznámkou, odkud je ([IncomingRequest.fromCircleMember]), stejně jako obrazovky
 * ([app.pulse4.ui.PlanPeople]).
 */
internal data class NoticeSender(val name: String?, val circleMember: Boolean) {
    companion object {
        fun of(id: String, contactNames: Map<String, String?>, passedOnNames: Map<String, String?>): NoticeSender = when (id) {
            in contactNames -> NoticeSender(contactNames[id]?.takeIf { it.isNotBlank() }, circleMember = false)
            in passedOnNames -> NoticeSender(passedOnNames[id]?.takeIf { it.isNotBlank() }, circleMember = true)
            else -> NoticeSender(null, circleMember = false)
        }

        /** Jména, která předali správci kruhů, podle identity člena. */
        fun passedOnNames(db: AppDatabase): Map<String, String?> =
            CircleMemberKeys.decode(db.settings().get(CircleMemberKeys.KEY)).associate { it.identity to it.name }
    }
}

/**
 * Zdroje žádostí kolem kontaktů, rodiny a kruhů (H2-03): žádosti o spárování, rodinné propojení, souhlasy zákonného
 * zástupce, pozvánky do kruhu (nezletilému čekají na souhlas zástupce, dospělý potvrzuje kruh, který telefon nemůže
 * ověřit), noví členové kruhu čekající na potvrzení sdílení, nabídky předání správy kruhu, žádosti členů o převzetí
 * správy a zprávy dětí o nových členech jejich kruhů. Návrhy plánů zapojuje [withPlanProposals], zprávy o náhradě
 * zástupce, konci dohledu a změně klíče kontaktu [withFamilyNotices].
 */
internal fun IncomingRequestNotifier.withBuiltInSources(
    pairing: ContactPairingService,
    servers: ContactServerService?,
    introductions: IntroductionService?,
    db: AppDatabase,
    share: ShareService,
    selfId: () -> String,
    nowMs: () -> Long = System::currentTimeMillis,
): IncomingRequestNotifier = apply {
    val names = { db.contacts().allNow().associate { it.identity to it.displayName } }
    registerSource(setOf(RequestKind.PAIRING)) {
        // Jen žádosti s pozvánkou z vlastního kódu: pozdrav bez ní pošle kdokoli, kdo zná adresu telefonu ze sítě,
        // a oznámení (ani počet v banneru) nesmí jít vyvolat na dálku. V seznamu žádostí zůstává vidět.
        pairing.requests.value.pending.filter { it.invited }.map { IncomingRequest(RequestKind.PAIRING, it.address, from = it.name) }
    }
    servers?.let { s ->
        registerSource(setOf(RequestKind.CONTACT_SERVER)) {
            val known = names()
            // Nová nabídka téhož kontaktu je nová žádost.
            s.state.value.talks.filterValues { it.status == ContactServerService.Status.INCOMING }
                .map { (contact, talk) -> IncomingRequest(RequestKind.CONTACT_SERVER, "$contact@${talk.ref}", from = known[contact]) }
        }
    }
    introductions?.let { i ->
        registerSource(setOf(RequestKind.CONTACT_INTRODUCTION)) {
            val known = names()
            i.state.value.waiting.map { IncomingRequest(RequestKind.CONTACT_INTRODUCTION, it.ref, from = known[it.by], subject = it.name) }
        }
        registerSource(setOf(RequestKind.CONTACT_INTRODUCED)) {
            val known = names()
            i.state.value.origins.filterValues { !it.checked }.keys.map { IncomingRequest(RequestKind.CONTACT_INTRODUCED, it, from = known[it]) }
        }
    }
    registerSource(setOf(RequestKind.FAMILY_LINK)) {
        val self = selfId()
        val known = names()
        db.pendingRequests().pendingNow()
            .filter { it.kind == FAMILY_LINK_ROW && it.toId == self && it.fromId != self }
            .map { IncomingRequest(RequestKind.FAMILY_LINK, it.id, from = known[it.fromId]) }
    }
    registerSource(setOf(RequestKind.GUARDIAN_CONSENT)) {
        val known = names()
        // Co dítě odeslalo najednou (každý druh dat je vlastní žádost), je jedna otázka a jedno oznámení.
        share.pendingGuardianInboxNow().groupBy { consentBundleKey(it) + "@" + it.createdAtMs / HOUR_MS }
            .map { (key, rows) -> IncomingRequest(RequestKind.GUARDIAN_CONSENT, key, from = known[rows.first().peerId]) }
    }
    registerSource(setOf(RequestKind.GUARDIAN_ANSWER)) {
        val known = names()
        val circles = share.groups()
        recentAnswers(share.consent.items(ConsentRole.CHILD_OUT), nowMs()).let(::consentBundles).map { bundle ->
            val title = bundle.title({ known[it] ?: it.take(SHORT_ID) }) { id -> circles[id]?.name }
            IncomingRequest(RequestKind.GUARDIAN_ANSWER, bundle.key + "@" + bundle.items.maxOf { it.decidedAtMs ?: 0L } / HOUR_MS, subject = title)
        }
    }
    withCircleSources(share, names, selfId, nowMs)
}

/** Zdroje žádostí kolem kruhů; popis u [withBuiltInSources]. */
private fun IncomingRequestNotifier.withCircleSources(
    share: ShareService,
    names: () -> Map<String, String>,
    selfId: () -> String,
    nowMs: () -> Long,
) {
    // Review H2-V01: člen kruhu, jehož klíč předal správce, se jmenuje tak, jak se spároval se správcem. Devátý audit
    // (11): to jméno si zvolil sám, třeba stejné, jako má některý kontakt, a oznámení o novém členovi a o žádosti
    // o převzetí správy ho ukazovala jako jméno kontaktu. Každý odesílatel teď prochází [NoticeSender.of], stejně jako
    // u návrhů plánů: jméno od správce nese poznámku, odkud je.
    val passedOnNames = { share.circleKeys.byIdentity().mapValues { (_, key) -> key.name } }
    registerSource(setOf(RequestKind.CIRCLE_INVITATION)) {
        val known = names()
        val parked = share.circleInvites().map {
            IncomingRequest(RequestKind.CIRCLE_INVITATION, it.group.id, from = known[it.fromId], subject = it.group.name)
        }
        // Šestý audit (2): kruh, u kterého telefon nemůže ověřit správce, čeká na slovo dospělého uživatele. Každý
        // zvoucí má svou pozvánku (i když zvou do kruhu se stejným označením), proto i své oznámení.
        val unverified = share.circleInvitations().map {
            IncomingRequest(RequestKind.CIRCLE_INVITATION, it.id, from = known[it.inviterId], subject = it.circleName)
        }
        parked + unverified
    }
    withCircleMemberSource(share, names, passedOnNames, selfId)
    registerSource(setOf(RequestKind.ADMIN_HANDOVER)) {
        val self = selfId()
        val now = nowMs()
        val known = names()
        share.groups().values.mapNotNull { g ->
            CircleAdminPolicy.openHandoverFor(g, self, now)?.let { h ->
                // Nová nabídka téhož kruhu (po odmítnutí nebo vypršení) je nová žádost.
                IncomingRequest(RequestKind.ADMIN_HANDOVER, "${g.id}@${h.initiatedAtMs}", from = known[h.initiatedBy], subject = g.name)
            }
        }
    }
    registerSource(setOf(RequestKind.ADMIN_CLAIM)) {
        val self = selfId()
        val now = nowMs()
        val contacts: Map<String, String?> = names()
        val passedOn = passedOnNames()
        // Review B-13: člen žádá o převzetí správy a tento telefon je správce, který si roli může ponechat. Stejné
        // pravidlo jako karta v detailu kruhu; nová žádost v témže kruhu je nová žádost.
        share.groups().values.mapNotNull { g ->
            (share.succession.view(g, self, now) as? SuccessionView.Claimed)?.takeIf { !it.byMe && it.canKeep }?.let { v ->
                val claimant = NoticeSender.of(v.claim.claimantId, contacts, passedOn)
                IncomingRequest(
                    RequestKind.ADMIN_CLAIM, "${g.id}@${v.claim.claimedAtMs}",
                    from = claimant.name, subject = g.name, fromCircleMember = claimant.circleMember,
                )
            }
        }
    }
    registerSource(setOf(RequestKind.CHILD_CIRCLE_MEMBERS)) {
        val known = names()
        // Review B-08: dítě hlásí, kdo přibyl do kruhu, který zástupce schválil. Zpráva čeká, dokud ji zástupce
        // nevezme na vědomí; další noví členové téhož kruhu (pozdější zpráva) se ohlásí znovu.
        share.guardianNotices.notices().map {
            IncomingRequest(RequestKind.CHILD_CIRCLE_MEMBERS, "${it.id}@${it.notice.sentAtMs}", from = known[it.childId], subject = it.notice.circleName)
        }
    }
}

/** Noví členové kruhu, o kterých vlastník sdílení ještě nerozhodl; každý se jmenuje zvlášť ([RequestSender]). */
private fun IncomingRequestNotifier.withCircleMemberSource(
    share: ShareService,
    names: () -> Map<String, String>,
    passedOnNames: () -> Map<String, String>,
    selfId: () -> String,
) {
    registerSource(setOf(RequestKind.CIRCLE_MEMBER)) {
        val self = selfId()
        val groups = share.groups()
        val contacts: Map<String, String?> = names()
        val passedOn = passedOnNames()
        val reachable = contacts.keys + passedOn.keys
        share.grants().filter { it.active && it.ownerId == self }.asAsked(share.waitingForGuardian()).mapNotNull { grant ->
            val group = grant.groupId?.let { groups[it] }?.takeUnless { it.dissolved } ?: return@mapNotNull null
            // Jen členové, ke kterým se sdílení dostane (H2-V01): spárovaní a ti, jejichž klíč předal správce. Ostatním
            // by nic nedoručilo; karta „Čekající žádosti“ nabízí tytéž.
            val waiting = MembershipPolicy.awaitingConsent(grant, group, reachable).sorted()
            // Jedno rozhodnutí na sdílení (jako karta „Čekající žádosti“); další nový člen je nová žádost.
            waiting.takeIf { it.isNotEmpty() }?.let {
                IncomingRequest(
                    RequestKind.CIRCLE_MEMBER,
                    "${grant.id}:${it.joinToString(",")}",
                    subject = group.name,
                    senders = it.map { id -> NoticeSender.of(id, contacts, passedOn).let { s -> RequestSender(s.name, s.circleMember) } },
                )
            }
        }
    }
}

/** Žádosti správců o sdílení v kruhu, o kterých uživatel ještě nerozhodl; změněná žádost se ohlásí znovu. */
internal fun IncomingRequestNotifier.withCircleSharing(db: AppDatabase, sharing: CircleSharingService, selfId: () -> String): IncomingRequestNotifier = apply {
    registerSource(setOf(RequestKind.CIRCLE_SHARING)) {
        val known: Map<String, String?> = db.contacts().allNow().associate { it.identity to it.displayName }
        val passedOn = NoticeSender.passedOnNames(db)
        sharing.waiting(selfId()).filter { it.undecided.isNotEmpty() }.mapNotNull { view ->
            val author = NoticeSender.of(view.askedBy ?: return@mapNotNull null, known, passedOn)
            IncomingRequest(
                RequestKind.CIRCLE_SHARING, "${view.group.id}@${view.askedRev}",
                from = author.name, subject = view.group.name, fromCircleMember = author.circleMember,
            )
        }
    }
}

/** Nové pochvaly za vlastní aktivity, každá jednou. Za co přesně, oznámení neříká, jen kdo chválí. */
internal fun IncomingRequestNotifier.withPraises(db: AppDatabase, praises: PraiseService): IncomingRequestNotifier = apply {
    registerSource(setOf(RequestKind.PRAISE)) {
        val known: Map<String, String?> = db.contacts().allNow().associate { it.identity to it.displayName }
        val passedOn = NoticeSender.passedOnNames(db)
        praises.news().map { row ->
            val author = NoticeSender.of(row.author, known, passedOn)
            IncomingRequest(RequestKind.PRAISE, "${row.author}:${row.objectId}", from = author.name, fromCircleMember = author.circleMember)
        }
    }
}

/**
 * Návrhy změn vlastního tréninkového plánu, které čekají na rozhodnutí vlastníka (H2-04). Jen k plánu, který ukazuje
 * obrazovka Tréninky: jinde by návrh nešel vyřídit. Plán nemá jméno, oznámení říká jen, kdo změnu navrhuje. Plán
 * sdílený s kruhem dostávají i členové, se kterými telefon spárovaný není, a návrh může přijít i od nich (H2-V01).
 */
internal fun IncomingRequestNotifier.withPlanProposals(db: AppDatabase, settings: Settings): IncomingRequestNotifier = apply {
    registerSource(setOf(RequestKind.PLAN_PROPOSAL)) {
        val known: Map<String, String?> = db.contacts().allNow().associate { it.identity to it.displayName }
        val passedOn = NoticeSender.passedOnNames(db)
        PlanRequests.waiting(db.plans(), settings.getRaw(Settings.KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }).map {
            val author = NoticeSender.of(it.authorId, known, passedOn)
            IncomingRequest(RequestKind.PLAN_PROPOSAL, it.proposalId, from = author.name, fromCircleMember = author.circleMember)
        }
    }
}
