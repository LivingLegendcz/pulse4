package app.pulse4.android.ui

import app.pulse4.analytics.RunEffort
import app.pulse4.analytics.RunRecords
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.domain.Sport
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.Serializable

/** Nejlepší úseky všech vlastních běhů; spočítané si pamatuje [ActivityCache]. */
internal object RunRecordsLoader {
    const val KEY = "training.runEfforts.v2"

    /** Časy na [RunRecords.DISTANCES_M], záporný je z průměru běhu; [wrong] viz [RunRecords.Measured.distanceWrong]. */
    @Serializable
    private data class Stored(val s: List<Double?>, val wrong: Boolean = false)

    private val cache = ActivityCache(KEY, Stored.serializer())

    /** Nejdřív hned vydá, co už je spočítané, potom úplný výsledek. */
    fun watch(db: AppDatabase, settings: Settings): Flow<List<RunRecords.Run>> =
        combine(db.activities().allSummaries(), db.activities().trackIds()) { rows, tracks -> rows.filter(::counts) to tracks.toHashSet() }
            .conflate()
            .transform { (rows, tracks) -> load(db, settings, rows, tracks) { emit(it) } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    private fun counts(row: ActivitySummaryRow) = RunRecords.counts(Sport.entries.firstOrNull { it.name == row.sport } ?: Sport.OTHER, row.garminType)

    suspend fun load(db: AppDatabase, settings: Settings, rows: List<ActivitySummaryRow>, tracks: Set<String>, emit: suspend (List<RunRecords.Run>) -> Unit) =
        cache.load(settings, rows.associate { it.id to ActivityCache.stamp(it, it.id in tracks) }, { stored(db, it) }) { known ->
            val runs = measured(known)
            emit(rows.mapNotNull { r -> runs[r.id]?.let { RunRecords.Run(r.id, r.startUtcMs, it) } })
        }

    /** Už spočítané úseky podle aktivity, bez čtení tras: pro widget, který musí ukázat stejné tempo jako Tréninky. */
    fun remembered(settings: Settings): Map<String, RunRecords.Measured> = measured(cache.remembered(settings))

    private fun stored(db: AppDatabase, id: String): Stored {
        val run = db.readActivity(id)?.let { RunRecords.measure(it, db.readTrack(id)) } ?: return Stored(emptyList())
        val efforts = run.efforts.associateBy { it.distanceM }
        return Stored(RunRecords.DISTANCES_M.map { d -> efforts[d]?.let { if (it.average) -it.timeS else it.timeS } }, run.distanceWrong)
    }

    private fun measured(known: Map<String, Stored>) = RunRecords.believable(
        known.mapValues { (_, k) ->
            RunRecords.Measured(RunRecords.DISTANCES_M.zip(k.s).mapNotNull { (d, t) -> t?.let { RunEffort(d, abs(it), average = it < 0) } }, k.wrong)
        },
    )
}
