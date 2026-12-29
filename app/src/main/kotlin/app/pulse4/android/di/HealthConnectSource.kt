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
import app.pulse4.domain.ImportFilter
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.tr
import app.pulse4.provider.AreaState
import app.pulse4.provider.SyncArea
import app.pulse4.withings.HcApplied
import app.pulse4.withings.HcChange
import app.pulse4.withings.HcRecord
import app.pulse4.withings.HealthConnectMapper
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface HcResult {
    /** [skipped] = záznamy, které nešlo převzít (hodnota mimo fyzikální rozsah); nikdy kvůli aplikaci, která je zapsala. */
    data class Done(val upserts: Int, val deletions: Int, val mode: HealthConnectMapper.Plan, val skipped: Int = 0) : HcResult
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

/** Aplikace, která do Health Connect zapsala načtená měření, a zda je uživatel chce započítat. */
data class HcOrigin(val packageName: String, val records: Int, val latestUtcMs: Long, val counted: Boolean)

/** Jedna stránka změn z Health Connect. [expired] = token už neplatí a okno se musí načíst znovu. */
internal class HcChangesPage(val changes: List<HcChange>, val nextToken: String, val hasMore: Boolean, val expired: Boolean)

/** Čtení z Health Connect oddělené od Androidu, aby šla pravidla synchronizace ověřit testem na JVM. */
internal interface HcReader {
    suspend fun newToken(): String
    suspend fun changes(token: String): HcChangesPage
    suspend fun read(fromMs: Long, toMs: Long): List<HcRecord>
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
     * Health Connect synchronizuje jen při otevření aplikace. Oprávnění k historii se záměrně nežádá: bez něj
     * Health Connect vrací data nejvýš 30 dní před prvním udělením oprávnění a vše pozdější.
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
            recordAttemptError(nowMs, tr("Health Connect není dostupný", "Health Connect is not available"))
            return@withLock HcResult.Unavailable
        }
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        if (!granted.containsAll(permissions)) {
            recordAttemptError(nowMs, tr("Chybí oprávnění Health Connect", "The Health Connect permission is missing"))
            return@withLock HcResult.NoPermission
        }
        if (background && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
            // Není to chyba: bez oprávnění na pozadí se čte při otevření aplikace (Pulse4App.onAppForeground).
            return@withLock HcResult.ForegroundOnly
        }

        importFrom(ClientReader(client), nowMs)
    }

    /**
     * Jádro synchronizace nad [reader]: změny podle tokenu, při neplatném tokenu nové čtení od posledního úspěchu.
     * Načítají se záznamy všech aplikací; uživatelova vyřazení („Cizí“) se uplatní stejně jako u Withings a CSV.
     */
    internal suspend fun importFrom(reader: HcReader, nowMs: Long): HcResult.Done {
        val s = sl.settings
        val zone = s.zoneId
        val db = sl.db
        val areaStore = RoomAreaStateStore(db, "hc.")
        try {
            val lastSuccessMs = areaStore.get(SyncArea.WEIGHT).lastSuccessMs
            val token = s.healthConnectToken?.takeIf { it.isNotBlank() }
            // Starší verze zahazovaly záznamy jiných aplikací než Withings; změnový token je už nikdy nevrátí.
            val rulesChanged = s.healthConnectImportVersion < IMPORT_VERSION
            var mode = HealthConnectMapper.plan(token != null, tokenExpired = false)
            val applied: HcApplied
            val tokenToSave: String
            if (token == null) {
                // Token PŘED čtením okna: co se zapíše během čtení, přijde v dalších změnách (jinak by se ztratilo).
                tokenToSave = reader.newToken()
                applied = HealthConnectMapper.reread(reader.read(nowMs - HealthConnectMapper.DEFAULT_WINDOW_MS, nowMs), emptySet(), zone)
            } else {
                val changes = ArrayList<HcChange>()
                var next: String = token
                var expired = false
                var pages = 0
                while (!rulesChanged) {
                    val page = reader.changes(next)
                    if (page.expired) { expired = true; break }
                    changes += page.changes
                    next = page.nextToken
                    if (!page.hasMore || ++pages >= MAX_PAGES || changes.size >= MAX_RECORDS) break
                }
                if (expired || rulesChanged) {
                    // Token neplatí (30 dní bez čtení) nebo se změnila pravidla importu: čte se znovu od posledního
                    // úspěchu, při změně pravidel co nejdál, a deduplikuje se podle ID záznamu.
                    mode = HealthConnectMapper.plan(hasToken = true, tokenExpired = true)
                    tokenToSave = reader.newToken()
                    val wantedFrom = if (rulesChanged) nowMs - HealthConnectMapper.MAX_REREAD_MS else HealthConnectMapper.rereadFromMs(nowMs, lastSuccessMs)
                    val (readFrom, fetched) = readSince(reader, wantedFrom, nowMs)
                    val reconcileFrom = HealthConnectMapper.reconcileFromMs(nowMs, readFrom, fetched)
                    applied = HealthConnectMapper.reread(fetched, db.observations().idsIn(Provider.HEALTH_CONNECT.name, reconcileFrom, nowMs).toSet(), zone)
                } else {
                    applied = HealthConnectMapper.apply(changes, zone)
                    tokenToSave = next
                }
            }
            // Vážení, které uživatel vyřadil („Cizí“), se úpravou záznamu ani novým čtením okna nevrací.
            val upserts = ImportFilter.apply(applied.upserts, sl.bodyComposition.importExclusions())
            db.runInTransaction {
                db.observations().upsert(upserts.map { it.toRow() })
                if (applied.deletedObservationIds.isNotEmpty()) db.observations().markDeleted(applied.deletedObservationIds)
            }
            s.healthConnectToken = tokenToSave
            if (rulesChanged) s.healthConnectImportVersion = IMPORT_VERSION
            // Stav po zdroji (čas posledního úspěchu) – oddělený od Garminu.
            areaStore.put(SyncArea.WEIGHT, AreaState(null, nowMs, nowMs, null, null))
            return HcResult.Done(upserts.count { !it.deleted }, applied.deletedObservationIds.size, mode, applied.skipped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordAttemptError(nowMs, e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    /**
     * Čtení od [wantedFromMs]. Starší data, než dovoluje oprávnění, Health Connect obvykle jen nevrátí; odmítne-li
     * dotaz jako nepovolený, čte se výchozí okno. Přechodná chyba (I/O) se nepřebíjí kratším čtením: token se
     * neuloží a celé čtení se zopakuje příště, jinak by se mezera ztratila natrvalo.
     */
    private suspend fun readSince(reader: HcReader, wantedFromMs: Long, nowMs: Long): Pair<Long, List<HcRecord>> {
        val defaultFrom = nowMs - HealthConnectMapper.DEFAULT_WINDOW_MS
        if (wantedFromMs >= defaultFrom) return defaultFrom to reader.read(defaultFrom, nowMs)
        return try {
            wantedFromMs to reader.read(wantedFromMs, nowMs)
        } catch (e: SecurityException) {
            PLog.w("HealthConnect", e) { "long re-read refused, falling back to the default window" }
            defaultFrom to reader.read(defaultFrom, nowMs)
        } catch (e: IllegalArgumentException) {
            PLog.w("HealthConnect", e) { "long re-read rejected, falling back to the default window" }
            defaultFrom to reader.read(defaultFrom, nowMs)
        }
    }

    /** Aplikace, jejichž záznamy jsou načtené, s počtem měření a s tím, zda se započítávají. */
    fun origins(): List<HcOrigin> {
        val hidden = sl.settings.healthConnectHiddenOrigins
        return sl.db.observations()
            .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name, MetricType.BODY_FAT.name), "0000-01-01", "9999-12-31")
            .asSequence()
            .filter { it.provider == Provider.HEALTH_CONNECT.name && !it.deleted }
            .mapNotNull { row -> row.origin?.let { it to row.startUtcMs } }
            .groupBy({ it.first }, { it.second })
            .map { (origin, times) -> HcOrigin(origin, times.size, times.max(), counted = origin !in hidden) }
            .sortedBy { it.packageName }
    }

    /** Zapne nebo vypne započítávání záznamů jedné aplikace. Data zůstávají uložená, změna je vratná. */
    fun setOriginCounted(packageName: String, counted: Boolean) {
        val hidden = sl.settings.healthConnectHiddenOrigins
        sl.settings.healthConnectHiddenOrigins = if (counted) hidden - packageName else hidden + packageName
    }

    private class ClientReader(private val client: HealthConnectClient) : HcReader {
        override suspend fun newToken(): String =
            client.getChangesToken(ChangesTokenRequest(setOf(WeightRecord::class, BodyFatRecord::class)))

        override suspend fun changes(token: String): HcChangesPage {
            val r = try {
                client.getChanges(token)
            } catch (e: IllegalArgumentException) {
                // Neplatný token (např. po obnově dat Health Connect) se už nikdy nezplatní: stejná cesta jako vypršení.
                PLog.w("HealthConnect", e) { "changes token rejected, re-reading the window" }
                return HcChangesPage(emptyList(), token, hasMore = false, expired = true)
            }
            if (r.changesTokenExpired) return HcChangesPage(emptyList(), token, hasMore = false, expired = true)
            val out = ArrayList<HcChange>()
            r.changes.forEach { c ->
                when (c) {
                    is UpsertionChange -> when (val rec = c.record) {
                        is WeightRecord -> out += HcChange.Upsert(rec.toHcRecord())
                        is BodyFatRecord -> out += HcChange.Upsert(rec.toHcRecord())
                        else -> Unit
                    }
                    is DeletionChange -> out += HcChange.Delete(c.recordId)
                }
            }
            return HcChangesPage(out, r.nextChangesToken, r.hasMore, expired = false)
        }

        override suspend fun read(fromMs: Long, toMs: Long): List<HcRecord> {
            val range = TimeRangeFilter.between(Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs))
            val out = ArrayList<HcRecord>()
            var pageToken: String? = null
            var pages = 0
            do {
                val r = client.readRecords(ReadRecordsRequest(WeightRecord::class, range, pageToken = pageToken))
                r.records.forEach { out += it.toHcRecord() }
                pageToken = r.pageToken
            } while (pageToken != null && ++pages < MAX_PAGES && out.size < MAX_RECORDS)
            pageToken = null
            pages = 0
            do {
                val r = client.readRecords(ReadRecordsRequest(BodyFatRecord::class, range, pageToken = pageToken))
                r.records.forEach { out += it.toHcRecord() }
                pageToken = r.pageToken
            } while (pageToken != null && ++pages < MAX_PAGES && out.size < MAX_RECORDS)
            return out
        }

        private fun WeightRecord.toHcRecord() = HcRecord(
            metadata.id, MetricType.WEIGHT, time.toEpochMilli(), zoneOffset?.totalSeconds, weight.inKilograms,
            metadata.dataOrigin.packageName, metadata.lastModifiedTime.toEpochMilli(),
        )

        private fun BodyFatRecord.toHcRecord() = HcRecord(
            metadata.id, MetricType.BODY_FAT, time.toEpochMilli(), zoneOffset?.totalSeconds, percentage.value,
            metadata.dataOrigin.packageName, metadata.lastModifiedTime.toEpochMilli(),
        )
    }

    private companion object {
        /** Zvyšuje se, když změna pravidel importu vyžaduje jednorázové nové čtení (1 = záznamy všech aplikací). */
        const val IMPORT_VERSION = 1
        const val MAX_PAGES = 500
        const val MAX_RECORDS = 100_000
    }
}
