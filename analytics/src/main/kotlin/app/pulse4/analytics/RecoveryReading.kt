package app.pulse4.analytics

/** Hodnota regenerace; [lastNight] = zná se až po dnešní noci. */
enum class RecoveryKind(val lastNight: Boolean) {
    SLEEP(true), SLEEP_THREE_NIGHTS(false), HRV(true), RESTING_HR(true), BODY_BATTERY(true), RESPIRATION(true), STRESS_YESTERDAY(false)
}

/**
 * Hodnota regenerace proti vlastnímu obvyklému stavu. [towardBetter] je odchylka v SD vlastních dní, záporná = horší.
 *
 * Zhoršení se u většiny hodnot bere vážně od [NightDeviation.NOTABLE_SD]; menší výkyv jedné z nich je běžný. Spánek má
 * mez nižší, protože jeho vliv na druhý den je doložený: po nejvýš 6 hodinách spánku klesal výkon v průměru o 7,6 %
 * (souhrn studií z roku 2022, PMC9584849). Průměr tří nocí kolísá méně než jedna noc, proto má mez [THREE_NIGHTS_SD].
 */
data class RecoveryReading(val kind: RecoveryKind, val value: Double, val usual: Double, val towardBetter: Double) {
    val worse: Boolean
        get() = towardBetter <= -when (kind) {
            RecoveryKind.SLEEP -> if (value <= SHORT_SLEEP_S) SHORT_SLEEP_SD else NightDeviation.CLEAR_SD
            RecoveryKind.SLEEP_THREE_NIGHTS -> THREE_NIGHTS_SD
            else -> NightDeviation.NOTABLE_SD
        }

    private companion object {
        const val SHORT_SLEEP_S = 6 * 3600.0
        const val SHORT_SLEEP_SD = 1.0
        const val THREE_NIGHTS_SD = 1.0
    }
}
