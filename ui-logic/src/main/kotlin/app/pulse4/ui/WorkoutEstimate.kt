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
 * Odhad, jak dlouho trénink potrvá a kolik se při něm uběhne. Běžecký krok bez tempa počítá s
 * volným tempem [easyS], které je vždy pomalejší než úseky; když ho není z čeho určit, vzdálenost se neukáže.
 * Opakování cviku trvá tři sekundy, krok ukončený tlačítkem délku nemá ([open]).
 */
data class WorkoutEstimate(val bars: List<Bar>, val seconds: Int, val meters: Int?, val open: Boolean, val easyS: Int? = null) {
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
        /** Jen pro délku kroku zadaného vzdáleností, když tempo neznáme. */
        private const val RUN_S_PER_KM = 360
        private const val RIDE_S_PER_KM = 144
        private const val SWIM_S_PER_KM = 1500
        private const val LAP_BAR_S = 60

        /** Volný běh je asi o čtvrtinu pomalejší než prahové tempo. */
        private const val EASY = 1.25
        private const val SLOWER_THAN_WORK = 1.1
        private const val ROUND_S = 10.0

        fun of(w: Workout, t: AthleteThresholds = AthleteThresholds.NONE): WorkoutEstimate {
            val easy = easyPace(w, t)
            val usual = when (w.kind) {
                WorkoutKind.RUN -> easy ?: RUN_S_PER_KM
                WorkoutKind.RIDE -> RIDE_S_PER_KM
                WorkoutKind.SWIM -> SWIM_S_PER_KM
                else -> 0
            }
            val steps = w.nodes.flatMapIndexed { i, n ->
                (if (n is WorkoutNode.Repeat) List(n.count.coerceIn(0, MAX_REPEATS)) { n.steps }.flatten() else listOf(n as WorkoutNode.Step)).map { i to it }
            }
            val seconds = steps.map { (_, s) -> seconds(s, pace(s, usual)) }
            val bars = steps.mapIndexed { k, (i, s) -> Bar(s.stepType, seconds[k].takeIf { it > 0 } ?: LAP_BAR_S, i) }
            val unknown = easy == null && steps.any { (_, s) -> s.duration is DurationSpec.Time && runs(w, s) }
            val meters = if (unknown) 0 else steps.sumOf { (_, s) -> meters(s, if (runs(w, s)) pace(s, usual) else 0) }.roundToInt()
            return WorkoutEstimate(bars, seconds.sum(), meters.takeIf { it > 0 }, open = steps.any { (_, s) -> s.duration == DurationSpec.LapButton && s.exercise?.reps == null }, easy)
        }

        private fun runs(w: Workout, s: WorkoutNode.Step) = w.kind == WorkoutKind.RUN && s.stepType != StepType.REST

        /** Tempo rozklusání: z prahového tempa, bez něj z tempa úseků; nikdy ne rychlejší než nejpomalejší úsek. */
        private fun easyPace(w: Workout, t: AthleteThresholds): Int? {
            if (w.kind != WorkoutKind.RUN) return null
            val work = w.nodes.flatMap { if (it is WorkoutNode.Repeat) it.steps else listOf(it as WorkoutNode.Step) }
                .filter { it.stepType == StepType.WORK }.mapNotNull { (it.target as? TargetSpec.Pace)?.centre }.maxOrNull()
            val own = t.pace?.let { it.amount * EASY }
            val s = if (own == null) work?.times(EASY) else maxOf(own, (work ?: 0) * SLOWER_THAN_WORK)
            return s?.let { (it / ROUND_S).roundToInt() * ROUND_S.toInt() }
        }

        private fun pace(s: WorkoutNode.Step, usual: Int) = (s.target as? TargetSpec.Pace)?.centre ?: usual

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
