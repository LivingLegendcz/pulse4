package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ChangesTokenRequest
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
import app.pulse4.withings.HcKind
import app.pulse4.withings.HcRecord
import app.pulse4.withings.HealthConnectMapper
import java.time.Instant
import kotlin.reflect.KClass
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

/** Stav Health Connect pro kartu v nastavení. [granted] = je co číst; co přesně, říká [weight], [bodyFat] a [kinds]; [missing] = něco z nabízeného povolené není. */
data class HcStatus(
    val sdkStatus: Int,
    val granted: Boolean,
    val backgroundGranted: Boolean,
    val historyGranted: Boolean,
    val missing: Boolean = false,
    val weight: Boolean = false,
    val bodyFat: Boolean = false,
    val kinds: Set<HcKind> = emptySet(),
) {
    val available: Boolean get() = sdkStatus == HealthConnectClient.SDK_AVAILABLE
    val needsProviderUpdate: Boolean get() = sdkStatus == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
}

/** Aplikace, která do Health Connect zapsala načtené údaje, a zda je uživatel chce započítat. [records] = počet vážení. */
data class HcOrigin(val packageName: String, val records: Int, val kinds: Set<HcKind>, val counted: Boolean)

/** Jedna stránka změn z Health Connect. [expired] = token už neplatí a okno se musí načíst znovu. */
internal class HcChangesPage(val changes: List<HcChange>, val nextToken: String, val hasMore: Boolean, val expired: Boolean)

/** Čtení z Health Connect oddělené od Androidu, aby šla pravidla synchronizace ověřit testem na JVM. */
internal interface HcReader {
    /** Čtené druhy záznamů; prázdné = váha i tělesný tuk. */
    val types: String get() = ""
    suspend fun newToken(): String
    suspend fun changes(token: String): HcChangesPage
    suspend fun read(fromMs: Long, toMs: Long): List<HcRecord>
}

/**
 * Health Connect jako zdroj bez dalšího účtu: váha a tělesný tuk po jednotlivých měřeních (tato třída), spánek, tep, HRV,
 * kroky a aktivity po celých dnech ([HealthConnectDailyImport]). Každý údaj má vlastní oprávnění a čte se jen to, co
 * uživatel povolil. Mapování, tombstony a deduplikace jsou v JVM modulu `connector-withings` (testované).
 */
class HealthConnectSource(private val context: Context, private val sl: ServiceLocator) {
    private val weightPermission = HealthPermission.getReadPermission(WeightRecord::class)
    private val bodyFatPermission = HealthPermission.getReadPermission(BodyFatRecord::class)
    private val daily = HealthConnectDailyImport(sl)

