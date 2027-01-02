package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.Issue
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.training.WorkoutValidator
import java.util.UUID

/** Tempo, které člověk zadal, a odchylka, do které se hodinky neozvou. */
internal val TargetSpec.Pace.centre: Int get() = (minSecPerKm + maxSecPerKm) / 2
internal val TargetSpec.Pace.spread: Int get() = (maxSecPerKm - minSecPerKm + 1) / 2

object WorkoutText {
    /** Širší rozmezí už není jedno tempo a ukazuje se celé. */
    private const val ONE_PACE_S = 15
    private const val SPRINT_S = 60

    private const val S_PER_MIN = 60
    private const val M_PER_KM = 1000.0

    fun duration(d: DurationSpec) = when (d) {
        is DurationSpec.Time -> when {
            d.seconds < S_PER_MIN -> "${d.seconds} s"
            d.seconds % S_PER_MIN == 0 -> "${d.seconds / S_PER_MIN} min"
            else -> "${d.seconds / S_PER_MIN}:%02d min".format(d.seconds % S_PER_MIN)
        }
        is DurationSpec.Distance -> if (d.meters < M_PER_KM) "${d.meters} m" else "${ExerciseForm.decimal(d.meters / M_PER_KM, StepForm.PLACES_M)} km"
        DurationSpec.LapButton -> tr("do stisknutí tlačítka Lap", "until you press Lap")
    }

    fun target(t: TargetSpec) = when (t) {
        TargetSpec.None -> ""
        is TargetSpec.Pace -> " @ ${if (t.spread <= ONE_PACE_S) PaceInput.format(t.centre) else "${PaceInput.format(t.minSecPerKm)}–${PaceInput.format(t.maxSecPerKm)}"} /km"
        is TargetSpec.HeartRate -> " @ ♥ ${t.minBpm}–${t.maxBpm}"
        is TargetSpec.Power -> " @ ${t.minW}–${t.maxW} W"
        is TargetSpec.Cadence -> " @ ${t.min}–${t.max} rpm"
    }

    fun step(s: WorkoutNode.Step): String {
        val e = s.exercise ?: return "${stepType(s.stepType)} · ${duration(s.duration)}${target(s.target)}"
        val weight = e.weightG?.let { " · ${ExerciseForm.kilograms(it)} kg" }.orEmpty()
        return "${ExerciseCatalog.title(e)} · ${e.reps?.let { "$it×" } ?: duration(s.duration)}$weight${target(s.target)}"
    }

    fun describe(n: WorkoutNode): String = when (n) {
        is WorkoutNode.Step -> step(n)
        is WorkoutNode.Repeat -> "${n.count}× [ " + n.steps.joinToString(" → ") { step(it) } + " ]"
    }

    /** Co krok obnáší, bez druhu kroku nebo názvu cviku; ty jsou v editoru nadpisem. */
    fun detail(s: WorkoutNode.Step): String = step(s).substringAfter(" · ").replace(" @ ", " · ")

    /** Jak rychle běžet krok bez cíle: „volně, asi 9:20 /km“; `null` u úseků a jiných sportů. */
    fun easy(kind: WorkoutKind?, s: WorkoutNode.Step, easyS: Int?): String? =
        if (kind != WorkoutKind.RUN || s.target != TargetSpec.None || s.stepType in setOf(StepType.WORK, StepType.REST)) null
        else tr("volně", "easy") + easyS?.let { tr(", asi ", ", about ") + PaceInput.format(it) + " /km" }.orEmpty()

    /** Běžeckému úseku chybí tempo; krátké sprinty se běží naplno a tempo nepotřebují. */
    fun lacksPace(kind: WorkoutKind?, s: WorkoutNode.Step): Boolean =
        kind == WorkoutKind.RUN && s.stepType == StepType.WORK && s.target == TargetSpec.None && (s.duration as? DurationSpec.Time)?.let { it.seconds >= SPRINT_S } != false

    fun title(s: WorkoutNode.Step): String = s.exercise?.let(ExerciseCatalog::title) ?: stepType(s.stepType).replaceFirstChar(Char::uppercase)

    /** „3 série · 10× · 40 kg · pauza 1:30 min“ pro blok s jediným cvikem. */
    fun sets(r: WorkoutNode.Repeat): String =
        listOfNotNull(repeats(r), detail(r.steps[0]), r.steps.getOrNull(1)?.let { tr("pauza ", "rest ") + duration(it.duration) }).joinToString(" · ")

    /** Nadpis opakovaného bloku: „4 série“ jednoho cviku, „4 kola“ více cviků, u intervalů „4× opakovat“. */
    fun repeats(r: WorkoutNode.Repeat): String = when (r.steps.count { it.exercise != null }) {
        0 -> tr("${r.count}× opakovat", "Repeat ${r.count}×")
        1 -> CzechPlural.count(r.count.toLong(), "série", "série", "sérií", "set", "sets")
        else -> CzechPlural.count(r.count.toLong(), "kolo", "kola", "kol", "round", "rounds")
    }

