package app.pulse4.ui

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Jak čerstvá jsou data, která mi kontakt sdílí (H1-V04, H1-V08). Počítá se ze dne nejnovějších přijatých dat
 * (denní projekce nebo aktivita), ne z času posledního přijetí zprávy: to zahrnuje i potvrzení mých vlastních zpráv,
 * změny členství nebo odebrání dat, takže kontakt, který nic nesdílí, vypadal jako „Sdíleno před 0 min · OK“.
 */
object SharedDataFreshness {
    /** Od kolika dnů stáří se data označí jako stará. */
    const val STALE_AFTER_DAYS = 7L

    enum class Level { NONE, FRESH, RECENT, STALE }

    data class Label(val text: String, val badge: String, val level: Level)

    fun of(newestDay: String?, today: LocalDate, fmt: Fmt): Label {
        val day = DayWindow.parse(newestDay) ?: return Label("Zatím nic nesdílí", "—", Level.NONE)
        val age = ChronoUnit.DAYS.between(day, today).coerceAtLeast(0L)
        val text = when (age) {
            0L -> "Data z dneška"
            1L -> "Data ze včerejška"
            else -> "Poslední data ${fmt.date(day)}"
        }
        val level = when {
            age <= 1L -> Level.FRESH
            age < STALE_AFTER_DAYS -> Level.RECENT
            else -> Level.STALE
        }
        val badge = if (level == Level.FRESH) "OK" else "$age d"
        return Label(text, badge, level)
    }

    private const val LOCAL_DATE_KEY = """"localDate":""""
    private const val ISO_DATE_LENGTH = 10

    /** Den sdílené aktivity z jejího payloadu bez dekódování celé projekce (trasa a grafy můžou být velké). */
    fun activityDay(payload: String): String? {
        val at = payload.indexOf(LOCAL_DATE_KEY)
        if (at < 0) return null
        val start = at + LOCAL_DATE_KEY.length
        return payload.substring(start, minOf(payload.length, start + ISO_DATE_LENGTH)).takeIf { DayWindow.parse(it) != null }
    }

    /** Nejnovější den z denních projekcí (ISO den v id objektu) a ze dnů sdílených aktivit. */
    fun newestDay(dailyDays: Collection<String>, activityDays: Collection<String?>): String? =
        (dailyDays.asSequence() + activityDays.asSequence().filterNotNull())
            .filter { DayWindow.parse(it) != null }
            .maxOrNull()
}
