package app.pulse4.sync

/**
 * Kódy důvodů z transportní vrstvy (pole `reason` výsledku doručení). Všechny jsou přechodné: položka zůstává
 * ve frontě a zkusí se znovu (trvalé jsou jen [TransportResult.REJECTED_BY_NODE] a [TransportResult.TOO_LARGE]).
 * Texty pro uživatele k nim má UI (`TransportReasonLabels`).
 */
object TransportReasons {
    /**
     * Příjemce nepotvrdil přímé spojení (starší verze aplikace, nebo právě není online): zpráva odešla starým
     * způsobem bez potvrzení přijetí.
     */
    const val DIRECT_UNCONFIRMED = "DIRECT_UNCONFIRMED"

    /** Bez potvrzeného přímého spojení a bez schránky jde poslat jen malá zpráva; tahle je větší. */
    const val DIRECT_TOO_LARGE = "DIRECT_TOO_LARGE"

    /** Příjemce teď není přes internetový uzel dosažitelný a není nastavená schránka. */
    const val RECIPIENT_OFFLINE = "RECIPIENT_OFFLINE"

    /** Schránka (propagation uzel) je nastavená, ale teď do ní nejde uložit, a příjemce není online. */
    const val MAILBOX_UNAVAILABLE = "MAILBOX_UNAVAILABLE"

    /** Přímé spojení s příjemcem se během přenosu zavřelo. */
    const val DIRECT_LINK_CLOSED = "DIRECT_LINK_CLOSED"

    /** Příjemce po přímém spojení přijetí nepotvrdil včas. */
    const val DIRECT_PROOF_TIMEOUT = "DIRECT_PROOF_TIMEOUT"

    /**
     * Příjemce přenosu (uzel se schránkou nebo kontakt) rozdělaný přenos zrušil (RESOURCE_RCL): typicky mu
     * přestaly chodit části (telefon usnul, pomalé nebo ztrátové spojení) nebo se poškodily. Není to odmítnutí
     * zprávy; teprve opakované zrušení téže zprávy se hlásí jako [TransportResult.REJECTED_BY_NODE].
     */
    const val TRANSFER_CANCELLED = "TRANSFER_CANCELLED_BY_RECEIVER"
}
