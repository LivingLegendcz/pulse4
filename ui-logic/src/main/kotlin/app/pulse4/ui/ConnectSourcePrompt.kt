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
