package app.pulse4.sync

import app.pulse4.domain.Sport
import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val MIN_METRES = 1_000L
private const val MAX_METRES = 100_000_000L
private const val MIN_SECONDS = 3_600L
private const val MAX_SECONDS = 36_000_000L
private const val MAX_COUNT = 10_000L

/** Co se ve společném cíli sčítá a jak velký cíl smí být. */
@Serializable
enum class CircleGoalMetric(val range: LongRange) {
    /** Metry. */
    DISTANCE(MIN_METRES..MAX_METRES),

    /** Sekundy. */
    TIME(MIN_SECONDS..MAX_SECONDS),

    /** Počet aktivit. */
    COUNT(1L..MAX_COUNT),
}

/** Které sporty se do cíle počítají. */
@Serializable
enum class CircleGoalSport(private val sports: Set<Sport>) {
    ALL(Sport.entries.toSet()),
    RUNNING(setOf(Sport.RUNNING)),
    CYCLING(setOf(Sport.CYCLING)),
    ON_FOOT(setOf(Sport.WALKING, Sport.HIKING)),
    SWIMMING(setOf(Sport.SWIMMING)),
    ;

    fun counts(sport: Sport): Boolean = sport in sports
}

@Serializable
enum class CircleGoalPeriod { WEEK, MONTH }

/**
 * Společný cíl kruhu, obsah zprávy [Kinds.CIRCLE_GOAL]. Nastavuje ho správce a je to jen zadání: neobsahuje žádné
 * naměřené hodnoty ani příspěvky členů. Kolik je splněno, si každý telefon spočítá sám z aktivit, které už od členů
 * podle jejich sdílení má. Nenese ani volný text, takže se přes něj nedá nikomu (třeba dítěti) nic napsat.
 *
 * @property rev pořadí změn cíle v kruhu; vyšší vyhrává ([supersedes])
 * @property setOn den nastavení (ISO); podle něj se pozná, jestli cíl platil už v minulém období
 * @property ended správce cíl ukončil; zůstává uložený, aby ho starší zpráva neobnovila
 */
@Serializable
data class CircleGoal(
    val circleId: String,
    val rev: Long,
    val metric: CircleGoalMetric,
    val sport: CircleGoalSport,
    val period: CircleGoalPeriod,
    val target: Long,
    val setOn: String,
    val ended: Boolean = false,
) {
    fun encode(): String = Wire.json.encodeToString(this)

    val isValid: Boolean
        get() = circleId.isNotBlank() && circleId.length <= MAX_ID && rev > 0 && target in metric.range && DAY.matches(setOn)

    /**
     * Nahradí tento cíl dosavadní [other]? Dva správci můžou cíl změnit současně se stejným pořadím; pak rozhodne
     * obsah, aby všechny telefony skončily u téhož.
     */
    fun supersedes(other: CircleGoal?): Boolean =
        other == null || rev > other.rev || (rev == other.rev && Wire.hashOf(encode()) > Wire.hashOf(other.encode()))

    /**
     * Pořadí smí být nejvýš den napřed proti hodinám telefonu, nebo o málo vyšší než dosavadní. Bez toho by jediná
     * zpráva s obrovským číslem znemožnila cíl v kruhu kdykoli změnit.
     */
    fun plausibleAfter(other: CircleGoal?, nowMs: Long): Boolean =
        rev <= nowMs + MAX_AHEAD_MS || (other != null && rev - other.rev in 0..MAX_STEP)

    companion object {
        const val OBJECT_TYPE = "circle_goal"
        const val MAX_AHEAD_MS: Long = 24L * 3600 * 1000
        private const val MAX_STEP = 1_000L
        private const val MAX_ID = 128
        private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")

        /** Pořadí pro změnu cíle [current]: čas, ale vždy vyšší než dosavadní (i po posunu hodin zpět nebo obnově ze zálohy). */
        fun nextRev(current: CircleGoal?, nowMs: Long): Long = maxOf(nowMs, (current?.rev ?: 0L) + 1)

        /** `null`, když zpráva nemá platný tvar nebo nese hodnotu, kterou tato verze nezná. */
        fun parse(payload: String): CircleGoal? =
            runCatchingCancellable { Wire.json.decodeFromString<CircleGoal>(payload) }.getOrNull()?.takeIf { it.isValid }
    }
}
