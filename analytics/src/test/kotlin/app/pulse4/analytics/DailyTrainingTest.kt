package app.pulse4.analytics

import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.analytics.DailyTraining.Result
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DailyTrainingTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val now = Instant.parse("2026-12-29T08:00:00Z").toEpochMilli() // 9:00 v Praze
    private val hour = 3_600_000L

    /** Aktivita, která skončila před [endedH] hodinami. */
    private fun session(
        endedH: Int, strain: Strain = Strain.MODERATE, sport: Sport = Sport.RUNNING, minutes: Double = 50.0, km: Double? = 8.0, id: String = "$sport-$endedH",
    ): RatedSession {
        val end = now - endedH * hour
        return RatedSession(id, sport, end - (minutes * 60_000).toLong(), end, minutes, km?.times(1000), strain, measured = true)
    }

    /** Čtyři týdny lehkých běhů obden: pravidelný člověk, který je dnes odpočatý. */
    private val regular = (3..27 step 2).map { session(it * 24, Strain.LIGHT) }

    private fun result(vararg sessions: RatedSession, change: (DailyTraining.Input) -> DailyTraining.Input = { it }) =
        DailyTraining.evaluate(change(DailyTraining.Input(now, zone, sessions.toList(), Readiness.Verdict.USUAL, nightBelow = false)))

    private fun advice(vararg sessions: RatedSession, change: (DailyTraining.Input) -> DailyTraining.Input = { it }) =
        assertIs<Result.Advice>(result(*sessions, change = change))

    private fun regularPlus(vararg sessions: RatedSession, change: (DailyTraining.Input) -> DailyTraining.Input = { it }) =
        advice(*(regular + sessions).toTypedArray(), change = change)

    @Test
    fun `time since the last demanding activity raises the level step by step`() {
        fun level(endedH: Int, strain: Strain) = regularPlus(session(endedH, strain)).level
        assertEquals(TrainingLevel.LIGHT, level(20, Strain.HARD))
        assertEquals(TrainingLevel.LIGHT, level(47, Strain.HARD))
        assertEquals(TrainingLevel.HARD, level(48, Strain.HARD))
        assertEquals(TrainingLevel.LIGHT, level(23, Strain.MODERATE))
        assertEquals(TrainingLevel.REGULAR, level(24, Strain.MODERATE))
        assertEquals(TrainingLevel.HARD, level(48, Strain.MODERATE))
        assertEquals(TrainingLevel.HARD, level(13, Strain.LIGHT))
    }

    @Test
    fun `an easy walk does not hide yesterday's hard run`() {
        val a = regularPlus(session(20, Strain.HARD, id = "run"), session(12, Strain.LIGHT, Sport.WALKING, id = "walk"))
        assertEquals("walk", a.last.id)
        val reason = assertIs<Reason.Recovering>(a.reasons.single())
        assertEquals("run" to 20L, reason.session.id to reason.hours)
        assertEquals(now + 28 * hour, a.regularFromMs)
    }

    @Test
    fun `a bad night lowers the advice and right after a hard session means rest`() {
        val bad = { i: DailyTraining.Input -> i.copy(readiness = Readiness.Verdict.BELOW) }
        assertEquals(TrainingLevel.LIGHT, regularPlus(change = bad).level)
        assertEquals(listOf<Reason>(Reason.BelowUsual(byReadiness = false)), regularPlus(change = { it.copy(nightBelow = true) }).reasons)
        val rest = regularPlus(session(14, Strain.HARD), change = bad)
        assertEquals(TrainingLevel.REST, rest.level)
        assertEquals(2, rest.reasons.size)
        assertNull(rest.regularFromMs) // noc se s hodinami nezlepší, čas neslibovat
        assertEquals(TrainingLevel.REST, regularPlus(change = { it.copy(readiness = Readiness.Verdict.FAR_BELOW) }).level)
    }

    @Test
    fun `hard training is offered only to a rested adult who trains regularly`() {
        val rested = regularPlus()
        assertEquals(TrainingLevel.HARD, rested.level)
        assertEquals(listOf<Reason>(Reason.Rested), rested.reasons)
        assertEquals(TrainingLevel.REGULAR, regularPlus(change = { it.copy(adult = false) }).level)
        assertEquals(TrainingLevel.REGULAR, advice(session(72), session(120)).level)
        val twoHard = regularPlus(session(60, Strain.HARD, minutes = 30.0), session(110, Strain.HARD, minutes = 30.0))
        assertEquals(TrainingLevel.REGULAR, twoHard.level)
        assertTrue(Reason.EnoughHard(2) in twoHard.reasons)
    }

    @Test
    fun `an unusually demanding week, a streak and a long pause have their own reasons`() {
        val busy = regularPlus(session(50, minutes = 170.0, id = "a"), session(75, minutes = 170.0, id = "b"))
        assertEquals(TrainingLevel.REGULAR, busy.level)
        assertTrue(assertIs<Reason.BusyWeek>(busy.reasons.single()).percentMore >= 50)
        val streak = advice(*(1..6).map { session(it * 24 - 8) }.toTypedArray())
        assertEquals(TrainingLevel.REST to listOf<Reason>(Reason.NoRestDay(6)), streak.level to streak.reasons)
        val pause = advice(session(20 * 24))
        assertEquals(TrainingLevel.LIGHT to listOf<Reason>(Reason.LongPause(20)), pause.level to pause.reasons)
    }

    @Test
    fun `a finished training today is recognised, a light walk is not`() {
        assertTrue(regularPlus(session(1)).doneToday)
        assertFalse(regularPlus(session(1, Strain.LIGHT, Sport.WALKING)).doneToday)
        assertFalse(regularPlus(session(12)).doneToday)
    }

    @Test
    fun `missing and old data are said, not guessed`() {
        assertEquals(Result.NoActivities, result())
        assertEquals(Result.NoActivities, result(session(61 * 24), session(-5)))
        val last = now - 9 * 24 * hour
        assertEquals(Result.OldData(last), result(*regular.filter { it.endMs < last }.toTypedArray()) { it.copy(lastDataMs = last) })
        val stale = regularPlus(change = { it.copy(lastDataMs = now - 40 * hour) })
        assertEquals(now - 40 * hour to TrainingLevel.REGULAR, stale.staleSinceMs to stale.level)
        // Bez zdroje, který se stahuje sám, není co prohlásit za zastaralé; bez dat z noci rada platí, ale ví se o tom.
        val noWatch = regularPlus(change = { it.copy(readiness = null, nightBelow = null, lastDataMs = null) })
        assertEquals(Triple(null, false, TrainingLevel.HARD), Triple(noWatch.staleSinceMs, noWatch.nightKnown, noWatch.level))
    }

    @Test
    fun `the same activity from two sources counts once`() {
        val fromWatch = session(60, Strain.HARD, id = "watch")
        val a = regularPlus(fromWatch, fromWatch.copy(id = "account", startMs = fromWatch.startMs + 60_000, measured = false))
        assertEquals(TrainingLevel.HARD, a.level)
        assertEquals("watch", a.last.id)
    }

    @Test
    fun `length, sport and the longest run come from the person's own history`() {
        val rested = regularPlus(session(24, km = 10.0))
        assertEquals(TrainingLevel.REGULAR, rested.level)
        assertEquals(Triple(Sport.RUNNING, 50, 11_000), Triple(rested.sport, rested.minutes, rested.maxRunM!!.toInt()))
        val light = regularPlus(session(20, Strain.HARD))
        assertEquals(35, light.minutes)
        assertNull(light.maxRunM)
        // Posilování se nenavrhuje na lehký den ani hned po posledním posilování.
        val lifts = (1..5).map { session(it * 48 + 2, sport = Sport.STRENGTH, km = null) }.toTypedArray()
        assertEquals(Sport.STRENGTH, advice(*lifts).sport)
        assertEquals(Sport.WALKING, advice(*lifts, session(30, sport = Sport.STRENGTH, km = null)).sport)
    }

    @Test
    fun `a plan harder than the advice is pointed out`() {
        val intervals = { i: DailyTraining.Input -> i.copy(planned = DailyTraining.Planned("4x1 km", intervals = true)) }
        assertTrue(regularPlus(session(30), change = intervals).planTooHard)
        assertFalse(regularPlus(change = intervals).planTooHard)
        assertFalse(regularPlus(session(1), change = intervals).planTooHard)
        // Volný trénink v plánu lehkému dni neodporuje.
        assertFalse(regularPlus(session(20), change = { it.copy(planned = DailyTraining.Planned("Volně", intervals = false)) }).planTooHard)
    }

    private fun activity(sport: Sport, minutes: Int, change: (Activity) -> Activity = { it }) =
        change(Activity("a", Provider.MANUAL, "me", null, sport, now, zone.id, totalTimeS = minutes * 60.0))

    private fun strain(sport: Sport, minutes: Int, hrMax: Int? = null, change: (Activity) -> Activity = { it }) =
        SessionEffort.rate(activity(sport, minutes, change), hrMax)!!.strain

    @Test
    fun `effort uses own rating first, then the highest measured signal, then the kind of sport`() {
        val zones = { a: Activity -> a.copy(hrZoneTimesS = listOf(300.0, 900.0, 600.0, 500.0, 200.0), aerobicTrainingEffect = 2.5) }
        assertEquals(Strain.HARD, strain(Sport.RUNNING, 45, change = zones))
        assertEquals(Strain.LIGHT, strain(Sport.RUNNING, 45) { zones(it).copy(perceivedEffort = 3) })
        assertEquals(Strain.HARD, strain(Sport.RUNNING, 45, hrMax = 190) { it.copy(avgHeartRate = 165) })
        assertEquals(Strain.LIGHT, strain(Sport.RUNNING, 45, hrMax = 190) { it.copy(avgHeartRate = 130) })
        val unknown = SessionEffort.rate(activity(Sport.RUNNING, 45) { it.copy(avgHeartRate = 165) }, hrMaxBpm = null)!!
        assertEquals(Strain.MODERATE to false, unknown.strain to unknown.measured)
        assertEquals(Strain.MODERATE, strain(Sport.STRENGTH, 45, hrMax = 190) { it.copy(avgHeartRate = 100) })
    }

    @Test
    fun `long activities count for more and very short ones not at all`() {
        assertEquals(Strain.LIGHT, strain(Sport.WALKING, 120))
        assertEquals(Strain.MODERATE, strain(Sport.HIKING, 120))
        assertEquals(Strain.HARD, strain(Sport.HIKING, 300))
        assertEquals(Strain.HARD, strain(Sport.CYCLING, 100))
        assertNull(SessionEffort.rate(activity(Sport.RUNNING, 5), null))
    }
}
