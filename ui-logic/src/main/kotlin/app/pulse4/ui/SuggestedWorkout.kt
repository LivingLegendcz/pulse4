package app.pulse4.ui

import app.pulse4.analytics.BodyPart
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.RunKind
import app.pulse4.analytics.StrengthFocus
import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingLevel
import app.pulse4.analytics.TrainingOption
import app.pulse4.domain.StrengthSet
import app.pulse4.domain.Tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode

/** Návrh z karty „Dnešní trénink“ jako rozepsaný trénink: do editoru v Trénincích, nebo rovnou do hodinek. */
object SuggestedWorkout {
    private const val EDGE_S = 300
    private const val S_PER_MIN = 60
    internal const val REGULAR_SETS = 2
    private const val LIGHT_SWIM_LENGTHS = 4
    private val LIGHT_SWIM = Tr("Volné plavání 4×50 m", "Easy swim 4×50 m")
    internal val WALK = Tr("Chůze volným tempem", "Easy walk")
    private val EASY_CARDIO = Tr("Klidné kardio", "Easy cardio")
    private val LONG_RUN = Tr("Dlouhý běh", "Long run")

    /** Kdy stačí hotová předvolba. */
    private val PRESETS = mapOf(
        (TrainingChoice.RIDE to TrainingLevel.HARD) to WorkoutPreset.SWEETSPOT_RIDE,
        (TrainingChoice.CARDIO to TrainingLevel.REGULAR) to WorkoutPreset.CARDIO_CIRCUIT,
        (TrainingChoice.CARDIO to TrainingLevel.HARD) to WorkoutPreset.HIIT_40_20,
        (TrainingChoice.SWIM to TrainingLevel.REGULAR) to WorkoutPreset.SWIM_INTERVALS,
        (TrainingChoice.SWIM to TrainingLevel.HARD) to WorkoutPreset.SWIM_INTERVALS,
    )

    /** Souvislý pohyb: druh a název v lehký a v běžný den. Chůzi jako trénink Garmin nemá, uloží se jako jiný druh. */
    private val STEADY = mapOf(
        TrainingChoice.RUN to Triple(WorkoutKind.RUN, Tr("Volný běh", "Easy run"), Tr("Běh v obvyklé délce", "Usual run")),
        TrainingChoice.RIDE to Triple(WorkoutKind.RIDE, Tr("Volná jízda", "Easy ride"), Tr("Jízda v obvyklé délce", "Usual ride")),
        TrainingChoice.CARDIO to Triple(WorkoutKind.CARDIO, EASY_CARDIO, EASY_CARDIO),
        TrainingChoice.WALK to Triple(WorkoutKind.OTHER, WALK, WALK),
    )
    /**
     * Vybraný návrh jako trénink; `null`, když není co připravit: hotovo, trénink už v plánu, dnes neposilovat, nebo
     * na náročnější běh nestačí nejdelší běh.
     */
    fun of(advice: DailyTraining.Result.Advice, option: TrainingOption, t: AthleteThresholds): WorkoutDraft? =
        if (advice.doneToday || advice.planned != null) null else of(option, t)

    fun of(o: TrainingOption, t: AthleteThresholds): WorkoutDraft? {
        val preset = PRESETS[o.choice to o.level]
        return when {
            o.choice == TrainingChoice.REST || o.planned?.kind == RunKind.RACE -> null
            o.planned?.meters != null -> fromPlan(o)
            o.choice == TrainingChoice.STRENGTH -> strength(o, t)
            o.choice == TrainingChoice.MOBILITY -> WorkoutPreset.MOBILITY_SHORT.build(t)
            preset != null -> preset.build(t)
            o.choice == TrainingChoice.SWIM -> WorkoutPreset.SWIM_INTERVALS.build(t).repeated(LIGHT_SWIM_LENGTHS).rename(LIGHT_SWIM())
            o.choice == TrainingChoice.RUN && o.level == TrainingLevel.HARD -> HarderRun.of(o, t)
            else -> STEADY[o.choice]?.let { (kind, easy, usual) -> steady(o, kind, if (o.level == TrainingLevel.LIGHT) easy else usual) }
        }
    }

    /** Souvislý pohyb s pozvolným začátkem a koncem; chůze je celá stejná, ta je nepotřebuje. */
    private fun steady(o: TrainingOption, kind: WorkoutKind, name: Tr): WorkoutDraft? {
        val s = (o.minutes ?: return null) * S_PER_MIN
        val parts = if (o.choice == TrainingChoice.WALK) listOf(StepType.WORK to s)
        else listOf(StepType.WARMUP to EDGE_S, StepType.WORK to s - 2 * EDGE_S, StepType.COOLDOWN to EDGE_S)
        return parts.fold(WorkoutDraft.empty(kind).rename(name())) { d, (type, seconds) ->
            d.add(WorkoutNode.Step(type, DurationSpec.Time(seconds), if (type == StepType.WORK) easyTarget(o) else TargetSpec.None))
        }
    }

