package app.pulse4.android.di

import app.pulse4.domain.MetricType
import app.pulse4.garmin.ble.LiveSnapshot
import app.pulse4.garmin.ble.MlRegisterStatus

/** Výsledek čtení živých hodnot pro uživatele. */
internal object GarminLiveTexts {
    const val NOTHING = "Hodinky teď žádné živé hodnoty neposlaly."
    const val BUSY = "Živé hodnoty teď čte jiná aplikace, hodinky je Pulse4 nedaly."

    fun describe(s: LiveSnapshot): String {
        val values = listOfNotNull(
            s.heartRate.lastOrNull()?.let { "tep ${it.value.toInt()}" },
            s.steps?.let { "kroky $it" },
            s.bodyBattery?.let { "Body Battery $it" },
            s.respiration?.let { "dech $it" },
            s.totals[MetricType.CALORIES]?.let { "kalorie $it" },
            s.totals[MetricType.ACTIVE_CALORIES]?.let { "z toho aktivní $it" },
            s.totals[MetricType.FLOORS]?.let { "patra $it" },
            s.totals[MetricType.INTENSITY_MINUTES]?.let { "minuty intenzity tento týden $it" },
        )
        return when {
            values.isNotEmpty() -> "Teď v hodinkách: ${values.joinToString(", ")}."
            s.refused.values.any { it == MlRegisterStatus.ALREADY_IN_USE } -> BUSY
            else -> NOTHING
        }
    }
}
