package app.pulse4.ui

/** Záložky Nastavení v pořadí zobrazení; trasa `settings/{tab}` (H2-11). Diagnostika je jen pro ladění. */
object SettingsTabs {
    const val UNITS = 0
    const val SHARING = 1
    const val SOURCES = 2
    const val NETWORK = 3
    const val PRIVACY = 4
    const val FAMILY = 5
    const val DIAGNOSTICS = 6

    /** Číslo záložky z argumentu trasy; dřív se ořezávalo na 0..5, takže `settings/6` otevřelo Rodinu. */
    fun fromRoute(arg: String?): Int = arg?.toIntOrNull()?.coerceIn(UNITS, DIAGNOSTICS) ?: UNITS
}
