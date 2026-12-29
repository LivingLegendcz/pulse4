package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.sync.TransportReasons

/** Čitelné texty k přechodným důvodům z transportní vrstvy ([TransportReasons]). */
object TransportReasonLabels {
    /** Text pro uživatele ke kódu [reason], nebo `null`, když kód není známý. */
    fun describe(reason: String): String? = when (reason) {
        TransportReasons.DIRECT_UNCONFIRMED ->
            tr(
                "odesláno bez potvrzení přijetí (příjemce nepotvrdil přímé spojení: není online, ",
                "sent without confirmation of receipt (the recipient did not confirm a direct connection: they are not online, ",
            ) +
                tr("nebo má starší verzi aplikace); zkusí se znovu", "or have an older app version); will be tried again")
        TransportReasons.DIRECT_TOO_LARGE ->
            tr(
                "příliš velké na přímé doručení bez potvrzeného spojení; doručí se, až bude příjemce online ",
                "too large for direct delivery without a confirmed connection; it is delivered when the recipient is online ",
            ) +
                tr("s aktuální verzí aplikace, na společné Wi-Fi, nebo po nastavení schránky", "with a current app version, on a shared Wi-Fi, or after a mailbox is set")
        TransportReasons.RECIPIENT_OFFLINE ->
            tr(
                "příjemce teď není online a není nastavená schránka; doručí se, až se připojí",
                "the recipient is not online now and no mailbox is set; it is delivered when they connect",
            )
        TransportReasons.MAILBOX_UNAVAILABLE ->
            tr("schránka teď není dostupná a příjemce není online; zkusí se znovu", "the mailbox is not available now and the recipient is not online; will be tried again")
        TransportReasons.DIRECT_LINK_CLOSED -> tr(
            "přímé spojení s příjemcem se během přenosu přerušilo; zkusí se znovu",
            "the direct connection to the recipient dropped during the transfer; will be tried again",
        )
        TransportReasons.DIRECT_PROOF_TIMEOUT -> tr("příjemce přijetí včas nepotvrdil; zkusí se znovu", "the recipient did not confirm receipt in time; will be tried again")
        TransportReasons.TRANSFER_CANCELLED ->
            tr("přenos se přerušil (pomalé nebo nestabilní spojení); zkusí se znovu", "the transfer was interrupted (slow or unstable connection); will be tried again")
        else -> null
    }
}
