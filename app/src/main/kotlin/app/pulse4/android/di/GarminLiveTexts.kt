package app.pulse4.android.di

import app.pulse4.domain.MetricType
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.LiveSnapshot
import app.pulse4.garmin.ble.MlRegisterStatus

/** Výsledek čtení živých hodnot pro uživatele. */
internal object GarminLiveTexts {
    val NOTHING get() = tr("Hodinky teď žádné živé hodnoty neposlaly.", "The watch did not send any live values just now.")
    val BUSY get() = tr("Živé hodnoty teď čte jiná aplikace, hodinky je Pulse4 nedaly.", "Another app is reading live values now, the watch did not give them to Pulse4.")

    private val LEAD get() = tr("Teď v hodinkách: ", "On the watch now: ")

    /** Hodnoty z věty, kterou složil [describe], jako řádky název a číslo; jiný výsledek nemá žádné. */
    fun values(result: String): List<Pair<String, String>> {
        if (!result.startsWith(LEAD)) return emptyList()
        return result.removePrefix(LEAD).substringBefore('.').split(", ")
            .map { it.substringBeforeLast(' ').replaceFirstChar(Char::uppercase) to it.substringAfterLast(' ') }
    }

    fun describe(s: LiveSnapshot): String {
        val values = listOfNotNull(
            s.heartRate.lastOrNull()?.let { tr("tep ${it.value.toInt()}", "heart rate ${it.value.toInt()}") },
            s.steps?.let { tr("kroky $it", "steps $it") },
            s.bodyBattery?.let { "Body Battery $it" },
            s.respiration?.let { tr("dech $it", "breathing $it") },
            s.totals[MetricType.CALORIES]?.let { tr("kalorie $it", "calories $it") },
            s.totals[MetricType.ACTIVE_CALORIES]?.let { tr("z toho aktivní $it", "of which active $it") },
            s.totals[MetricType.FLOORS]?.let { tr("patra $it", "floors $it") },
            s.totals[MetricType.INTENSITY_MINUTES]?.let { tr("minuty intenzity tento týden $it", "intensity minutes this week $it") },
        )
        return when {
            values.isNotEmpty() -> LEAD + values.joinToString(", ") + "."
            s.refused.values.any { it == MlRegisterStatus.ALREADY_IN_USE } -> BUSY
            else -> NOTHING
        }
    }
}
