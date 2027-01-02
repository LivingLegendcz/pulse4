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
    val DISTANCES_M = listOf(1000.0, 5000.0, 10_000.0)

    /** Vzdálenost na páse a v hale jen odhaduje snímač pohybu, rekord z ní být nemá. */
    private val ESTIMATED_DISTANCE = setOf("treadmill_running", "virtual_run", "indoor_running")
    private const val TRACK_TOLERANCE = 0.1

    /** Od jaké části trasy tvořené skokem neplatí vzdálenost celého běhu. */
    private const val MAX_BROKEN_SHARE = 0.03
    private const val PACE_TOLERANCE = 0.98
    private const val MIN_OTHER_RUNS = 3
    private const val MAX_TIMES_USUAL_SPEED = 2.5

    /** [distanceWrong]: vzdálenost celého běhu zkreslil skok v GPS nebo jízda, tempo se z ní počítat nesmí. */
    data class Measured(val efforts: List<RunEffort>, val distanceWrong: Boolean = false)

    data class Run(val id: String, val startUtcMs: Long, val measured: Measured) {
        val efforts get() = measured.efforts
    }

    /** [previousS] je nejlepší čas ze starších běhů; `null`, když před rekordem žádný nebyl. */
    data class Record(val run: Run, val effort: RunEffort, val previousS: Double?)

    fun counts(sport: Sport, garminType: String?): Boolean = sport == Sport.RUNNING && garminType !in ESTIMATED_DISTANCE

    fun measure(a: Activity, track: List<TrackPoint>): Measured {
        if (!counts(a.sport, a.garminType) || a.distanceFrom != null) return Measured(emptyList())
        val own = track.takeIf { matches(a, it) }.orEmpty()
        val segments = RunInsights.of(a.sport, own).bestEfforts.associate { it.distanceM to it.timeS }
        val broken = RunningDynamicsModel.brokenShare(own)
        val device = mapOf(1000.0 to a.fastestSplit1kS, 5000.0 to a.fastestSplit5kS).filterValues { it != null && it > 0.0 }
        // Skok, který je v trase, je i v úsecích a v délce od hodinek.
        val distanceWrong = broken > MAX_BROKEN_SHARE || (segments.isEmpty() && !possible(a, device))
        val efforts = DISTANCES_M.mapNotNull { d ->
            val segment = segments[d] ?: device[d]?.takeIf { broken == 0.0 }
            if (segment != null) RunEffort(d, segment) else a.distanceM?.takeIf { it >= d }?.let { RunEffort(d, a.durationS * d / it, average = true) }
        }.filter { !distanceWrong || it.distanceM in segments }
        return Measured(efforts, distanceWrong)
    }

    /** Nejrychlejší kilometr nemůže být pomalejší než pětka ani než celý běh a nic z toho rychlejší než světový rekord. */
    private fun possible(a: Activity, device: Map<Double, Double?>): Boolean {
        val whole = a.distanceM?.takeIf { it >= DISTANCES_M.first() }?.let { it to a.durationS }
        val paces = (device.toList() + listOfNotNull(whole)).sortedBy { it.first }.mapNotNull { (m, s) -> s?.let { m to it / m } }
        return paces.zipWithNext().all { (short, long) -> long.second >= short.second * PACE_TOLERANCE } &&
            paces.all { (m, pace) -> RunningDynamicsModel.WORLD_RECORDS.all { (d, s) -> m < d || pace >= s / d } }
    }

    /**
     * Vyřadí záznam, který je mnohem rychlejší než ostatní běhy téhož člověka: bývá to kolo uložené jako běh. Mez je
     * vysoká schválně, aby závod nevypadl ani tomu, kdo jinak běhá s dítětem nebo střídá běh s chůzí.
     */
    fun believable(runs: Map<String, Measured>): Map<String, Measured> {
        val usual = DISTANCES_M.associateWith { d -> runs.values.mapNotNull { r -> r.timeS(d) }.sorted().takeIf { it.size > MIN_OTHER_RUNS }?.let { it[it.size / 2] } }
        return runs.mapValues { (_, r) ->
            if (r.efforts.any { e -> usual[e.distanceM]?.let { e.timeS * MAX_TIMES_USUAL_SPEED < it } == true }) Measured(emptyList(), distanceWrong = true) else r
        }
    }

    private fun Measured.timeS(distanceM: Double) = efforts.firstOrNull { it.distanceM == distanceM }?.timeS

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
