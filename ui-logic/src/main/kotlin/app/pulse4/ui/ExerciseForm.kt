package app.pulse4.ui

import app.pulse4.domain.AppLanguage
import app.pulse4.domain.tr
import app.pulse4.training.DurationSpec
import app.pulse4.training.Exercise
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import kotlin.math.roundToInt

/**
 * Formulář jednoho cviku. [amount] jsou opakování, nebo sekundy, když je cvik na čas ([timed]). Cvik uvnitř bloku
 * s dalšími cviky ([inBlock]) série a pauzu nemá, ty patří bloku. Hodnoty jsou texty z polí; neúplný formulář
 * [ready] nepustí, takže se nic tiše nezahodí.
 */
data class ExerciseForm(
    val category: String,
    val name: String,
    val timed: Boolean,
    val amount: String,
    val weight: String = "",
    val sets: String = "3",
    val rest: String = "90",
    val inBlock: Boolean = false,
) {
    val title: String get() = ExerciseCatalog.title(Exercise(category, name))
    val amountOk: Boolean get() = amount.toIntOrNull() in (if (timed) 1..MAX_TIME_S else Exercise.REPS)
    val weightOk: Boolean get() = weight.isBlank() || grams(weight) != null
    val setsOk: Boolean get() = sets.toIntOrNull() in 1..MAX_SETS
    val single: Boolean get() = inBlock || sets.toIntOrNull() == 1

    /** Prázdná pauza je žádná. */
    val restOk: Boolean get() = single || rest.isBlank() || rest.toIntOrNull() in 0..MAX_TIME_S
    val ready: Boolean get() = amountOk && weightOk && restOk && (inBlock || setsOk)

    /** Přepnutí mezi opakováním a časem; číslo jednoho by jako druhé nedávalo smysl. */
    fun timed(on: Boolean) = if (on == timed) this else copy(timed = on, amount = if (on) DEFAULT_TIME else DEFAULT_REPS)

    fun step() = WorkoutNode.Step(
        StepType.WORK,
        if (timed) DurationSpec.Time(amount.toInt()) else DurationSpec.LapButton,
        exercise = Exercise(category, name, amount.toInt().takeUnless { timed }, grams(weight)),
    )

    /** Uzel tréninku: série s pauzou, nebo při jedné sérii samotný krok. */
    fun build(): WorkoutNode = if (single) step() else WorkoutNode.Repeat(
        sets.toInt(),
        listOfNotNull(step(), rest.toIntOrNull()?.takeIf { it > 0 }?.let { WorkoutNode.Step(StepType.REST, DurationSpec.Time(it)) }),
    )

    companion object {
        private const val MAX_SETS = 99
        private const val MAX_TIME_S = 3600
        private const val G_PER_STEP = 10
        private const val STEPS_PER_KG = 100
        private const val MAX_KG_STEPS = 1e6
        private const val DEFAULT_TIME = "40"
        private const val DEFAULT_REPS = "10"

        /** Shyb zvládne deset opakování jen málokdo. */
        private const val PULL_UP_REPS = "5"

        /**
         * Nový cvik; výdrže a protažení jsou na čas a u jógy a mobility stačí jednou. Kdo má zadaná vlastní závaží
         * ([own]), dostane rovnou jedno z nich.
         */
        fun new(entry: ExerciseCatalog.Entry, own: Equipment = Equipment(), easier: Boolean = false): ExerciseForm {
            val timed = entry.group in listOf(ExerciseGroup.MOBILITY, ExerciseGroup.PILATES, ExerciseGroup.CARDIO) || "PLANK" in entry.name || "HOLD" in entry.name || "WALL_SQUAT" in entry.name
            val once = entry.group == ExerciseGroup.MOBILITY
            val reps = if (own.limited && Gear.BAR in ExerciseNeed.of(entry).gear) PULL_UP_REPS else DEFAULT_REPS
            return ExerciseForm(entry.category, entry.name, timed, if (timed) DEFAULT_TIME else reps, own.startWeight(entry, easier)?.let(::kilograms).orEmpty(), sets = if (once) "1" else "3")
        }

        /** Cvik z dřívějšího tréninku s opakováními a váhou, které člověk naposledy zadal. */
        fun reused(s: WorkoutNode.Step): ExerciseForm? = of(s)?.let { it.copy(sets = ExerciseCatalog.find(s.exercise!!)?.let { e -> new(e) }?.sets ?: "3") }

        /** Číslo z pole posunuté o [delta]; pod nulu nejde a prázdné pole začíná od nuly. */
        fun stepped(text: String, delta: Double): String =
            ((text.trim().replace(',', '.').toDoubleOrNull() ?: 0.0) + delta).coerceAtLeast(0.0).let { if (it == 0.0) "" else decimal(it, 2) }

        /** Váha v gramech po desítkách; čte čárku i tečku. */
        fun grams(text: String): Int? =
            text.trim().replace(',', '.').toDoubleOrNull()?.let { (it * STEPS_PER_KG).coerceIn(0.0, MAX_KG_STEPS).roundToInt() * G_PER_STEP }?.takeIf { it in Exercise.WEIGHT_G }

        /** `40`, `12,5`; bez jednotky a s čárkou podle jazyka. */
        fun kilograms(grams: Int): String = decimal(grams / Exercise.G_PER_KG, 2)

        /** Formulář pro uzel, který z něj mohl vzniknout; `null` u kroku bez cviku a u bloku s více cviky. */
        fun of(node: WorkoutNode, inBlock: Boolean = false): ExerciseForm? {
            val steps = if (node is WorkoutNode.Repeat) node.steps else listOf(node as WorkoutNode.Step)
            val s = steps.firstOrNull()
            val e = s?.exercise ?: return null
            val form = ExerciseForm(
                e.category, e.name, e.reps == null, (e.reps ?: (s.duration as? DurationSpec.Time)?.seconds)?.toString().orEmpty(), e.weightG?.let(::kilograms).orEmpty(),
                sets = "${(node as? WorkoutNode.Repeat)?.count ?: 1}",
                rest = if (node is WorkoutNode.Repeat) (steps.getOrNull(1)?.duration as? DurationSpec.Time)?.seconds?.toString().orEmpty() else "90",
                inBlock = inBlock,
            )
            return form.takeIf { it.ready && it.build() == node }
        }

        internal fun decimal(value: Double, places: Int): String =
            "%.${places}f".format(AppLanguage.locale, value).let { if (places > 0) it.trimEnd('0').trimEnd(',', '.') else it }
    }
}

