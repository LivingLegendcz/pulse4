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
