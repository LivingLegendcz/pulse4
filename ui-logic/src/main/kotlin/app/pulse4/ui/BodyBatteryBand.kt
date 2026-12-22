package app.pulse4.ui

/**
 * Pásma Body Battery tak, jak je popisuje výrobce (Garmin): 0–25 velmi nízká, 26–50 nízká, 51–75 střední a 76–100
 * vysoká energetická rezerva. Aplikace k hodnotě ukazuje toto zařazení výrobce, vlastní rady z něj neodvozuje.
 */
enum class BodyBatteryBand {
    VERY_LOW, LOW, MEDIUM, HIGH;

    companion object {
        private const val LOW_FROM = 26.0
        private const val MEDIUM_FROM = 51.0
        private const val HIGH_FROM = 76.0

        fun of(level: Double): BodyBatteryBand = when {
            level >= HIGH_FROM -> HIGH
            level >= MEDIUM_FROM -> MEDIUM
            level >= LOW_FROM -> LOW
            else -> VERY_LOW
        }
    }
}
