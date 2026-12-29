package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sync.Wire
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlinx.serialization.SerializationException

/**
 * Jak čerstvá jsou data, která mi kontakt sdílí (H1-V04, H1-V08). Počítá se ze dne nejnovějších přijatých dat
 * (denní projekce nebo aktivita), ne z času posledního přijetí zprávy: to zahrnuje i potvrzení mých vlastních zpráv,
 * změny členství nebo odebrání dat, takže kontakt, který nic nesdílí, vypadal jako „Sdíleno před 0 min · OK“.
 */
object SharedDataFreshness {
    /** Od kolika dnů stáří se data označí jako stará. */
    const val STALE_AFTER_DAYS = 7L

    /**
     * O kolik dnů smí být den dat před „dneškem“ toho, kdo se dívá: pásma se liší až o 26 hodin, takže kontakt může
     * mít datum až o dva dny napřed. Pozdější den je chyba data (špatně nastavený telefon nebo hodinky) a nesmí
     * natrvalo tvrdit „Data z dneška“ a zakrýt, že kontakt už dlouho nic neposlal.
     */
    const val MAX_DAYS_AHEAD = 2L

    enum class Level { NONE, FRESH, RECENT, STALE }

    data class Label(val text: String, val badge: String, val level: Level)

    /** Dokud se den nejnovějších dat teprve čte; „Zatím nic nesdílí“ smí zaznít, až když je to jisté. */
    val LOADING = Label("…", "…", Level.NONE)

    /** Nejzazší den, který se ještě bere jako skutečná data (ISO), viz [MAX_DAYS_AHEAD]. */
    fun latestPlausibleDay(today: LocalDate): String = today.plusDays(MAX_DAYS_AHEAD).toString()

    fun of(newestDay: String?, today: LocalDate, fmt: Fmt): Label {
        val day = DayWindow.parse(newestDay) ?: return Label(tr("Zatím nic nesdílí", "Shares nothing yet"), "—", Level.NONE)
        val age = ChronoUnit.DAYS.between(day, today).coerceAtLeast(0L)
        val text = when (age) {
            0L -> tr("Data z dneška", "Data from today")
            1L -> tr("Data ze včerejška", "Data from yesterday")
            else -> tr("Poslední data ${fmt.date(day)}", "Last data ${fmt.date(day)}")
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

    /**
     * Den sdílené aktivity z jejího payloadu. Běžný kompaktní zápis se čte bez dekódování celé projekce (trasa a grafy
     * můžou být velké); jiný zápis JSON (mezery, jiné pořadí polí) se dekóduje, ať se den shodne se seznamem aktivit.
     */
    fun activityDay(payload: String): String? = quickActivityDay(payload) ?: decodedActivityDay(payload)

    private fun quickActivityDay(payload: String): String? {
        val at = payload.indexOf(LOCAL_DATE_KEY)
        if (at < 0) return null
        val start = at + LOCAL_DATE_KEY.length
        return payload.substring(start, minOf(payload.length, start + ISO_DATE_LENGTH)).takeIf { DayWindow.parse(it) != null }
    }

    private fun decodedActivityDay(payload: String): String? = try {
        Wire.json.decodeFromString(ActivityProjection.serializer(), payload).localDate.takeIf { DayWindow.parse(it) != null }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * Nejnovější den z denních projekcí (ISO den v id objektu) a ze dnů sdílených aktivit. Dny, které nejsou platné
     * datum nebo leží dál než [MAX_DAYS_AHEAD] za [today], se nepočítají.
     */
    fun newestDay(dailyDays: Collection<String>, activityDays: Collection<String?>, today: LocalDate): String? {
        val latest = today.plusDays(MAX_DAYS_AHEAD)
        return (dailyDays.asSequence() + activityDays.asSequence().filterNotNull())
            .mapNotNull { DayWindow.parse(it) }
            .filter { !it.isAfter(latest) }
            .maxOrNull()
            ?.toString()
    }
}

/**
 * Dny sdílených aktivit jednoho kontaktu, zapamatované podle verze objektu (H1-V04).
 *
 * Den aktivity leží v jejím payloadu a ten může mít s trasou a grafy desítky kilobajtů. Číst payloady všech aktivit
 * při každé změně přijatých dat (tak to dělal první dotaz) by na hlavní obrazovce znamenalo megabajty čtení
 * z šifrované databáze u každého kontaktu. Verze objektu se při každé změně zvyšuje, takže stačí přečíst payload
 * jen u aktivit, které jsou nové nebo mají jinou verzi.
 */
class SharedActivityDays {
    data class Stored(val objectId: String, val version: Long)

    private class Known(val version: Long, val day: String?)

    private val known = HashMap<String, Known>()

    /**
     * Platné dny aktivit [current] (to, co teď leží v databázi). [readDays] dostane id aktivit, jejichž den ještě
     * není známý, a vrátí k nim den z payloadu; zavolá se nejvýš jednou a jen když je co číst.
     */
    @Synchronized
    fun days(current: List<Stored>, readDays: (List<String>) -> Map<String, String?>): List<String> {
        val unread = current.filter { known[it.objectId]?.version != it.version }.map { it.objectId }
        val read = if (unread.isEmpty()) emptyMap() else readDays(unread)
        val next = HashMap<String, Known>(current.size)
        for (stored in current) {
            next[stored.objectId] = known[stored.objectId]?.takeIf { it.version == stored.version }
                ?: Known(stored.version, read[stored.objectId]?.takeIf { DayWindow.parse(it) != null })
        }
        known.clear()
        known.putAll(next)
        return next.values.mapNotNull { it.day }
    }
}
