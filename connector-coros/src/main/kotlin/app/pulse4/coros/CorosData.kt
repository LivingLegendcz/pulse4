package app.pulse4.coros

import java.time.LocalDate
import kotlinx.serialization.Serializable

/** Denní souhrn. Co Coros za den nemá, je `null`, nikdy nula. */
data class CorosDay(val date: LocalDate, val steps: Int? = null, val activeKcal: Int? = null, val restingHeartRate: Int? = null, val stress: Int? = null)

enum class CorosStage { DEEP, LIGHT, REM, AWAKE, OTHER }

data class CorosStageSpan(val stage: CorosStage, val startMs: Long, val endMs: Long)

/** Jeden spánek. Noc patří ke dni probuzení [wakeDay]. */
data class CorosSleep(val wakeDay: LocalDate, val nap: Boolean, val startMs: Long, val endMs: Long, val offsetSeconds: Int, val stages: List<CorosStageSpan>)

data class CorosSample(val timeMs: Long, val value: Double)

/** Aktivita ze seznamu. Z [sportType] a čísla [label] se žádá o soubor. */
@Serializable
data class CorosRecord(
    val label: String,
    val sportType: Int,
    val startMs: Long,
    val endMs: Long,
    val title: String = "",
    val durationS: Int? = null,
    val distanceM: Double? = null,
    val avgHeartRate: Int? = null,
    val calories: Int? = null,
    val attempts: Int = 0,
)

/** Aktivita s původním souborem FIT; [file] je `null`, když ho Coros nemá (ručně zapsaná nebo stará aktivita). */
class CorosActivity(val record: CorosRecord, val file: ByteArray?)

data class CorosData(
    val device: String? = null,
    val days: List<CorosDay> = emptyList(),
    val sleeps: List<CorosSleep> = emptyList(),
    /** Skóre spánku podle dne probuzení. */
    val sleepScores: Map<LocalDate, Int> = emptyMap(),
    /** Průměrné HRV noci podle dne probuzení. */
    val sleepHrv: Map<LocalDate, Double> = emptyMap(),
    val heartRate: List<CorosSample> = emptyList(),
    val stress: List<CorosSample> = emptyList(),
    val spo2: List<CorosSample> = emptyList(),
    val respiration: List<CorosSample> = emptyList(),
    val activities: List<CorosActivity> = emptyList(),
)

/** Kam až čtení došlo. Ukládá se až po uložení dat, aby se po pádu nic nepřeskočilo. */
@Serializable
data class CorosProgress(
    /** Poslední den, za který Coros měl kroky; hodinky se mohou s telefonem spojit až po několika dnech. */
    val lastDay: String? = null,
    /** Aktivity, na jejichž soubor ještě nedošlo, od nejnovější. */
    val waiting: List<CorosRecord> = emptyList(),
    val done: Set<String> = emptySet(),
    /** Časy stažení souborů za posledních 24 hodin: Coros jich dovolí 50, a to všem propojeným aplikacím dohromady. */
    val downloadsMs: List<Long> = emptyList(),
    val device: String? = null,
)

/** Výsledek čtení; může být neúplný a nikdy neznamená, že se má něco smazat. */
class CorosReading(
    val data: CorosData,
    val progress: CorosProgress,
    /** Stručný záznam pro diagnostiky: nástroj a počet nebo důvod, bez naměřených hodnot a míst. */
    val trace: List<String>,
    /** Některá část se nepřečetla. */
    val partial: Boolean,
)
