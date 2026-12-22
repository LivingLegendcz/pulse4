package app.pulse4.ui

/** H2-12: výzva „Připojit zdroj dat“ na obrazovce Dnes. */
object ConnectSourcePrompt {
    /**
     * Výzva patří jen na Dnes, dokud ji uživatel neskryl, žádný zdroj se ještě nesynchronizoval a v telefonu nejsou
     * žádná vlastní data: hodinky přes Bluetooth, obnova ze zálohy, import souboru ani ruční zápis stav synchronizace
     * nezapisují, a jejich data přitom na obrazovce jsou. Dokud se něco načítá (`null`), výzva se neukáže, aby
     * neproblikla.
     */
    fun show(onToday: Boolean, hidden: Boolean, anySourceSynced: Boolean?, anyOwnData: Boolean?): Boolean =
        onToday && !hidden && listOf(anySourceSynced, anyOwnData).all { it == false }
}

/**
 * H2-12: krok uvítání „Sdílení s blízkými“ pro toho, kdo v kroku 1 odešel rovnou připojit zdroj dat (dřív se tím
 * uvítání ukončilo a krok 2 se už neukázal). Stav se ukládá jako text v nastavení.
 */
object WelcomeSharingStep {
    /** Odešel z uvítání připojit zdroj. */
    const val WAITING = "true"

    /** Obrazovku zdrojů viděl: krok se ukáže po návratu na Dnes. */
    const val BACK = "visited"

    /** Krok proběhl (nastavit sdílení nebo přeskočit). */
    const val DONE = "false"

    private const val TODAY = "today"
    private const val SETTINGS = "settings"

    /** Nový stav po přechodu na obrazovku [route] (cesta nebo vzor cesty navigace). */
    fun afterRoute(state: String?, route: String?): String? =
        if (state == WAITING && route?.startsWith(SETTINGS) == true) BACK else state

    /** Krok se ukáže na Dnes, až uživatel byl v nastavení zdrojů (ne v okamžiku, kdy se teprve přechází). */
    fun show(state: String?, route: String?): Boolean = state == BACK && route == TODAY
}
