package app.pulse4.android.data

/** Odkud aplikace bere časové pásmo pro dělení měření do dní a pro zobrazení časů. */
enum class ZoneMode {
    /** Vždy aktuální pásmo telefonu (výchozí); po cestě do jiného pásma se „dnes“ posune s telefonem. */
    FOLLOW_PHONE,

    /** Pásmo, které uživatel výslovně vybral; změna pásma telefonu ho nemění. */
    FIXED,
}

/** Pravidla režimu pásma mimo [Settings], aby šla ověřit bez databáze. */
internal object ZoneModes {
    const val KEY = "zoneMode"

    fun parse(raw: String?): ZoneMode? = ZoneMode.entries.firstOrNull { it.name == raw }

    /** Instalace z doby před režimem: uložené pásmo jiné než pásmo telefonu bereme jako vědomou volbu. */
    fun inferLegacy(storedZone: String?, phoneZone: String): ZoneMode =
        if (storedZone.isNullOrBlank() || storedZone == phoneZone) ZoneMode.FOLLOW_PHONE else ZoneMode.FIXED

    fun effective(mode: ZoneMode, storedZone: String?, phoneZone: String): String =
        if (mode == ZoneMode.FIXED && isValid(storedZone)) storedZone!! else phoneZone

    private fun isValid(id: String?): Boolean =
        !id.isNullOrBlank() && app.pulse4.domain.runCatchingCancellable { java.time.ZoneId.of(id) }.isSuccess
}
