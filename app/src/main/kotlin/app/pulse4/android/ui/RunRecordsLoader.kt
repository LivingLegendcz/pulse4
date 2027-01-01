package app.pulse4.android.ui

import app.pulse4.analytics.RunEffort
import app.pulse4.analytics.RunRecords
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.domain.Activity
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Nejlepší úseky všech vlastních běhů. Rozbalit trasy stovek běhů trvá, proto se spočítané úseky pamatují v nastavení
 * (šifrovaná databáze; do zálohy nejdou) a znovu se počítá jen běh, který je nový nebo se změnil.
 */
internal object RunRecordsLoader {
    const val KEY = "training.runEfforts.v1"
    private const val SAVE_EVERY = 40

    /** [stamp] pozná změněný běh (ořez, doplněná trasa), [times] jsou časy na [RunRecords.DISTANCES_M], záporný je z průměru běhu. */
    @Serializable
    private data class Known(val stamp: String, val times: List<Double?>)

    private val codec = MapSerializer(String.serializer(), Known.serializer())

    /** Nejdřív hned vydá, co už je spočítané, potom úplný výsledek. */
    fun watch(db: AppDatabase, settings: Settings): Flow<List<RunRecords.Run>> =
        combine(db.activities().allSummaries(), db.activities().trackIds()) { rows, tracks -> rows.filter(::counts) to tracks.toHashSet() }
            .conflate()
            .transform { (rows, tracks) -> load(db, settings, rows, tracks) { emit(it) } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    private fun counts(row: ActivitySummaryRow) = RunRecords.counts(Sport.entries.firstOrNull { it.name == row.sport } ?: Sport.OTHER, row.garminType)

    suspend fun load(db: AppDatabase, settings: Settings, rows: List<ActivitySummaryRow>, tracks: Set<String>, emit: suspend (List<RunRecords.Run>) -> Unit) {
        val stored = stored(settings)
        val stamps = rows.associate { it.id to "${it.startUtcMs}|${it.distanceM}|${it.durationS}|${it.id in tracks}" }
        val known = stored.filterTo(HashMap()) { (id, k) -> stamps[id] == k.stamp }
        fun save() = settings.put(KEY, Wire.json.encodeToString(codec, known))
        fun runs() = rows.mapNotNull { r -> known[r.id]?.let { RunRecords.Run(r.id, r.startUtcMs, it.efforts()) } }

        val missing = rows.filter { it.id !in known }
        if (missing.isNotEmpty() && known.isNotEmpty()) emit(runs())
        missing.forEachIndexed { i, row ->
            currentCoroutineContext().ensureActive()
            known[row.id] = Known(stamps.getValue(row.id), times(db, row.id))
            if ((i + 1) % SAVE_EVERY == 0) save()
        }
        if (missing.isNotEmpty() || known.size != stored.size) save()
        emit(runs())
    }

    private fun stored(settings: Settings): Map<String, Known> =
        settings.getRaw(KEY)?.let { runCatchingCancellable { Wire.json.decodeFromString(codec, it) }.getOrNull() }.orEmpty()

    /** Už spočítané úseky podle aktivity, bez čtení tras: pro widget, který musí ukázat stejné tempo jako Tréninky. */
    fun remembered(settings: Settings): Map<String, List<RunEffort>> = stored(settings).mapValues { (_, k) -> k.efforts() }

    private fun times(db: AppDatabase, id: String): List<Double?> {
        val activity = db.activities().get(id)?.let { runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), it.json) }.getOrNull() }
        val track = runCatchingCancellable { db.activities().track(id)?.let { Wire.json.decodeFromString(ListSerializer(TrackPoint.serializer()), it.json) } }.getOrNull()
        val efforts = activity?.let { RunRecords.effortsOf(it, track.orEmpty()) }.orEmpty().associateBy { it.distanceM }
        return RunRecords.DISTANCES_M.map { d -> efforts[d]?.let { if (it.average) -it.timeS else it.timeS } }
    }

    private fun Known.efforts() = RunRecords.DISTANCES_M.zip(times).mapNotNull { (d, t) -> t?.let { RunEffort(d, kotlin.math.abs(it), average = it < 0) } }
}
