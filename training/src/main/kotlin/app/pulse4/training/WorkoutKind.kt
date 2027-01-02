@file:Suppress("MagicNumber") // čísla sportů jsou daná Garmin Connect a formátem FIT

package app.pulse4.training

import app.pulse4.domain.Sport
import app.pulse4.domain.Tr
import kotlinx.serialization.Serializable

/** Upřesnění sportu [Sport.OTHER]. Je zvlášť, protože starší verze aplikace by neznámý sport v plánu nepřečetla. */
@Serializable
enum class WorkoutStyle { CARDIO, HIIT, YOGA, PILATES, MOBILITY }

/**
 * Druhy tréninku, které Garmin Connect umí uložit a naplánovat. Chůzi a turistiku mezi nimi nemá, pro ně je [OTHER].
 *
 * [garmin] je typ sportu služby `workout-service`, [fitSport] a [fitSubSport] totéž v souboru pro hodinky.
 */
enum class WorkoutKind(
    val sport: Sport,
    val style: WorkoutStyle?,
    private val label: Tr,
    internal val garmin: GarminWorkoutCodes.Coded,
    internal val fitSport: Int,
    internal val fitSubSport: Int,
) {
    RUN(Sport.RUNNING, null, Tr("Běh", "Running"), GarminWorkoutCodes.Coded(1, "running", 1), 1, 0),
    RIDE(Sport.CYCLING, null, Tr("Kolo", "Cycling"), GarminWorkoutCodes.Coded(2, "cycling", 2), 2, 0),
    STRENGTH(Sport.STRENGTH, null, Tr("Síla", "Strength"), GarminWorkoutCodes.Coded(5, "strength_training", 5), 10, 20),
    CARDIO(Sport.OTHER, WorkoutStyle.CARDIO, Tr("Kardio", "Cardio"), GarminWorkoutCodes.Coded(6, "cardio_training", 6), 10, 26),
    HIIT(Sport.OTHER, WorkoutStyle.HIIT, Tr("HIIT"), GarminWorkoutCodes.Coded(9, "hiit", 9), 62, 70),
    SWIM(Sport.SWIMMING, null, Tr("Plavání", "Swimming"), GarminWorkoutCodes.Coded(4, "swimming", 3), 5, 17),
    YOGA(Sport.OTHER, WorkoutStyle.YOGA, Tr("Jóga", "Yoga"), GarminWorkoutCodes.Coded(7, "yoga", 7), 10, 43),
    PILATES(Sport.OTHER, WorkoutStyle.PILATES, Tr("Pilates"), GarminWorkoutCodes.Coded(8, "pilates", 8), 10, 44),
    MOBILITY(Sport.OTHER, WorkoutStyle.MOBILITY, Tr("Mobilita", "Mobility"), GarminWorkoutCodes.Coded(11, "mobility", 11), 86, 0),
    OTHER(Sport.OTHER, null, Tr("Jiný", "Other"), GarminWorkoutCodes.Coded(3, "other", 3), 0, 0),
    ;

    val title: String get() = label()

    /** Trénink se skládá z cviků (série, opakování, váha), ne jen z úseků na čas nebo vzdálenost. */
    val hasExercises: Boolean get() = this == STRENGTH || style != null

    /**
     * Aktivity v hodinkách, ve kterých jde trénink spustit; první je jeho vlastní. Hodinky trénink nabídnou jen u aktivity
     * stejného druhu. Mobilitu mají jen novější modely, jógu i starší.
     */
    val watchKinds: List<WorkoutKind> get() = when (this) {
        STRENGTH, CARDIO, HIIT -> listOf(this) + (listOf(STRENGTH, CARDIO, HIIT) - this)
        YOGA, PILATES -> listOf(this, CARDIO)
        MOBILITY -> listOf(this, YOGA, CARDIO)
        else -> listOf(this)
    }

    /** Kam jde nový trénink, dokud si uživatel nevybere; `null` je jeho vlastní aktivita. */
    val usualWatch: WorkoutKind? get() = YOGA.takeIf { this == MOBILITY }

    companion object {
        /** `null` pro sport, který jako trénink Garmin nemá (chůze, turistika). */
        fun of(w: Workout): WorkoutKind? = entries.firstOrNull { it.sport == w.sport && it.style == w.style }
        internal fun ofGarmin(key: String?): WorkoutKind? = entries.firstOrNull { it.garmin.key == key }
    }
}
