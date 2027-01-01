package app.pulse4.sync

import app.pulse4.domain.Sport
import app.pulse4.sharing.Category
import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val MIN_METRES = 1_000L
private const val MAX_METRES = 100_000_000L
private const val MIN_SECONDS = 3_600L
private const val MAX_SECONDS = 36_000_000L
private const val MAX_COUNT = 10_000L
private const val MIN_ASCENT_M = 100L
private const val MAX_ASCENT_M = 10_000_000L
private const val MIN_STEPS = 1_000L
private const val MAX_STEPS = 100_000_000L

/** Co se ve společném cíli sčítá a jak velký cíl smí být. */
@Serializable
enum class CircleGoalMetric(val range: LongRange, /** Druh dat, ze kterého se cíl počítá. */ val source: Category = Category.ACTIVITY) {
    /** Metry. */
    DISTANCE(MIN_METRES..MAX_METRES),

    /** Sekundy. */
    TIME(MIN_SECONDS..MAX_SECONDS),

    /** Počet aktivit. */
    COUNT(1L..MAX_COUNT),

    /** Nastoupané metry z aktivit. */
    ASCENT(MIN_ASCENT_M..MAX_ASCENT_M),

    /** Kroky za celý den, nejen z aktivit. */
    STEPS(MIN_STEPS..MAX_STEPS, Category.STEPS),
    ;

    /** Dá se cíl omezit na jeden sport? */
    val bySport: Boolean get() = source == Category.ACTIVITY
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
 * podle jejich sdílení má.
 *
 * @property setOn den nastavení (ISO); podle něj se pozná, jestli cíl platil už v minulém období
 * @property ended správce cíl ukončil; zůstává uložený, aby ho starší zpráva neobnovila
 */
@Serializable
data class CircleGoal(
    override val circleId: String,
    override val rev: Long,
    val metric: CircleGoalMetric,
    val sport: CircleGoalSport,
    val period: CircleGoalPeriod,
    val target: Long,
    val setOn: String,
    val ended: Boolean = false,
) : CircleNote {
    override fun encode(): String = Wire.json.encodeToString(this)

    override val isValid: Boolean
        get() = super.isValid && target in metric.range && DAY.matches(setOn)

    companion object {
        const val OBJECT_TYPE = "circle_goal"
        private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")

        /** `null`, když zpráva nemá platný tvar nebo nese hodnotu, kterou tato verze nezná. */
        fun parse(payload: String): CircleGoal? =
            runCatchingCancellable { Wire.json.decodeFromString<CircleGoal>(payload) }.getOrNull()?.takeIf { it.isValid }
    }
}
