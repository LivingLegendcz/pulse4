package app.pulse4.android.reticulum

/**
 * Výsledek zkoušky dostupnosti příjemce před odesláním jeho fronty.
 *
 * @property reachable k příjemci teď vede cesta (Wi-Fi, přímý link přes uzel, nebo schránka)
 * @property retryAfterMs jen pro nedostupného: o kolik frontu příjemce odložit. `0` = neodkládat, jen ji v tomto
 *   běhu přeskočit (příjemce není online; fronta se zkusí hned, jak se ozve, nebo při dalším běhu).
 */
data class RecipientProbe(val reachable: Boolean, val retryAfterMs: Long = 0L)
