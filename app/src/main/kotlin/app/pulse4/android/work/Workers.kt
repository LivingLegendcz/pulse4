package app.pulse4.android.work

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.pulse4.android.Pulse4App
import app.pulse4.android.data.NetworkMode
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandLink
import app.pulse4.domain.runCatchingCancellable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Context.services get() = (applicationContext as Pulse4App).services

/**
 * Import (Garmin, Withings) a údržba relací. Potřebuje internet; Health Connect čte [HealthConnectWorker] bez sítě. Výsledek (včetně chyb po oblastech) se ukládá do `area_state`;
 * úloha sama vždy skončí úspěšně, aby periodický plán nezanikl a stav byl čitelný v UI, ne ve frontě workeru.
 *
 * Importy běží jen tady, nikdy ve službě v popředí (revize I-04 / G-08): jsou odložitelné. Android je ve spánku
 * telefonu nebo u málo používané aplikace odkládá i o hodiny (G-09); zmeškané dožene [Scheduler.catchUpNow]
 * při otevření aplikace.
 */
class ImportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        val isManual = inputData.getBoolean(ShareWorker.KEY_MANUAL, false)
        // R4-1: poškozený nebo zamčený klíč nesmí shodit worker; zkusí se znovu podle backoffu.
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        // A MINOR waiting for a guardian is gated: no provider work (the ShareWorker still pumps the transport).
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@withContext Result.success()
        val runner = AutoSyncRunner.forServices(sl)
        // Manuální běh ignoruje intervaly. Automatický běh provede jen to, co je podle plánovače splatné:
        // import každého poskytovatele podle jeho intervalu a keepalive relace Withings na vlastní frekvenci
        // (keepalive není vázán na AutoImportPolicy ani na single-flight import).
        val importRan = if (isManual) {
            runner.runManual()
            true
        } else {
            // Worker často sám startuje proces, takže se neuplatňuje ochranná lhůta po startu.
            runner.tick(processStartMs = null, toleranceMs = AutoSyncPlanner.WORKER_TOLERANCE_MS, tasks = AutoSyncRunner.NETWORK_TASKS)
                .ran.any { it != SyncTask.WITHINGS_KEEPALIVE }
        }
        // Po úspěšném importu zkusit hned odeslat nové projekce, ať nečekají na další interval.
        if (importRan && applicationContext.services.settings.networkMode != NetworkMode.MANUAL) Scheduler.shareNow(applicationContext)
        Result.success()
    }
}

/**
 * Health Connect je úložiště v telefonu: čtení nepotřebuje síť, a proto má vlastní periodickou úlohu bez podmínky
 * připojení. Dřív běželo jen v [ImportWorker], takže telefon bez internetu (letadlo, chata, jen místní Wi-Fi)
 * nenačetl nic. Kadenci a zapnutí hlídá [AutoSyncPlanner]; bez oprávnění ke čtení na pozadí se čtení přeskočí.
 */
class HealthConnectWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        // Stejná brána jako ImportWorker: nezletilý čekající na souhlas zákonného zástupce = žádná práce s daty.
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@withContext Result.success()
        BleSessions.reviveQuiet(applicationContext, sl.garminDirect.address)
        val ran = AutoSyncRunner.forServices(sl)
            .tick(processStartMs = null, toleranceMs = AutoSyncPlanner.WORKER_TOLERANCE_MS, tasks = AutoSyncRunner.LOCAL_TASKS).ran
        // Nová data z Health Connect sdílet hned; místní síť bez internetu je pro sdílení platná cesta.
        if (ran.isNotEmpty() && sl.settings.networkMode != NetworkMode.MANUAL) Scheduler.shareNow(applicationContext)
        Result.success()
    }
}

/**
 * Výměna změn mezi aplikacemi přes Reticulum. NEMÁ podmínku validovaného internetu – místní Wi-Fi bez internetu
 * je platná cesta. Pracuje v okně, které přidělí systém; Doze může úlohu odložit (15 minut není záruka).
 */
class ShareWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        // R4-1: poškozený nebo zamčený klíč nesmí shodit worker; zkusí se znovu podle backoffu.
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        if (sl.settings.networkMode == NetworkMode.MANUAL && !isManual) return@withContext Result.success()
        val now = System.currentTimeMillis()
        // Tiká-li v procesu smyčka výměny (viditelné UI), dělá totéž; nezdvojovat.
        if (!isManual && ExchangeLoop.hasFreshHeartbeat(now)) return@withContext Result.success()
        runCatchingCancellable {
            sl.shareService.planAndEnqueue(now)
            if (isManual) {
                sl.outbox.resetBackoffForManualSync(now)
                sl.outbox.requeuePermanentFailures(now)
            }
            sl.transport.pump(now, windowMs = 45_000, isCancelled = { isStopped })
            sl.shareService.flushPlanNotifications(System.currentTimeMillis())
        }.onFailure { e ->
            app.pulse4.domain.PLog.w("ShareWorker", e) { "ShareWorker pump failed" }
        }
        // Chyba transportu není chyba úlohy: nepotvrzené položky zůstávají v outboxu a stav je vidět v UI.
        Result.success()
    }

    companion object { const val KEY_MANUAL = "manual" }
}

object Scheduler {
    private const val IMPORT = "import"
    private const val SHARE = "share"
    private const val HEALTH_CONNECT = "health-connect"

    /**
     * Dvě periodické úlohy (import a sdílení) po 15 minutách. Je to nejkratší interval WorkManageru a jen přání:
     * ve spánku telefonu (Doze) a u málo používané aplikace je Android odkládá i o hodiny (G-09).
     */
    fun schedulePeriodic(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork(IMPORT, ExistingPeriodicWorkPolicy.KEEP, periodicImportRequest())
        wm.enqueueUniquePeriodicWork(
            SHARE, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ShareWorker>(15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
        )
        wm.enqueueUniquePeriodicWork(HEALTH_CONNECT, ExistingPeriodicWorkPolicy.KEEP, periodicHealthConnectRequest())
    }

    internal fun periodicImportRequest(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<ImportWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()

    /** Bez podmínky sítě: Health Connect je v telefonu. Interval stejný jako výchozí kadence plánovače. */
    internal fun periodicHealthConnectRequest(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<HealthConnectWorker>(AutoSyncPlanner.HEALTH_CONNECT_INTERVAL_MIN.toLong(), TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()

    /**
     * Spěšná úloha jen tam, kde nevyžaduje službu v popředí: od Androidu 12 ji systém spustí hned i ve spánku
     * telefonu (v rámci kvóty, jinak jako běžnou úlohu). Na starších verzích by ji WorkManager spouštěl právě
     * jako službu v popředí, proto tam zůstává běžná. Jen pro krátkou práci: spěšné úloze systém zaručuje
     * jen pár minut běhu, běžné deset.
     */
    private fun OneTimeWorkRequest.Builder.expeditedWhereFree(): OneTimeWorkRequest.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        } else {
            this
        }

    /**
     * Ruční požadavek se spojí s již běžící úlohou (KEEP), nevytvoří druhý souběžný import. Záměrně běžná úloha:
     * ruční import může být dlouhý (první stažení historie) a aplikace je při něm v popředí, takže začne hned.
     */
    fun importNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork(
        "$IMPORT-now", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<ImportWorker>()
            .setInputData(androidx.work.workDataOf(ShareWorker.KEY_MANUAL to true))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build(),
    )

    /**
     * Dohnání při otevření aplikace: provede jen importy, které jsou podle svých intervalů splatné
     * (po spánku telefonu mohly být hodiny odložené). Nejde o ruční synchronizaci, intervaly platí dál.
     */
    fun catchUpNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork(
        "$IMPORT-catchup", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<ImportWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .expeditedWhereFree().build(),
    )

    /**
     * Nová data k odeslání. Běží-li v procesu smyčka výměny (viditelné UI), obslouží
     * požadavek sama a hned; jinak ho převezme jednorázová úloha WorkManageru. Ruční požadavek jde vždy přes
     * úlohu, protože navíc obnovuje položky po neúspěšných pokusech.
     */
    fun shareNow(ctx: Context, manual: Boolean = false): androidx.work.Operation? {
        val appCtx = ctx.applicationContext
        if (!manual && ExchangeLoop.signal()) return null
        return enqueueShare(appCtx, manual, expedited = manual)
    }

    /**
     * [expedited] jen pro požadavky, na které uživatel čeká (ruční synchronizace, změna těsně před odchodem
     * z aplikace). Odeslání po importu na pozadí spěšné není a kvótu spěšných úloh nespotřebovává.
     */
    internal fun enqueueShare(appCtx: Context, manual: Boolean, expedited: Boolean): androidx.work.Operation =
        WorkManager.getInstance(appCtx).enqueueUniqueWork(
            "$SHARE-now", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<ShareWorker>()
                .setInputData(androidx.work.workDataOf(ShareWorker.KEY_MANUAL to manual))
                .let { if (expedited) it.expeditedWhereFree() else it }.build(),
        )
}

/**
 * Přímá synchronizace Garmin hodinek přes BLE (bez internetu). Běží jen se spárovanými hodinkami a s oprávněním
 * „Zařízení v okolí“; nedosažitelné hodinky nejsou chyba úlohy (zkusí se v dalším okně), výsledek je vidět v kartě.
 */
class GarminBleSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        if (sl.garminDirect.address == null) return@withContext Result.success()
        // Stejná brána jako ImportWorker: nezletilý čekající na souhlas zákonného zástupce = žádná práce s daty.
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@withContext Result.success()
        runCatchingCancellable { sl.garminDirect.syncScheduled() }
            .onFailure { e -> app.pulse4.domain.PLog.w("GarminBleSyncWorker", e) { "garmin ble sync failed" } }
        Result.success()
    }

    companion object {
        private const val NAME = "garmin-ble-sync"
        private const val INTERVAL_HOURS = 2L

        /** Plán přežije restart telefonu (WorkManager ho drží sám); zapíná se spárováním, ruší zapomenutím hodinek. */
        fun schedule(ctx: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(ctx)
            if (!enabled) {
                wm.cancelUniqueWork(NAME)
                return
            }
            wm.enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<GarminBleSyncWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build(),
            )
        }
    }
}

