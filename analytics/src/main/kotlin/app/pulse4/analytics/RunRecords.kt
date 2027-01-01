package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.durationS
import kotlin.math.abs
import kotlin.math.pow

/** Nejrychlejší souvislý úsek dané délky. [average] = úsek neznáme, čas je dopočítaný z průměru celého běhu. */
data class RunEffort(val distanceM: Double, val timeS: Double, val average: Boolean = false)

/**
 * Osobní rekordy na 1, 5 a 10 km ze všech vlastních běhů. Úsek se hledá stejně jako v detailu aktivity
 * ([RunInsights]), aby obě místa ukazovala týž čas; bez trasy poslouží úseky od Garminu a nakonec průměr celého běhu.
 */
object RunRecords {
    /** Vzdálenosti a světové rekordy mužů na nich (s): rychlejší úsek je chyba měření. */
    private val WORLD_RECORDS = mapOf(1000.0 to 131.0, 5000.0 to 755.0, 10_000.0 to 1571.0)
    val DISTANCES_M = WORLD_RECORDS.keys.toList()

    /** Vzdálenost na páse a v hale jen odhaduje snímač pohybu, rekord z ní být nemá. */
    private val ESTIMATED_DISTANCE = setOf("treadmill_running", "virtual_run", "indoor_running")
    private const val TRACK_TOLERANCE = 0.1

    data class Run(val id: String, val startUtcMs: Long, val efforts: List<RunEffort>)

    /** [previousS] je nejlepší čas ze starších běhů; `null`, když před rekordem žádný nebyl. */
    data class Record(val run: Run, val effort: RunEffort, val previousS: Double?)

    fun counts(sport: Sport, garminType: String?): Boolean = sport == Sport.RUNNING && garminType !in ESTIMATED_DISTANCE

    fun effortsOf(a: Activity, track: List<TrackPoint>): List<RunEffort> {
        if (!counts(a.sport, a.garminType) || a.distanceFrom != null) return emptyList()
        val segments = if (matches(a, track)) RunInsights.of(a.sport, track).bestEfforts.associate { it.distanceM to it.timeS } else emptyMap()
        val device = mapOf(1000.0 to a.fastestSplit1kS, 5000.0 to a.fastestSplit5kS)
        return DISTANCES_M.mapNotNull { d ->
            val own = segments[d] ?: device[d]?.takeIf { it > 0.0 }
            val average = a.distanceM?.takeIf { own == null && it >= d }?.let { a.durationS * d / it }
            (own ?: average)?.takeIf { it >= WORLD_RECORDS.getValue(d) }?.let { RunEffort(d, it, average = own == null) }
        }
    }

    /** Trasa se skokem v GPS má jinou délku než aktivita a její úseky by byly rychlejší, než člověk běžel. */
    private fun matches(a: Activity, track: List<TrackPoint>): Boolean {
        val whole = a.distanceM ?: return true
        val measured = track.mapNotNull { it.distanceM }.maxOrNull()
            ?: track.filter { it.hasPosition }.zipWithNext { p, q -> Geo.haversineM(p.lat!!, p.lon!!, q.lat!!, q.lon!!) }.sum()
        return abs(measured - whole) <= TRACK_TOLERANCE * whole
    }

    fun best(runs: List<Run>, distanceM: Double): Record? {
        fun effort(r: Run) = r.efforts.firstOrNull { it.distanceM == distanceM }
        val (run, effort) = runs.mapNotNull { r -> effort(r)?.let { r to it } }
            .minWithOrNull(compareBy({ (_, e) -> e.timeS }, { (r, _) -> r.startUtcMs })) ?: return null
        return Record(run, effort, runs.filter { it.startUtcMs < run.startUtcMs }.mapNotNull { effort(it)?.timeS }.minOrNull())
    }
}

/**
 * Odhad závodního času. Vychází z téhož prahového tempa jako cíle tréninků ([ThresholdEstimate] nebo ruční hodnota)
 * a téhož Riegelova vztahu, takže si s nimi nemůže odporovat. Riegel ho uvádí pro závody od 3,5 do 230 minut.
 */
object RaceEstimate {
    private const val M_PER_KM = 1000.0

    /** Za jak dlouho uběhne [distanceM] člověk, který hodinu udrží tempo [thresholdPaceSPerKm]. */
    fun timeS(distanceM: Double, thresholdPaceSPerKm: Double): Double {
        val hourM = ThresholdEstimate.HOUR_S / thresholdPaceSPerKm * M_PER_KM
        return ThresholdEstimate.HOUR_S * (distanceM / hourM).pow(ThresholdEstimate.RIEGEL)
    }
}
