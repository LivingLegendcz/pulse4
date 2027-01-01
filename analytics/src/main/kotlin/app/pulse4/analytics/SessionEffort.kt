package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.Sport
import app.pulse4.domain.durationS
import kotlin.math.exp

/** Jak moc jedna aktivita zatížila: podle toho se počítá, za jak dlouho dává smysl další náročnější trénink. */
enum class Strain { LIGHT, MODERATE, HARD }

/**
 * Aktivita s odhadnutou náročností. [measured] je `false`, když chybí tep, zóny i vlastní hodnocení a náročnost je
 * odhad jen z druhu a délky; text to pak musí říct.
 */
data class RatedSession(
    val id: String,
    val sport: Sport,
    val startMs: Long,
    val endMs: Long,
    val minutes: Double,
    val distanceM: Double?,
    val strain: Strain,
    val measured: Boolean,
    /** Stupeň podle intenzity samotné, bez ohledu na délku a obvyklou zátěž. */
    val intensity: Strain = strain,
    /** Náročnost zadal sám člověk; tu už nic nepřepočítává. */
    val ownRating: Boolean = false,
    val loads: Map<LoadUnit, Double> = emptyMap(),
    /** Kolikrát větší zátěž proti obvyklé vlastní aktivitě; `null`, dokud není s čím srovnávat ([PersonalLoad]). */
    val shareOfUsual: Double? = null,
    val avgHeartRate: Int? = null,
    /** Hodinky k aktivitě spočítaly tréninkový efekt; při dvou kopiích téže aktivity má přednost před jen změřeným tepem. */
    val ratedByDevice: Boolean = false,
    /** Co se při posilování cvičilo; `null`, když to z aktivity poznat nejde. */
    val trained: Set<BodyPart>? = null,
    /** Vzdálenost je dopočítaná, tempo se z ní učit nesmí. */
    val distanceEstimated: Boolean = false,
) {
    /** Minuty vážené náročností 1/2/3, obdoba třízónového součtu zátěže (Foster et al. 2001, Lucía et al. 2003). */
    val load: Double get() = minutes * (strain.ordinal + 1)

    /** Procházka se psem není trénink: krátká lehká chůze se nepočítá do počtu tréninků ani do obvyklé délky. */
    val isTraining: Boolean get() = sport != Sport.WALKING || strain != Strain.LIGHT
}

/**
 * Náročnost aktivity ve třech stupních. Vlastní hodnocení 1–10 má přednost, s hranicemi 5 a 7 (Seiler & Kjerland 2006,
 * Scand J Med Sci Sports 16:49). Bez něj platí tréninkový efekt hodinek, který počítá s kondicí daného člověka, a čas
 * v tepových zónách; teprve když chybí oba, průměrný tep proti osobnímu maximu. Bez jakéhokoli údaje zbývá druh sportu.
 *
 * Samotné zóny náročnost nadsazují: podle výchozích zón hodinek je i klidný běh často z velké části ve čtvrté. Když
 * hodinky aktivitu vyhodnotily jako regeneraci nebo základní vytrvalost, zóny proto nerozhodují, u tempa a prahu (nebo
 * bez štítku) dají nejvýš střední stupeň a vysoký jen u intervalů pro VO2max a rychlost.
 *
 * Hranice zón, efektu a délky jsou naše pravidla od oka, ne výsledek studie. Dlouhá aktivita se posune o stupeň výš,
 * protože i volné tempo po hodinách unaví. Co je pro koho dlouhé, řekne až srovnání s jeho vlastními aktivitami
 * ([PersonalLoad]); pevné hranice délky platí, jen dokud jich nemá dost.
 */
object SessionEffort {
    private const val MIN_MINUTES = 10.0
    private const val MS_PER_MIN = 60_000.0
    private const val MS_PER_S = 1000.0
    private const val S_PER_MIN = 60.0

    private const val RPE_MODERATE = 5
    private const val RPE_HARD = 7

    private const val ZONES = 5
    private const val ZONE_3 = 2
    private const val HIGH_ZONES_HARD_S = 600.0
    private const val HIGH_ZONES_MODERATE_S = 180.0
    private const val MIDDLE_ZONES_MODERATE_S = 1200.0

    private const val TE_MODERATE = 3.0
    private const val TE_HARD = 4.0
    private const val ANAEROBIC_TE_MODERATE = 2.0
    private const val ANAEROBIC_TE_HARD = 3.0

    private val EASY_LABELS = setOf("RECOVERY", "AEROBIC_BASE")
    private val SHARP_LABELS = setOf("VO2MAX", "ANAEROBIC_CAPACITY", "SPEED")

    private const val HR_SHARE_MODERATE = 0.75
    private const val HR_SHARE_HARD = 0.85

    private const val USUAL_REST_BPM = 60
    private const val TRIMP_EXPONENT = 1.92

    private const val LONG_MIN = 90.0
    private const val LONG_WALK_MIN = 180.0
    private const val VERY_LONG_MIN = 240.0

