package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Reading
import app.pulse4.domain.TrackPoint
import app.pulse4.provider.AreaResult
import app.pulse4.provider.ProviderError
import app.pulse4.provider.RetryAction
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.Field
import app.pulse4.sharing.RevocationLimit
import app.pulse4.sync.DeliveryState
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExportLevel
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Pevné hodiny: Fmt přidává rok k datům mimo letošek (H1-V09), test nesmí záviset na dni běhu.
private val F = Fmt(ZoneId.of("Europe/Prague"), clock = java.time.Clock.fixed(java.time.Instant.parse("2026-10-20T10:00:00Z"), ZoneId.of("UTC")))
private val TODAY = LocalDate.of(2026, 10, 20)

private fun obs(t: MetricType, v: Double, ts: Long, date: String = TODAY.toString(), end: Long? = null) =
    MetricObservation("$t$ts$date", Provider.GARMIN_PERSONAL, "a", "$t$ts$date", t, ts, end, v, "Europe/Prague", date)

class FormatLabelsTest {
    @Test fun `an estimated distance is marked and rounded`() {
        val cs = Fmt(locale = java.util.Locale.forLanguageTag("cs"))
        assertEquals("≈ 6,2 km", cs.km(6_240.0, estimated = true))
        assertEquals("6,24 km", cs.km(6_240.0, estimated = false))
        assertEquals("—", cs.km(null, estimated = true))
    }

    @Test fun `czech formatting, safe fallbacks`() {
        assertEquals("5,23 km", F.km(5230.0)); assertEquals("—", F.km(null)); assertEquals("—", F.km(Double.NaN))
        assertEquals("1:02:05", F.duration(3725.0)); assertEquals("7 h 30 min", F.sleep(27_000.0))
        assertEquals("5:30 /km", F.pace(330.0)); assertEquals("—", F.pace(0.0)); assertEquals("—", F.pace(null))
        assertEquals("80,1", F.number(80.12, 1))
        val t = java.time.Instant.parse("2026-10-20T05:07:00Z").toEpochMilli()
        assertEquals("20. 10. 07:07", F.time(t)); assertEquals("—", F.time(null))
    }

    @Test fun `age text`() {
        val now = 1_000_000_000L
        assertEquals("právě teď", F.age(now, now - 10_000)); assertEquals("před 5 min", F.age(now, now - 300_000))
        assertEquals("před 3 h", F.age(now, now - 3 * 3_600_000L)); assertEquals("před 2 d", F.age(now, now - 2 * 86_400_000L))
        assertEquals("—", F.age(now, null)); assertTrue(F.age(now, now + 5000).contains("budoucnu"))
    }

    @Test fun `only acked means confirmed by the recipient and every state has its own text`() {
        val texts = DeliveryState.entries.associateWith(Labels::delivery)
        assertEquals(DeliveryState.entries.size, texts.values.toSet().size)
        assertEquals(listOf(DeliveryState.ACKED), texts.filterValues { it.startsWith("Potvrzeno") }.keys.toList())
        assertTrue(Labels.delivery(DeliveryState.STORED_IN_PROPAGATION).contains("schránce"))
        assertFalse(Labels.delivery(DeliveryState.HANDED_TO_TRANSPORT).startsWith("Potvrzeno"))
    }

    @Test fun `device verification is claimed only with evidence`() {
        val labels = ExportLevel.entries.associateWith(Labels::export)
        assertEquals(listOf(ExportLevel.DEVICE_VERIFIED), labels.filterValues { "hodink" in it }.keys.toList())
        assertTrue(labels.values.all { it.length <= 25 }, "štítek stojí vedle názvu tréninku, musí být krátký: $labels")
    }

    @Test fun `errors are explained as what they are`() {
        assertTrue(Labels.error(ProviderError.NotConfigured("endpoint X")).contains("endpoint X"))
        assertFalse(Labels.error(ProviderError.NotConfigured("x")).contains("serveru"))
        assertTrue(Labels.error(ProviderError.RateLimited(90)).contains("90"))
        assertTrue(Labels.error(ProviderError.Timeout()).contains("nejist"))
        assertEquals("Nespuštěno", Labels.result(null)); assertTrue(Labels.result(AreaResult.Success(3)).contains("3"))
        assertTrue(Labels.result(AreaResult.NeedsUser(RetryAction.NeedNewApiKey)).contains("klíč"))
        listOf(RetryAction.RefreshTokenOnce, RetryAction.NeedNewApiKey, RetryAction.WaitAndRetry(5000), RetryAction.ShowForbidden, RetryAction.PauseForMfa, RetryAction.ShowNetworkUnavailable, RetryAction.ShowNotConfigured)
            .forEach { assertTrue(Labels.action(it).isNotBlank()) }
        assertTrue(Labels.syncError("NotConfigured").contains("nastavení"))
        assertTrue(Labels.syncError("Unauthorized").contains("přihlaste", ignoreCase = true))
        assertEquals("Vlastní zpráva", Labels.syncError("Vlastní zpráva"))
    }