    val permissions: Set<String> = setOf(weightPermission, bodyFatPermission) + HcPermissions.OF_KIND.values + HcPermissions.ACTIVITY_DETAILS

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
            granted = canRead(granted),
            backgroundGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted,
            historyGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted,
            missing = !granted.containsAll(permissions),
            weight = weightPermission in granted,
            bodyFat = bodyFatPermission in granted,
            kinds = HcPermissions.kinds(granted),
        )
    }

    /** Stačí jediný povolený údaj (samotné podrobnosti aktivit bez aktivit nic nepřinesou). */
    fun canRead(granted: Set<String>): Boolean = weightPermission in granted || bodyFatPermission in granted || HcPermissions.kinds(granted).isNotEmpty()

    /** Souhrn stavů všech druhů údajů pro kartu: poslední úspěch a první chyba. */
    fun areaState(): AreaState {
        val store = areaStore()
        val all = SyncArea.entries.map(store::get)
        return AreaState(null, all.mapNotNull { it.lastSuccessMs }.maxOrNull(), all.mapNotNull { it.lastAttemptMs }.maxOrNull(), all.firstNotNullOfOrNull { it.lastError }, null)
    }

    private fun areaStore() = RoomAreaStateStore(sl.db, "hc.")

    private fun recordAttemptError(nowMs: Long, error: String, areas: Set<SyncArea> = setOf(SyncArea.WEIGHT)) {
        val store = areaStore()
        areas.forEach { store.put(it, store.get(it).copy(lastAttemptMs = nowMs, lastError = error)) }
    }

    /** Oblast, jejíž oprávnění uživatel odebral, nesmí na kartě dál hlásit starou chybu. */
    private fun clearErrors(except: Set<SyncArea>) {
        val store = areaStore()
        (SyncArea.entries - except).forEach { a -> store.get(a).takeIf { it.lastError != null }?.let { store.put(a, it.copy(lastError = null)) } }
    }

    suspend fun sync(nowMs: Long, background: Boolean): HcResult = syncMutex.withLock {
        if (!available()) {
            recordAttemptError(nowMs, tr("Health Connect není dostupný", "Health Connect is not available"))
            return@withLock HcResult.Unavailable
        }
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        if (!canRead(granted)) {
            recordAttemptError(nowMs, tr("Chybí oprávnění Health Connect", "The Health Connect permission is missing"))
            return@withLock HcResult.NoPermission
        }
        if (background && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
            // Není to chyba: bez oprávnění na pozadí se čte při otevření aplikace (Pulse4App.onAppForeground).
            return@withLock HcResult.ForegroundOnly
        }
        val body = buildSet {
            if (weightPermission in granted) add(WeightRecord::class)
            if (bodyFatPermission in granted) add(BodyFatRecord::class)
        }
        importAll(ClientReader(client, body).takeIf { body.isNotEmpty() }, HcClientDailyReader(client, granted), HcPermissions.kinds(granted), nowMs)
    }

    /** Vážení a denní údaje jsou na sobě nezávislé: chyba jednoho nesmí připravit o druhé, ohlásí se až po obou. */
    internal suspend fun importAll(body: HcReader?, dailyReader: HcDailyReader, kinds: Set<HcKind>, nowMs: Long): HcResult.Done {
        clearErrors(kinds.mapTo(HashSet(), HcPermissions::area).apply { if (body != null) add(SyncArea.WEIGHT) })
        val weighings = body?.let { runCatchingCancellable { importFrom(it, nowMs) } }
        val days = if (kinds.isEmpty()) null else runCatchingCancellable { importDaily(dailyReader, kinds, nowMs) }
        val done = weighings?.getOrThrow() ?: HcResult.Done(0, 0, HealthConnectMapper.Plan.USE_CHANGES)
        return done.copy(upserts = done.upserts + (days?.getOrThrow() ?: 0))
    }

    private suspend fun importDaily(reader: HcDailyReader, kinds: Set<HcKind>, nowMs: Long): Int {
        val areas = kinds.mapTo(LinkedHashSet(), HcPermissions::area)
        val saved = runCatchingCancellable { daily.sync(reader, kinds, nowMs) }
            .onFailure { recordAttemptError(nowMs, it.message ?: it.javaClass.simpleName, areas) }.getOrThrow()
        val store = areaStore()
        areas.forEach { store.put(it, AreaState(null, nowMs, nowMs, null, null)) }
        return saved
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
            val types = reader.types
            // Token platí jen pro druhy záznamů, se kterými vznikl; po změně oprávnění se čte znovu.
            val token = s.healthConnectToken?.takeIf { it.isNotBlank() && s.healthConnectTokenTypes == types }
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
            s.healthConnectTokenTypes = types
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

    /** Aplikace, jejichž záznamy jsou načtené, s tím, co přinesly a zda se započítávají. */
    fun origins(): List<HcOrigin> {
        val hidden = sl.settings.healthConnectHiddenOrigins
        val rows = sl.db.observations().originsOf(Provider.HEALTH_CONNECT.name).groupBy { it.source }
        val trained = sl.db.activities().fromHealthConnect(0, Long.MAX_VALUE).mapNotNullTo(HashSet()) { ActivityEditing.activity(it.json)?.accountId }
        // Vypnutá aplikace, která psala jen aktivity, už žádné řádky nemá, ale musí ji jít znovu zapnout.
        return (rows.keys + trained + hidden).sorted().map { origin ->
            val types = rows[origin].orEmpty().associateBy { MetricType.valueOf(it.type) }
            HcOrigin(
                packageName = origin,
                records = types.filterKeys { it == MetricType.WEIGHT || it == MetricType.BODY_FAT }.values.sumOf { it.records },
                kinds = types.keys.mapNotNullTo(LinkedHashSet(), HcKind::of).apply { if (origin in trained) add(HcKind.ACTIVITIES) },
                counted = origin !in hidden,
            )
        }
    }

    /** Zapne nebo vypne započítávání záznamů jedné aplikace. Měření zůstávají uložená, změna je vratná. */
    suspend fun setOriginCounted(packageName: String, counted: Boolean, nowMs: Long = System.currentTimeMillis()) = syncMutex.withLock {
        val hidden = sl.settings.healthConnectHiddenOrigins
        sl.settings.healthConnectHiddenOrigins = if (counted) hidden - packageName else hidden + packageName
        daily.originsChanged(nowMs, packageName.takeIf { !counted })
    }

    private class ClientReader(private val client: HealthConnectClient, private val records: Set<KClass<out Record>>) : HcReader {
        override val types = if (records.size == 2) "" else records.joinToString { it.simpleName.orEmpty() }

        override suspend fun newToken(): String = client.getChangesToken(ChangesTokenRequest(records))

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
            if (WeightRecord::class in records) client.readAll(WeightRecord::class, range) { out += it.toHcRecord() }
            if (BodyFatRecord::class in records) client.readAll(BodyFatRecord::class, range) { out += it.toHcRecord() }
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
