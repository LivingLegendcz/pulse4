package app.pulse4.android.notify

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.di.ContactPairingService
import app.pulse4.android.di.ShareService
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind

/** Typ řádku `pending_request` s příchozí žádostí o rodinné propojení. */
internal const val FAMILY_LINK_ROW = "FAMILY_LINK_REQUEST"

/**
 * Zdroje žádostí, které už aplikace má (H2-03): žádosti o spárování, rodinné propojení, souhlasy zákonného zástupce,
 * pozvánky do kruhu čekající na souhlas, noví členové kruhu čekající na potvrzení sdílení a nabídky předání správy
 * kruhu. Další druhy (např. návrhy plánů) zapojí jejich část aplikace přes [IncomingRequestNotifier.registerSource].
 */
internal fun IncomingRequestNotifier.withBuiltInSources(
    pairing: ContactPairingService,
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
    registerSource(setOf(RequestKind.FAMILY_LINK)) {
        val self = selfId()
        val known = names()
        db.pendingRequests().pendingNow()
            .filter { it.kind == FAMILY_LINK_ROW && it.toId == self && it.fromId != self }
            .map { IncomingRequest(RequestKind.FAMILY_LINK, it.id, from = known[it.fromId]) }
    }
    registerSource(setOf(RequestKind.GUARDIAN_CONSENT)) {
        val known = names()
        share.pendingGuardianInboxNow().map { IncomingRequest(RequestKind.GUARDIAN_CONSENT, it.requestId, from = known[it.peerId]) }
    }
    registerSource(setOf(RequestKind.CIRCLE_INVITATION)) {
        val known = names()
        share.circleInvites().map {
            IncomingRequest(RequestKind.CIRCLE_INVITATION, it.group.id, from = known[it.fromId], subject = it.group.name)
        }
    }
    registerSource(setOf(RequestKind.CIRCLE_MEMBER)) {
        val self = selfId()
        val groups = share.groups()
        val known = names()
        share.grants().filter { it.active && it.ownerId == self }.mapNotNull { grant ->
            val group = grant.groupId?.let { groups[it] }?.takeUnless { it.dissolved } ?: return@mapNotNull null
            // Jen spárovaní členové: nespárovanému by sdílení stejně nic nedoručilo (H2-V01).
            val waiting = MembershipPolicy.awaitingConsent(grant, group).filter { it in known }.sorted()
            // Jedno rozhodnutí na sdílení (jako karta „Čekající žádosti“); další nový člen je nová žádost.
            waiting.takeIf { it.isNotEmpty() }?.let {
                IncomingRequest(
                    RequestKind.CIRCLE_MEMBER,
                    "${grant.id}:${it.joinToString(",")}",
                    from = it.mapNotNull(known::get).joinToString(", "),
                    subject = group.name,
                )
            }
        }
    }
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
}
