package app.pulse4.android.di

import app.pulse4.android.data.RoomPlanStore
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.garmin.ble.WatchUpload
import app.pulse4.training.ExportRecord
import app.pulse4.training.RemoteScheduled
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.WatchFileId
import app.pulse4.training.WatchFit
import app.pulse4.training.WatchWorkout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Kalendář tréninků v účtu Garmin a jejich soubory v podobě, jakou dostávají hodinky. */
interface WatchCalendarApi {
    fun listCalendar(from: String, to: String): List<RemoteScheduled>
    fun downloadWorkoutFit(id: String): ByteArray
}

/**
 * Odeslání tréninku přes Bluetooth rovnou do hodinek, bez čekání na synchronizaci Garmin Connect.
 *
 * Hodinky s každým rozvrhem nahradí celý svůj kalendář, proto se s tréninkem pošle všechno, co v něm na nejbližší dny
 * má být: tréninky z kalendáře účtu a ty, které už Pulse4 přímo poslalo. Trénink, který je i v účtu, jde do hodinek
 * v souboru od Garminu, aby ho pozdější synchronizace Garmin Connect nahradila a nepřidala podruhé.
 */
class WatchWorkouts internal constructor(
    private val plan: (planId: String) -> List<ScheduledWorkout>,
    private val exports: ExportService,
    /** `null` = účet Garmin není připojený. */
    private val account: () -> WatchCalendarApi?,
    private val upload: suspend (suspend () -> List<WatchUpload>) -> Unit,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(sl: ServiceLocator) : this(
        plan = { RoomPlanStore(sl.db).head(it)?.workouts.orEmpty() },
        exports = sl.exportService,
        account = { sl.garminExt.takeIf { api -> runCatchingCancellable { api.ensureSession() }.getOrDefault(false) } },
        upload = sl.garminDirect::upload,
        zone = { ZoneId.of(sl.settings.zoneId) },
    )

    /**
     * Pošle [sw] a zapíše, že ho hodinky převzaly. Neúspěch vyhodí výjimku ze spojení s hodinkami.
     *
     * [onLinked] zapíše trénink do účtu, a to až když hodinky odpoví: když se spojit nepodaří, v účtu nic nepřibude
     * a uživatel se může rozhodnout sám.
     */
    suspend fun send(planId: String, sw: ScheduledWorkout, onLinked: suspend () -> Unit = {}) {
        PLog.i(TAG) { "workout upload asked" }
        runCatchingCancellable { write(planId, sw, onLinked) }
            .onFailure { PLog.w(TAG) { "workout upload failed: ${it.javaClass.simpleName}" } }
            .getOrThrow()
        PLog.i(TAG) { "workout upload taken by the watch" }
        exports.markDelivered(planId, sw, now())
    }

    private suspend fun write(planId: String, sw: ScheduledWorkout, onLinked: suspend () -> Unit) {
        upload {
            onLinked()
            val calendar = calendar(planId, sw)
            // Nejdřív rozvrh, potom tréninky, na které odkazuje; stejné pořadí má i Garmin Connect.
            listOf(WatchUpload(WatchUpload.SCHEDULE, WatchFit.schedule(calendar, PLAN_NAME, now()))) +
                calendar.distinctBy { it.id }.map { WatchUpload(WatchUpload.WORKOUT, it.fit) }.also { PLog.i(TAG) { "watch linked, workouts to send: ${it.size}" } }
        }
    }

    private fun calendar(planId: String, sw: ScheduledWorkout): List<WatchWorkout> {
        // Rozvrh začíná vždycky dneškem: trénink na pozítří nesmí z hodinek vymazat ten dnešní.
        val today = Instant.ofEpochMilli(now()).atZone(zone()).toLocalDate()
        val from = today.toString()
        val last = today.plusDays(DAYS_AHEAD).toString()
        val records = exports.records(planId).associateBy { it.scheduledWorkoutId }
        val planned = plan(planId).filter { it.date in from..last && it.id != sw.id }
        val remote = fromAccount(from, last)
        fun key(w: ScheduledWorkout) = records[w.id]?.garminWorkoutId?.let { "${w.date} $it" }
        // Trénink, který má mít v hodinkách jinou aktivitu než v účtu, jde z telefonu; soubor z účtu by ho vrátil do té staré.
        fun inAccount(w: ScheduledWorkout) = key(w)?.takeIf { records.getValue(w.id).fits(w.workout) }?.let { remote[it] }
        val mine = inAccount(sw) ?: own(sw)
        val sentBefore = planned.filter { records[it.id].deliveredOn(it.date) && inAccount(it) == null }
        val others = (remote - (sentBefore + sw).mapNotNull(::key).toSet()).values + sentBefore.map(::own)
        return listOf(mine) + others.sortedBy { it.date }.take(MAX_WORKOUTS - 1)
    }

    /** Tréninky z kalendáře účtu podle dne a čísla. Co nejde stáhnout, chybí; do hodinek to doplní Garmin Connect. */
    private fun fromAccount(from: String, to: String): Map<String, WatchWorkout> {
        val api = account() ?: return emptyMap()
        val entries = runCatchingCancellable { api.listCalendar(from, to) }.onFailure { warn(it) }.getOrDefault(emptyList())
        val files = HashMap<String, Pair<WatchFileId, ByteArray>?>()
        return entries.sortedBy { it.date }.take(MAX_WORKOUTS).mapNotNull { e ->
            val file = files.getOrPut(e.workoutId) {
                runCatchingCancellable { api.downloadWorkoutFit(e.workoutId).let { identify(it) to it } }.onFailure { warn(it) }.getOrNull()
            }
            file?.let { (id, fit) -> "${e.date} ${e.workoutId}" to WatchWorkout(e.date, id, fit) }
        }.toMap()
    }

    private fun identify(fit: ByteArray): WatchFileId {
        val info = (FitHealthImporter.parse(fit) as? FitHealthResult.Ok)?.health?.info
        return WatchFileId(
            requireNotNull(info?.manufacturer) { "manufacturer missing" }, info.product ?: 0,
            requireNotNull(info.serialNumber) { "serial number missing" }, requireNotNull(info.timeCreatedMs) { "creation time missing" },
        )
    }

    private fun own(sw: ScheduledWorkout) = WatchFit.workout(sw.workout, sw.id, sw.date)
    private fun ExportRecord?.deliveredOn(date: String) = this != null && deviceVerifiedEvidence != null && this.date == date
    private fun warn(e: Throwable) = PLog.w(TAG) { "Garmin calendar not complete: ${e.javaClass.simpleName}" }

    companion object {
        private const val TAG = "WatchWorkouts"
        private const val PLAN_NAME = "Pulse4"

        /** Hodinky mají na tréninky omezené místo a přes Bluetooth je smazat nejde: jen dnešek a nejbližších pár dní. */
        const val DAYS_AHEAD = 6L
        private const val MAX_WORKOUTS = 10

        /** Vejde se trénink na [day] do rozvrhu, který hodinky dostávají? */
        fun fits(day: LocalDate, today: LocalDate): Boolean = day in today..today.plusDays(DAYS_AHEAD)
    }
}
