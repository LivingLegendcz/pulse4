package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKind
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.DistanceFrom
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.durationS
import app.pulse4.domain.hasLegs
import app.pulse4.domain.kindOf

/**
 * Dopočet vzdálenosti u aktivity, ke které ji hodinky nezměřily (bruslení, hala, hřiště bez GPS). Vždy je to odhad.
 *
 * - Kola: počet krát délka okruhu, jediný způsob, který se blíží měření.
 * - Kroky: počet z hodinek krát délka kroku z vlastních aktivit téhož druhu, jinak z vlastní chůze a běhu.
 * - Tep: z tepové rezervy (Swain & Leutholtz 1997: podíl rezervy odpovídá podílu rezervy kyslíku) výdej v MET a z něj
 *   rychlost podle druhu pohybu. Kolik MET má kdo v maximu, řeknou jeho běhy (rovnice ACSM: 0,2 ml/kg na metr), bez nich
 *   poměr maximálního a klidového tepu (Uth et al. 2004). Počítá se po úsecích, takže stání s nízkým tepem nepřidává.
 *   Vlastní změřené aktivity téhož druhu výsledek ještě posunou.
 * - Rychlost: zadá ji člověk sám.
 *
 * Šířka rozpětí je naše volba od oka, ne výsledek studie.
 */
object DistanceEstimate {
    private const val S_PER_MIN = 60.0
    private const val KMH = 3.6

    /** Pomalejší průměr není změřená vzdálenost, jen šum snímače u stojícího člověka. */
    private const val NOTHING_MPS = 0.1
    private val PLAUSIBLE_MPS = 0.3..15.0
    private const val MIN_HISTORY_S = 600.0

    private const val MIN_STEPS = 200
    private const val MIN_OWN_STEPS = 500
    private val STEP_M = 0.3..2.2
    private const val WALK_STEP_M = 0.72
    private const val RUN_STEP_M = 1.0

    private const val MIN_WATCH_LAPS = 3

    private val OWN_FACTOR = 0.5..1.6

    private const val OWN_SPREAD = 0.15
    private const val STEP_SPREAD = 0.25
    private const val PULSE_SPREAD = 0.3

    internal val GAMES = setOf(
        "soccer", "american_football", "basketball", "volleyball", "field_hockey", "rugby", "lacrosse", "ultimate_disc", "team_sports",
    )

    /** Pohyb bez kroků: co hodinky přesto napočítají, vzdálenosti neodpovídá. */
    private val NO_STEPS = setOf(
        "skating", "inline_skating", "ice_hockey", "elliptical", "stair_climbing", "indoor_rowing", "rowing", "kayaking", "paddling",
        "stand_up_paddleboarding", "cross_country_skiing", "skate_skiing", "cross_country_indoor_skiing", "horseback_riding",
    )

    /** U těchto druhů vzdálenost nedává smysl. */
    private val NO_DISTANCE = setOf("jump_rope", "e_sport", "archery", "shooting", "bouldering", "indoor_climbing", "rock_climbing", "floor_climbing")

    private val USUAL_KMH = mapOf(
        "skating" to 11.0, "inline_skating" to 13.0, "ice_hockey" to 7.0, "indoor_rowing" to 8.0, "rowing" to 8.0, "elliptical" to 7.0,
    )
    private const val USUAL_OTHER_KMH = 5.0
    private const val USUAL_RIDE_KMH = 22.0
    private const val USUAL_RUN_KMH = 8.5
    private const val USUAL_SWIM_KMH = 2.0

    /** Tepy, podle kterých se pozná námaha; [hrMaxBpm] `null` = podle tepu se počítat nedá. */
    data class Person(val restingBpm: Int? = null, val hrMaxBpm: Int? = null)

    /** [own] = z kolika vlastních změřených aktivit téhož druhu odhad vychází; [steps] a [stepM] jen u kroků. */
    data class Guess(val from: DistanceFrom, val distanceM: Double, val lowM: Double, val highM: Double, val own: Int, val steps: Int? = null, val stepM: Double? = null)

    /** [guesses] od nejspolehlivějšího; [speedMps] je rychlost, od které začne ruční zadání; [laps] kola zapsaná hodinkami. */
    data class Options(val guesses: List<Guess>, val speedMps: Double, val laps: Int?)

    fun possible(a: Activity, sport: Sport, kind: ActivityKind?): Boolean {
        val missing = a.distanceFrom != null || (a.distanceM ?: 0.0) <= NOTHING_MPS * a.durationS
        val moves = !ActivityKinds.isCalm(kind) && kind?.key !in NO_DISTANCE && (sport != Sport.STRENGTH || ActivityKinds.isCardio(kind))
        return missing && moves && !a.hasLegs && a.durationS > 0.0
    }

