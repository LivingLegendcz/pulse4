package app.pulse4.android.di

import app.pulse4.android.data.ExportRow
import app.pulse4.android.data.PlanDao
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.provider.ProviderError
import app.pulse4.sync.Wire
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.ExportRunner
import app.pulse4.training.GarminWorkoutApi
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.Workout
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Export tréninku do Garminu: fronta kroků s vlastním stavem. Zapisuje do účtu vlastníka tohoto telefonu –
 * právo upravovat plán neznamená právo přihlásit se do cizího Garminu. Nejednoznačný timeout zastaví další mutace.
 *
 * Záznam se ukládá před prvním vzdáleným voláním a po každém kroku ([ExportRunner] dostává [store] jako `save`),
 * takže po pádu procesu uprostřed exportu zůstane v databázi značka i ID tréninku a další pokus nezaloží druhý.
 * Exporty běží po jednom: druhé klepnutí počká a naváže na uložený záznam prvního.
 */
class ExportService internal constructor(
    private val plans: () -> PlanDao,
    private val api: () -> GarminWorkoutApi,
    private val ensureSession: () -> Boolean,
) {
    constructor(sl: ServiceLocator) : this({ sl.db.plans() }, { sl.garminExt }, { sl.garminExt.ensureSession() })

    private val json = Wire.json
    private val lock = Any()

    fun records(planId: String): List<ExportRecord> =
        plans().exports(planId).map { json.decodeFromString(ExportRecord.serializer(), it.json) }

    private fun store(r: ExportRecord) {
        plans().putExport(ExportRow(r.exportId, r.planId, r.scheduledWorkoutId, json.encodeToString(ExportRecord.serializer(), r)))
    }

    /** Hodinky trénink převzaly přímo přes Bluetooth. Kroky exportu do účtu zůstávají, jak jsou. */
    fun markDelivered(planId: String, sw: ScheduledWorkout, atMs: Long): Unit = synchronized(lock) {
        val rec = records(planId).firstOrNull { it.scheduledWorkoutId == sw.id } ?: ExportRecord(UUID.randomUUID().toString(), planId, 0, sw.id, sw.date)
        store(rec.movedTo(sw.date).copy(deliveredAs = sw.workout.watchKind, deviceVerifiedEvidence = "${ExportRecord.BLUETOOTH}$atMs", message = null))
    }

    /** Trénink je v kalendáři Coros; na stavu v Garminu to nic nemění. */
    fun markInCoros(planId: String, sw: ScheduledWorkout): Unit = synchronized(lock) {
        val rec = records(planId).firstOrNull { it.scheduledWorkoutId == sw.id } ?: ExportRecord(UUID.randomUUID().toString(), planId, 0, sw.id, sw.date)
        store(rec.copy(corosDate = sw.date))
    }

    fun run(
        planId: String,
        revision: Long,
        scheduledWorkoutId: String,
        date: String,
        w: Workout,
        forceOverwrite: Boolean = false,
    ): ExportOutcome = synchronized(lock) {
        val existing = records(planId).firstOrNull { it.scheduledWorkoutId == scheduledWorkoutId }
        val rec = existing ?: ExportRecord(UUID.randomUUID().toString(), planId, revision, scheduledWorkoutId, date)
        if (!ensureSession()) throw ProviderError.Unauthorized()
        // Trénink přesunutý v plánu: položka kalendáře ze starého dne neplatí a nový den se musí naplánovat znovu.
        // O tom, co je teď v hodinkách, řekne až nové odeslání.
        var last = rec.movedTo(date).copy(revision = revision, deviceVerifiedEvidence = null)
        try {
            ExportRunner(api(), save = { last = it; store(it) }).run(last, w, forceOverwrite)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // Runner ukládá poslední stav i po nečekané chybě konektoru; sem se dostane jen selhání samotného zápisu
            // do databáze. Volajícímu vrátíme poslední známý stav místo pádu.
            PLog.w("ExportService", e) { "Export record could not be stored" }
            ExportOutcome.Failed(last.copy(message = tr("Stav exportu se nepodařilo uložit; zkuste to znovu", "The export state could not be saved; try again")))
        }
    }
}
