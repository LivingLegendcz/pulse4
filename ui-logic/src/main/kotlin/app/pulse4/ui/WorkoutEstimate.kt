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
                else -> null
            }
            var meters = 0.0
            var open = false
            val bars = w.nodes.flatMapIndexed { i, n ->
                val steps = if (n is WorkoutNode.Repeat) List(n.count.coerceIn(0, MAX_REPEATS)) { n.steps }.flatten() else listOf(n as WorkoutNode.Step)
                steps.map { s ->
                    val perKm = (s.target as? TargetSpec.Pace)?.let { (it.minSecPerKm + it.maxSecPerKm) / 2 } ?: usual
                    val seconds = when (val d = s.duration) {
                        is DurationSpec.Time -> d.seconds.also { if (w.kind == WorkoutKind.RUN && s.stepType != StepType.REST && perKm != null) meters += it * M_PER_KM / perKm }
                        is DurationSpec.Distance -> (d.meters * (perKm ?: 0) / M_PER_KM).roundToInt().also { meters += d.meters }
                        DurationSpec.LapButton -> s.exercise?.reps?.times(S_PER_REP) ?: 0.also { open = true }
                    }
                    Bar(s.stepType, seconds, i)
                }
            }
            return WorkoutEstimate(bars.map { if (it.seconds == 0) it.copy(seconds = LAP_BAR_S) else it }, bars.sumOf { it.seconds }, meters.roundToInt().takeIf { it > 0 }, open)
        }

        private const val MAX_REPEATS = 99
    }
}
