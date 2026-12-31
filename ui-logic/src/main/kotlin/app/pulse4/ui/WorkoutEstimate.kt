package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import kotlin.math.roundToInt

/**
 * Odhad, jak dlouho trénink potrvá a kolik se při něm uběhne. Krok bez tempa počítá s obvyklou rychlostí, opakování
 * se třemi sekundami; krok ukončený tlačítkem délku nemá ([open]).
 */
data class WorkoutEstimate(val bars: List<Bar>, val seconds: Int, val meters: Int?, val open: Boolean) {
    /** Jeden krok po rozepsání opakování; [node] je pořadí uzlu v tréninku. */
    data class Bar(val type: StepType, val seconds: Int, val node: Int)

    /** „asi 52 min · 9,8 km“; `null`, když není co odhadnout. */
    val text: String? get() = listOfNotNull(
        seconds.takeIf { it > 0 }?.let { s ->
            val min = (s / S_PER_MIN).roundToInt().coerceAtLeast(1)
            val length = if (min < MIN_PER_H) "$min min" else "${min / MIN_PER_H} h ${min % MIN_PER_H} min"
            if (open) tr("asi $length a kroky do stisknutí tlačítka", "about $length plus steps ended by the button") else tr("asi $length", "about $length")
        },
        meters?.takeIf { it > 0 }?.let { if (it < M_PER_KM) "$it m" else "${ExerciseForm.decimal(it / M_PER_KM, 1)} km" },
    ).joinToString(" · ").ifEmpty { null }

    companion object {
        private const val S_PER_MIN = 60.0
        private const val MIN_PER_H = 60
        private const val M_PER_KM = 1000.0
        private const val S_PER_REP = 3
        private const val RUN_S_PER_KM = 360
        private const val RIDE_S_PER_KM = 144
        private const val SWIM_S_PER_KM = 1500
        private const val LAP_BAR_S = 60

        /** Volný běh je asi o čtvrtinu pomalejší než prahové tempo. */
        private const val EASY = 1.25

        fun of(w: Workout, t: AthleteThresholds = AthleteThresholds.NONE): WorkoutEstimate {
            val usual = when (w.kind) {
                WorkoutKind.RUN -> t.pace?.let { (it.amount * EASY).roundToInt() } ?: RUN_S_PER_KM
                WorkoutKind.RIDE -> RIDE_S_PER_KM
                WorkoutKind.SWIM -> SWIM_S_PER_KM
                else -> 0
            }
            val steps = w.nodes.flatMapIndexed { i, n ->
                (if (n is WorkoutNode.Repeat) List(n.count.coerceIn(0, MAX_REPEATS)) { n.steps }.flatten() else listOf(n as WorkoutNode.Step)).map { i to it }
            }
            val seconds = steps.map { (_, s) -> seconds(s, pace(s, usual)) }
            val bars = steps.mapIndexed { k, (i, s) -> Bar(s.stepType, seconds[k].takeIf { it > 0 } ?: LAP_BAR_S, i) }
            val meters = steps.sumOf { (_, s) -> meters(s, pace(s, usual).takeIf { w.kind == WorkoutKind.RUN && s.stepType != StepType.REST } ?: 0) }.roundToInt()
            return WorkoutEstimate(bars, seconds.sum(), meters.takeIf { it > 0 }, open = steps.any { (_, s) -> s.duration == DurationSpec.LapButton && s.exercise?.reps == null })
        }

        private fun pace(s: WorkoutNode.Step, usual: Int) = (s.target as? TargetSpec.Pace)?.let { (it.minSecPerKm + it.maxSecPerKm) / 2 } ?: usual

        private fun seconds(s: WorkoutNode.Step, perKm: Int): Int = when (val d = s.duration) {
            is DurationSpec.Time -> d.seconds
            is DurationSpec.Distance -> (d.meters * perKm / M_PER_KM).roundToInt()
            DurationSpec.LapButton -> (s.exercise?.reps ?: 0) * S_PER_REP
        }

        /** Vzdálenost z času se odhaduje jen u běhu ([perKm] nad nulou). */
        private fun meters(s: WorkoutNode.Step, perKm: Int): Double = when (val d = s.duration) {
            is DurationSpec.Time -> if (perKm > 0) d.seconds * M_PER_KM / perKm else 0.0
            is DurationSpec.Distance -> d.meters.toDouble()
            DurationSpec.LapButton -> 0.0
        }

        private const val MAX_REPEATS = 99
    }
}
