package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.provider.AreaState
import app.pulse4.provider.SyncArea
import app.pulse4.withings.HcChange
import app.pulse4.withings.HcRecord
import app.pulse4.withings.HealthConnectMapper
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface HcResult {
    data class Done(val upserts: Int, val deletions: Int, val mode: HealthConnectMapper.Plan) : HcResult
    data object Unavailable : HcResult
    data object NoPermission : HcResult
    /** Běh na pozadí bez oprávnění READ_HEALTH_DATA_IN_BACKGROUND: tiše přeskočeno, data se načtou v popředí. */
    data object ForegroundOnly : HcResult
}

/** Stav Health Connect pro kartu v nastavení. */
data class HcStatus(
    val sdkStatus: Int,
    val granted: Boolean,
    val backgroundGranted: Boolean,
    val historyGranted: Boolean,
) {
    val available: Boolean get() = sdkStatus == HealthConnectClient.SDK_AVAILABLE
    val needsProviderUpdate: Boolean get() = sdkStatus == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
}

/**
 * Health Connect jako nezávislá cesta pro váhu a složení těla (bez Withings účtu v aplikaci). Ne všechny metriky Withings se
 * do Health Connect dostávají; přejímací test porovná hodnoty se zdrojovým měřením. Mapování, tombstony a deduplikace
 * jsou v JVM modulu `connector-withings` (testované); tato třída je tenký adaptér nad Androidem.
 */