    /** Běh z plánu k cíli má přesnou vzdálenost; celý se běží stejně volně, rozklusání zvlášť nepotřebuje. */
    private fun fromPlan(o: TrainingOption): WorkoutDraft? = o.planned?.let { run ->
        val name = if (run.kind == RunKind.LONG) LONG_RUN else STEADY.getValue(TrainingChoice.RUN).second
        WorkoutDraft.empty(WorkoutKind.RUN).rename(name()).add(WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(run.meters ?: return null), easyTarget(o)))
    }

    /**
     * V náročnější den tři série od cviku, jindy dvě. Dospělý, který dlouho neposiloval, začne s vlastní vahou, nebo
     * s lehčími ze svých závaží; po delší pauze a u dětí zůstává jen vlastní váha.
     */
    private fun strength(o: TrainingOption, t: AthleteThresholds): WorkoutDraft? {
        val starting = o.why == TrainingOption.Why.NewToYou && t.equipment.run { limited && !empty }
        val preset = if (starting) WorkoutPreset.STRENGTH_FULL else when (o.focus) {
            StrengthFocus.FULL -> WorkoutPreset.STRENGTH_FULL
            StrengthFocus.BODYWEIGHT -> WorkoutPreset.STRENGTH_HOME
            StrengthFocus.UPPER -> WorkoutPreset.STRENGTH_UPPER
            StrengthFocus.LEGS -> WorkoutPreset.STRENGTH_LEGS
            null -> return null
        }
        return preset.build(t, easier = starting).let { if (o.level == TrainingLevel.HARD && !starting) it else it.repeated(REGULAR_SETS) }
    }

    private fun WorkoutDraft.repeated(count: Int) =
        copy(workout = workout.copy(nodes = workout.nodes.map { if (it is WorkoutNode.Repeat) it.copy(count = count) else it }))

    /** Stejné rozmezí, jaké ukazuje karta: tempo u běhu, jinak tep; bez vlastních dat trénink cíl nemá. */
    private fun easyTarget(o: TrainingOption): TargetSpec {
        val g = o.guide
        val (fast, slow) = g?.paceFast to g?.paceSlow
        val (low, high) = g?.hrLow to g?.hrHigh
        return when {
            fast != null && slow != null && fast < slow -> TargetSpec.Pace(fast, slow)
            low != null && high != null && low < high -> TargetSpec.HeartRate(low, high)
            else -> TargetSpec.None
        }
    }
}

/** Co z hotového nebo naplánovaného tréninku plyne pro další návrh. */
object WorkoutTraits {
    private val WHOLE_BODY = setOf("DEADLIFT", "OLYMPIC_LIFT", "TOTAL_BODY", "SANDBAG", "SLED", "SLEDGE_HAMMER", "TIRE")
    private val UPPER = setOf(ExerciseGroup.CHEST, ExerciseGroup.BACK, ExerciseGroup.SHOULDERS, ExerciseGroup.ARMS)

    /**
     * Je trénink z plánu náročný? Intervaly, posilování s víc než dvěma sériemi, nebo svižný úsek s cílem běhu v tempu;
     * volný běh se zadaným tempem, kruh, plavání, jóga, pilates a mobilita ne.
     */
    fun isDemanding(w: Workout): Boolean = when (w.kind) {
        WorkoutKind.CARDIO, WorkoutKind.SWIM, WorkoutKind.YOGA, WorkoutKind.PILATES, WorkoutKind.MOBILITY -> false
        WorkoutKind.STRENGTH -> w.nodes.any { it is WorkoutNode.Repeat && it.count > SuggestedWorkout.REGULAR_SETS }
        else -> w.nodes.any { it is WorkoutNode.Repeat } || isTempo(w)
    }

    /** Chůze a protažení nevadí ani v den volna. */
    fun isGentle(w: Workout): Boolean = w.kind == WorkoutKind.MOBILITY || w.name == SuggestedWorkout.WALK()

    private fun isTempo(w: Workout): Boolean = HarderRun.TEMPO_MIN.any { w.name == WorkoutPreset.TEMPO_RUN.workoutName.replace("${HarderRun.TEMPO_MIN.first()}", "$it") }

    /** Cviky, které se v posilování sečtou k horní polovině těla a k nohám; co poznat nejde, bere se jako celé tělo. */
    fun trained(sets: List<StrengthSet>): Set<BodyPart>? {
        val parts = sets.filter { it.isActive }.map { part(it) }
        return if (parts.isEmpty() || null in parts) null else parts.filterNotNull().flatten().toSet().ifEmpty { null }
    }

    private fun part(s: StrengthSet): List<BodyPart>? {
        val category = s.exerciseCategory?.uppercase()
        val group = ExerciseCatalog.entries.let { all -> all.firstOrNull { it.category == category && it.name == s.exerciseName?.uppercase() } ?: all.firstOrNull { it.category == category } }?.group
        return when {
            group == null || category in WHOLE_BODY -> null
            group == ExerciseGroup.LEGS -> listOf(BodyPart.LEGS)
            group in UPPER -> listOf(BodyPart.UPPER)
            group == ExerciseGroup.CARDIO -> null
            else -> emptyList()
        }
    }
}
