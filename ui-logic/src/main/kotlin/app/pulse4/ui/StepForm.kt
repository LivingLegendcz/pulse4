package app.pulse4.ui

import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.training.WorkoutValidator
import kotlin.math.roundToInt

/**
 * Formulář jednoho kroku. Krok na hodinkách končí po vzdálenosti, po čase, nebo tlačítkem ([end]). U běhu s cílem
 * tempo spolu vzdálenost, čas a tempo souvisí: stačí zadat dvě hodnoty a třetí se dopočítá ([computed]).
 */
@Suppress("TooManyFunctions") // každá úprava pole je jedna krátká neměnná funkce
data class StepForm(
    val kind: WorkoutKind?,
    val type: StepType,
    val end: End,
    val distance: String = "",
    val inKm: Boolean = true,
    val minutes: String = "",
    val seconds: String = "",
    val pace: String = "",
    val tolerance: Int = TOLERANCE,
    val goal: Goal? = goals(kind).firstOrNull(),
    val from: String = "",
    val to: String = "",
    /** Hodnoty, které zadal člověk, od nejstarší; nejvýš dvě. */
    private val entered: List<Field> = emptyList(),
    /** Cíl upravovaného kroku; beze změny tempa a odchylky se vrátí přesně. */
    private val original: TargetSpec.Pace? = null,
) {
    enum class End { DISTANCE, TIME, LAP }
    enum class Goal { PACE, HEART, POWER, CADENCE }
    enum class Field { DISTANCE, TIME, PACE }

    /** Ukazuje se vzdálenost, čas i tempo najednou. */
    val linked: Boolean get() = goal == Goal.PACE && end != End.LAP
    val computed: Field? get() = if (linked && entered.size == 2) Field.entries.first { it !in entered } else null

    private val meters: Int? get() = distance.trim().replace(',', '.').toDoubleOrNull()?.let { (if (inKm) it * M_PER_KM else it).takeIf { m -> m in 1.0..MAX_M }?.roundToInt() }
    private val time: Int? get() = if (minutes.isBlank() && seconds.isBlank()) null else {
        val m = if (minutes.isBlank()) 0L else minutes.toLongOrNull()
        val s = if (seconds.isBlank()) 0L else seconds.toLongOrNull()
        if (m == null || s == null || m > MAX_S) null else (m * S_PER_MIN + s).takeIf { it in 1..MAX_S }?.toInt()
    }

    /** Rozepsané „4:3“ jsou zatím 4 minuty a 3 sekundy; samotné minuty stačí. */
    private val paceS: Int? get() = pace.split(':').let { p ->
        val sec = p.getOrElse(1) { "" }.ifBlank { "0" }.toIntOrNull()?.takeIf { it < S_PER_MIN }
        p[0].toIntOrNull()?.let { m -> sec?.let { m.coerceAtMost(S_PER_MIN) * S_PER_MIN + it } }?.takeIf { it in PACES }
    }

    val distanceOk: Boolean get() = if (needs(Field.DISTANCE, distance.isNotBlank())) meters?.let { kind != WorkoutKind.SWIM || it % WorkoutValidator.POOL_M == 0 } == true else true
    val timeOk: Boolean get() = !needs(Field.TIME, minutes.isNotBlank() || seconds.isNotBlank()) || time != null
    val paceOk: Boolean get() = goal != Goal.PACE || pace.isBlank() || paceS != null

    /** Meze cíle jsou nepovinné, ale musí být obě a různé; půlka cíle by se jinak tiše ztratila. */
    val goalOk: Boolean get() = goal == null || goal == Goal.PACE || (from.isBlank() && to.isBlank()) || limits() != null
    val ready: Boolean get() = distanceOk && timeOk && paceOk && goalOk

    /** Rozmezí, které ohlídají hodinky. */
    val paceRange: TargetSpec.Pace? get() = paceS?.let { p ->
        original?.takeIf { centre(it) == p && spread(it) == tolerance } ?: TargetSpec.Pace((p - tolerance).coerceAtLeast(PACES.first), (p + tolerance).coerceAtMost(PACES.last))
    }

    private fun needs(f: Field, filled: Boolean) = (f == Field.DISTANCE && end == End.DISTANCE) || (f == Field.TIME && end == End.TIME) || (linked && filled)

    fun distance(text: String, km: Boolean = inKm) = copy(distance = text, inKm = km).touched(Field.DISTANCE, text.isNotBlank())
    fun time(min: String, sec: String) = copy(minutes = min, seconds = sec).touched(Field.TIME, min.isNotBlank() || sec.isNotBlank())
    fun time(total: Int) = time("${total / S_PER_MIN}", "%02d".format(total % S_PER_MIN))
    fun pace(text: String) = copy(pace = text).touched(Field.PACE, text.isNotBlank())

    /** Jiná jednotka nemění vzdálenost, jen její zápis. */
    fun unit(km: Boolean): StepForm = if (km == inKm) this else copy(inKm = km, distance = meters?.let { text(it, km) } ?: distance)

    fun goal(g: Goal) = if (g == goal) this else copy(goal = g, from = "", to = "").recomputed()

    /** Přepnutí konce kroku: zadané hodnoty zůstanou, jen osamocená vzdálenost nebo čas uvolní místo té druhé. */
    fun end(e: End): StepForm {
        if (e == end) return this
        val alone = !linked || entered.none { it == Field.PACE } && entered.size < 2
        val next = copy(end = e)
        return when {
            e == End.DISTANCE && (alone || meters == null) -> next.dropped(Field.TIME, alone).let { d -> defaultMeters(kind).let { d.distance(text(it, it >= M_PER_KM), it >= M_PER_KM) } }
            e == End.TIME && (alone || time == null) -> next.dropped(Field.DISTANCE, alone).time(DEFAULT_S)
            else -> next
        }
    }

    private fun dropped(f: Field, really: Boolean) = if (!really) this else when (f) {
        Field.DISTANCE -> copy(distance = "", entered = entered - f)
        Field.TIME -> copy(minutes = "", seconds = "", entered = entered - f)
        Field.PACE -> this
    }

    private fun touched(f: Field, filled: Boolean): StepForm {
        val was = computed
        val next = copy(entered = (entered - f + listOfNotNull(f.takeIf { filled })).takeLast(2))
        // Dopočítaná hodnota bez podkladu nesmí zůstat stát jako zadaná.
        return (if (next.computed == null && was != null && was != f) next.cleared(was) else next).recomputed()
    }

    private fun cleared(f: Field) = when (f) {
        Field.DISTANCE -> copy(distance = "")
        Field.TIME -> copy(minutes = "", seconds = "")
        Field.PACE -> copy(pace = "")
    }

    private fun recomputed(): StepForm = computed?.let { counted(it) ?: cleared(it) } ?: this

    private fun counted(f: Field): StepForm? = when (f) {
        Field.DISTANCE -> both(time, paceS) { t, p -> (t * M_PER_KM / p / ROUND_M).roundToInt() * ROUND_M.toInt() }?.let { copy(distance = text(it, it >= M_PER_KM), inKm = it >= M_PER_KM) }
        Field.TIME -> both(meters, paceS) { m, p -> (m * p / M_PER_KM).roundToInt() }?.let { copy(minutes = "${it / S_PER_MIN}", seconds = "%02d".format(it % S_PER_MIN)) }
        Field.PACE -> both(time, meters) { t, m -> (t * M_PER_KM / m).roundToInt() }?.let { copy(pace = PaceInput.format(it)) }
    }

    private fun limits(): Pair<Int, Int>? {
        val a = from.trim().toIntOrNull(); val b = to.trim().toIntOrNull()
        return if (a == null || b == null || a == b) null else minOf(a, b) to maxOf(a, b)
    }

    fun build(): WorkoutNode.Step = WorkoutNode.Step(
        type,
        when (end) {
            End.DISTANCE -> DurationSpec.Distance(meters ?: 0)
            End.TIME -> DurationSpec.Time(time ?: 0)
            End.LAP -> DurationSpec.LapButton
        },
        (if (goal == Goal.PACE) paceRange else limits()?.let { (lo, hi) -> target(lo, hi) }) ?: TargetSpec.None,
    )

    private fun target(lo: Int, hi: Int): TargetSpec? = when (goal) {
        Goal.HEART -> TargetSpec.HeartRate(lo, hi)
        Goal.POWER -> TargetSpec.Power(lo, hi)
        Goal.CADENCE -> TargetSpec.Cadence(lo, hi)
        Goal.PACE, null -> null
    }

    companion object {
        const val TOLERANCE = 5
        private const val M_PER_KM = 1000.0
        private const val MAX_M = 500_000.0
        private const val MAX_S = 86_400L
        private const val S_PER_MIN = 60
        private const val ROUND_M = 10.0

        /** Kilometry na tři místa jsou celé metry. */
        internal const val PLACES_M = 3
        private const val DEFAULT_S = 300
        private const val POOL_START_M = 100
        private val PACES = 60..1800

        fun goals(kind: WorkoutKind?): List<Goal> = when (kind) {
            WorkoutKind.RUN -> listOf(Goal.PACE, Goal.HEART, Goal.CADENCE)
            WorkoutKind.RIDE -> listOf(Goal.POWER, Goal.HEART, Goal.CADENCE)
            // Plavání cíl nemá: tep hodinky v bazénu měří nespolehlivě a tempo na 100 m aplikace nezadává.
            WorkoutKind.SWIM -> emptyList()
            else -> listOf(Goal.HEART)
        }

        /** Vzdálenost má smysl jen tam, kde ji hodinky měří. */
        fun ends(kind: WorkoutKind?): List<End> =
            if (kind in setOf(WorkoutKind.RUN, WorkoutKind.RIDE, WorkoutKind.SWIM, WorkoutKind.OTHER)) End.entries else listOf(End.TIME, End.LAP)

        private fun defaultMeters(kind: WorkoutKind?) = if (kind == WorkoutKind.SWIM) POOL_START_M else M_PER_KM.toInt()

        /** Nový krok; [first] v prázdném tréninku je rozcvičení. */
        fun new(kind: WorkoutKind?, first: Boolean = false): StepForm {
            if (first && kind != WorkoutKind.SWIM) return StepForm(kind, StepType.WARMUP, End.TIME).time(if (kind?.hasExercises == true) DEFAULT_S else 2 * DEFAULT_S)
            val byDistance = kind == WorkoutKind.RUN || kind == WorkoutKind.SWIM
            return StepForm(kind, if (first) StepType.WARMUP else StepType.WORK, if (byDistance) End.TIME else End.LAP).end(if (byDistance) End.DISTANCE else End.TIME)
        }

        fun of(kind: WorkoutKind?, s: WorkoutNode.Step): StepForm {
            val blank = StepForm(kind, s.stepType, End.LAP)
            val ended = when (val d = s.duration) {
                is DurationSpec.Distance -> (d.meters >= M_PER_KM).let { km -> blank.copy(end = End.DISTANCE).distance(text(d.meters, km), km) }
                is DurationSpec.Time -> blank.copy(end = End.TIME).time(d.seconds)
                DurationSpec.LapButton -> blank
            }
            return when (val t = s.target) {
                TargetSpec.None -> ended
                is TargetSpec.Pace -> ended.copy(goal = Goal.PACE, tolerance = spread(t), original = t).pace(PaceInput.format(centre(t)))
                is TargetSpec.HeartRate -> ended.range(Goal.HEART, t.minBpm, t.maxBpm)
                is TargetSpec.Power -> ended.range(Goal.POWER, t.minW, t.maxW)
                is TargetSpec.Cadence -> ended.range(Goal.CADENCE, t.min, t.max)
            }
        }

        private fun StepForm.range(g: Goal, lo: Int, hi: Int) = copy(goal = g, from = "$lo", to = "$hi")
        private fun centre(t: TargetSpec.Pace) = (t.minSecPerKm + t.maxSecPerKm) / 2
        private fun spread(t: TargetSpec.Pace) = (t.maxSecPerKm - t.minSecPerKm + 1) / 2
        private fun both(a: Int?, b: Int?, count: (Int, Int) -> Int): Int? = if (a == null || b == null) null else count(a, b)
        private fun text(meters: Int, km: Boolean) = if (km) ExerciseForm.decimal(meters / M_PER_KM, PLACES_M) else "$meters"
    }
}