    /** Smí se z ní učit: vzdálenost změřil přístroj nebo ji člověk spočítal z kol. */
    fun measured(a: Activity): Boolean =
        (a.distanceFrom == null || a.distanceFrom == DistanceFrom.LAPS) && a.durationS >= MIN_HISTORY_S && (a.distanceM ?: 0.0) / a.durationS in PLAUSIBLE_MPS

    fun options(a: Activity, sport: Sport, kind: ActivityKind?, track: List<TrackPoint>, history: List<Activity>, person: Person): Options {
        val known = history.filter { it.id != a.id && measured(it) }
        val same = known.filter { sameKind(it, sport, kind) }
        val guesses = listOfNotNull(bySteps(a, sport, kind, known, same), byPulse(a, sport, kind, track, known, same, person))
        val usual = median(same.map(::speed)) ?: guesses.firstOrNull()?.let { it.distanceM / a.durationS } ?: (usualKmh(sport, kind) / KMH)
        return Options(guesses, usual, a.laps.size.takeIf { it >= MIN_WATCH_LAPS })
    }

    private fun sameKind(other: Activity, sport: Sport, kind: ActivityKind?): Boolean =
        other.sport == sport && other.sport.kindOf(other.garminType, other.title)?.key == kind?.key && (kind != null || sport != Sport.OTHER)

    private fun usualKmh(sport: Sport, kind: ActivityKind?): Double = kind?.key?.let { USUAL_KMH[plain(it)] } ?: when (sport) {
        Sport.CYCLING -> USUAL_RIDE_KMH
        Sport.RUNNING -> USUAL_RUN_KMH
        Sport.SWIMMING -> USUAL_SWIM_KMH
        else -> USUAL_OTHER_KMH
    }

    private fun plain(key: String) = key.removeSuffix("_v2")

    // ---------- kroky ----------

    private fun bySteps(a: Activity, sport: Sport, kind: ActivityKind?, known: List<Activity>, same: List<Activity>): Guess? {
        val steps = steps(a, sport)?.takeIf { it >= MIN_STEPS && sport != Sport.CYCLING && sport != Sport.SWIMMING && plain(kind?.key.orEmpty()) !in NO_STEPS } ?: return null
        val own = same.mapNotNull(::stepM)
        fun usual(of: Sport, otherwise: Double) = median(known.filter { it.sport == of }.mapNotNull(::stepM)) ?: otherwise
        val walk = usual(Sport.WALKING, WALK_STEP_M)
        val step = median(own) ?: when {
            sport == Sport.RUNNING -> RUN_STEP_M
            kind?.key in GAMES -> (walk + usual(Sport.RUNNING, RUN_STEP_M)) / 2
            else -> walk
        }
        return guess(DistanceFrom.STEPS, steps * step, if (own.isEmpty()) STEP_SPREAD else OWN_SPREAD, own.size).copy(steps = steps, stepM = step)
    }

    private fun steps(a: Activity, sport: Sport): Int? = a.steps
        ?: a.avgCadence?.takeIf { a.sport == sport && (sport == Sport.RUNNING || sport == Sport.WALKING) }?.let { (it * a.durationS / S_PER_MIN).toInt() }

    private fun stepM(a: Activity): Double? = steps(a, a.sport)?.takeIf { it >= MIN_OWN_STEPS }?.let { checkNotNull(a.distanceM) / it }?.takeIf { it in STEP_M }

    private fun guess(from: DistanceFrom, meters: Double, spread: Double, own: Int) = Guess(from, meters, meters * (1 - spread), meters * (1 + spread), own)

    private fun byPulse(a: Activity, sport: Sport, kind: ActivityKind?, track: List<TrackPoint>, known: List<Activity>, same: List<Activity>, person: Person): Guess? {
        val pace = PulsePace.of(sport, kind, known, person) ?: return null
        val factors = same.mapNotNull { own -> own.avgHeartRate?.let { pace.at(it.toDouble()) }?.takeIf { it > 0.0 }?.let { speed(own) / it } }
        val factor = median(factors)?.coerceIn(OWN_FACTOR) ?: 1.0
        return (pace.over(track, a.durationS) ?: a.avgHeartRate?.let { pace.at(it.toDouble()) })?.takeIf { it > NOTHING_MPS }?.let { mean ->
            guess(DistanceFrom.PULSE, mean * factor * a.durationS, if (factors.isEmpty()) PULSE_SPREAD else OWN_SPREAD, factors.size)
        }
    }
}

internal fun speed(a: Activity): Double = checkNotNull(a.distanceM) / a.durationS

internal fun median(values: List<Double>): Double? = values.sorted().takeIf { it.isNotEmpty() }?.let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