    @Test fun `per-metric partial sync errors are readable and keep unknown codes verbatim`() {
        assertTrue(Labels.syncError("EmptyResponse").contains("žádná data"))
        val text = Labels.syncError("Partial:RESTING_HEART_RATE=Forbidden,STEPS=EmptyResponse,SPO2=Server")
        assertTrue(text.startsWith("Část metrik se nestáhla"))
        assertTrue(text.contains("Klidový tep: Služba odmítla přístup"))
        assertTrue(text.contains("Kroky: Služba nevrátila žádná data"))
        assertTrue(text.contains("SpO2: Chyba serveru"))
        assertTrue(Labels.syncError("Partial:FOO=Bar").contains("FOO: Bar"))
    }

    @Test fun `partial Withings sync names the watch areas that failed`() {
        val text = Labels.syncError("Partial:ECG=Server,STEPS=Network,SLEEP=Server,WORKOUTS=RateLimited")
        assertTrue(text.contains("EKG: Chyba serveru"), text)
        assertTrue(text.contains("Kroky: Síť není dostupná"), text)
        assertTrue(text.contains("Spánek: Chyba serveru"), text)
        assertTrue(text.contains("Tréninky: Limit požadavků"), text)
    }

    @Test fun `revocation text lists exactly the limits that apply, never promises recall`() {
        val all = Labels.revocation(RevocationLimit.entries)
        assertEquals(3, all.size); assertTrue(all[0].contains("nelze spolehlivě vzít zpět"))
        assertEquals(1, Labels.revocation(setOf(RevocationLimit.OFFLINE_RECIPIENT_LEARNS_LATER)).size)
        assertEquals(emptyList(), Labels.revocation(emptySet<RevocationLimit>()))
        assertTrue(app.pulse4.sharing.Field.entries.all { Labels.field.containsKey(it) }, "každé pole má český popis")
    }
}

class CardsTest {
    @Test fun `card states differ - not synced, device does not measure, value`() {
        val synced = mapOf<SyncArea, Long?>(SyncArea.SLEEP to 5_000L)
        val cards = TodayCards.build(listOf(obs(MetricType.SLEEP_DURATION, 27_000.0, 1000, end = 30_000)), synced, F).associateBy { it.key }
        assertIs<Reading.Value<String>>(cards.getValue("sleep").reading)
        assertEquals("7 h 30 min", (cards.getValue("sleep").reading as Reading.Value).value)
        assertEquals(30_000L, (cards.getValue("sleep").reading as Reading.Value).measuredAtUtcMs)
        assertEquals(5_000L, (cards.getValue("sleep").reading as Reading.Value).fetchedAtUtcMs)
        assertEquals(Reading.NotSyncedYet, cards.getValue("hrv").reading, "oblast nikdy nesynchronizována")
        val both = TodayCards.build(emptyList(), mapOf(SyncArea.HRV to 1L), F).associateBy { it.key }
        assertEquals(Reading.DeviceDoesNotMeasure, both.getValue("hrv").reading)
    }

    @Test fun `a real zero is a value, not a missing state`() {
        val c = TodayCards.build(listOf(obs(MetricType.STEPS, 0.0, 1)), mapOf(SyncArea.STEPS_STRESS to 2L), F).first { it.key == "steps" }
        assertEquals("0", (c.reading as Reading.Value).value)
    }