/**
 * Čtení hodinek Withings přes Bluetooth v nejkratším rozestupu, jaký Android dovolí. Hodinky mimo dosah nejsou chyba
 * úlohy, zkusí se příště.
 */
class WithingsWatchSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        sl.withingsWatch.syncScheduled()
        Result.success()
    }

    companion object {
        private const val NAME = "withings-watch-sync"
        private const val INTERVAL_MIN = 15L

        fun schedule(ctx: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(ctx)
            if (enabled) wm.enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WithingsWatchSyncWorker>(INTERVAL_MIN, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build(),
            ) else wm.cancelUniqueWork(NAME)
        }
    }
}

/** Čtení hodinek nebo účtu další značky; každá má vlastní úlohu, protože potřebuje buď Bluetooth, nebo internet. */
class BrandSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = applicationContext.services
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        sl.brandSources.all.firstOrNull { it.brand.name == inputData.getString(BRAND) }?.syncScheduled()
        Result.success()
    }

    companion object {
        private const val BRAND = "brand"

        internal fun schedule(ctx: Context, driver: BrandDriver, enabled: Boolean) {
            val wm = WorkManager.getInstance(ctx)
            val name = "brand-sync-${driver.brand.name}"
            val network = if (driver.link == BrandLink.ACCOUNT) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED
            if (enabled) wm.enqueueUniquePeriodicWork(
                name, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<BrandSyncWorker>(driver.spacingMs, TimeUnit.MILLISECONDS)
                    .setInputData(workDataOf(BRAND to driver.brand.name))
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiredNetworkType(network).build()).build(),
            ) else wm.cancelUniqueWork(name)
        }
    }
}

/** Smaže diagnostický ZIP po sdílení (soubor obsahuje rozšifrovaná zdravotní data). Nepotřebuje klíče ani databázi. */
class DiagnosticsCleanupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        app.pulse4.android.diagnostics.DiagnosticsRetention.purge(java.io.File(applicationContext.cacheDir, "diagnostics"), System.currentTimeMillis())
        Result.success()
    }

    companion object {
        private const val NAME = "diagnostics-cleanup"

        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DiagnosticsCleanupWorker>()
                    .setInitialDelay(app.pulse4.android.diagnostics.DiagnosticsRetention.TTL_MS + 60_000, TimeUnit.MILLISECONDS).build(),
            )
        }
    }
}