    /** Kratší než [MIN_MINUTES] je omyl nebo přesun, ne aktivita; do doporučení nevstupuje. */
    fun rate(a: Activity, hrMaxBpm: Int?, restingBpm: Int? = null): RatedSession? {
        val minutes = a.durationS / S_PER_MIN
        if (!minutes.isFinite() || minutes < MIN_MINUTES) return null
        val measured = measured(a, hrMaxBpm)
        val byKind = measured ?: byKind(a.sport)
        // Tep silový trénink podceňuje: svaly potřebují pauzu, i když srdce běželo zvolna.
        val base = if (a.sport == Sport.STRENGTH && a.perceivedEffort == null) maxOf(byKind, Strain.MODERATE) else byKind
        val elapsedMs = maxOf(a.totalTimeS * MS_PER_S, minutes * MS_PER_MIN).toLong()
        return RatedSession(
            a.id, a.sport, a.startUtcMs, a.startUtcMs + elapsedMs, minutes, a.distanceM, lengthened(base, minutes, a.sport), measured != null,
            intensity = base, ownRating = a.perceivedEffort != null, loads = loads(a, minutes, hrMaxBpm, restingBpm ?: USUAL_REST_BPM),
            avgHeartRate = a.avgHeartRate?.takeIf { it > 0 }, ratedByDevice = (a.aerobicTrainingEffect ?: 0.0) > 0.0,
            distanceEstimated = a.distanceFrom != null,
        )
    }

    private fun loads(a: Activity, minutes: Double, hrMaxBpm: Int?, restingBpm: Int): Map<LoadUnit, Double> = listOfNotNull(
        a.hrZoneTimesS.takeIf { it.size == ZONES }?.let { z -> LoadUnit.ZONES to z.withIndex().sumOf { (i, s) -> s / S_PER_MIN * (i + 1) } },
        a.trainingLoad?.let { LoadUnit.DEVICE to it },
        a.avgHeartRate?.let { hr -> hrMaxBpm?.takeIf { it > restingBpm }?.let { LoadUnit.HEART_RATE to trimp(minutes, (hr - restingBpm).toDouble() / (it - restingBpm)) } },
        LoadUnit.TIME to minutes,
    ).filter { it.second.isFinite() && it.second > 0.0 }.toMap()

    /** Násobek podle pohlaví vynechává: při srovnání s vlastními aktivitami se vykrátí. */
    private fun trimp(minutes: Double, reserve: Double) = reserve.coerceIn(0.0, 1.0).let { minutes * it * exp(TRIMP_EXPONENT * it) }

    private fun measured(a: Activity, hrMaxBpm: Int?): Strain? =
        a.perceivedEffort?.let { grade(it.toDouble(), RPE_MODERATE.toDouble(), RPE_HARD.toDouble()) }
            ?: listOfNotNull(
                zonesBesideDevice(a),
                a.aerobicTrainingEffect?.takeIf { it > 0.0 }?.let { grade(it, TE_MODERATE, TE_HARD) },
                a.anaerobicTrainingEffect?.takeIf { it > 0.0 }?.let { grade(it, ANAEROBIC_TE_MODERATE, ANAEROBIC_TE_HARD) },
            ).maxOrNull()
            ?: a.avgHeartRate?.takeIf { it > 0 }?.let { hr -> hrMaxBpm?.let { grade(hr.toDouble() / it, HR_SHARE_MODERATE, HR_SHARE_HARD) } }

    private fun zonesBesideDevice(a: Activity): Strain? = zones(a.hrZoneTimesS)?.let { z ->
        when {
            (a.aerobicTrainingEffect ?: 0.0) <= 0.0 || a.trainingEffectLabel in SHARP_LABELS -> z
            a.trainingEffectLabel in EASY_LABELS -> null
            else -> minOf(z, Strain.MODERATE)
        }
    }

    private fun grade(value: Double, moderate: Double, hard: Double): Strain = when {
        value >= hard -> Strain.HARD
        value >= moderate -> Strain.MODERATE
        else -> Strain.LIGHT
    }

    private fun zones(seconds: List<Double>): Strain? {
        if (seconds.size != ZONES || seconds.none { it > 0.0 }) return null
        val high = seconds.drop(ZONE_3 + 1).sum()
        return when {
            high >= HIGH_ZONES_HARD_S -> Strain.HARD
            high >= HIGH_ZONES_MODERATE_S || high + seconds[ZONE_3] >= MIDDLE_ZONES_MODERATE_S -> Strain.MODERATE
            else -> Strain.LIGHT
        }
    }

    private fun byKind(sport: Sport): Strain = when (sport) {
        Sport.WALKING, Sport.HIKING -> Strain.LIGHT
        Sport.RUNNING, Sport.CYCLING, Sport.SWIMMING, Sport.STRENGTH, Sport.OTHER -> Strain.MODERATE
    }

    private fun lengthened(base: Strain, minutes: Double, sport: Sport): Strain = when {
        minutes >= VERY_LONG_MIN -> Strain.HARD
        minutes < (if (sport == Sport.WALKING) LONG_WALK_MIN else LONG_MIN) -> base
        base == Strain.LIGHT -> Strain.MODERATE
        else -> Strain.HARD
    }
}