    @Test fun `steps and sleep add up, body battery is the day maximum, deleted samples are ignored`() {
        val day = listOf(
            obs(MetricType.STEPS, 3000.0, 1), obs(MetricType.STEPS, 4500.0, 2),
            obs(MetricType.SLEEP_DURATION, 20_000.0, 1), obs(MetricType.SLEEP_DURATION, 3_000.0, 2),
            obs(MetricType.BODY_BATTERY, 90.0, 1), obs(MetricType.BODY_BATTERY, 40.0, 5),
            obs(MetricType.HRV, 40.0, 1), obs(MetricType.HRV, 60.0, 2), obs(MetricType.HRV, 999.0, 3).copy(deleted = true),
        )
        val m = TodayCards.build(day, SyncArea.entries.associateWith { 9L }, F)
            .mapNotNull { c -> (c.reading as? Reading.Value)?.let { c.key to it.value } }.toMap()
        assertEquals("7500", m.getValue("steps")); assertEquals("6 h 23 min", m.getValue("sleep"))
        assertEquals("90", m.getValue("bb")); assertEquals("50 ms", m.getValue("hrv"))
        assertFalse("stress" in m, "bez měření není hodnota")
    }

    @Test fun `RE-2 ECG_AFIB uses LAST categorical aggregation instead of averaging`() {
        val samples = listOf(
            obs(MetricType.ECG_AFIB, 0.0, 1000L),
            obs(MetricType.ECG_AFIB, 1.0, 2000L),
        )
        assertEquals(Agg.LAST, Aggregation.of(MetricType.ECG_AFIB))
        assertEquals(1.0, Aggregation.value(MetricType.ECG_AFIB, samples))
    }
}

class SeriesTest {
    @Test fun `days without measurement are gaps, steps sum, weight takes the last of the day`() {
        val rows = listOf(
            obs(MetricType.STEPS, 1000.0, 1, "2026-10-18"), obs(MetricType.STEPS, 2000.0, 2, "2026-10-18"), obs(MetricType.STEPS, 500.0, 1, "2026-10-20"),
            obs(MetricType.WEIGHT, 81.0, 1, "2026-10-20"), obs(MetricType.WEIGHT, 80.0, 9, "2026-10-20"),
        )
        val steps = MetricSeries.build(MetricType.STEPS, rows, TODAY, 5)
        assertEquals(listOf(null, null, 3000.0, null, 500.0), steps.values); assertEquals(TODAY.minusDays(4), steps.dates.first())
        assertEquals(80.0, MetricSeries.build(MetricType.WEIGHT, rows, TODAY, 3).values.last())
        assertFalse(MetricSeries.build(MetricType.HRV, rows, TODAY, 5).hasData)
    }

    @Test fun `usual range needs at least seven days`() {
        fun rows(n: Int) = (0 until n).map { obs(MetricType.HRV, 40.0 + it, it.toLong(), TODAY.minusDays(it.toLong()).toString()) }
        assertNull(MetricSeries.build(MetricType.HRV, rows(6), TODAY).usual)
        assertNotNull(MetricSeries.build(MetricType.HRV, rows(8), TODAY).usual)
    }
}

class ActivityViewTest {
    /** 0–50 s běh 3 m/s, 50–150 s pauza bez vzorků, 150–200 s dál; bod 20 bez GPS. */
    private val track: List<TrackPoint> = buildList {
        var d = 0.0
        for (s in 0..50 step 5) { add(TrackPoint(s * 1000L, if (s == 20) null else 50.0 + s * 1e-5, if (s == 20) null else 14.0, 200.0 + s / 10.0, 140 + s / 5, 3.0, null, null, d)); d += 15 }
        for (s in 150..200 step 5) { add(TrackPoint(s * 1000L, 50.01 + s * 1e-5, 14.0, 210.0, 150, 3.0, null, null, d)); d += 15 }
    }
    private val v = ActivityView(track)

    @Test fun `time axis shows a pause as a gap and never as zero`() {
        val c = v.chart(Channel.HEART_RATE, Axis.TIME, 40)
        assertEquals(40, c.size)
        assertTrue(c.values.any { it == null }, "pauza je mezera")
        assertTrue(c.values.filterNotNull().all { it >= 140 }, "žádné nuly")
        assertEquals(0.0, c.xStart); assertEquals(200.0, c.xEnd)
    }

    @Test fun `distance axis has no gap because no distance was covered during the pause`() {
        val c = v.chart(Channel.HEART_RATE, Axis.DISTANCE, 20) // 22 bodů na 315 m: každý koš má aspoň jeden bod
        assertTrue(c.values.all { it != null }, "bez mezer")
        assertTrue(c.xEnd > 300)
    }

    @Test fun `chart range maps back to track points for linking with the route`() {
        val c = v.chart(Channel.SPEED, Axis.TIME, 40)
        val r = c.trackRange(0..39)
        assertEquals(0, r.first); assertTrue(r.last >= track.size - 3)
        val mid = c.trackRange(2..4)
        assertTrue(mid.first <= mid.last && mid.last < track.size)
        assertTrue(c.trackRange(39..0 + 0).first >= 0)
        assertEquals(0..0, ActivityView(track.take(2)).chart(Channel.HEART_RATE, Axis.TIME, 2).trackRange(0..0))
    }

