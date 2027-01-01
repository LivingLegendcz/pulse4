package app.pulse4.android.ui

import app.pulse4.analytics.RunEffort
import app.pulse4.analytics.RunRecords
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.domain.Sport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

/** Nejlepší úseky všech vlastních běhů; spočítané si pamatuje [ActivityCache]. */
internal object RunRecordsLoader {
    const val KEY = "training.runEfforts.v1"

    /** Časy na [RunRecords.DISTANCES_M], záporný je z průměru běhu. */
    private val cache = ActivityCache(KEY, ListSerializer(Double.serializer().nullable))

    /** Nejdřív hned vydá, co už je spočítané, potom úplný výsledek. */
    fun watch(db: AppDatabase, settings: Settings): Flow<List<RunRecords.Run>> =
        combine(db.activities().allSummaries(), db.activities().trackIds()) { rows, tracks -> rows.filter(::counts) to tracks.toHashSet() }
            .conflate()
            .transform { (rows, tracks) -> load(db, settings, rows, tracks) { emit(it) } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    private fun counts(row: ActivitySummaryRow) = RunRecords.counts(Sport.entries.firstOrNull { it.name == row.sport } ?: Sport.OTHER, row.garminType)

    suspend fun load(db: AppDatabase, settings: Settings, rows: List<ActivitySummaryRow>, tracks: Set<String>, emit: suspend (List<RunRecords.Run>) -> Unit) =
        cache.load(settings, rows.associate { it.id to ActivityCache.stamp(it, it.id in tracks) }, { times(db, it) }) { known ->
            emit(rows.mapNotNull { r -> known[r.id]?.let { RunRecords.Run(r.id, r.startUtcMs, efforts(it)) } })
        }

    /** Už spočítané úseky podle aktivity, bez čtení tras: pro widget, který musí ukázat stejné tempo jako Tréninky. */
    fun remembered(settings: Settings): Map<String, List<RunEffort>> = cache.remembered(settings).mapValues { (_, times) -> efforts(times) }

    private fun times(db: AppDatabase, id: String): List<Double?> {
        val efforts = db.readActivity(id)?.let { RunRecords.effortsOf(it, db.readTrack(id)) }.orEmpty().associateBy { it.distanceM }
        return RunRecords.DISTANCES_M.map { d -> efforts[d]?.let { if (it.average) -it.timeS else it.timeS } }
    }

    private fun efforts(times: List<Double?>) = RunRecords.DISTANCES_M.zip(times).mapNotNull { (d, t) -> t?.let { RunEffort(d, kotlin.math.abs(it), average = it < 0) } }
}
