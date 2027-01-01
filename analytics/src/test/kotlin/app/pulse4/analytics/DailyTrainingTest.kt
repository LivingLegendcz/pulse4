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
        DailyTraining.evaluate(change(DailyTraining.Input(now, zone, sessions.toList(), readiness = Readiness.Verdict.USUAL, nightBelow = false)))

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
        assertEquals(Triple(Sport.RUNNING, 50, 11_000), rested.options.first().let { Triple(it.sport, it.minutes, it.maxRunM!!.toInt()) })
        val light = regularPlus(session(20, Strain.HARD))
        assertEquals(35, light.options.first().minutes)
        assertNull(light.options.first().maxRunM)
        // Kdo víc chodí po horách než běhá, dostane na náročnější den běh.
        val hikes = (4..26 step 2).map { session(it * 24, Strain.LIGHT, Sport.HIKING) }.toTypedArray()
        val hiker = advice(*hikes, *listOf(3, 9, 15).map { session(it * 24, Strain.LIGHT) }.toTypedArray())
        assertEquals(TrainingLevel.HARD to Sport.RUNNING, hiker.level to hiker.options.first().sport)
        // Posilování se nenavrhuje na lehký den ani hned po posledním posilování.
        val lifts = (1..5).map { session(it * 48 + 2, sport = Sport.STRENGTH, km = null) }.toTypedArray()
        assertEquals(Sport.STRENGTH, advice(*lifts).options.first().sport)
        assertEquals(Sport.WALKING, advice(*lifts, session(30, sport = Sport.STRENGTH, km = null)).options.first().sport)
    }

    @Test
    fun `a plan harder than the advice is pointed out`() {
        val intervals = { i: DailyTraining.Input -> i.copy(planned = DailyTraining.Planned("w", "4x1 km", demanding = true)) }
        assertTrue(regularPlus(session(30), change = intervals).planTooHard)
        assertFalse(regularPlus(change = intervals).planTooHard)
        assertFalse(regularPlus(session(1), change = intervals).planTooHard)
        // Volný trénink v plánu lehkému dni neodporuje.
        assertFalse(regularPlus(session(20), change = { it.copy(planned = DailyTraining.Planned("w", "Volně", demanding = false)) }).planTooHard)
    }

    private fun activity(sport: Sport, minutes: Int, change: (Activity) -> Activity = { it }) =
        change(Activity("a", Provider.MANUAL, "me", null, sport, now, zone.id, totalTimeS = minutes * 60.0))

    private fun strain(sport: Sport, minutes: Int, hrMax: Int? = null, change: (Activity) -> Activity = { it }) =
        SessionEffort.rate(activity(sport, minutes, change), hrMax)!!.strain

    @Test
    fun `effort uses own rating first, then the highest measured signal, then the kind of sport`() {
        val zones = { a: Activity -> a.copy(hrZoneTimesS = listOf(300.0, 900.0, 600.0, 500.0, 200.0), aerobicTrainingEffect = 2.5) }
        // Zóny dávají vysokou zátěž, hodinky vyhodnotily základní vytrvalost, práh nebo intervaly.
        fun labelled(label: String?) = strain(Sport.RUNNING, 44) { zones(it).copy(aerobicTrainingEffect = 3.2, trainingEffectLabel = label) }
        assertEquals(listOf(Strain.MODERATE, Strain.MODERATE, Strain.MODERATE, Strain.HARD), listOf("AEROBIC_BASE", "LACTATE_THRESHOLD", null, "VO2MAX").map(::labelled))
        assertEquals(Strain.LIGHT, strain(Sport.RUNNING, 44) { zones(it).copy(trainingEffectLabel = "AEROBIC_BASE") })
        assertEquals(Strain.HARD, strain(Sport.RUNNING, 45) { zones(it).copy(aerobicTrainingEffect = null) })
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
        val gym = SessionEffort.rate(activity(Sport.STRENGTH, 60) { it.copy(id = "garmin-1", movingTimeS = 240.0) }, null)
        assertEquals(60.0, gym?.minutes, "rest between sets belongs to the workout")
    }

    private fun loaded(endedH: Int, zones: Double, strain: Strain = Strain.LIGHT, minutes: Double = 50.0, own: Boolean = false) =
        session(endedH, strain, minutes = minutes).copy(ownRating = own, loads = mapOf(LoadUnit.ZONES to zones, LoadUnit.TIME to minutes))

    /** Obden běh se zátěží 90 až 110, běžná je 100. */
    private val usualLoads = (3..27 step 2).map { loaded(it * 24, 90.0 + it % 5 * 5) }

    private fun last(s: RatedSession, others: List<RatedSession> = usualLoads) = advice(*(others + s).toTypedArray()).last

    @Test
    fun `effort depends on what the person usually does`() {
        val run = loaded(20, 300.0, minutes = 100.0)
        assertEquals(Strain.HARD, last(run).strain)
        assertEquals(3.0, last(run).shareOfUsual!!, 0.1)
        // Stejný běh u někoho, kdo takhle běhá pořád, je běžný den.
        assertEquals(Strain.LIGHT, last(run, usualLoads.map { it.copy(loads = mapOf(LoadUnit.ZONES to 300.0)) }).strain)
        assertEquals(Strain.MODERATE, last(loaded(20, 150.0, minutes = 70.0)).strain)
        assertEquals(Strain.HARD, last(loaded(20, 150.0, Strain.MODERATE, minutes = 70.0)).strain)
        assertEquals(Strain.LIGHT, last(loaded(20, 40.0, Strain.MODERATE, minutes = 20.0)).strain)
        assertEquals(Strain.HARD, last(loaded(20, 50.0, Strain.HARD, minutes = 25.0)).strain) // krátké, ale ostré
        assertEquals(Strain.LIGHT, last(loaded(20, 300.0, minutes = 100.0, own = true)).strain) // vlastní hodnocení platí
    }

    @Test
    fun `without enough comparable activities the general limits stay`() {
        val alone = last(loaded(20, 300.0, Strain.MODERATE), usualLoads.take(7))
        assertEquals(Strain.MODERATE to null, alone.strain to alone.shareOfUsual)
        // Málo aktivit za 60 dní doplní starší; samy o sobě ale radu nezaloží.
        val old = usualLoads.map { it.copy(id = "old" + it.id, startMs = it.startMs - 90 * 24 * hour, endMs = it.endMs - 90 * 24 * hour) }
        assertEquals(3.0, advice(loaded(20, 300.0, minutes = 100.0)) { it.copy(older = old) }.last.shareOfUsual!!, 0.1)
        assertEquals(Result.NoActivities, result { it.copy(older = old) })
        // Délka se srovnává jen ve stejném sportu, zátěž z jiného výpočtu vůbec.
        val ride = session(20, Strain.MODERATE, Sport.CYCLING, minutes = 200.0).copy(loads = mapOf(LoadUnit.DEVICE to 300.0, LoadUnit.TIME to 200.0))
        assertNull(last(ride).shareOfUsual)
        val loads = SessionEffort.rate(activity(Sport.RUNNING, 60) { it.copy(avgHeartRate = 150, hrZoneTimesS = listOf(0.0, 1800.0, 1800.0, 0.0, 0.0)) }, 190, 50)!!.loads
        assertEquals(setOf(LoadUnit.ZONES, LoadUnit.HEART_RATE, LoadUnit.TIME), loads.keys)
        assertEquals(150.0, loads.getValue(LoadUnit.ZONES), 0.01)
    }

    @Test
    fun `someone who trains once a week gets at most one harder session in 7 days`() {
        val weekly = (4..25 step 7).map { session(it * 24, Strain.LIGHT) }.toTypedArray()
        assertEquals(TrainingLevel.HARD, advice(*weekly).level)
        assertEquals(TrainingLevel.REGULAR, advice(*weekly, session(3 * 24, Strain.HARD)).level)
        assertEquals(TrainingLevel.REGULAR, advice(*weekly.take(3).toTypedArray()).level)
    }

    @Test
    fun `an easy run gets a pace, heart rate and distance from own runs only`() {
        // 9 km za 50 min je 3 m/s; tep 155 je při klidovém 50 a maximu 190 tři čtvrtiny rozpětí.
        val runs = (2..26 step 3).map { session(it * 24, Strain.LIGHT, km = 9.0).copy(avgHeartRate = 155) }.toTypedArray()
        fun guide(vararg s: RatedSession, hrMax: Int? = 190) = advice(*s, session(20, Strain.HARD)) { it.copy(hrMaxBpm = hrMax, restingBpm = 50) }.options.first().guide!!
        val byHeart = guide(*runs)
        assertEquals(listOf(127, 148, 357, 455), listOf(byHeart.hrLow, byHeart.hrHigh, byHeart.paceFast, byHeart.paceSlow))
        assertEquals(true to 2.5 * 35 * 60, byHeart.paceFromHeartRate to byHeart.distanceM!!)
        val byPace = guide(*runs, hrMax = null)
        assertEquals(listOf(null, null, 333, 383), listOf(byPace.hrLow, byPace.hrHigh, byPace.paceFast, byPace.paceSlow))
        // Dva běhy na odhad tempa nestačí, tep známe i tak; na náročnější den a volno se čísla volného běhu nehodí.
        val few = guide(session(9 * 24, Strain.LIGHT))
        assertEquals(listOf(127, null, null), listOf(few.hrLow, few.paceFast, few.distanceM))
        assertNull(regularPlus().options.first().guide)
    }

    @Test
    fun `one clearly worse recovery value takes away only the hard session`() {
        fun level(kind: RecoveryKind, value: Double, sd: Double) =
            regularPlus(change = { it.copy(recovery = listOf(RecoveryReading(kind, value, 8 * 3600.0, sd))) }).let { it.level to it.reasons.single() }
        val lowered = TrainingLevel.REGULAR to Reason.WorseReadings
        val fine = TrainingLevel.HARD to Reason.Rested
        assertEquals(lowered, level(RecoveryKind.SLEEP, 6.5 * 3600, -1.6))
        assertEquals(fine, level(RecoveryKind.SLEEP, 6.5 * 3600, -1.2))
        assertEquals(lowered, level(RecoveryKind.SLEEP, 5.5 * 3600, -1.2))
        assertEquals(lowered, level(RecoveryKind.SLEEP_THREE_NIGHTS, 6.5 * 3600, -1.0))
        assertEquals(fine, level(RecoveryKind.HRV, 40.0, -1.6))
        assertEquals(lowered, level(RecoveryKind.STRESS_YESTERDAY, 60.0, -2.1))
    }

    @Test
    fun `worse sleep after training or too many demanding days mean a rest day`() {
        fun slept(kind: RecoveryKind, sd: Double = -1.6) = { i: DailyTraining.Input -> i.copy(recovery = listOf(RecoveryReading(kind, 5.5 * 3600, 7.5 * 3600, sd))) }
        val badNight = slept(RecoveryKind.SLEEP)
        val tired = regularPlus(session(26), change = badNight) // včera ráno
        assertEquals(TrainingLevel.REST to TrainingChoice.REST, tired.level to tired.options.first().choice)
        assertTrue(tired.reasons.any { it is Reason.Recovering } && Reason.PoorSleep(lastNight = true) in tired.reasons)
        assertEquals(TrainingLevel.REST, regularPlus(session(40, Strain.HARD), change = badNight).level)
        assertTrue(Reason.PoorSleep(lastNight = false) in regularPlus(session(20), change = slept(RecoveryKind.SLEEP_THREE_NIGHTS)).reasons)
        assertEquals(TrainingLevel.REST, regularPlus(session(20)) { it.copy(nightBelow = true) }.level)
        // Bez včerejší zátěže, po lehkém pohybu nebo s dobrým spánkem pauza nevyjde.
        assertEquals(TrainingLevel.REGULAR, regularPlus(change = badNight).level)
        assertEquals(TrainingLevel.REGULAR, regularPlus(session(26, Strain.LIGHT), change = badNight).level)
        assertEquals(TrainingLevel.LIGHT, regularPlus(session(20), change = slept(RecoveryKind.SLEEP, 0.5)).level)
        assertEquals(TrainingLevel.LIGHT, regularPlus(session(20), change = slept(RecoveryKind.HRV, -2.5)).level)

        val hardTwice = regularPlus(session(20, Strain.HARD), session(44, Strain.HARD))
        assertEquals(TrainingLevel.REST to listOf<Reason>(Reason.HardDaysInRow), hardTwice.level to hardTwice.reasons)
        val busyRow = regularPlus(*(0..2).map { session(20 + it * 24, minutes = 120.0) }.toTypedArray())
        assertEquals(TrainingLevel.REST, busyRow.level)
        assertEquals(Reason.NoRestDay(3), busyRow.reasons.first())
        assertEquals(TrainingLevel.LIGHT, regularPlus(*(0..2).map { session(20 + it * 24, minutes = 20.0) }.toTypedArray()).level)
    }

    @Test
    fun `a marked illness stops training and the return is gradual`() {
        val today = java.time.LocalDate.parse("2026-12-29")
        fun ill(from: Long, well: Long?) = { i: DailyTraining.Input -> i.copy(illness = Illness(today.minusDays(from), well?.let(today::minusDays))) }
        assertEquals(4, assertIs<Result.Ill>(result(change = ill(3, null))).day) // i bez aktivit
        assertEquals(4, assertIs<Result.Ill>(result(*regular.toTypedArray(), change = ill(3, null))).day)
        // Šest dní nemoci = šest dní návratu: dva krátké, dva lehké, dva běžné.
        fun back(day: Long) = regularPlus(change = ill(6 + day - 1, day - 1))
        assertEquals(listOf(TrainingLevel.LIGHT, TrainingLevel.LIGHT, TrainingLevel.LIGHT, TrainingLevel.LIGHT, TrainingLevel.REGULAR, TrainingLevel.REGULAR, TrainingLevel.HARD), (1L..7L).map { back(it).level })
        assertEquals(listOf<Reason>(Reason.AfterIllness(Illness.Return(2, 6))), back(2).reasons)
        assertEquals(20 to 35, back(1).options.first().minutes to back(3).options.first().minutes)
        assertEquals(TrainingOption.Why.AfterIllness, back(1).option(TrainingChoice.STRENGTH).why)
        assertEquals(StrengthFocus.BODYWEIGHT, back(3).option(TrainingChoice.STRENGTH).focus)
        // Nejméně 3 a nejvýš 14 dní.
        assertEquals(listOf(3, 14), listOf(0L, 40L).map { Illness(today.minusDays(it), today).returning(today)!!.of })

        val cold = Illness(today.minusDays(4), today.minusDays(1))
        assertEquals(cold, Illness.parse(cold.toString()))
        assertEquals(listOf(null, null, Illness(today)), listOf(null, "", "$today/").map(Illness::parse))
        assertEquals(Illness(cold.from), Illness.marked(cold, today)) // vrátila se
        assertEquals(Illness(today), Illness.marked(Illness(today.minusDays(60), today.minusDays(50)), today))
    }

    private fun Result.Advice.option(c: TrainingChoice) = options.single { it.choice == c }
    private fun lift(endedH: Int, trained: Set<BodyPart>? = null, strain: Strain = Strain.MODERATE) = session(endedH, strain, Sport.STRENGTH, km = null).copy(trained = trained)

    @Test
    fun `other kinds of training are offered under the same limit and new ones start easy`() {
        val rested = regularPlus(session(72, Strain.LIGHT, Sport.CYCLING), session(100, Strain.LIGHT, Sport.SWIMMING))
        assertEquals(listOf(TrainingChoice.RUN, TrainingChoice.REST, TrainingChoice.RIDE, TrainingChoice.STRENGTH, TrainingChoice.CARDIO, TrainingChoice.SWIM, TrainingChoice.WALK, TrainingChoice.MOBILITY), rested.options.map { it.choice })
        assertEquals(TrainingLevel.HARD to TrainingLevel.HARD, rested.options.first().level to rested.option(TrainingChoice.CARDIO).level)
        assertEquals(RunStyle.entries.toList(), rested.options.first().styles)
        assertEquals(emptyList(), rested.option(TrainingChoice.RIDE).styles)
        val ride = rested.option(TrainingChoice.RIDE)
        assertEquals(TrainingLevel.LIGHT to TrainingOption.Why.NewToYou, ride.level to ride.why)
        val tired = regularPlus(session(30, Strain.HARD))
        assertTrue(tired.options.none { it.level > TrainingLevel.LIGHT || it.choice == TrainingChoice.SWIM })
        assertEquals(20, tired.option(TrainingChoice.CARDIO).minutes)
        val rest = regularPlus(change = { it.copy(readiness = Readiness.Verdict.FAR_BELOW) })
        assertEquals(listOf(TrainingChoice.REST, TrainingChoice.WALK, TrainingChoice.MOBILITY), rest.options.map { it.choice })
        val rider = (3..27 step 2).map { session(it * 24, Strain.LIGHT, Sport.CYCLING) }
        assertEquals(TrainingChoice.RIDE, advice(*rider.toTypedArray()).options.first().choice)
    }

    @Test
    fun `strength training respects what was trained last and what is tired`() {
        fun strength(vararg s: RatedSession, change: (DailyTraining.Input) -> DailyTraining.Input = { it }) =
            regularPlus(lift(240), *s, change = change).option(TrainingChoice.STRENGTH).let { it.focus to it.why }
        val upper = setOf(BodyPart.UPPER)
        val legs = setOf(BodyPart.LEGS)
        assertEquals(StrengthFocus.FULL to null, strength())
        assertEquals(StrengthFocus.FULL to null, strength(lift(48)))
        // Druhá polovina těla po 24 hodinách, neznámé cviky až po 48.
        assertEquals(StrengthFocus.LEGS to TrainingOption.Why.Alternate(BodyPart.UPPER), strength(lift(26, upper)))
        assertEquals(StrengthFocus.UPPER to TrainingOption.Why.Alternate(BodyPart.LEGS), strength(lift(26, legs)))
        assertEquals(null to TrainingOption.Why.TooSoon(now + 22 * hour), strength(lift(26)))
        assertEquals(null to TrainingOption.Why.TooSoon(now + 28 * hour), strength(lift(20, upper)))
        // Po běhu odpočívají nohy; hned po náročném celé tělo.
        assertEquals(StrengthFocus.UPPER to TrainingOption.Why.LegsRest, strength(session(20)))
        assertEquals(StrengthFocus.UPPER to TrainingOption.Why.LegsRest, strength(session(30, Strain.HARD)))
        assertEquals(null, strength(session(20, Strain.HARD)).first)
        assertEquals(null, strength(session(20, sport = Sport.SWIMMING)).first)
        assertEquals(null, strength(session(20), lift(30, upper)).first)
        assertEquals(null to TrainingOption.Why.NotRested, strength { it.copy(readiness = Readiness.Verdict.BELOW) })
        assertEquals(StrengthFocus.BODYWEIGHT to null, strength { it.copy(adult = false) })
        assertEquals(StrengthFocus.BODYWEIGHT to TrainingOption.Why.NewToYou, regularPlus().option(TrainingChoice.STRENGTH).let { it.focus to it.why })
    }

    @Test
    fun `a planned walk is fine on a rest day, other plans are not`() {
        fun tooHard(gentle: Boolean) = regularPlus { it.copy(readiness = Readiness.Verdict.FAR_BELOW, planned = DailyTraining.Planned("w", "X", demanding = false, gentle = gentle)) }.planTooHard
        assertEquals(listOf(false, true), listOf(true, false).map(::tooHard))
    }

    @Test
    fun `a run from the goal plan leads the day unless the body needs less`() {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun run(kind: RunKind, meters: Int? = 9_000, style: RunStyle? = null) = PlannedRun(today, kind, meters, style)
        fun day(run: PlannedRun?, vararg s: RatedSession, change: (DailyTraining.Input) -> DailyTraining.Input = { it }) =
            regularPlus(*s) { change(it.copy(plan = DailyTraining.PlanDay(run))) }
        val bad = { i: DailyTraining.Input -> i.copy(nightBelow = true) }

        val off = day(null)
        assertEquals(TrainingLevel.LIGHT to listOf<Reason>(Reason.ByPlan(null)), off.level to off.reasons)
        assertEquals(TrainingChoice.WALK, off.options.first().choice)

        val long = run(RunKind.LONG)
        val first = day(long).options.first()
        assertEquals(Triple(TrainingChoice.RUN, long, 9_000.0), Triple(first.choice, first.planned, first.guide?.distanceM))
        assertEquals(60, first.minutes) // volné tempo podle vlastních běhů, kolem 6:40 na kilometr
        assertNull(day(long).eased)
        // Špatná noc dlouhý běh odloží, volný běh snese.
        val tired = day(long, change = bad)
        assertEquals(Triple(TrainingLevel.LIGHT, long, null), Triple(tired.level, tired.eased, tired.options.first().planned))
        assertNull(day(run(RunKind.EASY, 5_000), change = bad).eased)

        val fast = run(RunKind.FAST, null, RunStyle.INTERVALS)
        assertEquals(RunStyle.INTERVALS to fast, day(fast).options.first().let { it.styles.first() to it.planned })
        assertEquals(fast, day(fast, session(30)).eased)

        // Den cíle jedna horší noc nesebere, nemoc ano.
        val race = run(RunKind.RACE, 10_000)
        val start = day(race, session(20, Strain.HARD), change = bad)
        assertEquals(Triple(TrainingLevel.REGULAR, race, null), Triple(start.level, start.options.first().planned, start.options.first().minutes))
        val ill = day(race) { it.copy(illness = Illness(today.minusDays(5), today)) }
        assertEquals(race, ill.eased)
        assertNull(day(run(RunKind.EASY, 5_000)) { it.copy(illness = Illness(today.minusDays(5), today)) }.options.first { it.choice == TrainingChoice.RUN }.planned)
    }
}
