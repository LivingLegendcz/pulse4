package app.pulse4.ui

import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.domain.Sport
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkoutPresetsTest {
    private val known = AthleteThresholds(AthleteThresholds.Value(300, null), AthleteThresholds.Value(200, 5))

    @Test
    fun targetsFollowTheAthlete() {
        assertEquals(TargetSpec.Pace(291, 306), WorkoutPreset.THRESHOLD_RUN.target(known))
        assertEquals(TargetSpec.Pace(268, 283), WorkoutPreset.VO2MAX_RUN.target(known))
        assertEquals(TargetSpec.Power(176, 188), WorkoutPreset.SWEETSPOT_RIDE.target(known))
        assertEquals(TargetSpec.None, WorkoutPreset.EASY_RUN.target(known))
    }

    @Test
    fun withoutThresholdsNoPresetInventsATarget() {
        WorkoutPreset.entries.forEach { assertEquals(TargetSpec.None, it.target(AthleteThresholds.NONE), it.name) }
    }

    @Test
    fun everyPresetIsValidAtTheLimits() {
        val cases = listOf(AthleteThresholds.NONE, known) + listOf(
            PaceInput.PACE_RANGE.first to PaceInput.FTP_RANGE.first,
            PaceInput.PACE_RANGE.last to PaceInput.FTP_RANGE.last,
        ).map { (p, w) -> AthleteThresholds(AthleteThresholds.Value(p, null), AthleteThresholds.Value(w, null)) }
        for (t in cases) for (p in WorkoutPreset.entries) {
            val issues = WorkoutValidator.validate(p.build(t).workout)
            assertTrue(issues.isEmpty(), "$p $t: $issues")
        }
    }

    @Test
    fun manualValueWinsOverEstimate() {
        val runs = List(3) { ThresholdEstimate.Session(Sport.RUNNING, 1_000, 12_000.0, 3600.0, null) }
        assertEquals(AthleteThresholds.Value(300, 3), AthleteThresholds.of(null, null, runs, 2_000).pace)
        assertEquals(AthleteThresholds.Value(250, null), AthleteThresholds.of(250, null, runs, 2_000).pace)
    }

    @Test
    fun untouchedPresetIsRetargetedAndEditedOneIsKept() {
        val draft = WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE)
        val updated = WorkoutPreset.retarget(draft, AthleteThresholds.NONE, known)
        assertEquals(WorkoutPreset.THRESHOLD_RUN.build(known).workout.nodes, updated.workout.nodes)
        val edited = draft.rename("Můj trénink")
        assertSame(edited, WorkoutPreset.retarget(edited, AthleteThresholds.NONE, known))
    }

    @Test
    fun paceIsReadAsClockOrSeconds() {
        assertEquals(275, PaceInput.parse("4:35"))
        assertEquals(275, PaceInput.parse(" 275 "))
        assertNull(PaceInput.parse("4:75"))
        assertNull(PaceInput.parse("4:"))
        assertEquals("4:05", PaceInput.format(245))
    }

    @Test
    fun intervalFormAcceptsClockPace() {
        val node = assertNotNull(IntervalForm.build(Sport.RUNNING, "4", "time", "300", "60", "4:30", "4:45"))
        assertTrue(node.toString().contains("270") && node.toString().contains("285"), node.toString())
    }

    @Test
    fun unreadableOrHalfTargetIsNotSilentlyDropped() {
        assertTrue(IntervalForm.targetComplete(Sport.RUNNING, "", ""))
        assertTrue(IntervalForm.targetComplete(Sport.RUNNING, "4:30", "285"))
        assertTrue(!IntervalForm.targetComplete(Sport.RUNNING, "4:75", "5:00"))
        assertTrue(!IntervalForm.targetComplete(Sport.CYCLING, "200", ""))
    }
}