    @Test fun `route keeps missing gps as null and the cursor snaps to the nearest positioned point`() {
        val route = v.route(); assertNull(route[4]); assertNotNull(route[3])
        assertEquals(3, v.nearestWithPosition(4)); assertEquals(0, v.nearestWithPosition(-5))
        assertNull(ActivityView(listOf(TrackPoint(0))).nearestWithPosition(0))
    }

    @Test fun `selected interval is summarised separately with its duration and matching pace`() {
        val full = v.summary(null)
        assertEquals(200.0, full.timeS); assertEquals(200.0 / (full.distanceM!! / 1000.0), full.paceSPerKm!!, 1e-9)
        val part = v.summary(0..5)
        assertTrue(part.timeS < full.timeS && (part.distanceM ?: 0.0) < full.distanceM)
        assertNull(ActivityView(emptyList()).summary(null).distanceM)
    }

    @Test fun `point details show dashes for missing values`() {
        val m = v.point(4).toMap()
        assertEquals("bez GPS", m["Poloha"]); assertEquals("—", m["Kadence"]); assertEquals("—", m["Výkon"]); assertEquals("10,8 km/h", m["Rychlost"]) // H1-14: rychlost v jednotkách uživatele, ne m/s
        assertEquals(emptyList(), v.point(999))
        assertTrue(v.hasChannel(Channel.HEART_RATE)); assertFalse(v.hasChannel(Channel.POWER))
    }
}

