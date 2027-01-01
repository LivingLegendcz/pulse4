package app.pulse4.android.ui

import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.di.GarminActivityReconcile
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.Sport
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.fit.FitRecovery
import app.pulse4.fit.FitRecoveryHr
import app.pulse4.physio.ActivityRecovery
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.RecoverySource
import app.pulse4.sync.Wire
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Poklesy tepu z uložených aktivit: ze zastavení uvnitř trasy a z měření, které si po aktivitě udělaly samy hodinky.
 * To druhé je jen v původním souboru FIT, který si aplikace ukládá zapečetěný, takže se najde i u starších aktivit.
 */
internal object ActivityRecoveryLoader {
    private const val FIT_KEY = "recovery.fit.v1"
    private const val SUFFIX = ".fit.enc"

    /** Zastavení a hodinky: okamžik, tep na konci zátěže a pokles; prázdné, když v aktivitě není z čeho počítat. */
    private val cache = ActivityCache("recovery.activities.v1", MapSerializer(String.serializer(), ListSerializer(Long.serializer())))

    /** Podle souboru: začátek aktivity, čas měření a tep; prázdné, když v souboru měření není. */
    private val fitCodec = MapSerializer(String.serializer(), ListSerializer(Long.serializer()))

    fun watch(sl: ServiceLocator): Flow<List<HrRecovery>> =
        combine(sl.db.activities().allSummaries(), sl.db.activities().trackIds()) { rows, tracks -> rows to tracks.toHashSet() }
            .conflate()
            .transform { (rows, tracks) -> load(sl.db, sl.settings, File(sl.context.noBackupFilesDir, "fit"), sl.sealedFiles::open, rows, tracks) { emit(it) } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** Nejdřív vydá výsledky podle už přečtených souborů, potom přečte nové. */
    suspend fun load(
        db: AppDatabase, settings: Settings, fitDir: File, open: (ByteArray) -> ByteArray,
        rows: List<ActivitySummaryRow>, tracks: Set<String>, emit: suspend (List<HrRecovery>) -> Unit,
    ) {
        val withTrack = rows.filter { it.id in tracks }
        val known = settings.getRaw(FIT_KEY)?.let { runCatchingCancellable { Wire.json.decodeFromString(fitCodec, it) }.getOrNull() }.orEmpty()
        activities(db, settings, withTrack, known, emit)
        val files = fitDir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty().associateBy { it.name.removeSuffix(SUFFIX) }
        if (files.keys == known.keys) return
        val all = files.mapValues { (hash, file) ->
            currentCoroutineContext().ensureActive()
            known[hash] ?: runCatchingCancellable { FitRecovery.read(open(file.readBytes())) }.getOrNull()
                ?.let { listOf(it.activityStartMs, it.measuredAtMs, it.bpm.toLong()) }.orEmpty()
        }
        settings.put(FIT_KEY, Wire.json.encodeToString(fitCodec, all))
        if (all.values.any { it.isNotEmpty() }) activities(db, settings, withTrack, all, emit)
    }

    private suspend fun activities(db: AppDatabase, settings: Settings, rows: List<ActivitySummaryRow>, fits: Map<String, List<Long>>, emit: suspend (List<HrRecovery>) -> Unit) {
        val measured = fits.values.filter { it.size == 3 }.map { (start, at, bpm) -> FitRecoveryHr(start, at, bpm.toInt()) }
        val byId = rows.associate { r -> r.id to measured.firstOrNull { abs(it.activityStartMs - r.startUtcMs) <= GarminActivityReconcile.TWIN_TOLERANCE_MS } }
        val stamps = rows.associate { it.id to ActivityCache.stamp(it, hasTrack = true) + "|" + byId[it.id]?.bpm }
        cache.load(settings, stamps, { compute(db, it, byId[it]) }) { known ->
            emit(known.flatMap { (id, found) -> found.map { (source, v) -> HrRecovery(v[0], RecoverySource.valueOf(source), v[1].toInt(), v[2].toInt(), activityId = id) } }.sortedBy { it.atMs })
        }
    }

    private fun compute(db: AppDatabase, id: String, watch: FitRecoveryHr?): Map<String, List<Long>> {
        val sport = db.readActivity(id)?.sport ?: Sport.OTHER
        if (watch == null && !ActivityRecovery.counts(sport)) return emptyMap()
        val track = db.readTrack(id)
        val beats = track.mapNotNull { p -> p.heartRate?.let { p.tMs to it } }
        return listOfNotNull(ActivityRecovery.ofTrack(id, sport, track), watch?.let { ActivityRecovery.ofWatch(id, beats, it.measuredAtMs, it.bpm) })
            .associate { it.source.name to listOf(it.atMs, it.startBpm.toLong(), it.drop.toLong()) }
    }
}