/** Název druhu tréninku; trénink sportu, který Garmin nemá, je „Jiný“. */
fun Workout.kindTitle(): String = (kind ?: WorkoutKind.OTHER).title

/** Druh tréninku, a když se má v hodinkách spustit jako jiná aktivita, tak i ta. */
fun Workout.sentKindTitle(): String = watchKind?.takeIf { it != kind }?.let { tr("${kindTitle()} (v hodinkách ${it.title})", "${kindTitle()} (on the watch: ${it.title})") } ?: kindTitle()

/** Výchozí název prázdného tréninku daného druhu. */
fun WorkoutKind.newWorkoutName(): String = tr("$title: nový trénink", "$title: new workout")

/** Naposledy použité cviky i s opakováními a váhou, od nejnovějšího tréninku; každý jen jednou. */
fun recentExercises(newestFirst: List<Workout>): List<WorkoutNode.Step> =
    newestFirst.flatMap { it.steps() }.filter { it.exercise != null }.distinctBy { it.exercise?.category to it.exercise?.name }.take(RECENT)

internal fun Workout.steps(): List<WorkoutNode.Step> = nodes.flatMap { if (it is WorkoutNode.Repeat) it.steps else listOf(it as WorkoutNode.Step) }

/** Cviky v pořadí tréninku, každý jednou. */
fun Workout.exercises(): List<Exercise> = steps().mapNotNull { it.exercise }.distinctBy { it.category to it.name }

private const val RECENT = 8