class EditorTest {
    private val run = WorkoutKind.RUN
    private fun km(target: TargetSpec = TargetSpec.None) = WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000), target)

    @Test fun `texts describe steps and repeats`() {
        val r = WorkoutNode.Repeat(4, listOf(km(TargetSpec.Pace(270, 285)), WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(90))))
        assertEquals("4× [ úsek · 1 km @ 4:37 /km → zotavení · 1:30 min ]", WorkoutText.describe(r))
        assertEquals("rozcvičení · 10 min", WorkoutText.describe(WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600))))
        val lap = WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.LapButton)
        assertEquals("Závěr" to "do stisknutí tlačítka Lap", WorkoutText.title(lap) to WorkoutText.detail(lap))
    }

    @Test fun `any two of distance, time and pace give the third`() {
        val f = StepForm.new(run)
        assertEquals("1", f.distance); assertNull(f.computed); assertEquals(km(), f.build())
        val byTime = f.time("4", "30")
        assertEquals(StepForm.Field.PACE to "4:30", byTime.computed to byTime.pace); assertEquals(km(TargetSpec.Pace(265, 275)), byTime.build())
        val byPace = f.pace("5:00").distance("10")
        assertEquals("50:00", "${byPace.minutes}:${byPace.seconds}")
        // Přepsání dopočítaného tempa pustí nejstarší zadanou hodnotu.
        val rewritten = byTime.pace("5:00")
        assertEquals(StepForm.Field.DISTANCE to "900", rewritten.computed to rewritten.distance); assertFalse(rewritten.inKm)
        assertEquals("", byTime.time("", "").pace, "tempo bez času nemá z čeho být")
    }

    @Test fun `step ends the way it was chosen and keeps what was entered`() {
        val timed = StepForm.new(run).end(StepForm.End.TIME)
        assertEquals("" to DurationSpec.Time(300), timed.distance to timed.build().duration)
        val paced = StepForm.new(run).time("4", "30").end(StepForm.End.TIME)
        assertEquals(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(270), TargetSpec.Pace(265, 275)), paced.build())
        assertEquals(DurationSpec.LapButton, paced.end(StepForm.End.LAP).build().duration)
    }

    @Test fun `editing a step without a change gives the same step`() {
        val targets = listOf(TargetSpec.None, TargetSpec.Pace(270, 285), TargetSpec.HeartRate(130, 145), TargetSpec.Cadence(170, 180))
        for (d in listOf(DurationSpec.Time(95), DurationSpec.Distance(1234), DurationSpec.Distance(400), DurationSpec.LapButton)) for (t in targets) {
            val s = WorkoutNode.Step(StepType.WARMUP, d, t)
            assertEquals(s, StepForm.of(run, s).also { assertTrue(it.ready, "$s") }.build())
        }
        assertEquals(TargetSpec.Pace(275, 281), StepForm.of(run, km(TargetSpec.Pace(270, 285))).copy(tolerance = 3).pace("4:38").build().target)
    }

    @Test fun `unreadable or half filled values are not silently dropped`() {
        val f = StepForm.new(run)
        for (bad in listOf(f.pace("4:75"), f.distance(""), f.distance("x"), f.time("a", ""), f.goal(StepForm.Goal.HEART).copy(from = "140"), f.end(StepForm.End.TIME).time("0", "00"))) assertFalse(bad.ready, "$bad")
        assertEquals(TargetSpec.HeartRate(140, 150), f.goal(StepForm.Goal.HEART).copy(from = "150", to = "140").build().target)
        val pool = StepForm.new(WorkoutKind.SWIM)
        assertEquals(DurationSpec.Distance(100), pool.build().duration); assertFalse(pool.distance("110").ready)
    }

    @Test fun `draft operations are immutable and bounds safe`() {
        val a = WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600)); val b = km()
        val d0 = WorkoutDraft.empty().rename("Tempo")
        val d = d0.add(a).add(b)
        assertEquals(0, d0.workout.nodes.size); assertEquals(listOf<WorkoutNode>(a, b), d.workout.nodes); assertTrue(d.valid)
        assertEquals(listOf<WorkoutNode>(b, a), d.move(NodePath(0), 1).workout.nodes); assertEquals(d, d.move(NodePath(0), -1)); assertEquals(d, d.move(NodePath(5), 1))
        assertEquals(listOf<WorkoutNode>(b), d.remove(NodePath(0)).workout.nodes); assertEquals(d, d.remove(NodePath(9))); assertEquals(d, d.set(NodePath(9), a))
        assertEquals(listOf<WorkoutNode>(a, a, b), d.duplicate(NodePath(0)).workout.nodes)
        assertEquals(0, d.kind(WorkoutKind.RIDE).workout.nodes.size, "změna sportu vymaže kroky"); assertEquals(d, d.kind(run))
        assertTrue(WorkoutDraft.empty().issues.any { it.path == "nodes" }, "prázdný trénink není platný")
    }

    @Test fun `steps inside a block are edited in place`() {
        val d = WorkoutDraft.empty().addInterval().addTo(0, km())
        val block = d.workout.nodes.single() as WorkoutNode.Repeat
        assertEquals(4 to 3, block.count to block.steps.size); assertTrue(d.valid)
        assertEquals(DurationSpec.Time(120), (d.at(NodePath(0, 1)) as WorkoutNode.Step).duration)
        val fast = km(TargetSpec.Pace(200, 210))
        assertEquals(fast, d.set(NodePath(0, 1), fast).at(NodePath(0, 1)))
        assertEquals(DurationSpec.Time(120), (d.move(NodePath(0, 1), 1).at(NodePath(0, 2)) as WorkoutNode.Step).duration)
        assertEquals(emptyList(), (1..3).fold(d) { x, _ -> x.remove(NodePath(0, 0)) }.workout.nodes, "prázdný blok zmizí")
        assertEquals(listOf(2, 7), listOf(d.repeats(0, 1), d.repeats(0, 7)).map { (it.workout.nodes[0] as WorkoutNode.Repeat).count })
        assertEquals(WorkoutNode.Repeat(4, listOf(km())), WorkoutDraft.empty().add(km()).wrap(0).at(NodePath(0)))
    }

}

class StatusTest {
    private val now = 10 * 86_400_000L

    @Test fun `api key expiry warns in the last week and after expiry`() {
        val day = 86_400_000L
        assertNull(Status.keyExpiry(null, now))
        assertEquals(false, Status.keyExpiry(now + 30 * day, now)!!.warn); assertTrue(Status.keyExpiry(now + 30 * day, now)!!.text.contains("30"))
        assertTrue(Status.keyExpiry(now + 3 * day, now)!!.warn); assertTrue(Status.keyExpiry(now - 1, now)!!.text.contains("vypršel"))
    }

    @Test fun `outbox line`() {
        val l = Status.outboxLine("projection.upsert", "daily/2026-10-20", "abcdef0123456789", DeliveryState.QUEUED, 2, "Failed")
        assertEquals("projection.upsert · daily/2026-10-20 → abcdef01", l.title); assertEquals("pokusů 2 · Failed", l.detail); assertEquals("Čeká na spojení", l.state)
        assertNull(Status.outboxLine("k", "o", "r", DeliveryState.ACKED, 0, null).detail)
    }
}