    fun stepType(t: StepType) = when (t) {
        StepType.WARMUP -> tr("rozcvičení", "warm-up"); StepType.WORK -> tr("úsek", "work"); StepType.RECOVERY -> tr("zotavení", "recovery"); StepType.REST -> tr("odpočinek", "rest"); StepType.COOLDOWN -> tr("závěr", "cool-down")
    }
}

/** Místo v tréninku: uzel, nebo krok [child] uvnitř opakovaného bloku. */
data class NodePath(val node: Int, val child: Int? = null)

/** Neměnný stav editoru. Změna druhu vymaže kroky (cíle i cviky se mezi druhy liší). */
@Suppress("TooManyFunctions") // každá úprava tréninku je jedna krátká neměnná funkce
data class WorkoutDraft(val workout: Workout) {
    val issues: List<Issue> get() = WorkoutValidator.validate(workout)
    val valid get() = issues.isEmpty()

    fun rename(name: String) = copy(workout = workout.copy(name = name))

    /** Jiný druh tréninku začíná prázdný a s vlastním názvem; „4×1 km“ by u posilování mátlo. */
    fun kind(k: WorkoutKind) = if (k == workout.kind) this else empty(k)
    private fun nodes(change: (List<WorkoutNode>) -> List<WorkoutNode>) = copy(workout = workout.copy(nodes = change(workout.nodes)))

    /** Změní kroky bloku; blok, ze kterého zmizel poslední krok, zmizí s ním. */
    private fun block(i: Int, change: (List<WorkoutNode.Step>) -> List<WorkoutNode.Step>) = nodes { all ->
        all.mapIndexedNotNull { k, n -> if (k == i && n is WorkoutNode.Repeat) change(n.steps).takeIf { it.isNotEmpty() }?.let { n.copy(steps = it) } else n }
    }

    fun add(n: WorkoutNode) = nodes { it + n }
    fun addTo(block: Int, s: WorkoutNode.Step) = block(block) { it + s }

    fun at(p: NodePath): WorkoutNode? = workout.nodes.getOrNull(p.node).let { n -> if (p.child == null) n else (n as? WorkoutNode.Repeat)?.steps?.getOrNull(p.child) }

    /** Uloží upravený uzel na místo [p]; uvnitř bloku může být jen krok. */
    fun set(p: NodePath, n: WorkoutNode) = when {
        at(p) == null -> this
        p.child == null -> nodes { all -> all.mapIndexed { k, old -> if (k == p.node) n else old } }
        n is WorkoutNode.Step -> block(p.node) { steps -> steps.mapIndexed { k, old -> if (k == p.child) n else old } }
        else -> this
    }

    fun remove(p: NodePath) = if (p.child == null) nodes { it.without(p.node) } else block(p.node) { it.without(p.child) }
    fun move(p: NodePath, delta: Int) = if (p.child == null) nodes { it.moved(p.node, delta) } else block(p.node) { it.moved(p.child, delta) }

    /** Kopie hned za původním uzlem. */
    fun duplicate(p: NodePath) = if (p.child == null) nodes { it.doubled(p.node) } else block(p.node) { it.doubled(p.child) }

    /** Počet opakování bloku; méně než dvě by nebyl blok. */
    fun repeats(i: Int, count: Int) = nodes { all -> all.mapIndexed { k, n -> if (k == i && n is WorkoutNode.Repeat) n.copy(count = count.coerceIn(REPEATS)) else n } }

    /** Ze samostatného kroku udělá blok, do kterého jde přidat další. */
    fun wrap(i: Int) = nodes { all -> all.mapIndexed { k, n -> if (k == i && n is WorkoutNode.Step) WorkoutNode.Repeat(START_REPEATS, listOf(n)) else n } }

    /** Obvyklý blok: rychlý úsek a volno, čtyřikrát; hodnoty si člověk upraví klepnutím. */
    fun addInterval(): WorkoutDraft {
        val work = StepForm.new(workout.kind).build()
        val easy = if (workout.kind == WorkoutKind.RUN || workout.kind == WorkoutKind.RIDE) StepType.RECOVERY else StepType.REST
        return add(WorkoutNode.Repeat(START_REPEATS, listOf(work, WorkoutNode.Step(easy, DurationSpec.Time(if (workout.kind == WorkoutKind.SWIM) SWIM_REST_S else REST_S)))))
    }

    companion object {
        val REPEATS = 2..99
        private const val START_REPEATS = 4
        private const val REST_S = 120
        private const val SWIM_REST_S = 20

        private fun <T> List<T>.without(i: Int) = filterIndexed { k, _ -> k != i }
        private fun <T> List<T>.doubled(i: Int) = flatMapIndexed { k, x -> if (k == i) listOf(x, x) else listOf(x) }
        private fun <T> List<T>.moved(i: Int, delta: Int): List<T> =
            if (i !in indices || i + delta !in indices) this else toMutableList().apply { add(i + delta, removeAt(i)) }

        fun empty(kind: WorkoutKind = WorkoutKind.RUN) =
            WorkoutDraft(Workout(UUID.randomUUID().toString(), kind.newWorkoutName(), kind.sport, emptyList(), "", kind.style, kind.usualWatch))
    }
}
