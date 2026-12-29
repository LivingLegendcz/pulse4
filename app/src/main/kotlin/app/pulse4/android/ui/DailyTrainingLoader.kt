package app.pulse4.android.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.Readiness
import app.pulse4.analytics.SessionEffort
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.Settings
import app.pulse4.android.di.ImportService
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricType
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.BirthDatePolicy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val ADULT_AGE = 18
private const val DAY_MS = 86_400_000L
/** Zdroj, ze kterého nic nepřišlo měsíc, už člověk nejspíš nepoužívá; platí pro něj jen uložené aktivity. */
private const val SOURCE_ABANDONED_DAYS = 30

/**
 * Návrh na dnešní trénink z databáze. Volejte mimo hlavní vlákno. `dataMs` jsou časy, kdy naposledy přišla data ze
 * zdrojů, které se stahují samy: úspěšné stažení účtu a měření přečtená přímo z hodinek.
 */
internal object DailyTrainingLoader {
    fun load(
        db: AppDatabase, settings: Settings, zone: ZoneId, nowMs: Long, readiness: Readiness.Inputs, night: NightDeviation.Result<MetricType>, dataMs: List<Long>,
    ): DailyTraining.Result {
        val birthDate = BirthDatePolicy.fromStored(settings.getRaw(KEY_BIRTH_DATE))
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val sessions = db.activities().since(nowMs - DailyTraining.HISTORY_DAYS * DAY_MS).mapNotNull { row ->
            val activity = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrNull()
            activity?.takeUnless { isMultisportLeg(it) }?.let { SessionEffort.rate(it, settings.hrMaxReference(today)?.bpm) }
        }
        return DailyTraining.evaluate(
            DailyTraining.Input(
                nowMs = nowMs,
                zone = zone,
                sessions = sessions,
                readiness = Readiness.evaluate(readiness).verdict,
                nightBelow = (night as? NightDeviation.Result.Day)?.below,
                lastDataMs = dataMs.filter { it <= nowMs }.maxOrNull()?.takeIf { nowMs - it < SOURCE_ABANDONED_DAYS * DAY_MS },
                adult = birthDate != null && BirthDatePolicy.ageYears(birthDate, today) >= ADULT_AGE,
                planned = planned(db, settings, today),
            )
        )
    }

    /** Úseky multisportu (triatlon) jsou uložené i zvlášť; počítá se jen celek. */
    private fun isMultisportLeg(a: Activity) =
        ImportService.isMultisportLegId(a.id) || "multisport-leg" in a.tags || a.tags.any { it.startsWith("parent:") }

    /** Trénink z vlastního plánu na dnešek; při více trénincích ten s intervaly. Bez založeného plánu nic nevytváří. */
    private fun planned(db: AppDatabase, settings: Settings, today: LocalDate): DailyTraining.Planned? {
        val planId = settings.getRaw(Settings.KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }
        val workouts = planId?.let { runCatchingCancellable { RoomPlanStore(db).head(it) }.getOrNull() }?.workouts.orEmpty()
        return workouts.filter { it.date == today.toString() }
            .map { sw -> DailyTraining.Planned(sw.workout.name, intervals = sw.workout.nodes.any { it is WorkoutNode.Repeat }) }
            .maxByOrNull { it.intervals }
    }
}
