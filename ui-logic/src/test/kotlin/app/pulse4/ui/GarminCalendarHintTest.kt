package app.pulse4.ui

import app.pulse4.training.ExportRecord
import app.pulse4.training.ExportStep
import app.pulse4.training.StepState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminCalendarHintTest {
    private val scheduled = ExportRecord("e1", "p1", 1, "sw1", "2026-12-20", garminWorkoutId = "gw1", garminCalendarId = "cal1")

    @Test
    fun `workout moved in the plan after the export asks for a new export and names the Garmin day`() {
        assertEquals(GarminCalendarHint.MovedSinceExport("2026-12-20"), GarminCalendarHint.of(scheduled, "2026-12-22"))
    }

    @Test
    fun `old days left in the calendar are listed in order without the current day`() {
        val rec = scheduled.copy(date = "2026-12-22", staleDates = listOf("2026-12-21", "2026-12-20", "2026-12-22"))
        assertEquals(GarminCalendarHint.LeftOnOldDays(listOf("2026-12-20", "2026-12-21")), GarminCalendarHint.of(rec, "2026-12-22"))
    }

    @Test
    fun `nothing to say without an export, before scheduling or when plan and calendar agree`() {
        assertNull(GarminCalendarHint.of(null, "2026-12-22"))
        assertNull(GarminCalendarHint.of(scheduled.copy(garminCalendarId = null), "2026-12-22"))
        assertNull(GarminCalendarHint.of(scheduled, "2026-12-20"))
    }

    @Test
    fun `workout moved after an uncertain scheduling still asks for a new export`() {
        // Plánování skončilo timeoutem: ID položky neznáme, ale na starém dni v kalendáři být může.
        val unsure = scheduled.copy(garminCalendarId = null, steps = scheduled.steps + (ExportStep.SCHEDULE to StepState.UNCERTAIN))
        assertEquals(GarminCalendarHint.MovedSinceExport("2026-12-20"), GarminCalendarHint.of(unsure, "2026-12-22"))
        assertNull(GarminCalendarHint.of(unsure, "2026-12-20"), "na stejném dni není co hlásit")
    }
}