class HealthConnectSource(private val context: Context, private val sl: ServiceLocator) {
    val permissions: Set<String> = setOf(
        HealthPermission.getReadPermission(WeightRecord::class),
        HealthPermission.getReadPermission(BodyFatRecord::class),
    )
    /**
     * Čtení na pozadí (deklarované v manifestu) se žádá volitelně spolu se základními oprávněními; bez něj se
     * Health Connect synchronizuje jen při otevření aplikace. Historie před 30denním oknem se záměrně nežádá.
     */
    val optionalPermissions: Set<String> = setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)

    /** Oprávnění, o která žádá karta Health Connect (základní + volitelné). */
    val requestedPermissions: Set<String> get() = permissions + optionalPermissions

    private val syncMutex = Mutex()

    fun available() = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    suspend fun status(): HcStatus {
        val sdk = HealthConnectClient.getSdkStatus(context)
        if (sdk != HealthConnectClient.SDK_AVAILABLE) return HcStatus(sdk, granted = false, backgroundGranted = false, historyGranted = false)
        val granted = runCatchingCancellable { HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
        return HcStatus(
            sdk,
            granted = granted.containsAll(permissions),
            backgroundGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted,
            historyGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted,
        )
    }

    private fun recordAttemptError(nowMs: Long, error: String) {
        val store = RoomAreaStateStore(sl.db, "hc.")
        val prev = store.get(SyncArea.WEIGHT)
        store.put(
            SyncArea.WEIGHT,
            prev.copy(
                lastAttemptMs = nowMs,
                lastError = error,
            )
        )
    }

    suspend fun sync(nowMs: Long, background: Boolean): HcResult = syncMutex.withLock {
        if (!available()) {
            recordAttemptError(nowMs, "Health Connect není dostupný")
            return@withLock HcResult.Unavailable
        }
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        if (!granted.containsAll(permissions)) {
            recordAttemptError(nowMs, "Chybí oprávnění Health Connect")
            return@withLock HcResult.NoPermission
        }
        if (background && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
            // Není to chyba: bez oprávnění na pozadí se čte při otevření aplikace (Pulse4App.onAppForeground).
            return@withLock HcResult.ForegroundOnly
        }

        val s = sl.settings
        val zone = s.zoneId
        val origins = s.healthConnectOrigins
        val token = s.healthConnectToken?.takeIf { it.isNotBlank() }
        val db = sl.db
        val historyDays = if (HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted) 365L else 29L

        suspend fun readWindow(): List<HcRecord> {
            val range = TimeRangeFilter.between(Instant.ofEpochMilli(nowMs - historyDays * 86_400_000L), Instant.ofEpochMilli(nowMs))
            val out = ArrayList<HcRecord>()
            var pageToken: String? = null
            var pages = 0
            do {
                val r = client.readRecords(ReadRecordsRequest(WeightRecord::class, range, pageToken = pageToken))
                r.records.forEach { out += HcRecord(it.metadata.id, MetricType.WEIGHT, it.time.toEpochMilli(), it.zoneOffset?.totalSeconds, it.weight.inKilograms, it.metadata.dataOrigin.packageName, it.metadata.lastModifiedTime.toEpochMilli()) }
                pageToken = r.pageToken
            } while (pageToken != null && ++pages < 500 && out.size < 100_000)
            pageToken = null
            pages = 0
            do {
                val r = client.readRecords(ReadRecordsRequest(BodyFatRecord::class, range, pageToken = pageToken))
                r.records.forEach { out += HcRecord(it.metadata.id, MetricType.BODY_FAT, it.time.toEpochMilli(), it.zoneOffset?.totalSeconds, it.percentage.value, it.metadata.dataOrigin.packageName, it.metadata.lastModifiedTime.toEpochMilli()) }
                pageToken = r.pageToken
            } while (pageToken != null && ++pages < 500 && out.size < 100_000)
            return out
        }

        suspend fun newToken() = client.getChangesToken(ChangesTokenRequest(setOf(WeightRecord::class, BodyFatRecord::class)))

        try {
            var mode = HealthConnectMapper.plan(token != null, tokenExpired = false)
            var applied: app.pulse4.withings.HcApplied
            var tokenToSave: String? = null
            if (token != null) {
                val changes = ArrayList<HcChange>()
                var t: String = token; var expired = false; var changePages = 0
                do {
                    val r = client.getChanges(t)
                    if (r.changesTokenExpired) { expired = true; break }
                    r.changes.forEach { c ->
                        when (c) {
                            is UpsertionChange -> when (val rec = c.record) {
                                is WeightRecord -> changes += HcChange.Upsert(HcRecord(rec.metadata.id, MetricType.WEIGHT, rec.time.toEpochMilli(), rec.zoneOffset?.totalSeconds, rec.weight.inKilograms, rec.metadata.dataOrigin.packageName, rec.metadata.lastModifiedTime.toEpochMilli()))
                                is BodyFatRecord -> changes += HcChange.Upsert(HcRecord(rec.metadata.id, MetricType.BODY_FAT, rec.time.toEpochMilli(), rec.zoneOffset?.totalSeconds, rec.percentage.value, rec.metadata.dataOrigin.packageName, rec.metadata.lastModifiedTime.toEpochMilli()))
                                else -> Unit
                            }
                            is DeletionChange -> changes += HcChange.Delete(c.recordId)
                        }
                    }
                    t = r.nextChangesToken
                    if (!r.hasMore || ++changePages >= 500 || changes.size >= 100_000) break
                } while (true)
                if (expired) {
                    // Token vypršel (30 dní): okno se načte znovu, deduplikuje a co chybí, dostane tombstone.
                    mode = HealthConnectMapper.plan(true, true)
                    val from = nowMs - historyDays * 86_400_000L
                    tokenToSave = newToken()
                    applied = HealthConnectMapper.reread(readWindow(), db.observations().idsIn(Provider.HEALTH_CONNECT.name, from, nowMs).toSet(), zone, origins)
                } else {
                    applied = HealthConnectMapper.apply(changes, zone, origins)
                    tokenToSave = t
                }
            } else {
                // Token PŘED čtením okna: co se zapíše během čtení, přijde v dalších změnách (jinak by se ztratilo).
                tokenToSave = newToken()
                applied = HealthConnectMapper.reread(readWindow(), emptySet(), zone, origins)
            }
            db.runInTransaction {
                db.observations().upsert(applied.upserts.map { it.toRow() })
                if (applied.deletedObservationIds.isNotEmpty()) db.observations().markDeleted(applied.deletedObservationIds)
            }
            if (tokenToSave != null) {
                s.healthConnectToken = tokenToSave
            }
            // Stav po zdroji (čas posledního úspěchu) – oddělený od Garminu.
            RoomAreaStateStore(db, "hc.").put(SyncArea.WEIGHT, AreaState(null, nowMs, nowMs, null, null))
            return@withLock HcResult.Done(applied.upserts.size, applied.deletedObservationIds.size, mode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordAttemptError(nowMs, e.message ?: e.javaClass.simpleName)
            throw e
        }
    }
}
