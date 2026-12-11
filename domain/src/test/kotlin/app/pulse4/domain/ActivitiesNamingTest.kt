package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ActivitiesNamingTest {
    @Test
    fun everySportHasCzechName() {
        Sport.entries.forEach { assertTrue(it.czechName().isNotBlank(), "$it") }
        assertEquals("Běh", Sport.RUNNING.czechName())
        assertEquals("Ostatní aktivita", Sport.OTHER.czechName())
    }

    @Test
    fun specificExerciseNamesWinOverGenericOnes() {
        assertEquals("Šikmý bench press", formatGarminExerciseName(null, "INCLINE_BENCH_PRESS"))
        assertEquals("Hlavou dolů bench press", formatGarminExerciseName(null, "DECLINE_BENCH_PRESS"))
        assertEquals("Bench press", formatGarminExerciseName("BENCH_PRESS", null))
        assertEquals("Zakopávání", formatGarminExerciseName(null, "LEG_CURL"))
        assertEquals("Bicepsový zdvih", formatGarminExerciseName(null, "DUMBBELL_BICEP_CURL"))
        assertEquals("Čelní dřep", formatGarminExerciseName(null, "FRONT_SQUAT"))
        assertEquals("Dřep", formatGarminExerciseName(null, "BACK_SQUAT"))
        assertEquals("Rumunský mrtvý tah", formatGarminExerciseName(null, "ROMANIAN_DEADLIFT"))
        assertEquals("Shyby podhmatem", formatGarminExerciseName(null, "CHIN_UP"))
        assertEquals("Přítahy v předklonu", formatGarminExerciseName(null, "BENT_OVER_ROW"))
    }

    @Test
    fun nameFallsBackToCategoryThenToReadableRaw() {
        assertEquals("Cvik", formatGarminExerciseName(null, null))
        assertEquals("Cvik", formatGarminExerciseName(" ", ""))
        assertEquals("Plank", formatGarminExerciseName("PLANK", " "))
        assertEquals("Farmers walk", formatGarminExerciseName(null, "FARMERS_WALK"))
        assertEquals("Dřep", formatGarminExerciseName(null, "goblet squat"))
    }
}
