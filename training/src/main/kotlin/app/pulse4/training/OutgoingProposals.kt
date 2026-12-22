package app.pulse4.training

import app.pulse4.sync.DeliveryState
import app.pulse4.sync.RejectReason

/** Stav vlastního návrhu do cizího plánu, jak ho vidí jeho autor. */
enum class OutgoingStatus {
    /** Zpráva ještě neopustila telefon nebo čeká na uzlu. */
    SENDING,

    /** Aplikace vlastníka zprávu přijala; odpověď zatím nedorazila. */
    DELIVERED,
    PENDING,
    ACCEPTED,
    REJECTED,
    CONFLICT,

    /** Aplikace vlastníka návrh odmítla zpracovat (právo navrhovat už nemáme, nebo je návrh neplatný). */
    REFUSED,

    /** Zprávu se nepodařilo doručit. */
    UNDELIVERED,

    /** O doručení nic nevíme (záznam fronty se mezitím smazal a odpověď nepřišla). */
    UNKNOWN,
    ;

    /** Návrh je vyřízený: nic dalšího už nepřijde. */
    val finished: Boolean get() = this == ACCEPTED || this == REJECTED || this == REFUSED || this == UNDELIVERED
}

/** Stav vlastního návrhu z odpovědi vlastníka a ze stavu zprávy ve frontě (H2-04). */
object OutgoingProposals {
    private const val DAY_MS = 24L * 3600 * 1000

    /** Vyřízený vlastní návrh zůstává v seznamu tak dlouho poté, co jsme jeho konečný stav poprvé viděli. */
    const val KEEP_FINISHED_MS = 30 * DAY_MS

    /** Návrh, na který vlastník neodpověděl, zůstává v seznamu tak dlouho od vytvoření. */
    const val KEEP_UNANSWERED_MS = 180 * DAY_MS

    /**
     * Má se vlastní návrh ze seznamu „Moje návrhy“ sám uklidit? Jinak by seznam jen rostl: každá úprava cizího plánu
     * je jeden návrh a skrýt ho šlo jen ručně. Vyřízený návrh se uklidí [KEEP_FINISHED_MS] poté, co jsme konečný stav
     * poprvé viděli ([closedAtMs], ne od vytvoření: odpověď může přijít až po týdnech a autor ji má vidět), návrh bez
     * odpovědi [KEEP_UNANSWERED_MS] od vytvoření. Návrh, jehož zpráva ještě odchází, se neuklízí nikdy.
     */
    fun expired(status: OutgoingStatus, createdAtMs: Long, closedAtMs: Long?, nowMs: Long): Boolean = when {
        status == OutgoingStatus.SENDING -> false
        status.finished -> closedAtMs != null && nowMs - closedAtMs >= KEEP_FINISHED_MS
        else -> nowMs - createdAtMs >= KEEP_UNANSWERED_MS
    }

    /**
     * @param decision poslední odpověď vlastníka (objekt `decision` od vlastníka plánu), nebo `null`
     * @param delivery stav zprávy s návrhem ve frontě, nebo `null`, když už záznam neexistuje
     * @param lastError důvod odmítnutí nebo chyby u zprávy ve frontě
     */
    fun status(decision: ProposalDecision?, delivery: DeliveryState?, lastError: String?): OutgoingStatus =
        if (decision != null) answered(decision.status) else delivered(delivery, lastError)

    private fun answered(status: ProposalStatus): OutgoingStatus = when (status) {
        ProposalStatus.PENDING -> OutgoingStatus.PENDING
        ProposalStatus.ACCEPTED -> OutgoingStatus.ACCEPTED
        ProposalStatus.REJECTED -> OutgoingStatus.REJECTED
        ProposalStatus.CONFLICT -> OutgoingStatus.CONFLICT
    }

    private fun delivered(delivery: DeliveryState?, lastError: String?): OutgoingStatus = when (delivery) {
        null -> OutgoingStatus.UNKNOWN
        DeliveryState.ACKED -> OutgoingStatus.DELIVERED
        DeliveryState.REJECTED_BY_PEER -> OutgoingStatus.REFUSED
        DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION -> OutgoingStatus.SENDING
        DeliveryState.CANCELLED -> if (lastError == RejectReason.NOT_PERMITTED.name) OutgoingStatus.REFUSED else OutgoingStatus.UNDELIVERED
        DeliveryState.SUPERSEDED, DeliveryState.EXPIRED_NEEDS_SNAPSHOT, DeliveryState.FAILED_PERMANENT -> OutgoingStatus.UNDELIVERED
    }
}
