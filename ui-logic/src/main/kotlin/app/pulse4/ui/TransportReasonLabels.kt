package app.pulse4.ui

import app.pulse4.sync.TransportReasons

/** Čitelné texty k přechodným důvodům z transportní vrstvy ([TransportReasons]). */
object TransportReasonLabels {
    /** Text pro uživatele ke kódu [reason], nebo `null`, když kód není známý. */
    fun describe(reason: String): String? = when (reason) {
        TransportReasons.DIRECT_UNCONFIRMED ->
            "odesláno bez potvrzení přijetí (příjemce nepotvrdil přímé spojení: není online, " +
                "nebo má starší verzi aplikace); zkusí se znovu"
        TransportReasons.DIRECT_TOO_LARGE ->
            "příliš velké na přímé doručení bez potvrzeného spojení; doručí se, až bude příjemce online " +
                "s aktuální verzí aplikace, na společné Wi-Fi, nebo po nastavení schránky (propagation uzlu)"
        TransportReasons.RECIPIENT_OFFLINE ->
            "příjemce teď není online a není nastavená schránka (propagation uzel); doručí se, až se připojí"
        TransportReasons.MAILBOX_UNAVAILABLE ->
            "schránka (propagation uzel) teď není dostupná a příjemce není online; zkusí se znovu"
        TransportReasons.DIRECT_LINK_CLOSED -> "přímé spojení s příjemcem se během přenosu přerušilo; zkusí se znovu"
        TransportReasons.DIRECT_PROOF_TIMEOUT -> "příjemce přijetí včas nepotvrdil; zkusí se znovu"
        TransportReasons.TRANSFER_CANCELLED ->
            "přenos se přerušil (pomalé nebo nestabilní spojení); zkusí se znovu"
        else -> null
    }
}
