package app.pulse4.android.di

import android.content.Context
import app.pulse4.android.brand.BrandSources
import app.pulse4.android.data.*
import app.pulse4.android.map.OfflineMaps
import app.pulse4.android.net.MapHttp
import app.pulse4.android.net.OkHttpGateway
import app.pulse4.android.net.readBytesBounded
import app.pulse4.android.net.readStringBounded
import app.pulse4.android.net.secureHttpClient
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.withBuiltInSources
import app.pulse4.android.notify.withCircleSharing
import app.pulse4.android.notify.withFamilyNotices
import app.pulse4.android.notify.withPlanProposals
import app.pulse4.android.notify.withPraises
import app.pulse4.android.reticulum.BridgeInfo
import app.pulse4.android.reticulum.BridgeNetworkUsage
import app.pulse4.android.reticulum.ExtendedGarminApi
import app.pulse4.android.reticulum.GatewayHealth
import app.pulse4.android.reticulum.MailboxCheck
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.android.reticulum.ReticulumTransport
import app.pulse4.android.security.CorruptedSecretException
import app.pulse4.android.security.CorruptedSecretIssue
import app.pulse4.android.security.CriticalSecretKind
import app.pulse4.android.security.KeyVault
import app.pulse4.android.security.SecretRecoveryState
import app.pulse4.android.security.SecretSealer
import app.pulse4.android.security.SecretStore
import app.pulse4.android.security.TransientKeystoreException
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityDuration
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.czechName
import app.pulse4.domain.durationS
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.shownTitle
import app.pulse4.domain.tr
import app.pulse4.fit.FitImporter
import app.pulse4.fit.FitResult
import app.pulse4.fit.FitSessionIndex
import app.pulse4.fit.ParsedFit
import app.pulse4.garmin.ApiKeyProvider
import app.pulse4.garmin.GarminEndpointsConfig
import app.pulse4.garmin.GarminPersonalFetcher
import app.pulse4.provider.AreaResult
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncEngine
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.GuardianAgeRelease
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.GuardianRevocation
import app.pulse4.sharing.LapIn
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.Revocation
import app.pulse4.sharing.RevocationPlan
import app.pulse4.sharing.RevocationReason
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.terms
import app.pulse4.sync.EnqueueResult
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.training.PlanService
import app.pulse4.training.PlanSyncHandlers
import app.pulse4.ui.SyncProvider
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.doubleOrNull

/** Bezpečnostní audit L2: ID aktivity ze serveru jde do URL, proto jen čísla. */
private val GARMIN_ACTIVITY_ID = Regex("^[0-9]{1,20}$")
private const val GARMIN_SUMMARY_MAX_BYTES = 8 * 1024 * 1024
private const val GARMIN_FIT_MAX_BYTES = 32 * 1024 * 1024

/** Ruční, bezzávislostní DI: pro čtyři lidi a jednu aktivitu stačí. Všechno běží v telefonu, žádný vlastní server. */
class ServiceLocator internal constructor(
    internal val context: Context,
    private val dbOverride: AppDatabase? = null,
    private val sealerOverride: SecretSealer? = null,
    /** Testovací náhrada `AppDatabase.open` (SQLCipher nejde v JVM testu načíst); dostává produkční [KeyVault]. */
    private val dbOpener: ((KeyVault) -> AppDatabase)? = null,
) {
    constructor(context: Context) : this(context, null, null, null)

    val vault by lazy {
        if (sealerOverride != null) {
            KeyVault(
                noBackupDir = context.noBackupFilesDir,
                dbPathProvider = { context.getDatabasePath("pulse4.db") },
                sealerOverride = sealerOverride,
                filesDir = context.filesDir,
            )
        } else {
            KeyVault(context)
        }
    }
    val secrets by lazy { SecretStore(context, vault) }

    /** Mapy uložené v telefonu; stahují se stejným klientem jako mapa, takže v požadavku je jen jméno a verze aplikace. */
    val offlineMaps by lazy { OfflineMaps(OfflineMaps.dir(context.noBackupFilesDir)) { MapHttp.client(secrets) } }

    /** G-V04: velké soubory (FIT, záznamy BLE) šifruje klíč v paměti; Keystore jen pečetí tento klíč. */
    val sealedFiles by lazy { app.pulse4.android.security.SealedFiles(context.noBackupFilesDir, vault) }
    val recoveryIssue: StateFlow<CorruptedSecretIssue?> get() = SecretRecoveryState.issue
    private val dbHolder = ReopenableDatabase { dbOverride ?: dbOpener?.invoke(vault) ?: AppDatabase.open(context, vault) }
    val db: AppDatabase get() = dbHolder.get()
    val settings by lazy { Settings { db } }

    private val _gatewayHealth = MutableStateFlow(GatewayHealth())
    val gatewayHealth: StateFlow<GatewayHealth> = _gatewayHealth.asStateFlow()
    private val gatewayHealthScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val migrationMutex = Mutex()
    private val migrationDone = CompletableDeferred<Unit>()
    internal var migrationRunner: (ServiceLocator) -> Unit = { ServiceMigrations.runOnce(it) }

    /** G-10: práce, která čeká na čitelné úložiště; nastavuje ji Pulse4App a volá se i po úspěšné obnově. */
    internal var onStorageReady: () -> Unit = {}
    private val _migrationsCompleted = MutableStateFlow(false)

    /** R4-1: počet neúspěšných pokusů o odloženou migraci v tomto procesu (limit [MAX_MIGRATION_FAILURES]). */
    private val migrationFailures = java.util.concurrent.atomic.AtomicInteger(0)

    /** R4-3 / L3: vlákno, které právě provádí migraci, nesmí v `bridge.ensureStarted()` čekat samo na sebe. */
    private val inMigration = ThreadLocal<Boolean>()

    fun isMigrationsCompleted(): Boolean = migrationDone.isCompleted

    /**
     * R4-3: `true`, jakmile startovní migrace doběhla a nastavení je nahřáté – teprve pak smí Compose
     * číst `db` / `settings`. Do té doby UI ukazuje lehký splash (při poškozeném klíči obnovovací obrazovku).
     */
    val migrationsCompleted: StateFlow<Boolean> = _migrationsCompleted.asStateFlow()

    internal val migrationFailureCount: Int get() = migrationFailures.get()

    /**
     * Jednorázové asynchronní spuštění a čekání na startovní migrace mimo hlavní vlákno (R3-1, R3-13).
     *
     * R4-1: nikdy nevyhazuje výjimku (kromě zrušení korutiny). Poškozený nebo dočasně nedostupný klíč
     * (`CorruptedSecretException` / `TransientKeystoreException`) se zapíše do [recoveryIssue] a UI ukáže
     * obnovovací obrazovku místo pádu. Lazy `db` a `settings` se otevírají jen zde, na IO vlákně (R4-3).
     */
    suspend fun awaitMigrations() {
        try {
            awaitMigrationsUnsafe()
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            reportStartupFailure(e)
        }
    }

    /**
     * Volání pro pracovníky na pozadí (workery, služba, activity): počká na migraci a vrátí `true`,
     * jen když je aplikace připravená (migrace doběhla a žádné kritické tajemství není poškozené).
     */
    suspend fun awaitStartupReady(): Boolean {
        runCatchingCancellable { awaitMigrations() }.onFailure { e ->
            if (e is CancellationException) throw e
            PLog.e("ServiceLocator", e) { "awaitMigrations failed unexpectedly" }
        }
        return isMigrationsCompleted() && recoveryIssue.value == null
    }

    private fun reportStartupFailure(e: Throwable) {
        val secretName = when (e) {
            is CorruptedSecretException -> e.secretName
            is TransientKeystoreException -> e.secretName
            else -> null
        }
        if (secretName == null) {
            PLog.e("ServiceLocator", e) { "Startup migrations failed" }
            return
        }
        // KeyVault / SecretStore už stav obvykle nahlásily; pro jistotu ho doplníme, ať UI vždy ukáže overlay.
        if (recoveryIssue.value == null) {
            val kind = if (secretName == KeyVault.DB_KEY_NAME) CriticalSecretKind.DB_KEY else CriticalSecretKind.RETICULUM_IDENTITY
            vault.reportCriticalFailure(kind, secretName, e, recoverable = e is TransientKeystoreException)
        }
        PLog.e("ServiceLocator", e) { "Critical secret unavailable during startup ($secretName); showing recovery" }
    }

    private suspend fun awaitMigrationsUnsafe() {
        if (migrationDone.isCompleted) {
            // R4-1: s nevyřešeným poškozením klíče na DB vůbec nesaháme (otevření by znovu selhalo).
            if (recoveryIssue.value != null) {
                // G-05: stav obnovy se čas od času ověří i bez uživatele, jinak by na pozadí trval do konce procesu.
                // Ne z migrace samotné: ta už drží migrationMutex a nový pokus by na něj čekal navždy.
                if (inMigration.get() != true) recovery.retryInBackgroundIfDue()
                return
            }
            withContext(Dispatchers.IO) {
                if (ServiceMigrations.needsDeferredMigration(this@ServiceLocator) &&
                    ServiceMigrations.hasSelfIdentity(secrets)
                ) {
                    migrationMutex.withLock { runDeferredMigrationAttemptLocked() }
                }
            }
            return
        }
        withContext(Dispatchers.IO) {
            migrationMutex.withLock {
                if (!migrationDone.isCompleted) {
                    try {
                        if (vault.probeCriticalSecrets(secrets) == null && recovery.databaseReadable()) {
                            // R4-3: db a settings se inicializují zde (IO), nikdy poprvé z kompozice.
                            db
                            settings
                            runMigrationLocked()
                            settings.warmUp()
                            // L5: WithingsService při konstrukci čte tajemství a soubory; inicializovat ji zde (IO),
                            // ne poprvé z kompozice obrazovky Dnes na hlavním vlákně.
                            runCatchingCancellable { withings }.onFailure { e ->
                                PLog.w("ServiceLocator", e) { "Withings warm-up failed" }
                            }
                            // R4-3: instanci mostu (bez startu) vytvořit zde; Groups/Sharing pak v kompozici
                            // čtou jen `bridge.info` a nečekají na lazy init držený IO workerem.
                            runCatchingCancellable { bridge }
                        }
                    } finally {
                        migrationDone.complete(Unit)
                        // S poškozeným klíčem zůstává UI na obnovovací obrazovce; „hotovo“ ohlásí až runMigrationsAfterRecovery.
                        if (recoveryIssue.value == null) _migrationsCompleted.value = true
                    }
                }
            }
        }
        migrationDone.await()
    }

    /** Spustí migraci s příznakem [inMigration]; musí se volat pod [migrationMutex]. */
    private fun runMigrationLocked() {
        val prev = inMigration.get()
        inMigration.set(true)
        try {
            migrationRunner(this)
        } finally {
            if (prev == null) inMigration.remove() else inMigration.set(prev)
        }
    }

    /**
     * R4-10: opakovaná odložená migrace s limitem [MAX_MIGRATION_FAILURES] neúspěšných pokusů za proces;
     * po vyčerpání se čeká na další start procesu. Musí se volat pod [migrationMutex].
     */
    private suspend fun runDeferredMigrationAttemptLocked() {
        if (!ServiceMigrations.needsDeferredMigration(this)) return
        if (migrationFailures.get() >= MAX_MIGRATION_FAILURES) return
        if (vault.probeCriticalSecrets(secrets) != null || recoveryIssue.value != null) return
        val failed = try {
            runMigrationLocked()
            settings.reloadFromDb()
            ServiceMigrations.needsDeferredMigration(this) && ServiceMigrations.hasSelfIdentity(secrets)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            migrationFailures.incrementAndGet()
            throw e
        }
        if (failed) {
            val n = migrationFailures.incrementAndGet()
            PLog.w("ServiceLocator") { "Deferred migration attempt $n/$MAX_MIGRATION_FAILURES did not complete" }
        }
    }

    suspend fun runMigrationsAfterRecovery() {
        retryStorageStartup()
    }

    /**
     * Znovu projde start úložiště (G-V01, G-11): ověří kritická tajemství, otevře databázi a doběhne startovní migraci.
     * UI uvolní a stav obnovy smaže až po úspěchu a v tomto pořadí, takže obrazovka obnovy přejde rovnou do aplikace
     * a neúspěch na ní zůstane vidět. Vrací `true`, když je aplikace připravená.
     */
    internal suspend fun retryStorageStartup(): Boolean = withContext(Dispatchers.IO) {
        migrationMutex.withLock {
            // Uživatel klíč obnovil: nový proces obnovy dostane opět plný počet pokusů.
            migrationFailures.set(0)
            val readable = vault.probeCriticalSecrets(secrets) == null && recovery.databaseReadable()
            if (readable) {
                app.pulse4.domain.runCatchingLogged("ServiceLocator", "migration after recovery") {
                    runMigrationLocked()
                    settings.warmUp()
                }
                _migrationsCompleted.value = true
                SecretRecoveryState.clear()
            }
            readable
        }
    }

    /** Zavře databázi před jejím nahrazením při obnově; další přístup otevře novou instanci. */
    internal fun closeDatabaseForRecovery() = dbHolder.close()

    suspend fun runDeferredMigrationsIfNeeded() {
        withContext(Dispatchers.IO) {
            if (!ServiceMigrations.needsDeferredMigration(this@ServiceLocator)) return@withContext
            migrationMutex.withLock { runDeferredMigrationAttemptLocked() }
        }
    }

    /** L3: brána `bridge.ensureStarted()` – most se nikdy nespustí před dokončením migrace. */
    internal fun awaitMigrationsBlockingForBridge() {
        if (migrationDone.isCompleted || inMigration.get() == true) return
        if (android.os.Looper.getMainLooper()?.isCurrentThread == true) {
            PLog.w("ServiceLocator") { "bridge.ensureStarted() on main thread before migrations; blocking" }
        }
        runBlocking { awaitMigrations() }
    }

    suspend fun ensureBridgeStarted(): BridgeInfo {
        awaitMigrations()
        return withContext(Dispatchers.IO) { bridge.ensureStarted() }
    }

    companion object {
        /** R4-10: maximum neúspěšných pokusů o odloženou migraci za proces; další pokus až po restartu. */
        internal const val MAX_MIGRATION_FAILURES = 3

        /**
         * Jak dlouho po posledním uživateli sítě (pumpa, smyčka výměny) zůstane most připojený. Krátký dojezd stačí
         * na doběhnutí odpovědí (ACK, proof) po skončení pumpy; delší držení by zbytečně budilo telefon.
         */
        internal const val BRIDGE_IDLE_STOP_MS = 30_000L
        private const val CONNECT_NOW_MS = 8_000L

        /**
         * Typy zpráv rodičovského souhlasu a rodinných vazeb, které se doručují okamžitým pumpem.
         *
         * Množina působí jen po přijetí zprávy ([hasUrgentQueued]): co obsluha přijaté zprávy zařadila do fronty jako
         * odpověď, odejde hned a nečeká na další pravidelnou výměnu. Mezemi schránky, serveru ani fronty nehýbe.
         *
         * Desátý audit (dovětek k nálezům 4 a 27): patří sem i odmítnutí náhrady zástupce a námitka proti konci
         * dohledu. Telefon zástupce je posílá znovu pokaždé, když telefon dítěte oznámení zopakuje (naposledy
         * po uplynutí lhůty), a telefon nezletilého navrženého za zástupce odmítá sám; obojí vzniká při příjmu.
         * Telefon dítěte po poslední výzvě čeká nejvýš hodinu, takže odpověď, která by čekala na další pravidelnou
         * výměnu, mohla přijít pozdě. Samotné oznámení a ohlášení plnoletosti (i jejich poslední opakování) sem
         * nepatří: zařazuje je běh sdílení, po kterém výměna následuje hned, a oznámení pro ztracený telefon zástupce
         * leží ve frontě celé týdny, takže by telefon dítěte spouštěl okamžitou výměnu po každé přijaté zprávě.
         */
        internal val URGENT_GUARDIAN_KINDS = setOf(
            Kinds.GUARDIAN_CONSENT_REQUEST,
            Kinds.GUARDIAN_CONSENT_APPROVED,
            Kinds.GUARDIAN_CONSENT_REJECTED,
            Kinds.GUARDIAN_CONSENT_REVOKED,
            Kinds.GUARDIAN_CONSENT_SYNC,
            Kinds.GUARDIAN_AGE_RELEASE,
            Kinds.FAMILY_LINK_REQUEST,
            Kinds.FAMILY_LINK_RESPONSE,
            Kinds.FAMILY_LINK_REVOKE,
            Kinds.PROJECTION_REMOVE,
            Kinds.GUARDIAN_SUCCESSION_VETO,
            Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION,
        )

        /**
         * Je mezi čekajícími druhy zpráv takový, který má odejít hned ([URGENT_GUARDIAN_KINDS])? Ptá se na to příjem
         * po každé přijaté zprávě; pak spustí okamžitou výměnu.
         */
        internal fun hasUrgentQueued(queuedKinds: List<String>): Boolean = queuedKinds.any { it in URGENT_GUARDIAN_KINDS }
    }

    private val urgentPumpScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Okamžité neblokující odeslání urgentních zpráv (rodičovský souhlas, rodinné vazby, revokace) přes aktivní
     * transport bez čekání na ~10min okno WorkManageru; souběžné volání se sloučí do jednoho průchodu.
     */
    internal fun triggerImmediatePump() {
        if (!urgentPumpScheduled.compareAndSet(false, true)) return
        // pump() je blokující: na Dispatchers.Unconfined (gatewayHealthScope) by běžel ve vlákně volajícího,
        // klidně i na hlavním. Proto explicitně na IO.
        gatewayHealthScope.launch(Dispatchers.IO) {
            try {
                runCatchingCancellable { transport.pump(System.currentTimeMillis(), 3_000L) }
            } finally {
                urgentPumpScheduled.set(false)
            }
        }
    }

    val outbox by lazy {
        OutboxManager(
            store = RoomOutboxStore(db),
            // Odepřené oprávnění zapisuje do evidence odeslaného SentLedgerOutcomes (lhůta před dalším pokusem);
            // dřív se tu řádek mazal a den se nabízel při každém denním plánu znovu.
            onItemCancelled = { eventId ->
                runCatchingCancellable { bridge.purgeDepositCache(eventId) }
            },
        )
    }
    val sentLedger by lazy { RoomSentLedger(db) }
    val bridge: ReticulumBridge by lazy {
        ReticulumBridge(
            context = context, secrets = secrets, settings = settings,
            filesDirOverride = null, identitySeedOverride = null, propagationNodeOverride = null,
            // Review G-01: identita předaná jinému telefonu (nebo čekající na restart, který ji převezme) zůstává mimo síť.
            networkModeOverride = {
                if (IdentityTransfer.suspended(settings::getRaw)) app.pulse4.android.data.NetworkMode.MANUAL else settings.networkMode
            },
            beforeStart = { awaitMigrationsBlockingForBridge() },
        ).also { b ->
            b.afterStart = { bridgeNetworkUsage.onStarted() }
            gatewayHealthScope.launch {
                b.gatewayHealth.collect { _gatewayHealth.value = it }
            }
            // Schránka na serveru uživatele se hlásí třeba jen jednou za šest hodin: zapsat hned, než proces skončí.
            gatewayHealthScope.launch(Dispatchers.IO) {
                b.heardMailboxes.found.collect { heard -> if (heard.any { it.server != null }) runCatchingCancellable { mailboxFinder.known(); adoptMailbox() } }
            }
        }
    }

    /** Kdo právě potřebuje síť Reticula; bez uživatele se most po [BRIDGE_IDLE_STOP_MS] zastaví (úspora baterie). */
    val bridgeNetworkUsage: BridgeNetworkUsage by lazy {
        BridgeNetworkUsage(
            graceMs = BRIDGE_IDLE_STOP_MS,
            scheduler = BridgeNetworkUsage.executorScheduler(),
        ) { bridge.stop() }
    }

    /** Kam ukládat zprávy kterému kontaktu a oznámení vlastních schránek kontaktům. */
    val contactMailboxes by lazy {
        ContactMailboxService(
            db = { db },
            settings = settings,
            outbox = outbox,
            selfId = { bridge.ensureStarted().deliveryHash },
            register = { contact, mailboxes -> bridge.setContactMailboxes(contact, mailboxes) },
            onQueued = {
                if (settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) app.pulse4.android.work.Scheduler.shareNow(context)
            },
        )
    }

    /** Na kterém propojovacím serveru se s kterým kontaktem posílá. */
    val contactServers by lazy {
        ContactServerService(
            db = { db },
            settings = settings,
            outbox = outbox,
            selfId = { bridge.ensureStarted().deliveryHash },
            applyServers = { plan -> bridge.sides.apply(plan, contactMailboxes::mailboxesOf) },
            sendVia = { server, contact, wire, eventId -> bridge.sendVia(server, contact, wire.toString(Charsets.UTF_8), eventId) },
            ownMailbox = contactMailboxes::ownForPairingCode,
            onQueued = {
                if (settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) app.pulse4.android.work.Scheduler.shareNow(context)
            },
        )
    }

    /** Seznámení dvou kontaktů přes společného známého. */
    val introductions: IntroductionService by lazy {
        IntroductionService(
            db = { db },
            settings = settings,
            outbox = outbox,
            selfId = { bridge.ensureStarted().deliveryHash },
            isAdult = { shareService.ageState() == app.pulse4.sharing.AgeState.ADULT },
            ownChildren = {
                val self = bridge.ensureStarted().deliveryHash
                shareService.familyLinks().filter { it.parentId == self && it.status == FamilyLinkStatus.VERIFIED }.mapTo(HashSet()) { it.childId }
            },
            supports = { transport.capabilities.book.supports(it, Kinds.CONTACT_INTRODUCTION) },
            ownCode = {
                Pairing.ownCode(
                    bridge.ensureStarted().publicKeyB64, settings.displayName, invite = null,
                    mailbox = contactMailboxes.ownForPairingCode(), relay = relaySelection.state().current,
                )
            },
            save = { pub, name, mailbox -> contactPairing.saveContact(pub, null, name, mailbox = mailbox, checked = false) },
            onQueued = { shareService.scheduleUrgentShare() },
        )
    }

    /** Schránky, které jde nabídnout uživateli, dokud žádnou nemá. */
    val mailboxFinder by lazy {
        MailboxFinder(
            settings = settings,
            ofContacts = { db.contacts().allNow().map { it.displayName to contactMailboxes.mailboxesOf(it.identity) } },
            reachable = { hashes, waitMs ->
                bridge.ensureStarted()
                bridgeNetworkUsage.use { bridge.reachableMailboxes(hashes, waitMs) }
            },
            connect = ::connectNow,
            heard = { bridge.heardMailboxes.found.value },
            servers = { settings.relayServers.filter { it.enabled }.mapTo(LinkedHashSet()) { it.key } + contactServers.agreedServers() },
            apply = ::applyConnection,
        )
    }

    /** Nové nastavení serverů a schránek: nejdřív srovnat, s kým který server platí, pak se podle toho připojit. */
    fun applyConnection() {
        contactServers.maintain()
        bridge.applyPropagationNode()
    }

    /**
     * Připojí se k serveru hned, bez čekání na další plánovaný pokus, a po výpadku rovnou pošle, co kvůli němu čekalo.
     * Blokující. @return `true`, když je telefon připojený aspoň k jednomu serveru.
     */
    fun connectNow(): Boolean {
        bridge.ensureStarted()
        val wasOnline = bridge.isAnyServerOnline
        if (!bridgeNetworkUsage.use { bridge.awaitGatewayReady(CONNECT_NOW_MS) }) return false
        if (!wasOnline) {
            outbox.resetBackoffForManualSync(System.currentTimeMillis())
            triggerImmediatePump()
        }
        return true
    }

    /** Viz [MailboxFinder.adopt]. Blokující, i půl minuty. */
    fun adoptMailbox(): FoundMailbox? = mailboxFinder.adopt { checkMailbox(it) == MailboxCheck.WORKS }

    /** Pošle si přes schránku zkušební zprávu a zase ji smaže. Blokující. */
    fun checkMailbox(hash: String): MailboxCheck {
        connectNow()
        return bridgeNetworkUsage.use { bridge.checkMailbox(hash) }
    }

    /** Společný cíl kruhu: rozeslání zadání od správce a výpočet z toho, co členové sdílejí. */
    val circleGoals by lazy {
        CircleGoalService(
            db = { db },
            settings = settings,
            outbox = outbox,
            selfId = { bridge.ensureStarted().deliveryHash },
            effectiveGrants = { shareService.effectiveGrants() },
            mayBroadcast = { self, group, nowMs -> shareService.consent.mayBroadcastGroup(self, group, nowMs) },
            onQueued = ::shareQueued,
            askFor = { circleId, category -> circleSharing.alsoAsk(circleId, category) },
        )
    }

    /** O která data kruh žádá a co do něj uživatel posílá. */
    val circleSharing by lazy {
        CircleSharingService({ db }, settings, outbox, { bridge.ensureStarted().deliveryHash }, { shareService }, onQueued = ::shareQueued)
    }

    /** Pochvaly za aktivity, které uživateli poslali ostatní, a pochvaly za jeho vlastní. */
    val praises by lazy { PraiseService({ db }, settings, outbox, { shareService.consent }, onQueued = ::shareQueued) }

    private fun shareQueued() {
        if (settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) app.pulse4.android.work.Scheduler.shareNow(context)
    }
    val planService by lazy {
        PlanService(RoomPlanStore(db) { shareService.effectiveGrants(System.currentTimeMillis()) })
    }
    val planHandlers by lazy { PlanSyncHandlers(planService) { owner, proposalId -> PlanCollaboration.awaitsDecision(db, owner, proposalId) } }
    val transport by lazy {
        ReticulumTransport(
            bridge, settings, db, outbox,
            beforePump = {
                shareService.expireStaleConsents()
                requestNotifier.reconcileSoon()
                runCatchingCancellable { contactMailboxes.maintain() }
                runCatchingCancellable { contactServers.maintain() }
                runCatchingCancellable { introductions.maintain() }
                runCatchingCancellable { mailboxFinder.known() }
                runCatchingCancellable { circleGoals.maintain() }
                runCatchingCancellable { circleSharing.maintain() }
                runCatchingCancellable { praises.maintain(bridge.ensureStarted().deliveryHash) }
            },
            afterConnect = { contactServers.sendTests() },
            onNotAContact = { source, content -> contactPairing.onRefusedHello(source, content) },
            afterReceive = {
                contactMailboxes.afterReceive()
                contactServers.afterReceive()
                runCatchingCancellable { introductions.maintain() }
                shareService.drainPendingRevokes()
                contactPairing.afterReceive()
                requestNotifier.reconcileSoon()
                val hasUrgent = runCatchingCancellable { hasUrgentQueued(db.outbox().queuedKinds()) }.getOrDefault(false)
                if (hasUrgent) shareService.scheduleUrgentShare()
            },
            suspended = { IdentityTransfer.suspended(settings::getRaw) },
        ) {
            (
            planHandlers.handlers() + contactMailboxes.handlers() + contactServers.handlers() + introductions.handlers() + circleGoals.handlers() + circleSharing.handlers() + praises.handlers() + buildGuardianConsentHandlers(shareService) + buildIdentityHandlers({ identity }, { familyContinuity }) + buildFamilyAndWeightHandlers(
                data = RoomPulseDataAccess(db),
                settings = RealShareSettingsAccess(settings),
                onSnapshotRequest = { childId, nowMs ->
                    withings.onFamilyWeightSnapshotRequest(childId, nowMs)
                },
            ) + buildAdminHandoverHandlers(
                data = RoomPulseDataAccess(db),
                shareService = shareService,
            ) + contactPairing.handlers()
            ).withProjectionSnapshotRequests(shareService)
        }.also { t ->
            t.networkUsage = bridgeNetworkUsage
            t.ensureContactsRegistered()
            bridge.onEventReceived = { ev -> t.processEvent(ev) }
            bridge.onUnknownSender = { contactPairing.onUnknownSender(it) }
            bridge.onLocalPeerDiscovered = { peerHash ->
                val requeued = outbox.requeuePermanentFailures(System.currentTimeMillis(), recipient = peerHash)
                // Odložení „příjemce nedostupný“ končí, jakmile se ozval; jinak by ho shareNow v due() nenašel.
                outbox.resumeRecipient(peerHash, System.currentTimeMillis())
                if (settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL &&
                    (requeued > 0 || outbox.hasPendingFor(peerHash))
                ) {
                    app.pulse4.android.work.Scheduler.shareNow(context)
                }
            }
            bridge.onPropagationChanged = {
                // Nový uzel nemá, co leželo na původním: uložené položky se mu nabídnou znovu (jinak se znovu nenahrávají).
                val requeued = outbox.requeuePermanentFailures(System.currentTimeMillis()) + outbox.redepositStored(System.currentTimeMillis())
                if (requeued > 0 && settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) {
                    app.pulse4.android.work.Scheduler.shareNow(context)
                }
            }
        }
    }
    /** H2-01: oboustranné párování kontaktů (pozdrav s klíčem, žádosti o spárování, stopy neznámých odesílatelů). */
    val contactPairing by lazy {
        ContactPairingService(
            contactDao = { db.contacts() },
            settings = settings,
            outbox = outbox,
            self = { bridge.ensureStarted().let { PairingSelf(it.deliveryHash, it.publicKeyB64, settings.displayName) } },
            registerKey = { bridge.addContact(it) },
            unregisterKey = { bridge.removeContact(it) },
            onQueued = { shareService.scheduleUrgentShare() },
            forgetDeposit = { eventId, recipient -> bridge.purgeDepositCache(eventId, recipient) },
            onRequestChanged = { _, _ -> requestNotifier.reconcileSoon() },
            onPaired = { address, mailbox -> contactMailboxes.onPaired(address, mailbox) },
        )
    }
    /** Vybraný propojovací server: ptá se na něj párování, mění se v Kruzích a v Nastavení. */
    val relaySelection by lazy { RelaySelection(settings, ::applyConnection) }

    /**
     * H2-03: systémová oznámení o žádostech, které čekají na rozhodnutí uživatele, a o zprávách, které má vidět.
     * Zdroje čtou uložený stav (žádosti, kruhy, návrhy plánů, zprávy o náhradě zástupce a konci dohledu, změny klíče
     * kontaktů); kdo stav mění, volá jen [IncomingRequestNotifier.reconcileSoon].
     */
    val requestNotifier: IncomingRequestNotifier by lazy {
        val selfId = { bridge.ensureStarted().deliveryHash }
        IncomingRequestNotifier(context, settings)
            .withBuiltInSources(contactPairing, contactServers, introductions, db, shareService, selfId)
            .withCircleSharing(db, circleSharing, selfId)
            .withPraises(db, praises)
            .withPlanProposals(db, settings)
            .withFamilyNotices({ familyContinuity }, { identity }, db, selfId, ageState = { shareService.ageState() })
    }
    val garminExt by lazy { ExtendedGarminApi(context, secrets) }

    val importService by lazy { ImportService(context, this) }
    val shareService by lazy { ShareService(this) }
    val exportService by lazy { ExportService(this) }
    val watchWorkouts by lazy { WatchWorkouts(this) }
    val withings by lazy { WithingsService(context, this) }
    /** Přímé čtení hodinek Withings přes Bluetooth. */
    val withingsWatch by lazy { WithingsWatchService(context, this) }
    val brandSources by lazy { BrandSources(context, this) }
    val weightToGarmin by lazy { WeightToGarmin.of(this) }
    val watchToGarmin by lazy { WatchToGarmin.of(this) }
    /** Vlastníkův pohled na váhu a složení těla – jediný zdroj pro obrazovky i sdílení. */
    val bodyComposition by lazy {
        BodyCompositionRepository(
            db = { db },
            settings = settings,
            activeWithingsAccount = { WithingsService.storedWebSession(secrets)?.primaryUserId?.takeIf { it > 0 }?.toString() },
            withingsConnected = { WithingsService.storedWebSession(secrets)?.isConnected() == true },
        )
    }
    val healthConnect by lazy { HealthConnectSource(context, this) }
    /** Přímé čtení Garmin hodinek přes vlastní BLE (bez Garmin Connect a cloudu). */
    val garminDirect by lazy { GarminDirectService(context, this) }
    /** Přímé čtení Garmin hodinek přes USB-C kabel (Android MTP, bez odpárování Garmin Connect). */
    val garminUsb by lazy { GarminUsbMtpService(context, this) }
    /** Balíček diagnostiky (záznamy BLE, surové FIT, log aplikace) pro ladění na skutečných hodinkách. */
    val diagnostics by lazy { DiagnosticsService(context, this) }
    /** Předání dat přes Bluetooth mezi dvěma telefony; `null`, když to telefon neumí (Android 9, bez Bluetooth LE). */
    val nearbyHandoff: NearbyHandoff? by lazy {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q ||
            !app.pulse4.android.ble.NearbyBluetooth.isSupported(context)
        ) {
            null
        } else {
            NearbyHandoff(
                radio = app.pulse4.android.ble.BluetoothNearbyRadio(context),
                prepare = {
                    if (!isMigrationsCompleted()) runBlocking { awaitMigrations() }
                    transport.ensureContactsRegistered()
                    bridge.ensureStarted()
                    // Plánovač vynucuje platné souhlasy; do fronty se nedostane nic, co by neodešlo i jinou cestou.
                    shareService.planAndEnqueue(System.currentTimeMillis())
                },
                // Předaná identita se neprokazuje ani přes Bluetooth.
                contactKeys = {
                    if (IdentityTransfer.suspended(settings::getRaw)) {
                        emptyList()
                    } else {
                        // Během hledání se nečinný most mohl zastavit a s ním i klíč identity.
                        bridge.ensureStarted()
                        transport.ensureContactsRegistered()
                        bridge.nearbyContactKeys()
                    }
                },
                exchange = { link, isCancelled ->
                    transport.exchangeNearby(
                        link,
                        replan = { shareService.planAndEnqueue(System.currentTimeMillis()) },
                        isCancelled = isCancelled,
                    ).also { shareService.flushPlanNotifications(System.currentTimeMillis()) }
                },
            )
        }
    }
    val backupService by lazy { BackupService(this) }
    val backupController by lazy { BackupController(this) }
    val recovery by lazy { RecoveryCoordinator(this) }

    /** Review I-01 / G-01 / B-05: rotace vlastního klíče, nová identita kontaktu a převzetí identity jiným telefonem. */
    internal val identitySecrets: IdentitySecrets by lazy { SecretStoreIdentitySecrets(secrets) { context.filesDir } }
    internal val identity: IdentityService by lazy {
        IdentityService(
            db = db,
            settings = settings,
            share = shareService,
            outbox = outbox,
            selfId = { bridge.ensureStarted().deliveryHash },
            selfPublicKey = { bridge.ensureStarted().publicKeyB64 },
            signWithOwnKey = { bridge.signDetached(it) },
            secrets = identitySecrets,
            dropContactKey = { id -> runCatchingCancellable { bridge.removeContact(id) } },
            onUrgent = { shareService.scheduleUrgentShare() },
            handedOver = { IdentityTransfer.handedOverAtMs(settings::getRaw) != null },
            familyMaintenance = { self, nowMs -> familyContinuity.maintenance(self, nowMs) },
            // I-01 × H2-03: kontakt přešel na nový klíč. Volá se uvnitř přijímací transakce, proto jen podnět ke
            // srovnání: oznámení vznikne ze zapsaného stavu (alias), ne tady (viz [FamilyNoticeRequests]).
            onContactRotated = { requestNotifier.reconcileSoon() },
        )
    }
    internal val identityTransfer: IdentityTransfer by lazy {
        IdentityTransfer(db, settings, identitySecrets, stopTransport = { bridge.stop() }, afterResume = { shareService.scheduleShare() })
    }
    internal val familyContinuity: FamilyContinuityService by lazy {
        FamilyContinuityService(
            db = db,
            settings = settings,
            share = shareService,
            identity = identity,
            selfId = { bridge.ensureStarted().deliveryHash },
            realtime = { android.os.SystemClock.elapsedRealtime() },
            onUrgent = { shareService.scheduleUrgentShare() },
            windows = { FamilyWindows.of(app.pulse4.android.BuildConfig.DEBUG, settings::getRaw) },
            // B-05 × H2-03: náhrada zástupce, ohlášená plnoletost, odmítnutí a námitka. Lhůta zástupci běží, jen když
            // o zprávě ví, proto se hlásí systémovým oznámením; uvnitř přijímací transakce jen podnět ke srovnání.
            onIncoming = { _, _ -> requestNotifier.reconcileSoon() },
        )
    }

    /**
     * Okamžitá ruční synchronizace s kruhem: naplánuje změny (volitelně vynutí znovuodeslání všech aktivně
     * sdílených dat), zruší backoff čekajících položek ve frontě, provede pump (odeslání + stažení schránky)
     * a vrátí přesný souhrn pro zobrazení v UI.
     */
    fun syncCircleNow(
        forceResendAll: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 10_000L,
    ): CircleSyncSummary {
        if (!isMigrationsCompleted()) {
            runBlocking { awaitMigrations() }
        }
        bridge.ensureStarted()
        val resetLedger = if (forceResendAll) shareService.markActiveGrantsForResend(nowMs) else 0
        val enqueued = shareService.planAndEnqueue(nowMs)
        val retried = outbox.resetBackoffForManualSync(nowMs) + outbox.requeuePermanentFailures(nowMs)
        val stats = transport.pump(nowMs, windowMs = windowMs)
        shareService.flushPlanNotifications(System.currentTimeMillis())
        val allRows = db.outbox().heads()
        val pendingLocal = allRows.count {
            val st = runCatchingCancellable { app.pulse4.sync.DeliveryState.valueOf(it.state) }.getOrNull()
            st == app.pulse4.sync.DeliveryState.QUEUED || st == app.pulse4.sync.DeliveryState.HANDED_TO_TRANSPORT
        }
        val storedOnNode = allRows.count {
            runCatchingCancellable { app.pulse4.sync.DeliveryState.valueOf(it.state) }.getOrNull() == app.pulse4.sync.DeliveryState.STORED_IN_PROPAGATION
        }
        return CircleSyncSummary(
            resetLedger = resetLedger,
            enqueued = enqueued,
            retried = retried,
            sent = stats.sent,
            received = stats.received,
            rejected = stats.rejected,
            pendingLocal = pendingLocal,
            storedOnNode = storedOnNode,
            gatewayOnline = bridge.isGatewayOnline,
            localPeersCount = bridge.localPeerHashes().size,
            hasActiveGrants = shareService.hasEffectiveSharingGrants(nowMs),
            propagationConfigured = settings.propagationNode.isNotBlank(),
            tooLargeForDirect = allRows.count {
                it.state == app.pulse4.sync.DeliveryState.QUEUED.name && it.lastError == app.pulse4.sync.TransportReasons.DIRECT_TOO_LARGE
            },
            gatewayConfigured = settings.gatewayHost.isNotBlank(),
        )
    }
}

data class CircleSyncSummary(
    val resetLedger: Int,
    val enqueued: Int,
    val retried: Int,
    val sent: Int,
    val received: Int,
    val rejected: Int,
    val pendingLocal: Int,
    val storedOnNode: Int,
    val gatewayOnline: Boolean,
    val localPeersCount: Int,
    val hasActiveGrants: Boolean,
    val propagationConfigured: Boolean,
    /** Čekající zprávy, které jsou bez schránky a bez potvrzeného přímého spojení příliš velké (revize C-V01). */
    val tooLargeForDirect: Int = 0,
    /** Je nastavená adresa internetového uzlu? (hlášení režimu „Vlastní vybraný uzel“, revize H2-07) */
    val gatewayConfigured: Boolean = true,
)

/** Import z oficiálního Garmin Personal API (a záložně z přihlášené relace Garmin Connect) a ruční import FIT. */
internal interface ActivityImportStore {
    fun allIds(): List<String> = emptyList()
    fun get(id: String): ActivityRow?
    fun track(id: String): TrackRow?
    fun hasTrack(id: String): Boolean = track(id) != null
    fun upsert(row: ActivityRow)
    fun upsertTrack(row: TrackRow)
    fun inTransaction(block: () -> Unit)

    /** Aktivity se začátkem v daném rozmezí (včetně krajů); výchozí podoba pro úložiště bez dotazu. */
    fun between(fromMs: Long, toMs: Long): List<ActivityRow> =
        allIds().mapNotNull(::get).filter { it.startUtcMs in fromMs..toMs }

    /** Smaže aktivitu i její stopu (D-09: aktivita smazaná v Garmin Connect, D-05: sloučená kopie). */
    fun delete(id: String) {}

    /** Úpravy uživatele (viz [ActivityEditing]). */
    fun edit(id: String): ActivityEditRow? = null
    fun saveEdit(row: ActivityEditRow) {}
    fun deleteEdit(id: String) {}

    /** Záznamy aktivit, které uživatel smazal (bez tras), viz [DeletedActivities]. */
    fun deleted(): List<ActivityEditRow> = emptyList()
    fun waitingEditIds(): List<String> = emptyList()
    fun trimmedStartingBetween(fromMs: Long, toMs: Long): List<String> = emptyList()

    /** Aktivita [from] pokračuje pod číslem [to]; co k ní přišlo od ostatních, jde s ní ([PraiseService.follow]). */
    fun renamed(from: String, to: String) {}
}

class ImportService(private val context: Context, private val sl: ServiceLocator) {
    private val json = Wire.json
    private val syncLock = Any()
    private val editUploadLock = Any()
    private val runAllGate = ImportGate()

    /** Jeden klient pro všechna stahování z Garminu, aby se spojení, vlákna a TLS nezakládaly při každém importu znovu. */
    private val garminHttp by lazy { secureHttpClient() }

    companion object {
        private const val SHORT_ACTIVITY_S = 150.0
        private val MULTISPORT_LEG_REGEX = Regex("""^(garmin|fit)-.+-s\d+$""")
        private val json = Wire.json

        fun isMultisportLegId(id: String): Boolean = MULTISPORT_LEG_REGEX.matches(id)

        /** R3-7 zbytek: oprava legacy multisportu se síťovým dotazem na Garmin summary běží jednou, ne při každém syncu. */
        internal const val MULTISPORT_NET_REPAIR_FLAG = "migration.multisport_repair_net_v1"

        /**
         * Spustí [block] jen tehdy, když [flag] ještě není nastaven; po úspěchu flag nastaví.
         * Výjimka z [block] flag nenastaví (zkusí se při další synchronizaci).
         */
        internal inline fun runOnceWithFlag(
            getFlag: (String) -> String?,
            setFlag: (String, String) -> Unit,
            flag: String,
            block: () -> Unit,
        ): Boolean {
            if (getFlag(flag) == "true") return false
            block()
            setFlag(flag, "true")
            return true
        }

        fun parentIdFromLegId(id: String): String? =
            if (isMultisportLegId(id)) id.substringBeforeLast("-s") else null

        internal fun multisportLegIds(baseId: String, baseExtId: String, sessionCount: Int): List<Pair<String, String>> =
            if (sessionCount <= 1) listOf(baseId to baseExtId)
            else (1..sessionCount).map { legNum -> "$baseId-s$legNum" to "$baseExtId-s$legNum" }

        internal fun extractFitFromZipOrRaw(bytes: ByteArray): ByteArray? {
            val maxFitBytes = 25 * 1024 * 1024
            val maxZipEntries = 32
            if (bytes.size < 4 || bytes.size > maxFitBytes) return null
            if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
                java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
                    var entries = 0
                    var entry = zis.nextEntry
                    while (entry != null && entries < maxZipEntries) {
                        entries++
                        if (!entry.isDirectory && entry.name.endsWith(".fit", ignoreCase = true)) {
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > maxFitBytes) return null
                                out.write(buf, 0, n)
                            }
                            return out.toByteArray()
                        }
                        entry = zis.nextEntry
                    }
                }
                return null
            }
            if (bytes.size > 14) {
                val tag = String(bytes.sliceArray(8..11), Charsets.US_ASCII)
                if (tag == ".FIT") return bytes
            }
            return null
        }

        internal fun parseGarminDetailsGpsPoints(detailsJson: String): List<app.pulse4.domain.TrackPoint> {
            return runCatchingCancellable<List<app.pulse4.domain.TrackPoint>> {
                val root = json.parseToJsonElement(detailsJson) as? kotlinx.serialization.json.JsonObject ?: return@runCatchingCancellable emptyList()
                val polyline = root["geoPolylineDTO"]?.let { (it as? kotlinx.serialization.json.JsonObject)?.get("polyline") as? kotlinx.serialization.json.JsonArray }
                if (polyline != null && polyline.isNotEmpty()) {
                    val pts = polyline.mapNotNull { elem ->
                        val obj = elem as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                        val lat = obj["lat"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } ?: return@mapNotNull null
                        val lon = obj["lon"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } ?: return@mapNotNull null
                        val alt = obj["altitude"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() }
                        val time = obj["time"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() } ?: 0L
                        app.pulse4.domain.TrackPoint(
                            tMs = time,
                            lat = lat,
                            lon = lon,
                            elevationM = alt,
                            heartRate = null,
                            speedMps = null,
                            cadence = null,
                            powerW = null,
                            distanceM = null
                        )
                    }
                    if (pts.size >= 2) return@runCatchingCancellable pts
                }

                val descArr = root["metricDescriptors"] as? kotlinx.serialization.json.JsonArray
                val metricsArr = root["activityDetailMetrics"] as? kotlinx.serialization.json.JsonArray
                if (descArr != null && metricsArr != null && metricsArr.isNotEmpty()) {
                    var latIdx = -1
                    var lonIdx = -1
                    var altIdx = -1
                    var timeIdx = -1
                    var hrIdx = -1
                    var spdIdx = -1
                    descArr.forEach { dElem ->
                        val dObj = dElem as? kotlinx.serialization.json.JsonObject ?: return@forEach
                        val idx = dObj["metricsIndex"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() } ?: return@forEach
                        val key = dObj["key"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }?.lowercase() ?: ""
                        when {
                            "latitude" in key -> latIdx = idx
                            "longitude" in key -> lonIdx = idx
                            "elevation" in key || "altitude" in key -> altIdx = idx
                            "timestamp" in key || "time" in key -> timeIdx = idx
                            "heartrate" in key || "hr" in key -> hrIdx = idx
                            "speed" in key -> spdIdx = idx
                        }
                    }
                    if (latIdx >= 0 && lonIdx >= 0) {
                        val pts = metricsArr.mapNotNull { mElem ->
                            val mObj = mElem as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                            val vals = mObj["metrics"] as? kotlinx.serialization.json.JsonArray ?: return@mapNotNull null
                            val lat = vals.getOrNull(latIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } ?: return@mapNotNull null
                            val lon = vals.getOrNull(lonIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } ?: return@mapNotNull null
                            val alt = if (altIdx >= 0) vals.getOrNull(altIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } else null
                            val t = if (timeIdx >= 0) vals.getOrNull(timeIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() } ?: 0L else 0L
                            val hr = if (hrIdx >= 0) vals.getOrNull(hrIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() } else null
                            val spd = if (spdIdx >= 0) vals.getOrNull(spdIdx)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } else null
                            app.pulse4.domain.TrackPoint(
                                tMs = t,
                                lat = lat,
                                lon = lon,
                                elevationM = alt,
                                heartRate = hr,
                                speedMps = spd,
                                cadence = null,
                                powerW = null,
                                distanceM = null
                            )
                        }
                        if (pts.size >= 2) return@runCatchingCancellable pts
                    }
                }
                emptyList<app.pulse4.domain.TrackPoint>()
            }.getOrDefault(emptyList())
        }

        internal fun buildActivityFromGarminAndFit(
            id: String,
            provider: Provider,
            extId: String?,
            obj: kotlinx.serialization.json.JsonObject?,
            parsed: app.pulse4.fit.ParsedFit?,
            nowMs: Long,
            accountId: String,
            zoneId: String,
        ): Activity {
            fun str(k: String): String? = obj?.get(k)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.content != "null" }?.content }
            fun dbl(k: String): Double? = obj?.get(k)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull }?.takeIf { it.isFinite() }
            fun int(k: String): Int? = dbl(k)?.toInt()

            val activityTypeObj = obj?.get("activityType") as? kotlinx.serialization.json.JsonObject
            val typeKey = activityTypeObj?.get("typeKey")?.let { tk -> (tk as? kotlinx.serialization.json.JsonPrimitive)?.content }?.let(GarminActivityTypes::informative)
            val parentTypeId = activityTypeObj?.get("parentTypeId")?.let { pt -> (pt as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull?.toInt() }
            val sportFromObj = GarminActivityTypes.sportOf(typeKey, parentTypeId)
            val sport = sportFromObj ?: parsed?.sport ?: app.pulse4.domain.Sport.OTHER
            val startMs = parsed?.startMs ?: runCatchingCancellable {
                val s = str("startTimeGMT")
                if (s != null) java.time.LocalDateTime.parse(s.replace(' ', 'T')).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
                else dbl("beginTimestamp")?.toLong()
            }.getOrNull() ?: nowMs

            val dur = dbl("duration")?.takeIf { it > 0.0 }
                ?: dbl("elapsedDuration")?.takeIf { it > 0.0 }
                ?: parsed?.movingTimeS?.takeIf { it > 0.0 && ActivityDuration.isAccountSummary(id) }
                ?: parsed?.totalTimeS?.takeIf { it > 0.0 }
                ?: 0.0
            val moving = dbl("movingDuration")?.takeIf { it > 0.0 }
                ?: parsed?.movingTimeS?.takeIf { it > 0.0 }
                ?: dur
            val dist = dbl("distance") ?: parsed?.distanceM
            val ascent = dbl("elevationGain") ?: parsed?.ascentM
            val descent = dbl("elevationLoss") ?: parsed?.descentM
            val avgHr = int("averageHR") ?: parsed?.avgHeartRate
            val maxHr = int("maxHR") ?: parsed?.maxHeartRate

            val pts = parsed?.points.orEmpty()
            val eles = pts.mapNotNull { it.elevationM }
            val minEle = dbl("minElevation") ?: eles.minOrNull()
            val maxEle = dbl("maxElevation") ?: eles.maxOrNull()
            val avgEle = dbl("avgElevation") ?: eles.takeIf { it.isNotEmpty() }?.average()

            val hrZonesFromJson = (1..5).mapNotNull { z -> dbl("hrTimeInZone_$z") }
            val hrZones = if (hrZonesFromJson.size == 5 && hrZonesFromJson.any { it > 0.0 }) {
                hrZonesFromJson
            } else {
                // Bez shrnutí z Garmin Connect jen zóny, které do FIT zapsaly hodinky (time_in_zone). Z maxima
                // samotné aktivity se zóny neodhadují: není to maximum uživatele (F-06).
                parsed?.hrZoneTimesS.orEmpty()
            }

            val pwrZonesFromJson = (1..5).mapNotNull { z -> dbl("powerTimeInZone_$z") }
            val pwrZones = if (pwrZonesFromJson.size == 5 && pwrZonesFromJson.any { it > 0.0 }) {
                pwrZonesFromJson
            } else emptyList()

            val lapsList = if (parsed != null && parsed.laps.isNotEmpty()) {
                parsed.laps.mapIndexed { idx, l ->
                    val lDur = ((l.endMs - l.startMs) / 1000.0).coerceAtLeast(1.0)
                    app.pulse4.domain.ActivityLap(
                        index = idx + 1,
                        startUtcMs = l.startMs,
                        endUtcMs = l.endMs,
                        durationS = lDur,
                        distanceM = l.distanceM,
                        avgHeartRate = l.avgHeartRate,
                        maxHeartRate = l.maxHeartRate,
                        avgSpeedMps = l.avgSpeedMps ?: l.distanceM?.let { it / lDur },
                        maxSpeedMps = l.maxSpeedMps,
                        ascentM = l.ascentM,
                        descentM = l.descentM,
                        avgCadence = l.avgCadence,
                        avgPowerW = l.avgPowerW,
                        caloriesKcal = l.caloriesKcal,
                    )
                }
            } else emptyList()

            val splitsList = (obj?.get("splitSummaries") as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val so = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                fun sDbl(k: String) = so[k]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull }
                fun sStr(k: String) = so[k]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                val st = sStr("splitType") ?: return@mapNotNull null
                val sDur = sDbl("duration") ?: return@mapNotNull null
                app.pulse4.domain.ActivitySplitSummary(
                    splitType = st,
                    noOfSplits = sDbl("noOfSplits")?.toInt() ?: 1,
                    durationS = sDur,
                    distanceM = sDbl("distance"),
                    avgSpeedMps = sDbl("averageSpeed"),
                    maxSpeedMps = sDbl("maxSpeed"),
                    ascentM = sDbl("totalAscent"),
                    descentM = sDbl("elevationLoss"),
                    avgCadence = sDbl("avgStepFrequency"),
                    avgStrideLengthCm = sDbl("avgStepLength")?.let { if (it < 5.0) it * 100.0 else it },
                    avgVerticalOscillationCm = sDbl("verticalOscillation"),
                    avgGroundContactTimeMs = sDbl("avgGroundContactTime"),
                    avgVerticalRatioPct = sDbl("verticalRatio"),
                )
            }.orEmpty()

            val setsFromJson = (obj?.get("exerciseSets") as? kotlinx.serialization.json.JsonArray)?.mapIndexedNotNull { idx, el ->
                val so = el as? kotlinx.serialization.json.JsonObject ?: return@mapIndexedNotNull null
                fun sDbl(k: String) = so[k]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull }
                fun sInt(k: String) = sDbl(k)?.toInt()
                fun sStr(k: String) = so[k]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }

                val setTypeRaw = sStr("setType") ?: sStr("type") ?: if ((sInt("repetitionCount") ?: 0) > 0) "ACTIVE" else "REST"
                val setType = if (setTypeRaw.equals("REST", ignoreCase = true)) "REST" else "ACTIVE"
                val reps = sInt("repetitionCount") ?: sInt("reps")
                val rawWeight = sDbl("weight")
                val weightKg = rawWeight?.let { if (it > 500.0) it / 1000.0 else it }
                val durationS = sDbl("duration") ?: sDbl("durationInSeconds")
                val cat = sStr("exerciseCategory") ?: sStr("category")
                val name = sStr("exerciseName") ?: sStr("name")
                val startMsSet = sDbl("startTime")?.toLong() ?: sDbl("startTimeGMT")?.toLong()
                val stepIdx = sInt("wktStepIndex")

                app.pulse4.domain.StrengthSet(
                    index = idx + 1,
                    setType = setType,
                    reps = reps,
                    weightKg = weightKg,
                    durationS = durationS,
                    exerciseCategory = cat,
                    exerciseName = name,
                    startUtcMs = startMsSet,
                    wktStepIndex = stepIdx
                )
            }.orEmpty()

            val finalStrengthSets = if (parsed?.strengthSets?.isNotEmpty() == true) {
                if (setsFromJson.isNotEmpty() && setsFromJson.size == parsed.strengthSets.size) {
                    parsed.strengthSets.mapIndexed { i, ps ->
                        val js = setsFromJson[i]
                        ps.copy(
                            exerciseName = js.exerciseName ?: ps.exerciseName,
                            exerciseCategory = js.exerciseCategory ?: ps.exerciseCategory
                        )
                    }
                } else parsed.strengthSets
            } else setsFromJson

            val activeSets = finalStrengthSets.filter { it.isActive }
            val computedTotalVolumeKg = activeSets.sumOf { it.volumeKg }.takeIf { it > 0.0 }
            val computedTotalReps = activeSets.sumOf { it.reps ?: 0 }.takeIf { it > 0 }
            val computedActiveSetsCount = activeSets.size.takeIf { it > 0 }
            val computedWorkDurationS = activeSets.sumOf { it.durationS ?: 0.0 }.takeIf { it > 0.0 }
            val computedRestDurationS = finalStrengthSets.filter { it.isRest }.sumOf { it.durationS ?: 0.0 }.takeIf { it > 0.0 }

            val totalVolumeKg = dbl("totalVolume")?.let { if (it > 5000.0) it / 1000.0 else it } ?: computedTotalVolumeKg
            val totalReps = int("totalReps") ?: int("repetitionCount") ?: parsed?.totalReps ?: computedTotalReps
            val activeSetsCount = int("activeSets") ?: int("activeSetsCount") ?: computedActiveSetsCount
            val workDurationS = dbl("totalWorkDuration") ?: dbl("totalExerciseDuration") ?: computedWorkDurationS
            val restDurationS = dbl("totalRestDuration") ?: dbl("totalRestTime") ?: computedRestDurationS

            val finalSport = if (sport == app.pulse4.domain.Sport.OTHER && finalStrengthSets.isNotEmpty()) {
                app.pulse4.domain.Sport.STRENGTH
            } else sport

            val totalStrokes = int("totalStrokes") ?: int("strokes") ?: parsed?.totalStrokes
            val avgSwolf = int("avgSwolf") ?: int("averageSwolf") ?: parsed?.avgSwolf
            val poolLengthM = dbl("poolLength") ?: parsed?.poolLengthM
            val swimStroke = str("swimStroke")

            return Activity(
                id = id,
                provider = provider,
                accountId = accountId,
                externalId = extId,
                sport = finalSport,
                startUtcMs = startMs,
                zoneId = zoneId,
                totalTimeS = dur,
                movingTimeS = moving,
                distanceM = dist,
                ascentM = ascent,
                avgHeartRate = avgHr,
                maxHeartRate = maxHr,
                title = str("activityName") ?: parsed?.profileName?.takeIf { typeKey == null && parsed.kind == null },
                notes = str("description"),
                perceivedEffort = int("directWorkoutRpe")?.let { it / ActivityEditing.EFFORT_SCALE }?.takeIf { it > 0 },
                feel = int("directWorkoutFeel"),
                garminType = typeKey ?: parsed?.kind,
                locationName = str("locationName"),
                descentM = descent,
                minElevationM = minEle,
                maxElevationM = maxEle,
                avgElevationM = avgEle,
                avgSpeedMps = dbl("averageSpeed") ?: parsed?.avgSpeedMps,
                maxSpeedMps = dbl("maxSpeed") ?: parsed?.maxSpeedMps,
                avgGradeAdjustedSpeedMps = dbl("avgGradeAdjustedSpeed"),
                caloriesKcal = dbl("calories") ?: parsed?.caloriesKcal,
                bmrCaloriesKcal = dbl("bmrCalories"),
                waterEstimatedMl = dbl("waterEstimated"),
                steps = int("steps") ?: parsed?.steps,
                avgCadence = dbl("averageRunningCadenceInStepsPerMinute") ?: dbl("averageBikingCadenceInRevPerMinute") ?: parsed?.avgCadence,
                maxCadence = dbl("maxRunningCadenceInStepsPerMinute") ?: dbl("maxBikingCadenceInRevPerMinute") ?: dbl("maxDoubleCadence") ?: parsed?.maxCadence,
                avgPowerW = dbl("avgPower") ?: parsed?.avgPowerW,
                maxPowerW = dbl("maxPower") ?: parsed?.maxPowerW,
                normPowerW = dbl("normPower") ?: parsed?.normPowerW,
                avgStrideLengthCm = dbl("avgStrideLength") ?: parsed?.avgStrideLengthCm,
                avgVerticalOscillationCm = dbl("avgVerticalOscillation") ?: parsed?.avgVerticalOscillationCm,
                avgGroundContactTimeMs = dbl("avgGroundContactTime") ?: parsed?.avgGroundContactTimeMs,
                avgVerticalRatioPct = dbl("avgVerticalRatio") ?: parsed?.avgVerticalRatioPct,
                aerobicTrainingEffect = dbl("aerobicTrainingEffect") ?: parsed?.aerobicTrainingEffect,
                anaerobicTrainingEffect = dbl("anaerobicTrainingEffect") ?: parsed?.anaerobicTrainingEffect,
                trainingEffectLabel = str("trainingEffectLabel"),
                aerobicTrainingEffectMessage = str("aerobicTrainingEffectMessage"),
                anaerobicTrainingEffectMessage = str("anaerobicTrainingEffectMessage"),
                trainingLoad = dbl("activityTrainingLoad"),
                moderateIntensityMinutes = int("moderateIntensityMinutes"),
                vigorousIntensityMinutes = int("vigorousIntensityMinutes"),
                bodyBatteryImpact = int("differenceBodyBattery"),
                fastestSplit1kS = dbl("fastestSplit_1000"),
                fastestSplit1miS = dbl("fastestSplit_1609"),
                fastestSplit5kS = dbl("fastestSplit_5000"),
                hrZoneTimesS = hrZones,
                powerZoneTimesS = pwrZones,
                laps = lapsList,
                splits = splitsList,
                strengthSets = finalStrengthSets,
                totalVolumeKg = totalVolumeKg,
                totalReps = totalReps,
                activeSetsCount = activeSetsCount,
                workDurationS = workDurationS,
                restDurationS = restDurationS,
                totalStrokes = totalStrokes,
                avgSwolf = avgSwolf,
                poolLengthM = poolLengthM,
                swimStroke = swimStroke,
            )
        }

        internal fun importParsedFitSessions(
            parsed: FitResult.Ok,
            hash: String,
            nowMs: Long,
            garminObj: kotlinx.serialization.json.JsonObject? = null,
            targetId: String? = null,
            store: ActivityImportStore,
            accountId: String,
            zoneId: String,
            sourceProvider: Provider = Provider.MANUAL,
        ): FitImportResult {
            if (garminObj == null && targetId == null) {
                if (sourceProvider == Provider.MANUAL) {
                    parsed.sessions.firstOrNull()?.let { DeletedActivities.forget(store, buildActivityFromGarminAndFit("fit-$hash", sourceProvider, hash, null, it, nowMs, accountId, zoneId)) }
                }
                // D-05: tentýž trénink už je uložený z jiného zdroje (cloud, dřívější soubor) – připojí se k němu.
                val twin = parsed.sessions.firstOrNull()?.let { GarminActivityReconcile.twin(store, it.startMs, excludeId = "fit-$hash") }
                if (twin != null) {
                    return importParsedFitSessions(parsed, hash, nowMs, null, twin.id, store, accountId, zoneId, sourceProvider)
                }
            }
            val actId = garminObj?.get("activityId")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            val baseId = targetId ?: if (actId != null) "garmin-$actId" else "fit-$hash"
            val baseExtId = actId ?: baseId.removePrefix("garmin-").takeIf { baseId.startsWith("garmin-") } ?: hash
            val prov = if (garminObj != null || baseId.startsWith("garmin-")) Provider.GARMIN_PERSONAL else sourceProvider
            val trackSerializer = kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer())

            store.inTransaction {
                if (parsed.sessions.size <= 1) {
                    val session = parsed.sessions.first()
                    val existing = store.get(baseId)
                    if (existing != null && targetId != null) {
                        if (session.points.isNotEmpty()) {
                            ActivityEditing.putTrack(store, baseId, json.encodeToString(trackSerializer, session.points))
                        }
                        ActivityKindRepair.fill(store, baseId, session)
                        return@inTransaction
                    }
                    val a = buildActivityFromGarminAndFit(
                        id = baseId,
                        provider = prov,
                        extId = baseExtId,
                        obj = garminObj,
                        parsed = session,
                        nowMs = nowMs,
                        accountId = accountId,
                        zoneId = zoneId,
                    )
                    ActivityEditing.put(store, a, session.points.takeIf { it.isNotEmpty() }?.let { json.encodeToString(trackSerializer, it) })
                } else {
                    // Multisport: zachováme rodiče `baseId` se souhrnem Garminu (nebo součtem ručního FIT)
                    // a jednotlivé úseky uložíme jako podřízené záznamy `-s1..-sN` (RE-4).
                    val existingParent = store.get(baseId)
                    if (existingParent == null) {
                        val parentAct = if (garminObj != null) {
                            buildActivityFromGarminAndFit(
                                id = baseId,
                                provider = prov,
                                extId = baseExtId,
                                obj = garminObj,
                                parsed = null,
                                nowMs = nowMs,
                                accountId = accountId,
                                zoneId = zoneId,
                            )
                        } else {
                            val firstSession = parsed.sessions.first()
                            val (sport, kind) = app.pulse4.fit.wholeOf(parsed.sessions.map { it.sport to it.kind })
                            val mixed = kind == ActivityKinds.MULTISPORT
                            val totalTimeS = parsed.sessions.sumOf { it.totalTimeS }
                            val movingTimeS = parsed.sessions.mapNotNull {
                                it.movingTimeS?.takeIf { m -> m > 0.0 } ?: it.totalTimeS.takeIf { t -> t > 0.0 }
                            }.takeIf { it.isNotEmpty() }?.sum()
                            val distanceM = parsed.sessions.mapNotNull { it.distanceM }.takeIf { it.isNotEmpty() }?.sum()
                            val ascentM = parsed.sessions.mapNotNull { it.ascentM }.takeIf { it.isNotEmpty() }?.sum()
                            val descentM = parsed.sessions.mapNotNull { it.descentM }.takeIf { it.isNotEmpty() }?.sum()
                            val caloriesKcal = parsed.sessions.mapNotNull { it.caloriesKcal }.takeIf { it.isNotEmpty() }?.sum()
                            Activity(
                                id = baseId,
                                provider = prov,
                                accountId = accountId,
                                externalId = baseExtId,
                                sport = sport,
                                startUtcMs = firstSession.startMs,
                                zoneId = zoneId,
                                totalTimeS = totalTimeS,
                                movingTimeS = movingTimeS?.takeIf { it > 0.0 } ?: totalTimeS,
                                distanceM = distanceM,
                                ascentM = ascentM,
                                descentM = descentM,
                                caloriesKcal = caloriesKcal,
                                title = if (mixed) "Multisport (${app.pulse4.ui.CzechPlural.legs(parsed.sessions.size)})" else null,
                                garminType = kind,
                                tags = if (mixed) emptySet() else setOf(ActivityKinds.PARTS_TAG),
                            )
                        }
                        store.upsert(parentAct.toRow(json.encodeToString(Activity.serializer(), parentAct)))
                    }

                    val parentTitle = existingParent?.title?.takeIf { it.isNotBlank() }
                        ?: garminObj?.get("activityName")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.content != "null" }?.content }
                    storeMultisportLegs(store, parsed.sessions, baseId, baseExtId, parentTitle, prov, nowMs, accountId, zoneId)
                }
            }
            return FitImportResult.Imported(baseId)
        }

        /**
         * Společná stopa rodiče a jednotlivé úseky vícesportovní aktivity jako podřízené záznamy `-s1..-sN` (RE-4).
         * Volá se uvnitř transakce [store].
         */
        private fun storeMultisportLegs(
            store: ActivityImportStore,
            sessions: List<app.pulse4.fit.ParsedFit>,
            parentId: String,
            parentExtId: String,
            parentTitle: String?,
            provider: Provider,
            nowMs: Long,
            accountId: String,
            zoneId: String,
        ) {
            val trackSerializer = kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer())
            val allPoints = sessions.flatMap { it.points }.sortedBy { it.tMs }
            if (allPoints.isNotEmpty()) {
                store.upsertTrack(TrackRow(parentId, json.encodeToString(trackSerializer, allPoints)))
            }
            val legIds = multisportLegIds(parentId, parentExtId, sessions.size)
            for ((idx, session) in sessions.withIndex()) {
                val (legId, legExtId) = legIds[idx]
                val ownTitle = "${idx + 1}. ${ActivityKinds.specific(session.kind)?.name ?: session.sport.czechName()}"
                val legAct = buildActivityFromGarminAndFit(
                    id = legId,
                    provider = provider,
                    extId = legExtId,
                    obj = null,
                    parsed = session,
                    nowMs = nowMs,
                    accountId = accountId,
                    zoneId = zoneId,
                ).copy(
                    title = if (parentTitle.isNullOrBlank()) ownTitle else "$parentTitle · $ownTitle",
                    tags = setOf("multisport-leg", "parent:$parentId"),
                )
                store.upsert(legAct.toRow(json.encodeToString(Activity.serializer(), legAct)))
                if (session.points.isNotEmpty()) {
                    store.upsertTrack(TrackRow(legId, json.encodeToString(trackSerializer, session.points)))
                }
            }
        }

        /** Stažený FIT (i v ZIPu) zapečetí a uloží; `false`, když v něm použitelný záznam není. */
        private fun importDownloadedFit(
            download: ByteArray?,
            garminObj: kotlinx.serialization.json.JsonObject?,
            targetId: String?,
            store: ActivityImportStore,
            nowMs: Long,
            accountId: String,
            zoneId: String,
            sealFit: (String, ByteArray) -> Unit,
        ): Boolean {
            val fit = download?.takeIf { it.isNotEmpty() }?.let(::extractFitFromZipOrRaw) ?: return false
            val hash = MessageDigest.getInstance("SHA-256").digest(fit).joinToString("") { "%02x".format(it) }
            sealFit(hash, fit)
            val parsed = FitImporter.parse(fit)
            return parsed is FitResult.Ok &&
                importParsedFitSessions(
                    parsed = parsed,
                    hash = hash,
                    nowMs = nowMs,
                    garminObj = garminObj,
                    targetId = targetId,
                    store = store,
                    accountId = accountId,
                    zoneId = zoneId,
                ) is FitImportResult.Imported
        }

        /** Trasa z podrobností aktivity (JSON), když FIT není; `false`, když v nich žádné body nejsou. */
        private fun storeTrackFromDetails(actKey: String, detailsJson: String, store: ActivityImportStore): Boolean {
            val gpsPoints = if (detailsJson.isBlank()) emptyList() else parseGarminDetailsGpsPoints(detailsJson)
            if (gpsPoints.isEmpty()) return false
            store.inTransaction {
                ActivityEditing.putTrack(store, actKey, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer()), gpsPoints))
            }
            return true
        }

        internal fun ensureActivityTrackWith(
            actKey: String,
            store: ActivityImportStore,
            hasSession: Boolean,
            downloadFit: (String) -> ByteArray?,
            fetchDetailsJson: (String) -> String,
            nowMs: Long,
            accountId: String,
            zoneId: String,
            sealFit: (String, ByteArray) -> Unit = { _, _ -> },
        ): Boolean {
            if (isMultisportLegId(actKey)) return false
            if (store.hasTrack(actKey)) return true
            val actId = actKey.removePrefix("garmin-")
            if (!hasSession) return false
            return runCatchingCancellable {
                importDownloadedFit(downloadFit(actId), null, actKey, store, nowMs, accountId, zoneId, sealFit) ||
                    storeTrackFromDetails(actKey, fetchDetailsJson(actId), store)
            }.getOrDefault(false)
        }

        internal fun normalizeGarminSummaryObj(obj: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject {
            val summary = obj["summaryDTO"] as? kotlinx.serialization.json.JsonObject ?: return obj
            val merged = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(obj)
            summary.forEach { (k, v) -> merged.putIfAbsent(k, v) }
            if (!merged.containsKey("activityType") && obj["activityTypeDTO"] is kotlinx.serialization.json.JsonObject) {
                merged["activityType"] = obj.getValue("activityTypeDTO")
            }
            return kotlinx.serialization.json.JsonObject(merged)
        }

        private fun synthesizeOfflineMultisportParent(
            parentId: String,
            extId: String,
            legs: List<Activity>,
            zoneId: String,
        ): Activity {
            val first = legs.first()
            val totalTimeS = legs.sumOf { it.durationS }
            val movingTimeS = legs.mapNotNull {
                it.movingTimeS?.takeIf { m -> m > 0.0 } ?: it.totalTimeS.takeIf { t -> t > 0.0 }
            }.takeIf { it.isNotEmpty() }?.sum()?.takeIf { it > 0.0 } ?: totalTimeS
            val distanceM = legs.mapNotNull { it.distanceM }.takeIf { it.isNotEmpty() }?.sum()
            val ascentM = legs.mapNotNull { it.ascentM }.takeIf { it.isNotEmpty() }?.sum()
            val descentM = legs.mapNotNull { it.descentM }.takeIf { it.isNotEmpty() }?.sum()
            val caloriesKcal = legs.mapNotNull { it.caloriesKcal }.takeIf { it.isNotEmpty() }?.sum()
            return Activity(
                id = parentId,
                provider = Provider.GARMIN_PERSONAL,
                accountId = first.accountId,
                externalId = extId,
                sport = Sport.OTHER,
                startUtcMs = first.startUtcMs,
                zoneId = zoneId,
                totalTimeS = totalTimeS,
                movingTimeS = movingTimeS,
                distanceM = distanceM,
                ascentM = ascentM,
                descentM = descentM,
                caloriesKcal = caloriesKcal,
                title = "Multisport (${app.pulse4.ui.CzechPlural.legs(legs.size)})",
                garminType = ActivityKinds.MULTISPORT,
                tags = setOf("multisport-summary-pending"),
            )
        }

        /**
         * R3-7: Jednorázová oprava multisport aktivit `garmin-X` importovaných verzí `9c61ec9`,
         * kde rodič `garmin-X` nesl jen 1. úsek (bez Garmin souhrnu) a podřízené úseky `-s1..-s(N-1)`
         * byly posunuty o jeden index a bez značek `multisport-leg` / `parent:`.
         */
        internal fun repairLegacyMultisportActivities(
            store: ActivityImportStore,
            garminSummariesByActKey: Map<String, kotlinx.serialization.json.JsonObject> = emptyMap(),
            findSealedFitForParent: (parentAct: Activity, legPairs: List<Pair<String, Activity>>) -> FitResult.Ok? = { _, _ -> null },
            fetchGarminSummary: (actId: String) -> kotlinx.serialization.json.JsonObject? = { null },
            nowMs: Long,
            accountId: String,
            zoneId: String,
        ): Int {
            val allIds = store.allIds()
            if (allIds.isEmpty()) return 0
            val groupedLegs = allIds
                .filter { isMultisportLegId(it) && it.startsWith("garmin-") }
                .groupBy { parentIdFromLegId(it)!! }
            if (groupedLegs.isEmpty()) return 0

            val trackSerializer = kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer())
            var repairedCount = 0

            for ((parentId, legIds) in groupedLegs) {
                val parentRow = store.get(parentId) ?: continue
                val parentAct = runCatchingCancellable { json.decodeFromString(Activity.serializer(), parentRow.json) }.getOrNull() ?: continue
                val sortedLegIds = legIds.sortedBy { it.substringAfterLast("-s").toIntOrNull() ?: Int.MAX_VALUE }
                val legPairs = sortedLegIds.mapNotNull { id ->
                    val row = store.get(id) ?: return@mapNotNull null
                    val act = runCatchingCancellable { json.decodeFromString(Activity.serializer(), row.json) }.getOrNull() ?: return@mapNotNull null
                    id to act
                }
                if (legPairs.isEmpty()) continue

                val anyLegUntagged = legPairs.any { (_, act) ->
                    "multisport-leg" !in act.tags || "parent:$parentId" !in act.tags
                }
                val parentSummaryPending = "multisport-summary-pending" in parentAct.tags
                val parentLacksSummary = parentAct.title.isNullOrBlank() &&
                    parentAct.aerobicTrainingEffect == null &&
                    parentAct.anaerobicTrainingEffect == null &&
                    parentAct.trainingLoad == null
                if (!anyLegUntagged && !parentSummaryPending && !parentLacksSummary) continue

                val actId = parentId.removePrefix("garmin-")
                val rawGarminObj = garminSummariesByActKey[parentId]
                    ?: if (parentLacksSummary || parentSummaryPending) fetchGarminSummary(actId) else null
                val garminObj = rawGarminObj?.let(::normalizeGarminSummaryObj)
                val sealedFit = if (anyLegUntagged) findSealedFitForParent(parentAct, legPairs) else null
                fun garminParent(summary: kotlinx.serialization.json.JsonObject) = buildActivityFromGarminAndFit(
                    id = parentId,
                    provider = Provider.GARMIN_PERSONAL,
                    extId = actId,
                    obj = summary,
                    parsed = null,
                    nowMs = nowMs,
                    accountId = accountId,
                    zoneId = zoneId,
                )

                store.inTransaction {
                    when {
                        // Případ 1: `9c61ec9` sync path — rodič `garmin-X` držel 1. úsek a `-s1..-sK` další úseky bez tagů.
                        anyLegUntagged && parentLacksSummary -> {
                            if (sealedFit != null && sealedFit.sessions.size >= 2) {
                                val newParent = if (garminObj != null) {
                                    garminParent(garminObj)
                                } else {
                                    val synthLegs = sealedFit.sessions.mapIndexed { idx, session ->
                                        buildActivityFromGarminAndFit(
                                            id = "$parentId-s${idx + 1}",
                                            provider = Provider.GARMIN_PERSONAL,
                                            extId = "$actId-s${idx + 1}",
                                            obj = null,
                                            parsed = session,
                                            nowMs = nowMs,
                                            accountId = accountId,
                                            zoneId = zoneId,
                                        )
                                    }
                                    synthesizeOfflineMultisportParent(parentId, actId, synthLegs, zoneId)
                                }
                                store.upsert(newParent.toRow(json.encodeToString(Activity.serializer(), newParent)))
                                val parentTitle = newParent.title?.takeIf { !("multisport-summary-pending" in newParent.tags) && it.isNotBlank() }
                                storeMultisportLegs(store, sealedFit.sessions, parentId, actId, parentTitle, Provider.GARMIN_PERSONAL, nowMs, accountId, zoneId)
                            } else {
                                // Bez sealed FIT přečíslujeme existující řádky: starý `garmin-X` -> `-s1`, `-s1` -> `-s2`, ...
                                val allLegsInOrder = listOf(parentAct) + legPairs.map { it.second }
                                val allTracksInOrder = listOf(store.track(parentId)) + legPairs.map { store.track(it.first) }
                                val newParent = if (garminObj != null) {
                                    garminParent(garminObj)
                                } else {
                                    synthesizeOfflineMultisportParent(parentId, actId, allLegsInOrder, zoneId)
                                }
                                store.upsert(newParent.toRow(json.encodeToString(Activity.serializer(), newParent)))
                                val combinedPoints = allTracksInOrder.filterNotNull()
                                    .flatMap { tr -> runCatchingCancellable { json.decodeFromString(trackSerializer, tr.json) }.getOrDefault(emptyList()) }
                                    .sortedBy { it.tMs }
                                if (combinedPoints.isNotEmpty()) {
                                    store.upsertTrack(TrackRow(parentId, json.encodeToString(trackSerializer, combinedPoints)))
                                }
                                val parentTitle = newParent.title?.takeIf { !("multisport-summary-pending" in newParent.tags) && it.isNotBlank() }
                                val newLegIds = multisportLegIds(parentId, actId, allLegsInOrder.size)
                                for ((idx, legAct) in allLegsInOrder.withIndex()) {
                                    val (newLegId, newLegExtId) = newLegIds[idx]
                                    val legTitle = legAct.title?.takeIf { it.isNotBlank() }
                                        ?: if (parentTitle != null) "$parentTitle · ${idx + 1}. ${legAct.sport.czechName()}"
                                        else "${idx + 1}. ${legAct.sport.czechName()}"
                                    val updatedLeg = legAct.copy(
                                        id = newLegId,
                                        externalId = newLegExtId,
                                        title = legTitle,
                                        tags = legAct.tags + setOf("multisport-leg", "parent:$parentId"),
                                    )
                                    store.upsert(updatedLeg.toRow(json.encodeToString(Activity.serializer(), updatedLeg)))
                                    allTracksInOrder[idx]?.let { tr ->
                                        store.upsertTrack(TrackRow(newLegId, tr.json))
                                    }
                                }
                            }
                            repairedCount++
                        }

                        // Případ 2: Rodič už byl dočasně opraven offline a nyní dorazil souhrn z Garmin API.
                        parentSummaryPending && garminObj != null -> {
                            val newParent = garminParent(garminObj)
                            store.upsert(newParent.toRow(json.encodeToString(Activity.serializer(), newParent)))
                            val parentTitle = newParent.title?.takeIf { it.isNotBlank() }
                            if (parentTitle != null) {
                                legPairs.forEachIndexed { idx, (legId, legAct) ->
                                    val updatedTitle = if (legAct.title.isNullOrBlank() || legAct.title!!.startsWith("${idx + 1}. ")) {
                                        "$parentTitle · ${idx + 1}. ${legAct.sport.czechName()}"
                                    } else legAct.title
                                    val updatedLeg = legAct.copy(
                                        title = updatedTitle,
                                        tags = legAct.tags + setOf("multisport-leg", "parent:$parentId"),
                                    )
                                    if (updatedLeg != legAct) {
                                        store.upsert(updatedLeg.toRow(json.encodeToString(Activity.serializer(), updatedLeg)))
                                    }
                                }
                            }
                            repairedCount++
                        }

                        // Případ 3: `9c61ec9` lazy path — rodič má Garmin souhrn, úseky `-s*` jen neměly tagy (případně chyběl `-s1`).
                        anyLegUntagged -> {
                            if (sealedFit != null && sealedFit.sessions.size >= 2 && sealedFit.sessions.size > legPairs.size) {
                                val parentTitle = parentAct.title?.takeIf { it.isNotBlank() }
                                storeMultisportLegs(store, sealedFit.sessions, parentId, actId, parentTitle, Provider.GARMIN_PERSONAL, nowMs, accountId, zoneId)
                            } else {
                                for ((legId, legAct) in legPairs) {
                                    val tagged = legAct.copy(tags = legAct.tags + setOf("multisport-leg", "parent:$parentId"))
                                    store.upsert(tagged.toRow(json.encodeToString(Activity.serializer(), tagged)))
                                }
                            }
                            repairedCount++
                        }
                    }
                }
            }
            return repairedCount
        }

        internal fun deduplicateBodyBatteryRows(db: AppDatabase) =
            GarminDailyMetrics.deduplicate(db, listOf(MetricType.BODY_BATTERY))

        internal fun syncGarminActivityElements(
            allActivityElements: List<kotlinx.serialization.json.JsonElement>,
            isInitialSync: Boolean,
            nowMs: Long,
            store: ActivityImportStore,
            accountId: String,
            zoneId: String,
            downloadFit: (String) -> ByteArray?,
            fetchDetailsJson: (String) -> String,
            sealFit: (String, ByteArray) -> Unit = { _, _ -> },
            throttleMs: Long = 0L,
            completeWindowFromMs: Long? = null,
            cloudTrim: (String) -> app.pulse4.domain.TrimWindow? = { null },
        ): Pair<Int, Long?> {
            // Tentýž trénink oříznutý v Garmin Connect začíná později než soubor z hodinek; rozhodne až detail aktivity.
            fun trimmedCopy(startMs: Long?, actId: String): Pair<ActivityRow, app.pulse4.domain.TrimWindow>? {
                val copy = startMs?.let { GarminActivityReconcile.fileCopiesContaining(store, it).firstOrNull() } ?: return null
                return runCatchingCancellable { cloudTrim(actId) }.getOrNull()?.let { copy to it }
            }
            var imported = 0
            var latestTimestampMs: Long? = null
            val activitiesToSave = mutableListOf<ActivityRow>()
            val alreadyExistedIds = HashSet<String>()
            if (completeWindowFromMs != null) {
                // D-09: co v úplně načteném okně chybí, bylo v Garmin Connect smazáno.
                val fetched = allActivityElements.mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.let(GarminActivityReconcile::activityId) }
                GarminActivityReconcile.removeMissing(store, fetched.map { "garmin-$it" }.toSet(), completeWindowFromMs, nowMs)
            }

            // Co uživatel smazal jen tady, v účtu zůstalo a seznam to nese dál; nesmí se vrátit ani znovu stahovat.
            val wanted = allActivityElements.filterNot { elem ->
                val obj = elem as? kotlinx.serialization.json.JsonObject
                val actId = obj?.let(GarminActivityReconcile::activityId)
                actId != null && store.deleted().isNotEmpty() &&
                    DeletedActivities.covers(store, buildActivityFromGarminAndFit("garmin-$actId", Provider.GARMIN_PERSONAL, actId, obj, null, nowMs, accountId, zoneId))
            }

            for (elem in wanted) {
                val obj = (elem as? kotlinx.serialization.json.JsonObject) ?: continue
                val actId = obj["activityId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: continue
                val actKey = "garmin-$actId"
                val existingGarmin = store.get(actKey)

                if (existingGarmin == null) {
                    val act = buildActivityFromGarminAndFit(
                        id = actKey,
                        provider = Provider.GARMIN_PERSONAL,
                        extId = actId,
                        obj = obj,
                        parsed = null,
                        nowMs = nowMs,
                        accountId = accountId,
                        zoneId = zoneId,
                    )
                    // D-05: trénink už přišel jako soubor z hodinek – záznam přejde pod cloudové id, nevznikne druhý.
                    val fileCopy = GarminActivityReconcile.cloudStartMs(obj)
                        ?.let { GarminActivityReconcile.twin(store, it, excludeId = actKey, onlyFileCopies = true) }
                    val cut = if (fileCopy == null) trimmedCopy(GarminActivityReconcile.cloudStartMs(obj), actId) else null
                    if (fileCopy != null) {
                        GarminActivityReconcile.adoptFileCopy(store, fileCopy, act)
                        alreadyExistedIds += actKey
                        imported++
                    } else if (cut != null) {
                        GarminActivityReconcile.adoptTrimmedCopy(store, cut.first, act, cut.second)
                        alreadyExistedIds += actKey
                        imported++
                    } else {
                        activitiesToSave.add(act.toRow(json.encodeToString(Activity.serializer(), act)))
                    }
                    if (latestTimestampMs == null || act.startUtcMs > latestTimestampMs) {
                        latestTimestampMs = act.startUtcMs
                    }
                } else {
                    alreadyExistedIds += actKey
                    // D-09: úprava v Garmin Connect (název, typ, vzdálenost) se promítne do uloženého záznamu.
                    val fresh = buildActivityFromGarminAndFit(actKey, Provider.GARMIN_PERSONAL, actId, obj, null, nowMs, accountId, zoneId)
                    ActivityEditing.absorbCloud(store, actKey, fresh, GarminActivityTypes.isKnown(obj), nowMs) { cloudTrim(actId) }
                    // Soubor z hodinek přišel až po aktivitě, kterou mezitím někdo v Garmin Connect ořízl.
                    trimmedCopy(GarminActivityReconcile.cloudStartMs(obj), actId)?.let { (copy, window) ->
                        GarminActivityReconcile.adoptTrimmedCopy(store, copy, fresh, window)
                    }
                    imported++
                }
            }

            if (activitiesToSave.isNotEmpty()) {
                store.inTransaction {
                    for (row in activitiesToSave) {
                        store.upsert(row)
                    }
                }
                imported += activitiesToSave.size
            }

            val garminSummariesByActKey = LinkedHashMap<String, kotlinx.serialization.json.JsonObject>()
            for (elem in wanted) {
                val obj = (elem as? kotlinx.serialization.json.JsonObject) ?: continue
                val actId = obj["activityId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: continue
                garminSummariesByActKey["garmin-$actId"] = obj
            }
            repairLegacyMultisportActivities(
                store = store,
                garminSummariesByActKey = garminSummariesByActKey,
                nowMs = nowMs,
                accountId = accountId,
                zoneId = zoneId,
            )

            val maxImmediateFitDownloads = if (isInitialSync) 15 else 30
            var fitDownloadsCount = 0

            for (elem in wanted) {
                if (fitDownloadsCount >= maxImmediateFitDownloads) break
                val obj = (elem as? kotlinx.serialization.json.JsonObject) ?: continue
                val actId = obj["activityId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: continue
                val actKey = "garmin-$actId"
                if ((!isInitialSync && actKey in alreadyExistedIds) || store.hasTrack(actKey)) continue

                val fitImported = importDownloadedFit(downloadFit(actId), obj, null, store, nowMs, accountId, zoneId, sealFit)
                if (!fitImported && !store.hasTrack(actKey)) {
                    storeTrackFromDetails(actKey, fetchDetailsJson(actId), store)
                }

                fitDownloadsCount++
                if (throttleMs > 0L) {
                    try { Thread.sleep(throttleMs) } catch (_: InterruptedException) {}
                }
            }
            return imported to latestTimestampMs
        }
    }

    private fun config(): GarminEndpointsConfig =
        GarminEndpointsConfig.parse(context.assets.open("garmin_endpoints.json").bufferedReader().use { it.readText() })

    /** True, pokud má uživatel zadaný alespoň jeden zdroj pro Garmin (osobní API klíč nebo přihlášení Garmin Connect). */
    fun hasGarminCredentials(): Boolean {
        val key = sl.secrets.getString(SecretStore.GARMIN_API_KEY)?.trim()?.removePrefix("ApiKey ")?.trim()
        val hasExt = sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null
        return !key.isNullOrBlank() || hasExt
    }

    /**
     * Smaže falešné chyby `Unauthorized` z `area_state` pro Garmin oblasti, pokud uživatel Garmin vůbec
     * nemá připojený (např. po dřívější verzi, která Garmin zkoušela stahovat i bez zadaných údajů).
     */
    fun clearUnconfiguredGarminErrors() {
        if (hasGarminCredentials()) return
        for (area in SyncArea.entries) {
            if (area == SyncArea.WEIGHT) continue
            val row = sl.db.areaStates().get(area.name) ?: continue
            if (row.lastSuccessMs == null && row.lastError == "Unauthorized") {
                sl.db.areaStates().put(row.copy(lastError = null, lastAttemptMs = null, retryNotBeforeMs = null))
            }
        }
    }

    /** Některou oblast Garminu nestáhl při posledním pokusu výpadek sítě. */
    internal fun garminLostToNetwork(): Boolean =
        SyncArea.entries.any { it != SyncArea.WEIGHT && app.pulse4.provider.lostToNetwork(sl.db.areaStates().get(it.name)?.lastError) }

    /** Poslední import Withings zmařila síť (zapisuje a čte jen běh, který drží [runAllGate]). */
    @Volatile private var withingsLostToNetwork = false

    /**
     * Spustí import všech oblastí; druhé souběžné volání se nefrontuje, ale hned vrátí `null`
     * („synchronizace již probíhá“). Vrací výsledek po oblastech.
     */
    fun runAll(nowMs: Long, scope: ImportScope = ImportScope.ALL): Map<SyncArea, AreaResult>? =
        runAllGate.tryRun(onBusy = {
            PLog.i("ImportService") { "runAll skipped: another import is already running" }
            null
        }) {
            val garminConfigured = hasGarminCredentials()
            try {
                runAllLocked(nowMs, scope, garminConfigured)
            } finally {
                // Perzistentní čas posledního importu: automatický plán po restartu procesu nezačíná od nuly.
                val finishedAt = System.currentTimeMillis()
                runCatchingCancellable { sl.settings.lastImportAtMs = finishedAt }
                fun mark(provider: SyncProvider, lost: Boolean) = sl.settings.markSynced(
                    provider, app.pulse4.android.work.AutoImportPolicy.attemptMark(finishedAt, sl.settings.syncIntervalMinutes(provider), lost),
                )
                if (scope.garmin && garminConfigured) runCatchingCancellable { mark(SyncProvider.GARMIN, garminLostToNetwork()) }
                if (scope.withings) runCatchingCancellable { mark(SyncProvider.WITHINGS, withingsLostToNetwork) }
            }
        }

    private fun runAllLocked(nowMs: Long, scope: ImportScope, garminConfigured: Boolean): Map<SyncArea, AreaResult>? = synchronized(syncLock) {
        try {
            // Garmin není připojen: vůbec ho nespouštíme ani nezapisujeme chyby.
            if (!garminConfigured) runCatchingCancellable { clearUnconfiguredGarminErrors() }
            if (scope.garmin && garminConfigured) runGarminLocked(nowMs) else emptyMap()
        } finally {
            // I po neočekávané chybě Garminu: jinak by se Withings tiše přeskočil a jeho interval by se přesto spotřeboval.
            if (scope.withings) {
                withingsLostToNetwork = false
                runCatchingCancellable { withingsLostToNetwork = sl.withings.lostToNetwork(sl.withings.runImport(nowMs)) }
                runCatchingCancellable { sl.withings.syncAndForwardChildWeights(nowMs) }
            } else {
                // Ověření dřív odeslaných vážení a to, co se minule nepovedlo; po importu Withings běží samo.
                sl.weightToGarmin.run(nowMs)
            }
            sl.watchToGarmin.kick()
        }
    }

    private fun runGarminLocked(nowMs: Long): Map<SyncArea, AreaResult>? {
        val cfg = config()
        val settings = sl.settings
        val baseHttp = OkHttpGateway(garminHttp)
        val smartHttp = object : app.pulse4.provider.HttpGateway {
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): app.pulse4.provider.HttpResponse {
                val rawKey = sl.secrets.getString(SecretStore.GARMIN_API_KEY)?.trim()?.removePrefix("ApiKey ")?.trim()
                if (!rawKey.isNullOrBlank()) {
                    val res = runCatchingCancellable { baseHttp.postForm(url, form, headers) }.getOrNull()
                    // Odpověď nese jen access token s platností do 24 h; datum vypršení klíče zadává uživatel (H2-11).
                    if (res != null && res.code in 200..299 && res.body.isNotBlank()) return res
                    // Pokud není přihlášený Garmin Connect účet, vrátíme skutečnou chybu API klíče
                    if (sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) == null && res != null) {
                        return res
                    }
                }
                if (sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null) {
                    return app.pulse4.provider.HttpResponse(200, emptyMap(), "GARTH_SESSION_TOKEN")
                }
                return baseHttp.postForm(url, form, headers)
            }

            override fun get(url: String, headers: Map<String, String>): app.pulse4.provider.HttpResponse {
                val auth = headers["Authorization"].orEmpty()
                if (auth.contains("GARTH_SESSION_TOKEN")) {
                    val pathAndQuery = url.removePrefix(cfg.baseUrl.trimEnd('/'))
                    return try {
                        val body = sl.garminExt.connectApiJson(pathAndQuery)
                        app.pulse4.provider.HttpResponse(200, emptyMap(), body)
                    } catch (e: app.pulse4.provider.ProviderError.Unauthorized) {
                        app.pulse4.provider.HttpResponse(401, emptyMap(), "")
                    } catch (e: app.pulse4.provider.ProviderError.Forbidden) {
                        app.pulse4.provider.HttpResponse(403, emptyMap(), "")
                    } catch (e: app.pulse4.provider.ProviderError.RateLimited) {
                        app.pulse4.provider.HttpResponse(429, emptyMap(), "")
                    } catch (e: app.pulse4.provider.ProviderError.Network) {
                        throw java.io.IOException(e.message ?: "Network error")
                    } catch (e: app.pulse4.provider.ProviderError.Server) {
                        if (e.code == 204 || e.code == 404) {
                            app.pulse4.provider.HttpResponse(200, emptyMap(), "")
                        } else {
                            app.pulse4.provider.HttpResponse(e.code, emptyMap(), "")
                        }
                    } catch (e: Exception) {
                        app.pulse4.provider.HttpResponse(500, emptyMap(), e.message.orEmpty())
                    }
                }
                val res = baseHttp.get(url, headers)
                if (res.code == 404 || res.code == 204) {
                    return app.pulse4.provider.HttpResponse(200, emptyMap(), "")
                }
                if (res.code != 429 && res.code !in 200..299 && sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null) {
                    val pathAndQuery = url.removePrefix(cfg.baseUrl.trimEnd('/'))
                    val fallbackBody = runCatchingCancellable { sl.garminExt.connectApiJson(pathAndQuery) }.getOrNull()
                    if (!fallbackBody.isNullOrBlank()) {
                        return app.pulse4.provider.HttpResponse(200, emptyMap(), fallbackBody)
                    }
                }
                return res
            }
        }
        val garminStates = RoomAreaStateStore(sl.db)
        BodyBatteryHistory.refreshOnce(garminStates, settings::getRaw, settings::put, nowMs)
        if (settings.getRaw("migration.bb_dedup_v1") != "true") {
            runCatchingCancellable {
                deduplicateBodyBatteryRows(sl.db)
                settings.put("migration.bb_dedup_v1", "true")
            }
        }
        // Obnova RHR/kroků/stresu po 0.2.x: sloučení duplicit starých a stabilních klíčů + znovustažení historie.
        GarminDailyMetrics.restoreOnce(sl.db, garminStates, settings::getRaw, settings::put)
        // Jedna noc = jeden řádek: sloučení nocí uložených dvakrát (Garmin posunul začátek) a znovustažení okna.
        GarminDailyMetrics.collapseNightsOnce(sl.db, garminStates, settings::getRaw, settings::put)
        if (settings.getRaw("migration.multisport_repair_v1") != "true") {
            runCatchingCancellable {
                repairLegacyMultisportActivities(
                    store = roomActivityImportStore(),
                    findSealedFitForParent = { parentAct, legPairs -> findSealedFitInDir(parentAct, legPairs) },
                    nowMs = nowMs,
                    accountId = settings.accountId,
                    zoneId = settings.zoneId,
                )
                settings.put("migration.multisport_repair_v1", "true")
            }
        }
        val areaCheckMetrics = mapOf(
            SyncArea.SLEEP to app.pulse4.domain.MetricType.SLEEP_DURATION,
            SyncArea.HRV to app.pulse4.domain.MetricType.HRV,
            SyncArea.BODY_BATTERY to app.pulse4.domain.MetricType.BODY_BATTERY,
            SyncArea.HEART_RATE to app.pulse4.domain.MetricType.RESTING_HEART_RATE,
            SyncArea.STEPS_STRESS to app.pulse4.domain.MetricType.STEPS,
        )
        for ((area, mType) in areaCheckMetrics) {
            val backfillDone = settings.getRaw("garmin.backfillDone.${area.name}") == "true"
            if (!backfillDone && sl.db.observations().latest(mType.name) == null) {
                val prev = garminStates.get(area)
                garminStates.put(area, prev.copy(cursorMs = null))
            }
        }
        val fetcher = GarminPersonalFetcher(
            config = cfg, http = smartHttp,
            keys = ApiKeyProvider {
                sl.secrets.getString(SecretStore.GARMIN_API_KEY)?.trim()?.removePrefix("ApiKey ")?.trim()?.takeIf { it.isNotBlank() }
                    ?: sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS)?.let { "GARTH_EXT" }
            },
            accountId = settings.accountId, zoneId = settings.zoneId,
            initialDays = 28,
            latestObservationMs = { t -> sl.db.observations().latest(t.name)?.startUtcMs },
        )
        val engine = SyncEngine(fetcher, { area, batch ->
            // Celá dávka v jedné transakci; kurzor se posune až po commitu (SyncEngine).
            val excluded = sl.db.exclusions().allIds().toHashSet()
            val allowed = batch.items.filter { it.id !in excluded }
            sl.db.runInTransaction {
                // Denní i noční souhrny: jeden řádek na (metrika, den); řádky téhož dne se starým klíčem se nahradí.
                GarminDailyMetrics.storeBatch(sl.db, allowed)
            }
        }, garminStates)
        val res = engine.singleFlight(settings.accountId) {
            SyncArea.entries.filter { a -> cfg.endpoints.any { it.area == a } }.let { engine.runAreas(it, nowMs) }
                .onEach { (area, r) -> if (r is AreaResult.Success) settings.put("garmin.backfillDone.${area.name}", "true") }
        }
        val actRes = runCatchingCancellable {
            val count = syncGarminActivities(nowMs)
            val st = sl.db.areaStates().get(SyncArea.ACTIVITIES.name)
            if (st?.lastSuccessMs != null && st.lastError.isNullOrBlank()) {
                AreaResult.Success(count)
            } else {
                AreaResult.Failed(app.pulse4.provider.ProviderError.Server(500))
            }
        }.getOrElse { AreaResult.Failed(app.pulse4.provider.ProviderError.Server(500)) }
        return res?.plus(SyncArea.ACTIVITIES to actRes)?.also { all ->
            // Jen oblast a výsledek, bez hodnot: z Diagnostiky pak jde poznat, co přišlo z účtu a co z hodinek.
            PLog.i("ImportService") { "Účet Garmin: " + all.entries.joinToString { (area, r) -> "$area=${(r as? AreaResult.Success)?.let { "uloženo ${it.saved}" } ?: r::class.simpleName}" } }
        }
    }

    internal fun deduplicateBodyBatteryRows(db: AppDatabase) = Companion.deduplicateBodyBatteryRows(db)

    /**
     * Kompletní vymazání všech testovacích dat a reset aktivit k čistému opětovnému stažení.
     * Záměrně NEmaže věkový zámek (nastavení `ageProfile.v2`) ani tabulku `guardian_consent`: test-data wipe nesmí
     * dítě „odemknout“. Smazání kontaktů znepřístupní podpisové klíče zástupců, takže nic zůstane neúčinné.
     */
    fun clearTestDataAndResetActivities() {
        sl.db.runInTransaction {
            sl.db.activities().deleteAll()
            sl.db.activities().deleteAllTracks()
            sl.db.activityEdits().deleteAll()
            sl.db.grants().deleteAllGroups()
            sl.db.grants().deleteAllGrants()
            sl.db.contacts().deleteAll()
            sl.db.inbox().deleteAll()
            sl.db.inbox().deleteAllReceipts()
            sl.db.inbox().deleteAllTombstones()
            sl.db.deliveredKeys().deleteAll()
            sl.db.inbox().deleteAllSent()
            sl.db.outbox().deleteAll()
            sl.db.observations().deleteSyntheticHistory()
            sl.db.areaStates().put(AreaStateRow(SyncArea.ACTIVITIES.name, null, null, null, null, null))
        }
        runCatchingCancellable {
            File(context.noBackupFilesDir, "fit").listFiles()?.forEach { it.delete() }
        }
    }

    /** Automaticky stáhne aktivity z oficiálního Garmin Personal API (nebo přihlášené relace Garmin Connect), stáhne FIT a uloží do DB. */
    fun syncGarminActivities(nowMs: Long): Int = synchronized(syncLock) {
        val key = sl.secrets.getString(SecretStore.GARMIN_API_KEY)?.trim()?.removePrefix("ApiKey ")?.trim()
        val hasExt = sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null
        if (key.isNullOrBlank() && !hasExt) {
            return@synchronized 0
        }
        sendActivityEdits(nowMs)
        runCatchingCancellable {
            val cfg = config()
            val client = garminHttp

            var authHeader: String? = null
            if (!key.isNullOrBlank()) {
                val tokenReq = okhttp3.Request.Builder()
                    .url(cfg.token.url)
                    .header("Authorization", "ApiKey $key")
                    .post(okhttp3.FormBody.Builder().build())
                    .build()
                val tokenRes = runCatchingCancellable {
                    client.newCall(tokenReq).execute().use { resp ->
                        if (resp.isSuccessful) resp.body.readStringBounded(64 * 1024).trim() else ""
                    }
                }
                val tokenBody = tokenRes.getOrDefault("")
                if (tokenBody.isNotBlank()) {
                    authHeader = cfg.authValue.replace("{accessToken}", tokenBody)
                } else if (!hasExt) {
                    throw (tokenRes.exceptionOrNull() ?: app.pulse4.provider.ProviderError.Unauthorized())
                }
            }

            // 2. Activities list: První sync načte kompletní historii (až 500 aktivit po 100),
            // následné synchronizace stahují pouze inkrementální přírůstky a změny (page size 30, zastaví při dosažení známých aktivit)
            val prevState = sl.db.areaStates().get(SyncArea.ACTIVITIES.name)
            val totalInDb = sl.db.activities().count()
            val isInitialSync = (prevState?.cursorMs == null || totalInDb == 0)

            val allActivityElements = mutableListOf<kotlinx.serialization.json.JsonElement>()
            val pageSize = if (isInitialSync) 100 else 30
            val maxActivitiesToFetch = if (isInitialSync) 1000 else GarminActivityReconcile.MAX_WINDOW_ACTIVITIES
            var pageStart = 0
            var stopIncremental = false
            // D-09: seznam pokrývá celé klouzavé okno (došel před jeho začátek nebo na konec historie).
            var windowComplete = false

            while (!stopIncremental) {
                val pagePath = "/activitylist-service/activities/search/activities?limit=$pageSize&start=$pageStart"
                val rawJson = if (authHeader != null) {
                    val listReq = okhttp3.Request.Builder()
                        .url("${cfg.baseUrl.trimEnd('/')}$pagePath")
                        .header(cfg.authHeader, authHeader)
                        .get()
                        .build()
                    val r = runCatchingCancellable {
                        client.newCall(listReq).execute().use { resp ->
                            if (resp.isSuccessful) {
                                resp.body.readStringBounded(8 * 1024 * 1024)
                            } else {
                                when (resp.code) {
                                    401, 403 -> throw app.pulse4.provider.ProviderError.Unauthorized()
                                    429 -> throw app.pulse4.provider.ProviderError.RateLimited(null)
                                    else -> throw app.pulse4.provider.ProviderError.Server(resp.code)
                                }
                            }
                        }
                    }
                    when {
                        r.isSuccess && r.getOrThrow().isNotBlank() -> r.getOrThrow()
                        hasExt -> sl.garminExt.connectApiJson(pagePath)
                        r.isFailure -> throw r.exceptionOrNull()!!
                        else -> ""
                    }
                } else if (hasExt) {
                    sl.garminExt.connectApiJson(pagePath)
                } else ""

                if (rawJson.isBlank()) break
                val pageArr = runCatchingCancellable {
                    kotlinx.serialization.json.Json.parseToJsonElement(rawJson).let { if (it is kotlinx.serialization.json.JsonArray) it else null }
                }.getOrNull() ?: break

                if (pageArr.isEmpty()) {
                    windowComplete = pageStart > 0
                    break
                }
                allActivityElements.addAll(pageArr)

                // Inkrementální synchronizace čte znovu celé klouzavé okno (úpravy a smazání v Garmin Connect, D-09)
                // a končí, jakmile stránka sáhne před jeho začátek.
                if (GarminActivityReconcile.pageReachesBeyondWindow(pageArr, nowMs) || pageArr.size < pageSize) {
                    windowComplete = true
                    if (!isInitialSync) stopIncremental = true
                }

                if (pageArr.size < pageSize || allActivityElements.size >= maxActivitiesToFetch) break
                pageStart += pageArr.size
            }

            if (allActivityElements.isEmpty()) {
                val prev = sl.db.areaStates().get(SyncArea.ACTIVITIES.name)
                sl.db.areaStates().put(
                    AreaStateRow(
                        SyncArea.ACTIVITIES.name,
                        prev?.cursorMs ?: nowMs,
                        nowMs,
                        nowMs,
                        if (key.isNullOrBlank() && !hasExt) tr("Garmin není připojen", "Garmin is not connected") else null,
                        null
                    )
                )
                return@runCatchingCancellable 0
            }

            val (imported, latestTimestampMs) = syncGarminActivityElements(
                allActivityElements = allActivityElements,
                isInitialSync = isInitialSync,
                // H2-V03: aktivity z doby před přepojením účtu mohou patřit ponechanému předchozímu účtu, ty se nemažou.
                completeWindowFromMs = if (windowComplete) {
                    maxOf(nowMs - GarminActivityReconcile.WINDOW_MS, GarminAccountGuard.of(sl).deleteFloorMs ?: 0L)
                } else null,
                nowMs = nowMs,
                store = roomActivityImportStore(),
                accountId = sl.settings.accountId,
                zoneId = sl.settings.zoneId,
                downloadFit = { actId ->
                    var dl: ByteArray? = null
                    if (authHeader != null && GARMIN_ACTIVITY_ID.matches(actId)) {
                        val downloadReq = okhttp3.Request.Builder()
                            .url("${cfg.baseUrl.trimEnd('/')}/download-service/files/activity/$actId")
                            .header(cfg.authHeader, authHeader)
                            .get()
                            .build()
                        dl = runCatchingCancellable {
                            client.newCall(downloadReq).execute().use { if (it.isSuccessful) it.body.readBytesBounded(GARMIN_FIT_MAX_BYTES) else null }
                        }.getOrNull()
                    }
                    if ((dl == null || dl.isEmpty()) && hasExt) {
                        dl = runCatchingCancellable { sl.garminExt.downloadActivityFit(actId) }.getOrNull()
                    }
                    dl
                },
                fetchDetailsJson = { actId ->
                    if (hasExt) runCatchingCancellable { sl.garminExt.getActivityDetailsJson(actId) }.getOrDefault("") else ""
                },
                sealFit = { hash, fit ->
                    val dir = File(context.noBackupFilesDir, "fit").apply { mkdirs() }
                    File(dir, "$hash.fit.enc").writeBytes(sl.sealedFiles.seal(fit))
                },
                throttleMs = 80L,
                cloudTrim = { actId -> if (hasExt) ActivityEditing.cloudTrim(sl.garminExt.activitySummary(actId)) else null },
            )

            runOnceWithFlag(sl.settings::getRaw, sl.settings::put, MULTISPORT_NET_REPAIR_FLAG) {
                repairLegacyMultisportActivities(
                    store = roomActivityImportStore(),
                    findSealedFitForParent = { parentAct, legPairs -> findSealedFitInDir(parentAct, legPairs) },
                    fetchGarminSummary = fetch@{ actId ->
                        // Audit 2026-12-22 (9, finding 10): the same id check and size bound as the FIT download.
                        if (!GARMIN_ACTIVITY_ID.matches(actId)) return@fetch null
                        val summaryPath = "/activity-service/activity/$actId"
                        val body = runCatchingCancellable {
                            if (authHeader != null) {
                                val req = okhttp3.Request.Builder()
                                    .url("${cfg.baseUrl.trimEnd('/')}$summaryPath")
                                    .header(cfg.authHeader, authHeader)
                                    .get()
                                    .build()
                                client.newCall(req).execute().use { resp ->
                                    if (resp.isSuccessful) resp.body.readStringBounded(GARMIN_SUMMARY_MAX_BYTES) else ""
                                }
                            } else ""
                        }.getOrDefault("").ifBlank {
                            if (hasExt) runCatchingCancellable { sl.garminExt.connectApiJson(summaryPath) }.getOrDefault("") else ""
                        }
                        body.takeIf { it.isNotBlank() }?.let { raw ->
                            runCatchingCancellable { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject }.getOrNull()
                        }
                    },
                    nowMs = nowMs,
                    accountId = sl.settings.accountId,
                    zoneId = sl.settings.zoneId,
                )
            }

            val cursor = latestTimestampMs ?: prevState?.cursorMs ?: nowMs
            sl.db.areaStates().put(AreaStateRow(SyncArea.ACTIVITIES.name, cursor, nowMs, nowMs, null, null))
            imported
        }.getOrElse { e ->
            PLog.e("ImportService", e) { "syncGarminActivities failed" }
            val prev = sl.db.areaStates().get(SyncArea.ACTIVITIES.name)
            sl.db.areaStates().put(
                AreaStateRow(
                    SyncArea.ACTIVITIES.name,
                    prev?.cursorMs,
                    prev?.lastSuccessMs,
                    nowMs,
                    when (e) {
                        is app.pulse4.provider.ProviderError -> e.errorCode
                        is java.io.IOException -> app.pulse4.provider.ProviderError.NETWORK_CODE
                        else -> e.message ?: tr("Chyba synchronizace aktivit", "Activity sync error")
                    },
                    null
                )
            )
            0
        }
    }

    private fun findSealedFitInDir(parentAct: Activity, legPairs: List<Pair<String, Activity>>): FitResult.Ok? {
        val fitDir = File(context.noBackupFilesDir, "fit")
        if (!fitDir.isDirectory) return null
        val files = fitDir.listFiles { f -> f.isFile && f.name.endsWith(".fit.enc") }.orEmpty()
        val firstLeg = legPairs.firstOrNull()?.second
        for (f in files) {
            val ok = runCatchingCancellable {
                val bytes = sl.sealedFiles.open(f.readBytes())
                FitImporter.parse(bytes) as? FitResult.Ok
            }.getOrNull() ?: continue
            if (ok.sessions.size < 2) continue
            val s0 = ok.sessions.first()
            if (kotlin.math.abs(s0.startMs - parentAct.startUtcMs) <= 2_000L &&
                (s0.sport == parentAct.sport || (firstLeg != null && ok.sessions.getOrNull(1)?.sport == firstLeg.sport))
            ) {
                return ok
            }
        }
        return null
    }

    private fun roomActivityImportStore(): ActivityImportStore = RoomActivityStore(sl.db)

    /** Uložené úpravy aktivity pro editor a její detail; `null`, když žádné nejsou. */
    fun activityEdit(id: String): ActivityEdit? = sl.db.activityEdits().get(id)?.let(ActivityEditing::decode)

    fun saveActivityChange(id: String, change: ActivityChange): Boolean = ActivityEditing.save(roomActivityImportStore(), id, change)

    fun trimActivity(id: String, window: app.pulse4.domain.TrimWindow): Boolean = ActivityEditing.trim(roomActivityImportStore(), id, window)

    fun untrimActivity(id: String) = ActivityEditing.untrim(roomActivityImportStore(), id)

    /**
     * Smaže aktivitu z Pulse4 a jen při [inGarmin] i z účtu Garmin (odešle ji [sendActivityEdits]). Do 30 dnů jde vrátit,
     * dokud ji nesmaže i Garmin.
     */
    fun deleteActivity(id: String, inGarmin: Boolean, nowMs: Long): Boolean = DeletedActivities.delete(roomActivityImportStore(), id, inGarmin, nowMs)

    /** Zámek odeslání: aktivita, která se zrovna maže v účtu Garmin, se vrátit nesmí. */
    fun restoreActivity(id: String): Boolean = synchronized(editUploadLock) { DeletedActivities.restore(RoomActivityStore(sl.db, guarded = false), id) }

    fun deletedActivities(nowMs: Long): List<DeletedActivity> {
        dropRawFiles(DeletedActivities.purgeOld(roomActivityImportStore(), nowMs).map { it.activity })
        return DeletedActivities.restorable(roomActivityImportStore())
    }

    /** Smaže i uložený obsah; zbude jen záznam, že se aktivita nemá znovu stáhnout. */
    fun purgeActivity(deleted: DeletedActivity) {
        DeletedActivities.purge(roomActivityImportStore(), deleted.activity.id)
        dropRawFiles(listOf(deleted.activity))
    }

    /** Zapečetěné kopie souborů z hodinek a z účtu patří k aktivitě, takže po konečném smazání nesmí zůstat ani ony. */
    private fun dropRawFiles(gone: List<Activity>) {
        val starts = gone.filter { it.id.startsWith("garmin-") || it.id.startsWith("fit-") }.map { it.startUtcMs }
        if (starts.isEmpty()) return
        for (f in sl.garminDirect.sealedFits()) {
            val parsed = runCatchingCancellable { FitImporter.parse(sl.sealedFiles.open(f.readBytes())) as? FitResult.Ok }.getOrNull()
            val start = parsed?.sessions?.firstOrNull()?.startMs ?: continue
            if (starts.any { kotlin.math.abs(it - start) <= GarminActivityReconcile.TWIN_TOLERANCE_MS }) f.delete()
        }
    }

    /** Zápis do účtu Garmin umí jen přihlášení ke Garmin Connect; osobní API klíč je jen pro čtení. */
    val canWriteToGarmin: Boolean get() = sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null

    /**
     * Odešle čekající úpravy aktivit do účtu Garmin. Volá se hned po uložení v editoru a na začátku každého stažení
     * aktivit, takže se úprava uložená bez signálu dožene sama. `false` = něco se nepodařilo odeslat.
     */
    fun sendActivityEdits(nowMs: Long): Boolean = synchronized(editUploadLock) {
        // Po přepojení na jiný účet se nejdřív rozhodne, co s daty toho předchozího.
        if (!canWriteToGarmin || GarminAccountGuard.of(sl).pending) return@synchronized false
        val store = roomActivityImportStore()
        val deleted = DeletedActivities.restorable(store)
        runCatchingCancellable { ActivityEditUpload(store, sl.garminExt).run(nowMs) }
            // Co právě smazal i Garmin, už vrátit nejde.
            .also {
                val left = DeletedActivities.restorable(store).map { it.activity.id }
                dropRawFiles(deleted.map { it.activity }.filter { it.id !in left })
            }
            .onFailure { PLog.w("ImportService") { "Activity edits stay queued: ${it.javaClass.simpleName}" } }
            .isSuccess
    }

    /** Odeslání na pozadí, které nezávisí na obrazovce, ze které ho uživatel spustil. */
    fun sendActivityEditsSoon(nowMs: Long) {
        CoroutineScope(Dispatchers.IO).launch { sendActivityEdits(nowMs) }
    }

    /** Na vyžádání (lazy) dotáhne FIT nebo GPS křivku pro zadanou aktivitu, pokud ji ještě nemá v lokální DB. */
    fun ensureActivityTrack(actKey: String): Boolean {
        val hasExt = sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null
        return ensureActivityTrackWith(
            actKey = actKey,
            store = roomActivityImportStore(),
            hasSession = hasExt,
            downloadFit = { actId -> sl.garminExt.downloadActivityFit(actId) },
            fetchDetailsJson = { actId -> sl.garminExt.getActivityDetailsJson(actId) },
            nowMs = System.currentTimeMillis(),
            accountId = sl.settings.accountId,
            zoneId = sl.settings.zoneId,
            sealFit = { hash, rawFit ->
                val dir = File(context.noBackupFilesDir, "fit").apply { mkdirs() }
                File(dir, "$hash.fit.enc").writeBytes(sl.sealedFiles.seal(rawFit))
            },
        )
    }

    /** Import FIT (stažený nebo vybraný ručně). Chybný soubor se zachová k diagnostice, ale historii nerozbije. */
    fun importFit(
        bytes: ByteArray,
        nowMs: Long,
        garminObj: kotlinx.serialization.json.JsonObject? = null,
        targetId: String? = null,
        sourceProvider: Provider = Provider.MANUAL,
    ): FitImportResult {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(context.noBackupFilesDir, "fit").apply { mkdirs() }
        // Příloha mimo databázi: autentizované šifrování přes Keystore.
        File(dir, "$hash.fit.enc").writeBytes(sl.sealedFiles.seal(bytes))
        return when (val r = FitImporter.parse(bytes)) {
            is FitResult.Invalid -> FitImportResult.Rejected(r.reason)
            is FitResult.Ok -> importParsedFitSessions(
                parsed = r,
                hash = hash,
                nowMs = nowMs,
                garminObj = garminObj,
                targetId = targetId,
                store = roomActivityImportStore(),
                accountId = sl.settings.accountId,
                zoneId = sl.settings.zoneId,
                sourceProvider = sourceProvider,
            )
        }
    }

    /** Uložené soubory krátkých aktivit bez určeného sportu, mezi kterými může být zdravotní snímek ze starší verze. */
    fun shortFileActivities(): List<File> = sl.db.activities().allSummariesNow()
        .filter { it.id.startsWith("fit-") && it.sport == app.pulse4.domain.Sport.OTHER.name && (it.movingTimeS ?: Double.MAX_VALUE) <= SHORT_ACTIVITY_S }
        .map { File(File(context.noBackupFilesDir, "fit"), "${it.id.removePrefix("fit-")}.fit.enc") }
        .filter { it.isFile }

    /**
     * Má se tento soubor aktivity z hodinek poslat do účtu Garmin? Ne, když ho účet už má (záznam nese jeho číslo) nebo
     * když aktivita v Pulse4 není, protože ji uživatel smazal. Zdravotní snímek mezi aktivitami není, ten se pošle.
     */
    fun missingInGarmin(activityFit: ByteArray): Boolean {
        val health = (app.pulse4.fit.FitHealthImporter.parse(activityFit) as? app.pulse4.fit.FitHealthResult.Ok)?.health
        if (!health?.snapshots.isNullOrEmpty()) return true
        val start = (FitImporter.parse(activityFit) as? FitResult.Ok)?.sessions?.firstOrNull()?.startMs ?: return false
        return GarminActivityReconcile.twin(roomActivityImportStore(), start, excludeId = "")?.id?.startsWith("garmin-") == false
    }

    /** Smaže aktivitu založenou ze souboru s tímto hashem (soubor byl ve skutečnosti zdravotní snímek). */
    fun removeFileActivity(fileHash: String) = roomActivityImportStore().delete("fit-$fileHash")

    /** D-05: starší importy z hodinek uložené jako ruční dostanou zdroj „přímo z hodinek“ (podle hashů uložených kopií). */
    fun relabelWatchImports(fileHashes: Collection<String>): Int =
        GarminActivityReconcile.relabelWatchImports(roomActivityImportStore(), fileHashes)

    /** Jednou po aktualizaci doplní druh aktivitám z hodinek, viz [ActivityKindRepair]. */
    fun nameFileActivitiesOnce(): Boolean = runOnceWithFlag(sl.settings::getRaw, sl.settings::put, ActivityKindRepair.FLAG) {
        val files = File(context.noBackupFilesDir, "fit")
        ActivityKindRepair.run(roomActivityImportStore(), sl.db.activities().allSummariesNow().filter { it.garminType == null }.map { it.id }) { hash ->
            File(files, "$hash.fit.enc").takeIf { it.isFile }?.let { FitImporter.parseSessionIndex(sl.sealedFiles.open(it.readBytes())) }.orEmpty()
        }
    }

    /** Doplní normalizované sloupce souhrnu (title, distance, time, calories atd.) u starších záznamů bez nutnosti číst JSON v seznamu. */
    fun backfillActivitySummaries(): Int {
        var updated = 0
        var iterations = 0
        while (iterations < 100) {
            iterations++
            val batch = sl.db.activities().unbackfilled(100)
            if (batch.isEmpty()) break
            sl.db.runInTransaction {
                for (item in batch) {
                    val a = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), item.json) }.getOrNull()
                    if (a != null) {
                        sl.db.activities().updateSummary(
                            id = item.id,
                            title = a.shownTitle,
                            distanceM = a.distanceM,
                            movingTimeS = a.movingTimeS?.takeIf { it > 0.0 } ?: a.totalTimeS,
                            ascentM = a.ascentM,
                            avgHeartRate = a.avgHeartRate,
                            maxHeartRate = a.maxHeartRate,
                            caloriesKcal = a.caloriesKcal,
                            aerobicTe = a.aerobicTrainingEffect,
                            anaerobicTe = a.anaerobicTrainingEffect,
                            trainingLoad = a.trainingLoad,
                            avgPowerW = a.avgPowerW,
                            avgCadence = a.avgCadence,
                            zoneId = a.zoneId,
                            durationS = a.durationS,
                            garminType = a.garminType,
                        )
                        updated++
                    } else {
                        sl.db.activities().markBackfillFailed(item.id)
                    }
                }
            }
        }
        return updated
    }
}

sealed interface FitImportResult {
    data class Imported(val activityId: String) : FitImportResult
    data class Rejected(val reason: String) : FitImportResult
}

internal interface PulseDataAccess {
    fun observations(): ObservationDao
    fun activities(): ActivityDao
    fun areaStates(): AreaStateDao
    fun grants(): GrantDao
    fun outbox(): OutboxDao
    fun inbox(): InboxDao
    fun familyLinks(): FamilyLinkDao
    fun pendingRequests(): PendingRequestDao
    fun contacts(): ContactDao
    fun guardianConsents(): GuardianConsentDao
    fun deliveredKeys(): app.pulse4.android.data.DeliveredKeyDao
    /** Evidence změn sdílených dat a dotazy plánovače. */
    fun shareChanges(): app.pulse4.android.data.ShareChangeLog
    fun sharePlan(): app.pulse4.android.data.SharePlanDao

    /** Tréninkové plány vlastníka pro kopie u diváků a odpovědi na návrhy (A-02). */
    fun planStore(): app.pulse4.training.PlanStore

    /** Tabulky plánů a návrhů pro úklid po odebraném kontaktu. */
    fun plans(): app.pulse4.android.data.PlanDao

    /** ID měření, která uživatel vyřadil („Cizí“). */
    fun excludedIds(): Set<String>

    /** Several writes that must commit together. */
    fun <T> inTransaction(block: () -> T): T
}

internal class RoomPulseDataAccess(private val db: AppDatabase) : PulseDataAccess {
    override fun contacts() = db.contacts()
    override fun guardianConsents() = db.guardianConsents()
    override fun <T> inTransaction(block: () -> T): T = db.runInTransaction(java.util.concurrent.Callable { block() })

    override fun observations() = db.observations()
    override fun activities() = db.activities()
    override fun areaStates() = db.areaStates()
    override fun grants() = db.grants()
    override fun outbox() = db.outbox()
    override fun inbox() = db.inbox()
    override fun familyLinks() = db.familyLinks()
    override fun pendingRequests() = db.pendingRequests()
    override fun deliveredKeys() = db.deliveredKeys()
    private val shareChangeLog = app.pulse4.android.data.ShareChangeLog(db)
    override fun shareChanges() = shareChangeLog
    override fun sharePlan() = db.sharePlan()
    override fun planStore() = app.pulse4.android.data.RoomPlanStore(db)
    override fun plans() = db.plans()
    override fun excludedIds(): Set<String> = db.exclusions().allIds().toHashSet()
}

internal interface ShareSettingsAccess {
    val zoneId: String
    val privacyZones: List<app.pulse4.sharing.PrivacyZone>
    val acceptWeightFromParent: Boolean
    val childRecipientIdentity: String
    /** Live age state; fakes without a settings backend may keep the empty default. */
    val ageStateFlow: kotlinx.coroutines.flow.Flow<app.pulse4.sharing.AgeState> get() = kotlinx.coroutines.flow.emptyFlow()
    fun getRaw(key: String): String?
    fun put(key: String, value: String)
}

internal class RealShareSettingsAccess(private val s: Settings) : ShareSettingsAccess {
    override val zoneId: String get() = s.zoneId
    override val privacyZones: List<app.pulse4.sharing.PrivacyZone> get() = s.privacyZones
    override val ageStateFlow: kotlinx.coroutines.flow.Flow<app.pulse4.sharing.AgeState> get() = s.ageStateFlow
    override val acceptWeightFromParent: Boolean get() = s.acceptWeightFromParent
    override val childRecipientIdentity: String get() = s.childRecipientIdentity
    override fun getRaw(key: String) = s.getRaw(key)
    override fun put(key: String, value: String) = s.put(key, value)
}

/**
 * The circle a handover message carries, as it is checked against [stored] and kept; `null` when it cannot be read.
 * - Review B-03: a removal or demotion this device knows of is kept, whatever the sender knew.
 * - Ninth audit (4): a handover message says nothing about a succession claim; this device keeps its own.
 * - Tenth audit (5): its history passes the same check as in a membership update (it used to pass none here), and
 *   where this device knows the circle the message adds nothing to the history but the step the device counts
 *   itself ([app.pulse4.sharing.CircleHistory.carryKnown]): the message is compared without its history, so its
 *   sender, who may be no admin yet, could write any count next to any name.
 */
private fun handoverCopy(payload: String, stored: Group?, author: String): Group? =
    runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), payload) }.getOrNull()
        ?.takeIf { app.pulse4.sharing.CircleHistory.wellFormed(it) }
        ?.let {
            app.pulse4.sharing.CircleSuccessionCheck.wholeCopy(
                app.pulse4.sharing.CircleHistory.carryKnown(app.pulse4.sharing.CircleMerge.carryInvited(it, stored), stored), stored,
                // Tenth audit (6, 7): an admin that offers the circle, or the member that takes it, is there: a claim
                // that is open on this device is over.
                keptBy = author.takeIf { a -> stored != null && (CircleAdminPolicy.hasAuthority(stored, a) || CircleAdminPolicy.hasAuthority(it, a)) },
            )
        }

internal fun buildAdminHandoverHandlers(
    data: PulseDataAccess,
    shareService: ShareService,
): Map<String, KindHandler> = mapOf(
    Kinds.ADMIN_HANDOVER_REQUEST to KindHandler { env, payload, rawStore, nowMs ->
        // Review B-01: on a non-ADULT device the request is checked against the newest authentic copy.
        val store = shareService.consent.circles.capture(rawStore, env.objectId, env.author, env.recipient, payload)
        val g = handoverCopy(payload, store.group(env.objectId), env.author)
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val handover = g.pendingAdminHandover
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        // Audit H-2: striktní validace obálky a předání správy kruhu.
        if (g.id.isBlank() || g.id != env.objectId || g.version <= 0L || g.version >= Long.MAX_VALUE ||
            g.dissolved || g.effectiveAdmins.isEmpty() ||
            handover.initiatedBy != env.author ||
            handover.targetMemberId !in g.members ||
            handover.expiresAtMs <= handover.initiatedAtMs
        ) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val existing = store.group(g.id)
        if (existing != null) {
            // Audit 2026-12: only a current member-admin may start a handover, and the request may change nothing
            // but the handover itself (no smuggled member/admin/name changes).
            if (!CircleAdminPolicy.hasAuthority(existing, env.author)) {
                return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            }
            if (g.version <= existing.version) return@KindHandler HandlerResult.Stale
            // Audit 2026-12 (2): a handover request is exactly one step on the stored copy (no version jump that
            // would make a pending removal of the initiator stale).
            if (g.version != existing.version + 1 ||
                !app.pulse4.sharing.CircleHistory.sameExceptHistory(g, existing.copy(pendingAdminHandover = g.pendingAdminHandover, version = g.version))
            ) {
                return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            }
        } else if (app.pulse4.sync.BuiltInHandlers.admission(env, g, payload, store) != app.pulse4.sharing.CircleAdmission.VERIFIED) {
            // Sixth audit (30): a handover message never brings a circle the device does not know on the sender's
            // word alone. It passes the same check as the first copy in a membership update, and only a proven
            // one is taken; an unproven circle has to be offered by a membership update, which the user confirms.
            return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        // Audit H-2: stejná ne-ADULT brána jako u MEMBERSHIP_UPDATE.
        if (!shareService.consent.circles.accept(env.recipient, env.author, g, true, rawStore, nowMs, capture = store)) {
            return@KindHandler HandlerResult.Applied
        }
        if (handover.targetMemberId == env.recipient) {
            data.pendingRequests().upsert(
                PendingRequestRow(
                    id = "handover-${g.id}",
                    kind = "ADMIN_HANDOVER_REQUEST",
                    fromId = handover.initiatedBy,
                    toId = handover.targetMemberId,
                    status = "PENDING",
                    createdAtMs = nowMs,
                    json = payload,
                )
            )
        }
        HandlerResult.Applied
    },
    Kinds.ADMIN_HANDOVER_ACCEPT to KindHandler { env, payload, rawStore, nowMs ->
        val store = shareService.consent.circles.capture(rawStore, env.objectId, env.author, env.recipient, payload)
        val g = handoverCopy(payload, store.group(env.objectId), env.author)
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        if (g.id.isBlank() || g.id != env.objectId || g.version <= 0L || g.version >= Long.MAX_VALUE) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (!g.dissolved && g.effectiveAdmins.isEmpty()) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val existing = store.group(g.id)
        if (existing != null) {
            // Audit 2026-12 (2): a handover result is exactly one step on the stored copy (no version jump).
            if (g.version > existing.version && g.version != existing.version + 1) {
                return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            }
            if (CircleAdminPolicy.hasAuthority(existing, env.author)) {
                if (g.version <= existing.version) return@KindHandler HandlerResult.Stale
                // An admin-side ACCEPT may only record the handover result (Audit 2026-12).
                val handover = existing.pendingAdminHandover
                    ?: return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                val keep = CircleAdminPolicy.acceptHandover(existing, handover.targetMemberId, nowMs, removeInitiator = false)
                val remove = CircleAdminPolicy.acceptHandover(existing, handover.targetMemberId, nowMs, removeInitiator = true)
                val sameAs = { expected: Group? -> expected != null && app.pulse4.sharing.CircleHistory.sameExceptHistory(g, expected.copy(version = g.version)) }
                if (!sameAs(keep) && !sameAs(remove)) {
                    return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                }
            } else {
                val handover = existing.pendingAdminHandover
                val validHandover = handover != null &&
                    handover.targetMemberId == env.author &&
                    nowMs <= handover.expiresAtMs &&
                    handover.initiatedBy in existing.effectiveAdmins &&
                    env.author in existing.members
                if (!validHandover) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                if (g.version <= existing.version) return@KindHandler HandlerResult.Stale
                val expectedKeep = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = false)
                val expectedRemove = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = true)
                val matchesKeep = expectedKeep != null && app.pulse4.sharing.CircleHistory.sameExceptHistory(g, expectedKeep.copy(version = g.version))
                val matchesRemove = expectedRemove != null && app.pulse4.sharing.CircleHistory.sameExceptHistory(g, expectedRemove.copy(version = g.version))
                if (!matchesKeep && !matchesRemove) {
                    return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                }
            }
        } else if (app.pulse4.sync.BuiltInHandlers.admission(env, g, payload, store) != app.pulse4.sharing.CircleAdmission.VERIFIED) {
            // Sixth audit (30): as in the request above, the result of a handover never brings an unknown circle.
            return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        // Audit H-2: stejná ne-ADULT brána jako u MEMBERSHIP_UPDATE.
        if (!shareService.consent.circles.accept(env.recipient, env.author, g, true, rawStore, nowMs, capture = store)) {
            return@KindHandler HandlerResult.Applied
        }
        data.pendingRequests().get("handover-${g.id}")?.let { req ->
            data.pendingRequests().upsert(req.copy(status = "ACCEPTED", json = payload))
        }
        HandlerResult.Applied
    },
)

internal fun buildFamilyAndWeightHandlers(
    data: PulseDataAccess,
    settings: ShareSettingsAccess,
    onSnapshotRequest: ((childId: String, nowMs: Long) -> Unit)? = null,
): Map<String, KindHandler> = mapOf(
    WithingsService.FAMILY_WEIGHT_PUSH_KIND to KindHandler { env, payload, store, nowMs ->
        FamilyWeightReceiver.apply(data, settings, env, payload, store, nowMs)
    },
    Kinds.SNAPSHOT_REQUEST to KindHandler { env, _, _, nowMs ->
        if (env.objectType != "own_weight") {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        // R4-6: snapshot obsloužíme jen aktuálně nastavenému dítěti – data (Withings profil, cache) jsou vázaná na něj;
        // jiné (i VERIFIED) dítě by jinak dostalo váhy sourozence.
        val configuredChild = settings.childRecipientIdentity
        if (configuredChild.isBlank() || configuredChild != env.author) {
            return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        // Audit 2026-12 (8): the child binding alone is not enough; the family link must still be VERIFIED.
        val linked = data.familyLinks().allNow().any { row ->
            row.status == FamilyLinkStatus.VERIFIED.name && row.childId == env.author && row.parentId == env.recipient
        }
        if (!linked) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        for (sent in data.inbox().allSentNow()) {
            if (sent.recipient == env.author && sent.objectKey.startsWith("own_weight/") && sent.contentHash.isNotEmpty()) {
                data.inbox().putSent(sent.copy(contentHash = ""))
            }
        }
        onSnapshotRequest?.invoke(env.author, nowMs)
        HandlerResult.Applied
    },
)

internal fun parseGrantRefs(rawGrantId: String?): List<String> =
    rawGrantId?.split(',')?.filter { it.isNotBlank() }.orEmpty()

/** Tvorba projekcí, zařazení do outboxu a odvolání sdílení. Filtrace probíhá před šifrováním a odesláním. */
class ShareService internal constructor(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    private val outbox: OutboxManager,
    private val sentLedger: app.pulse4.sync.SentLedger,
    private val recordSent: (recipient: String, objectKey: String, version: Long, hash: String) -> Unit,
    private val selfIdProvider: () -> String,
    private val runMigrations: () -> Unit = {},
    private val onScheduleShare: () -> Unit = {},
    private val onUrgentShare: () -> Unit = onScheduleShare,
    /** Detached Ed25519 signature with the own identity key (guardian decisions / revocations / releases). */
    private val signDetached: (ByteArray) -> ByteArray = { error("No signing key available") },
    private val onCancelDepositCache: (eventId: String, recipient: String) -> Unit = { _, _ -> },
    private val onRemoveContact: (identity: String) -> Unit = {},
    /** Zahodí klíč odebraného kontaktu v transportu; volá se až po doručení úklidových zpráv ([ContactRemovalCleanup]). */
    private val onDropContactKey: (identity: String) -> Unit = {},
    /**
     * Review B-V05 + audit 2026-12 (8): the last verified link in which this device is the parent of [childId] ended
     * (here or by the other side); the child's Withings binding is dropped.
     */
    private val onChildLinkEnded: (childId: String) -> Unit = {},
    /**
     * Vlastníkův pohled na váhu a složení těla (aktivní profil, ochranný filtr, vyřazená a nerozhodnutá vážení)
     * pro dny `from..to`: sdílí se jen to, co vlastník vidí ve svých grafech.
     */
    private val ownerBodyView: (
        observations: List<app.pulse4.domain.MetricObservation>,
        from: String,
        to: String,
    ) -> List<app.pulse4.domain.MetricObservation> = { o, _, _ -> o },
    /** Otisk nastavení, ze kterých [ownerBodyView] vychází; po jeho změně plánovač porovná všechny dny znovu. */
    private val ownerBodyViewVersion: () -> String = { "" },
    /** Review I-01 / B-05: změny identity a nástupnictví zástupce, které čekají na čas nebo na běžící most. */
    private val identityMaintenance: (self: String, nowMs: Long) -> Unit = { _, _ -> },
    /** Review G-01: identita je předaná jinému telefonu nebo čeká na převzetí; nic se neplánuje ani neodesílá. */
    private val identitySuspended: () -> Boolean = { false },
    /** Sixth audit (2): this device's public key (Base64, 64 bytes); it goes with what the device signs about its circles. */
    private val ownPublicKey: () -> String? = { null },
    /** H2-03 × A-02: návrhy změn plánu mohly přibýt nebo být vyřízeny; oznámení o žádostech se srovnají se stavem. */
    private val onPlanRequestsChanged: () -> Unit = {},
) {
    constructor(sl: ServiceLocator) : this(
        data = RoomPulseDataAccess(sl.db),
        settings = RealShareSettingsAccess(sl.settings),
        outbox = sl.outbox,
        sentLedger = sl.sentLedger,
        recordSent = { r, k, v, h -> sl.sentLedger.record(r, k, v, h) },
        selfIdProvider = {
            if (!sl.isMigrationsCompleted()) {
                runBlocking { sl.awaitMigrations() }
            }
            sl.bridge.ensureStarted().deliveryHash
        },
        runMigrations = {
            if (!sl.isMigrationsCompleted()) {
                runBlocking { sl.awaitMigrations() }
            }
        },
        onScheduleShare = {
            if (sl.settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) {
                app.pulse4.android.work.Scheduler.shareNow(sl.context)
            }
        },
        onUrgentShare = {
            if (sl.settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) {
                app.pulse4.android.work.Scheduler.shareNow(sl.context)
                sl.triggerImmediatePump()
            }
        },
        signDetached = { sl.bridge.signDetached(it) },
        onCancelDepositCache = { evId, r -> runCatchingCancellable { sl.bridge.purgeDepositCache(evId, r) } },
        onRemoveContact = { id ->
            runCatchingCancellable { sl.withings.removeChild(id) }
            // H2-01: co odebraný kontakt posílá dál, už není „neznámý odesílatel“, a jeho znalost párovacího kódu končí.
            runCatchingCancellable { sl.contactPairing.onContactRemoved(id) }
        },
        onDropContactKey = { id -> runCatchingCancellable { sl.bridge.removeContact(id) } },
        onChildLinkEnded = { id -> runCatchingCancellable { sl.withings.removeChild(id) } },
        ownerBodyView = { o, from, to -> sl.bodyComposition.forSharing(o, from, to) },
        ownerBodyViewVersion = { sl.bodyComposition.sharingViewSignature() },
        identityMaintenance = { self, nowMs -> sl.identity.maintenance(self, nowMs) },
        identitySuspended = { IdentityTransfer.suspended(sl.settings::getRaw) },
        ownPublicKey = { runCatchingCancellable { sl.bridge.ensureStarted().publicKeyB64 }.getOrNull() },
        onPlanRequestsChanged = { sl.requestNotifier.reconcileSoon() },
    )

    fun scheduleShare() = onScheduleShare()

    /** Okamžité doručení zpráv rodičovského souhlasu a rodinných vazeb (pump + fallback přes WorkManager). */
    fun scheduleUrgentShare() = onUrgentShare()

    private val json = Wire.json
    private val planLock = Any()

    /** The only writer of the local age state. */
    val ageProfile = AgeProfileManager(settings::getRaw, settings::put)

    /** Sixth audit (2): the signed admin histories of the circles; a first copy of a circle is checked against one. */
    internal val charters = CircleCharterBook(data, settings, ownPublicKey, signDetached)

    internal val consent = GuardianConsentService(
        data = data,
        age = ageProfile,
        outbox = outbox,
        selfIdProvider = selfIdProvider,
        sign = signDetached,
        revokeGrantHook = { grantId, nowMs, reason -> deferRevoke(grantId, nowMs, reason) },
        onGroupReplaced = { previous, updated, nowMs ->
            pruneAfterReceivedGroupChange(previous, updated, nowMs)
            resendToReturnedMembers(previous, updated)
            guardianNotices.onCircleChanged(selfIdProvider(), previous, updated, nowMs)
        },
        onGrantReplaced = { grantId, contentChanged -> markGrantNarrowed(grantId, contentChanged) },
        broadcastMembership = { group, nowMs, extra, self -> broadcastMembershipUpdate(group, nowMs, extra, selfOverride = self) },
        applyOwnCircleChange = { change, nowMs -> applyApprovedCircleChange(change, nowMs) },
        onChildLinkEnded = onChildLinkEnded,
        // Audit 10 (24): only a key and an id that keep their standing; an in-person replacement keeps neither.
        retiredKey = { id -> app.pulse4.android.data.IdentityAliasStore.load(settings::getRaw).standingKey(id) },
        currentIdentity = { id -> app.pulse4.android.data.IdentityAliasStore.load(settings::getRaw).standing(id) },
        replacedWithoutStanding = { id ->
            app.pulse4.android.data.IdentityAliasStore.load(settings::getRaw).aliasOf(id)
                ?.let { !app.pulse4.sharing.IdentityRotationPolicy.keepsStanding(it.kind) } == true
        },
        waitingSuccessor = { id -> FamilyContinuityService.isWaitingSuccessor(settings::getRaw, id) },
        circleCharters = charters,
    )

    fun grants(): List<ShareGrant> = data.grants().allNow().map { json.decodeFromString(ShareGrant.serializer(), it.json) }
    fun groups(): Map<String, Group> = data.grants().groupsNow().associate { it.id to json.decodeFromString(Group.serializer(), it.json) }
    fun familyLinks(): List<FamilyLink> = data.familyLinks().allNow().map { json.decodeFromString(FamilyLink.serializer(), it.json) }
    fun pendingRequests(): List<PendingRequestRow> = data.pendingRequests().pendingNow()

    private fun saveGrantDirect(g: ShareGrant) {
        val previous = data.grants().get(g.id)?.let {
            runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull()
        }
        data.grants().upsert(GrantRow(g.id, !g.active, json.encodeToString(ShareGrant.serializer(), g)))
        // Audit 2026-12 (2): a direct change (narrowing, member removal, contact delete, revoke) makes any pending
        // guardian request for this grant outdated; a late approval must not write the old proposal over it.
        if (previous != null && (previous.terms() != g.terms() || previous.active != g.active || previous.groupId != g.groupId)) {
            consent.onGrantChangedDirectly(g)
        }
        // Audit 2026-12 (7): an active grant rewritten in place (same id, other terms) gets the cleanup of a revoke for
        // what the new terms no longer cover. Deferred like [deferRevoke]: this may run inside a receive transaction.
        if (previous != null && previous.active && g.active && (previous.terms() != g.terms() || previous.groupId != g.groupId)) {
            markGrantNarrowed(g.id, contentChanged = previous.fields != g.fields || previous.sources != g.sources)
        }
    }

    /** Stores a circle this device changed, together with the change itself (review B-03, [CircleConsentGate.saveLocal]). */
    fun saveGroup(g: Group) = consent.circles.saveLocal(selfIdProvider(), g)

    /**
     * Sixth audit (2): a new circle of this user with [members]. Its id is bound to this device's identity, so
     * nobody else can pass off a circle of its own under that id; save and send it with [saveAndBroadcastGroup].
     */
    fun newCircle(name: String, members: Set<String>): Group = charters.newCircle(selfIdProvider(), name, members)

    /** Sixth audit (2): invitations to circles that wait for this user's word ([CircleInvitations]). */
    fun circleInvitations(): List<CircleInvitation> = consent.circles.invitations.pending(selfIdProvider())

    /** The user joins the circle of the invitation [id]; a version of the circle the phone kept before is replaced. */
    fun acceptCircleInvitation(id: String, nowMs: Long = System.currentTimeMillis()): Result<Group> = synchronized(planLock) {
        val self = selfIdProvider()
        data.inTransaction {
            val vouched = consent.circles.invitations.vouchedKeys(id)
            consent.circles.invitations.accept(self, id, nowMs).onSuccess { g ->
                // Review H2-V01: the member keys the inviting admin passed on with the circle.
                vouched?.let { (from, keys) -> circleKeys.importKeys(self, from, g, keys, nowMs) }
            }
        }.also { if (it.isSuccess) scheduleShare() }
    }

    /** The user does not join; the inviting admins are told. */
    fun declineCircleInvitation(id: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        consent.circles.invitations.decline(selfIdProvider(), id, nowMs).also { if (it) scheduleShare() }

    internal fun isGrantNarrowing(existingGrants: List<ShareGrant>, candidate: ShareGrant): Boolean =
        app.pulse4.sharing.GuardianConsentPolicy.isGrantNarrowing(existingGrants, candidate)

    /**
     * Saves a grant honoring the age/consent rules. ADULT, an approved (covered) grant and any narrowing are saved
     * immediately; for a non-ADULT a widening is NOT saved: a PENDING guardian request is created (or kept) and
     * the result fails with [ConsentPendingException]. UNKNOWN age fails with [AgeNotConfirmedException].
     */
    fun saveGrantWithPolicy(grant: ShareGrant): Result<ShareGrant> {
        if (!grant.active) {
            saveGrantDirect(grant)
            return Result.success(grant)
        }
        val self = selfIdProvider()
        val now = System.currentTimeMillis()
        val existingSame = data.grants().get(grant.id)?.let {
            runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull()
        }
        if (activatable(self, grant, now) ||
            (existingSame != null && existingSame.active && isGrantNarrowing(listOf(existingSame), grant))
        ) {
            saveGrantDirect(grant)
            drainPendingRevokes(now)
            return Result.success(grant)
        }
        return failWithConsent(grant, now)
    }

    /**
     * May [grant] be written as active right away? ADULT: yes. MINOR: only when already covered by a verified
     * guardian approval. UNKNOWN: never (grandfathered grants stay as they are; only narrowing may rewrite them).
     */
    private fun activatable(self: String, grant: ShareGrant, now: Long): Boolean = when (ageProfile.state) {
        AgeState.ADULT -> grant.active && grant.ownerId == self
        AgeState.MINOR -> consent.canActivate(self, grant, now)
        AgeState.UNKNOWN -> false
    }

    private fun <T> failWithConsent(grant: ShareGrant, now: Long): Result<T> =
        consent.requestGuardianConsent(grant, now).fold(
            onSuccess = { Result.failure(ConsentPendingException(it)) },
            onFailure = { Result.failure(it) },
        )

    /**
     * N-2 & RE-7: the global profile first validates and saves the new grant, only then revokes the old direct
     * grants. A widening for a non-ADULT revokes nothing and creates/keeps a PENDING guardian request (failure
     * [ConsentPendingException]); narrowing passes (for non-ADULT it reuses the id of the covering old grant so the
     * existing approval keeps applying).
     */
    fun saveGlobalDirectProfile(
        newGrant: ShareGrant?,
        existingDirectGrants: List<ShareGrant>,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<ShareGrant?> {
        if (newGrant == null) {
            existingDirectGrants.forEach { old -> revoke(old.id, nowMs) }
            return Result.success(null)
        }
        val self = selfIdProvider()
        var toSave = newGrant
        val narrowing = isGrantNarrowing(existingDirectGrants, newGrant)
        if (narrowing && ageProfile.state != AgeState.ADULT) {
            val survivor = existingDirectGrants.filter { it.active }.sortedBy { it.id }
                .firstOrNull { GuardianConsentPolicy.covers(it.terms(), newGrant.terms()) && it.groupId == newGrant.groupId }
            if (survivor != null) {
                toSave = newGrant.copy(id = survivor.id, createdAtMs = survivor.createdAtMs)
            } else if (ageProfile.state == AgeState.UNKNOWN) {
                ageProfile.setGrandfatheredGrantIds(ageProfile.grandfatheredGrantIds() + newGrant.id)
            }
        }
        if (!(activatable(self, toSave, nowMs) || narrowing)) {
            return requestProfileChange(newGrant, existingDirectGrants.filter { it.active && it.groupId == newGrant.groupId }, nowMs)
        }
        saveGrantDirect(toSave)
        existingDirectGrants.forEach { old ->
            if (old.id != toSave.id) {
                revoke(old.id, nowMs)
            }
        }
        planAndEnqueue(nowMs)
        return Result.success(toSave)
    }

    /**
     * Review B-V02: a minor's profile edit that needs the guardian. The edit used to become a request for a brand-new
     * grant: the old grant stayed active after the approval (a category switched off kept flowing and the editor
     * locked on two grants), and the guardian saw a first share, not a change. Now the edit is split: what it takes
     * away is saved at once under the surviving grant id, and the rest is asked for as the next version of that same
     * grant. Other old grants the new profile replaces are narrowed now and revoked when the approval arrives.
     */
    private fun requestProfileChange(newGrant: ShareGrant, old: List<ShareGrant>, nowMs: Long): Result<ShareGrant?> {
        val kept = old.sortedBy { it.id }.mapNotNull { g -> GuardianConsentPolicy.commonPart(g, newGrant)?.let { g to it } }
        // nothing in common with an old grant: that sharing ends now
        old.filter { g -> kept.none { it.first.id == g.id } }.forEach { revoke(it.id, nowMs) }
        kept.filter { (g, common) -> common != g }.forEach { (_, common) -> saveGrantDirect(common) }
        val survivor = kept.firstOrNull()?.first ?: return failWithConsent<ShareGrant?>(newGrant, nowMs)
        val proposal = newGrant.copy(id = survivor.id, createdAtMs = survivor.createdAtMs)
        return failWithConsent<ShareGrant?>(proposal, nowMs).also { res ->
            (res.exceptionOrNull() as? ConsentPendingException)?.let { pending ->
                consent.replaceOnApproval(pending.request.requestId, kept.drop(1).map { it.first.id })
            }
        }
    }

    /** Dítě po zapnutí příjmu váhy od rodiče požádá ověřené rodiče o znovuposlání 30denního okna (RE-5). */
    fun sendFamilyWeightResyncRequests(nowMs: Long = System.currentTimeMillis()): Int {
        val self = selfIdProvider()
        val verifiedParents = familyLinks()
            .filter { it.status == FamilyLinkStatus.VERIFIED && it.childId == self }
            .map { it.parentId }
            .distinct()
        if (verifiedParents.isEmpty()) return 0
        val builder = MessageBuilder(self)
        var queued = 0
        for (parentId in verifiedParents) {
            val msg = builder.build(
                recipient = parentId,
                kind = Kinds.SNAPSHOT_REQUEST,
                objectType = "own_weight",
                objectId = "family_weight",
                objectVersion = nowMs,
                payload = "{}",
                nowMs = nowMs,
            )
            val e = msg.envelope
            val item = OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs)
            if (outbox.enqueue(item) is EnqueueResult.Queued) queued++
        }
        if (queued > 0) scheduleShare()
        return queued
    }

    /** Parent-initiated link request (parent -> child); the child's acceptance ratchets the child to MINOR. */
    fun sendFamilyLinkRequest(
        childId: String,
        childAgeProfile: AgeProfile = AgeProfile.MINOR,
        nowMs: Long = System.currentTimeMillis(),
    ): FamilyLink = synchronized(planLock) {
        check(!consent.isUnchecked(childId)) { UNCHECKED_CONTACT }
        val self = selfIdProvider()
        // H2-12: dvojí klepnutí ani pozdější „Odeslat žádost“ nezakládá další vazbu; vlastní čekající žádost jde znovu.
        FamilyLinkPolicy.openLinkBetween(familyLinks(), self, childId)?.let { open ->
            if (open.status == FamilyLinkStatus.PENDING && open.initiator == self) resendFamilyLinkRequest(self, open, nowMs)
            return@synchronized open
        }
        val link = FamilyLinkPolicy.createRequest(
            id = java.util.UUID.randomUUID().toString(),
            parentId = self,
            childId = childId,
            childAgeProfile = childAgeProfile,
            nowMs = nowMs,
        )
        val linkJson = json.encodeToString(FamilyLink.serializer(), link)
        data.familyLinks().upsert(FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, linkJson))
        consent.emitFamilyLinkRequest(self, link, nowMs)
        link
    }.also { scheduleUrgentShare() }

    /**
     * „Odeslat znovu“ u vlastní čekající žádosti (H2-12). Dokud zpráva s žádostí čeká v telefonu nebo je na cestě
     * (i uložená na uzlu), další kopie nevzniká: dřív každé klepnutí přidalo do fronty tutéž zprávu znovu a příjemci
     * odešly všechny. Čekající zpráva se jen zkusí odeslat hned. Nová zpráva (se stejným ID vazby) vzniká, až když
     * žádná otevřená není: žádost byla doručena a dítě neodpovědělo, nebo její doručení selhalo či vypršelo.
     */
    private fun resendFamilyLinkRequest(self: String, link: FamilyLink, nowMs: Long) {
        val recipient = if (self == link.parentId) link.childId else link.parentId
        val waiting = outbox.inFlight().any {
            it.kind == Kinds.FAMILY_LINK_REQUEST && it.recipient == recipient && it.state in app.pulse4.sync.OPEN_STATES &&
                it.objectKey == "family_link/${link.id}"
        }
        if (waiting) outbox.resumeRecipient(recipient, nowMs, resendInFlight = true) else consent.emitFamilyLinkRequest(self, link, nowMs)
    }

    /**
     * Child-initiated link request (child -> parent) used by the onboarding of a MINOR account and to add another
     * guardian. Requires the MINOR age state. When the child already has a verified guardian a `GUARDIAN_ADD`
     * request is sent to the existing guardians as well; the link becomes VERIFIED only after both the parent
     * accepted and (for a further guardian) an existing guardian approved.
     */
    fun sendChildFamilyLinkRequest(
        parentContact: ContactRow,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<FamilyLink> = consent.sendChildFamilyLinkRequest(parentContact, nowMs).also {
        if (it.isSuccess) scheduleUrgentShare()
    }

    /** Accept / reject a pending incoming link request (either direction). Returns the stored link or `null`. */
    fun respondFamilyLink(
        linkId: String,
        accept: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FamilyLink? = consent.respondFamilyLink(linkId, accept, nowMs).also { if (it != null) scheduleUrgentShare() }

    /** Either party removes a link (also cancels a pending request). Consent fallout is applied locally. */
    fun revokeFamilyLink(linkId: String, nowMs: Long = System.currentTimeMillis()): Result<FamilyLink> =
        synchronized(planLock) { consent.revokeFamilyLink(linkId, nowMs) }.also { if (it.isSuccess) scheduleUrgentShare() }

    // ---- guardian consent API (UI) ----

    /** Local age state; changed only through [declareAge] / link acceptance / a signed release. */
    fun ageState(): AgeState = ageProfile.state

    /** User declaration (first-run choice, ADULT -> MINOR, undo of a self-declared MINOR before any verified link). */
    fun declareAge(target: AgeState, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ok = ageProfile.declare(target, nowMs) != null
        // Undoing a wrong "child" choice must not leave a request behind that could later re-lock the adult.
        if (ok && target == AgeState.ADULT) cancelOwnPendingChildLinks(nowMs)
        return ok
    }

    private fun cancelOwnPendingChildLinks(nowMs: Long) {
        val pending = familyLinks().filter { it.status == FamilyLinkStatus.PENDING }
        if (pending.isEmpty()) return
        val self = selfIdProvider()
        pending.filter { it.childId == self && it.initiator == self }.forEach { revokeFamilyLink(it.id, nowMs) }
    }

    val onboardingState: Flow<OnboardingState>
        get() = combine(settings.ageStateFlow, data.familyLinks().all(), data.guardianConsents().all()) { _, _, _ -> }
            .map { consent.onboardingState(selfIdProvider()) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    fun onboardingStateNow(): OnboardingState = consent.onboardingState(selfIdProvider())

    /**
     * MINOR without a verified guardian: the UI is gated and no provider (Garmin / Withings) work may run.
     * Fail-closed: when the age state cannot be read, nothing runs this time (callers used to treat the error as "not gated").
     */
    fun isAppGatedForGuardian(): Boolean = runCatchingCancellable { onboardingStateNow() == OnboardingState.MINOR_WAITING_FOR_GUARDIAN }
        .onFailure { e -> PLog.w("AgeGate", e) { "Age state unreadable; background work treated as gated" } }
        .getOrDefault(true)

    /** Child: sends the still PENDING link request again (a fresh message; the parent ignores duplicates). */
    fun resendFamilyLinkRequest(linkId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val self = selfIdProvider()
        val link = familyLinks().firstOrNull { it.id == linkId } ?: return false
        if (link.status != FamilyLinkStatus.PENDING || link.initiator != self) return false
        consent.emitFamilyLinkRequest(self, link, nowMs)
        scheduleUrgentShare()
        return true
    }

    /**
     * All consent rows (both roles), newest first. Audit 9 (24): a guardian's rows say how each decision is known
     * ([ConsentItem.proof]); that depends on the contacts too (two guardians who pair see each other's decisions as
     * verified from then on).
     */
    fun consentItems(): Flow<List<ConsentItem>> =
        combine(data.guardianConsents().all(), data.contacts().all()) { rows, _ -> rows }
            .map { rows -> consent.withCoGuardianProof(rows.mapNotNull { consent.decode(it) }) }
            .flowOn(Dispatchers.IO)

    /** Guardian inbox: incoming requests still waiting for this guardian's decision. */
    fun pendingGuardianInbox(): Flow<List<ConsentItem>> =
        consentItems().map { list ->
            val now = System.currentTimeMillis()
            list.filter { it.role == ConsentRole.GUARDIAN_IN && it.status == ConsentStatus.PENDING && it.expiresAtMs >= now }
        }

    fun pendingGuardianInboxNow(): List<ConsentItem> =
        consent.withCoGuardianProof(
            consent.items(ConsentRole.GUARDIAN_IN).filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= System.currentTimeMillis() },
        )

    /** Per grant: not required / grandfathered / needs approval / waiting / approved / rejected / expired / withdrawn. */
    fun consentStateByGrant(): Flow<Map<String, ConsentUiState>> =
        combine(data.guardianConsents().all(), data.grants().all(), settings.ageStateFlow) { _, _, _ -> }
            .map { consent.grantStates(grants(), selfIdProvider(), System.currentTimeMillis()) }
            .flowOn(Dispatchers.IO)

    /** Per circle (id of every stored circle plus parked invitations). */
    fun consentStateByCircle(): Flow<Map<String, ConsentUiState>> =
        combine(data.guardianConsents().all(), data.grants().groups(), settings.ageStateFlow, data.pendingRequests().all()) { _, _, _, _ -> }
            .map {
                val ids = groups().keys + consent.circleInvites().map { it.group.id }
                consent.circleStates(ids, selfIdProvider(), System.currentTimeMillis())
            }
            .flowOn(Dispatchers.IO)

    /** Circle invitations received while the membership is not approved (the group is not stored yet). */
    fun circleInvites(): List<CircleInvite> = consent.circleInvites()

    /** Ids of this child's currently verified guardians. */
    fun verifiedGuardianIds(): Set<String> = consent.verifiedGuardianIds(selfIdProvider())

    /** Own active grants that may flow right now (the send-time enforcement set). */
    fun effectiveGrants(nowMs: Long = System.currentTimeMillis()): List<ShareGrant> =
        consent.effectiveGrants(grants(), selfIdProvider(), nowMs)

    /** Child: asks all verified guardians to approve [grant] (creates or keeps a PENDING request). */
    fun requestGuardianConsent(grant: ShareGrant, nowMs: Long = System.currentTimeMillis()): Result<GuardianConsentRequest> =
        consent.requestGuardianConsent(grant, nowMs).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Child: asks for approval to join / create [circle]. No membership message leaves before it is approved. */
    fun requestCircleMembership(
        circle: Group,
        action: MembershipAction,
        nowMs: Long = System.currentTimeMillis(),
        inviterId: String? = null,
    ): Result<GuardianConsentRequest> =
        consent.requestCircleMembership(circle, action, nowMs, inviterId).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Child: asks an existing guardian to approve [newParentContact] as another guardian. */
    fun requestGuardianAdd(newParentContact: ContactRow, nowMs: Long = System.currentTimeMillis()): Result<GuardianConsentRequest> =
        consent.requestGuardianAdd(newParentContact, nowMs).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Child: own pending requests a guardian's phone refused (review B-09: usually a wrong date or time). */
    fun consentRequestsRefused(): Set<String> = consent.requestsRefusedByGuardian()

    /** Child: withdraws a pending outgoing request. */
    fun withdrawConsentRequest(requestId: String): Boolean = consent.withdrawRequest(requestId)

    /** Child: the sharing its guardians have not answered yet; empty for an adult. */
    fun waitingForGuardian(nowMs: Long = System.currentTimeMillis()): List<ShareGrant> = consent.waitingProposals(nowMs)

    fun withdrawGuardianRequests(grantIds: Collection<String>, nowMs: Long = System.currentTimeMillis()) = consent.withdrawRequestsFor(grantIds, nowMs)

    /**
     * Guardian: the answers to requests shown together as one question, `requestId` to approve or refuse. Each one is
     * signed on its own. Returns the first failure, if any; the other answers stay given.
     */
    fun decideConsents(answers: Map<String, Boolean>, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val results = answers.map { (id, approve) -> consent.decideConsent(id, approve, nowMs) }
        if (results.any { it.isSuccess }) scheduleUrgentShare()
        return results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    /** Guardian: signed decision on an incoming request; the first valid decision at the child wins. */
    fun decideConsent(requestId: String, approve: Boolean, nowMs: Long = System.currentTimeMillis()): Result<GuardianDecision> =
        consent.decideConsent(requestId, approve, nowMs).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Guardian: signed revocation of one approval (`grantId#version`, circle or guardian-add), also another guardian's. */
    fun revokeConsent(permissionId: String, nowMs: Long = System.currentTimeMillis()): Result<GuardianRevocation> =
        consent.revokeConsent(permissionId, nowMs).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Guardian: signed revocation scoped to a specific child to avoid permissionId collisions across siblings (Audit H-4). */
    fun revokeConsent(childId: String, permissionId: String, nowMs: Long = System.currentTimeMillis()): Result<GuardianRevocation> =
        consent.revokeConsent(permissionId, nowMs, childId = childId).also { if (it.isSuccess) scheduleUrgentShare() }

    /** Guardian: signed one-time release of the child's age lock (MINOR -> ADULT). */
    fun releaseAge(childId: String, nowMs: Long = System.currentTimeMillis()): Result<GuardianAgeRelease> =
        consent.releaseAge(childId, nowMs).also { if (it.isSuccess) scheduleUrgentShare() }

    /** PENDING requests past their expiry become EXPIRED. Returns the number of rows expired. */
    fun expireStaleConsents(nowMs: Long = System.currentTimeMillis()): Int = consent.expireStale(nowMs)

    fun promoteCircleAdmin(groupId: String, targetMemberId: String): Result<Group> {
        val group = groups()[groupId] ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        val updated = CircleAdminPolicy.promoteAdmin(group, self, targetMemberId)
            ?: return Result.failure(IllegalStateException(tr("Nelze povýšit člena na správce.", "The member cannot be made an admin.")))
        // Review B-01: a minor's guardian approves a new admin first; the promotion is made when the approval arrives.
        val change = OwnCircleChange(OwnCircleChange.Type.PROMOTE, groupId, targetMemberId)
        consent.circles.ownChangeBlock(self, group, updated, change, System.currentTimeMillis())?.let {
            scheduleUrgentShare()
            return Result.failure(it)
        }
        saveGroup(updated)
        broadcastMembershipUpdate(updated, System.currentTimeMillis())
        return Result.success(updated)
    }

    fun demoteCircleAdmin(groupId: String, targetMemberId: String): Result<Group> {
        val group = groups()[groupId] ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        val updated = CircleAdminPolicy.demoteAdmin(group, self, targetMemberId)
            ?: return Result.failure(IllegalStateException(tr(
                "Nelze odebrat roli správce (kruh musí mít alespoň jednoho správce).",
                "The admin role cannot be removed (a circle needs at least one admin).",
            )))
        consent.circles.ownChangeBlock(self, group, updated, null, System.currentTimeMillis())?.let { return Result.failure(it) }
        saveGroup(updated)
        broadcastMembershipUpdate(updated, System.currentTimeMillis())
        return Result.success(updated)
    }

    fun initiateAdminHandover(
        groupId: String,
        targetMemberId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<Group> {
        val group = groups()[groupId] ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        if (!consent.mayBroadcastGroup(self, group, nowMs)) {
            return Result.failure(IllegalStateException(tr(
                "Předání správy vyžaduje platné schválení členství v kruhu.",
                "Handing over the management requires a valid approval of the circle membership.",
            )))
        }
        val updated = CircleAdminPolicy.initiateHandover(group, self, targetMemberId, nowMs)
            ?: return Result.failure(IllegalStateException(tr("Nelze zahájit předání správy kruhu.", "The handover of the circle management cannot be started.")))
        consent.circles.ownChangeBlock(self, group, updated, null, nowMs)?.let { return Result.failure(it) }
        saveGroup(updated)
        broadcastMembershipUpdate(updated, nowMs)
        val payload = json.encodeToString(Group.serializer(), updated)
        val msg = MessageBuilder(self).build(
            recipient = targetMemberId,
            kind = Kinds.ADMIN_HANDOVER_REQUEST,
            objectType = "group",
            objectId = updated.id,
            objectVersion = updated.version,
            payload = payload,
            nowMs = nowMs,
        )
        val e = msg.envelope
        outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        return Result.success(updated)
    }

    /**
     * Sixth audit (31): under `planLock`, as [removeMemberFromGroup]. The admin that handed the circle over leaves
     * it, and a share plan computed before used to enqueue this device's circle data for it afterwards.
     */
    fun acceptAdminHandover(
        groupId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<Group> = synchronized(planLock) { acceptHandover(groupId, nowMs) }

    /** Without the plan lock: a guardian's approval makes this change inside the receive transaction. */
    @Suppress("ReturnCount")
    private fun acceptHandover(groupId: String, nowMs: Long): Result<Group> {
        val group = groups()[groupId] ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        if (!consent.mayBroadcastGroup(self, group, nowMs)) {
            return Result.failure(IllegalStateException(tr(
                "Přijetí správy vyžaduje platné schválení členství v kruhu.",
                "Taking over the management requires a valid approval of the circle membership.",
            )))
        }
        val initiator = group.pendingAdminHandover?.initiatedBy
        val updated = CircleAdminPolicy.acceptHandover(group, self, nowMs, removeInitiator = true)
            ?: return Result.failure(IllegalStateException(tr("Žádost o předání správy není platná nebo vypršela.", "The handover request is not valid or has expired.")))
        // Review B-01: for a minor the guardian approves the new set of admins first (see promoteCircleAdmin).
        val change = OwnCircleChange(OwnCircleChange.Type.ACCEPT_HANDOVER, groupId, self)
        consent.circles.ownChangeBlock(self, group, updated, change, nowMs)?.let {
            scheduleUrgentShare()
            return Result.failure(it)
        }
        saveGroup(updated)
        // Audit 2026-12 (3): the initiator leaves the circle; nothing queued for it under our circle grants stays.
        pruneAfterReceivedGroupChange(group, updated, nowMs)
        val payload = json.encodeToString(Group.serializer(), updated)
        data.pendingRequests().get("handover-${group.id}")?.let { req ->
            data.pendingRequests().upsert(req.copy(status = "ACCEPTED", json = payload))
        }
        val extra = setOfNotNull(initiator)
        broadcastMembershipUpdate(updated, nowMs, extraRecipients = extra)
        val builder = MessageBuilder(self)
        for (r in (updated.members + extra) - self) {
            val msg = builder.build(
                recipient = r,
                kind = Kinds.ADMIN_HANDOVER_ACCEPT,
                objectType = "group",
                objectId = updated.id,
                objectVersion = updated.version,
                payload = payload,
                nowMs = nowMs,
            )
            val e = msg.envelope
            outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        }
        return Result.success(updated)
    }

    fun leaveCircle(groupId: String, handOver: Boolean = false): Result<Group> {
        val group = consent.circles.editBase(groupId) ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        // Review B-13: with [handOver] (erasing all data) the last admin hands the circle to a member instead.
        val successor = if (handOver) succession.successorFor(group, self) else null
        if (successor == null && !CircleAdminPolicy.canLeaveDirectly(group, self)) {
            // Nobody who could run the circle is left (only children, or nobody): it ends, as before review B-13.
            if (handOver) return dissolveCircle(groupId)
            return Result.failure(
                IllegalStateException(tr(
                    "Jste poslední správce kruhu. Před odchodem musíte nejprve předat roli správce jinému členovi.",
                    "You are the last admin of the circle. Before leaving, hand the admin role over to another member.",
                ))
            )
        }
        val prevMembers = group.members
        val updated = successor?.let { CircleAdminPolicy.leaveWithSuccessor(group, self, it) } ?: CircleAdminPolicy.leaveCircle(group, self)
            ?: return Result.failure(IllegalStateException(tr("Kruh nelze opustit.", "The circle cannot be left.")))
        val nowMs = System.currentTimeMillis()
        consent.circles.saveOwnExit(self, group, updated, nowMs)
        // Audit 2026-12 (2): leaving ends the user's own sharing with the circle (as leaveCircleForced and
        // dissolveCircle do); otherwise projections keep flowing to the remaining members.
        for (g in grants().filter { it.active && it.ownerId == self && it.groupId == groupId }) {
            revoke(g.id, nowMs)
        }
        broadcastMembershipUpdate(updated, nowMs, extraRecipients = prevMembers - updated.members - self)
        return Result.success(updated)
    }

    fun dissolveCircle(groupId: String): Result<Group> {
        val group = consent.circles.editBase(groupId) ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val self = selfIdProvider()
        val prevMembers = group.members
        val updated = CircleAdminPolicy.dissolveCircle(group, self)
            ?: return Result.failure(IllegalStateException(tr("Kruh může rozpustit pouze správce.", "Only an admin can dissolve the circle.")))
        val nowMs = System.currentTimeMillis()
        consent.circles.saveOwnExit(self, group, updated, nowMs)
        for (g in grants().filter { it.active && it.groupId == groupId }) {
            revoke(g.id, nowMs)
        }
        broadcastMembershipUpdate(updated, nowMs, extraRecipients = prevMembers - self)
        return Result.success(updated)
    }

    /**
     * Audit 2026-12 (8): a new privacy zone must also reach activities that are already queued with the old route.
     * Open activity upserts are cancelled (any open state), then the plan runs again. The zones are part of the
     * planner's fingerprint, so it compares every activity: a cancelled one is queued again with what the recipient
     * may see now, and a delivered one whose projection changed is replaced by the redacted version.
     */
    fun onPrivacyZonesChanged(nowMs: Long = System.currentTimeMillis()): Int = synchronized(planLock) {
        markCancelledForResend(cancelQueuedItems { it.kind == Kinds.PROJECTION_UPSERT && it.objectType == "activity" })
        planAndEnqueue(nowMs)
    }

    /**
     * Odebere člena ze skupiny, zruší jeho čekající položky v outboxu, vyřadí ho z vlastních grantů a rozešle aktualizaci členství.
     * Review B-07: only an admin of the circle can do this. For anybody else nothing changes and a failure is returned
     * (the other devices would refuse the update anyway, and the caller used to report a success).
     * Sixth audit (31): runs under `planLock`. A share plan computed before the removal used to enqueue its items for
     * the removed member after the member's queue had been cancelled here, and they were delivered.
     */
    fun removeMemberFromGroup(group: Group, memberId: String): Result<Group> =
        synchronized(planLock) { removeMemberLocked(group, memberId) }

    @Suppress("ReturnCount")
    private fun removeMemberLocked(group: Group, memberId: String): Result<Group> {
        val self = selfIdProvider()
        val current = groups()[group.id] ?: group
        val updated = CircleAdminPolicy.removeMember(current, self, memberId)
            ?.let { CircleAdminPolicy.withoutExpiredHandover(it, System.currentTimeMillis()) }
            ?: return Result.failure(IllegalStateException(tr("Člena může z kruhu odebrat jen správce kruhu.", "Only the circle admin can remove a member from the circle.")))
        consent.circles.ownChangeBlock(self, current, updated, null, System.currentTimeMillis())?.let { return Result.failure(it) }
        val groupGrants = grants().filter { it.groupId == group.id }
        cancelQueuedToRecipients(setOf(memberId), groupGrants.mapTo(HashSet()) { it.id })
        for (g in groupGrants) {
            if (g.ownerId == self && memberId in g.recipients) {
                // Zúžení příjemců (odebrání člena) nesmí selhat na politice spolupodpisu nezletilého (RE-7).
                saveGrantDirect(g.copy(recipients = g.recipients - memberId))
            }
        }
        saveGroup(updated)
        drainPendingRevokes()
        broadcastMembershipUpdate(updated, System.currentTimeMillis(), extraRecipients = setOf(memberId))
        return Result.success(updated)
    }

    /** Review B-07: adds a contact to a circle; only an admin of the circle can do it. */
    @Suppress("ReturnCount")
    fun addMemberToGroup(groupId: String, memberId: String): Result<Group> {
        val self = selfIdProvider()
        val current = groups()[groupId] ?: return Result.failure(IllegalArgumentException(tr("Kruh nenalezen.", "Circle not found.")))
        val updated = CircleAdminPolicy.addMember(current, self, memberId)
            ?.let { CircleAdminPolicy.withoutExpiredHandover(it, System.currentTimeMillis()) }
            ?: return Result.failure(IllegalStateException(tr("Člena může do kruhu přidat jen správce kruhu.", "Only the circle admin can add a member to the circle.")))
        consent.circles.ownChangeBlock(self, current, updated, null, System.currentTimeMillis())?.let { return Result.failure(it) }
        saveAndBroadcastGroup(updated)
        resendToReturnedMembers(current, updated)
        guardianNotices.onCircleChanged(self, current, updated, System.currentTimeMillis())
        return Result.success(updated)
    }

    /** Review B-01: the guardian approved a circle change this device had asked for; make it now. */
    private fun applyApprovedCircleChange(change: OwnCircleChange, nowMs: Long) {
        when (change.type) {
            OwnCircleChange.Type.PROMOTE -> promoteCircleAdmin(change.circleId, change.targetId)
            OwnCircleChange.Type.ACCEPT_HANDOVER -> acceptHandover(change.circleId, nowMs)
        }
    }

    /**
     * Cancels this device's items to [recipients] that carry one of [grantIds] and can still leave the phone: open
     * ones, parked permanent failures (they would be requeued and delivered, audit 2026-12 (2)) and messages that wait
     * for the recipient's app update (they would go out once the recipient updates). The queue does it in its own
     * lock order ([OutboxManager.cancelWhere]): this runs both inside a receive transaction and outside of one.
     */
    private fun cancelQueuedToRecipients(recipients: Set<String>, grantIds: Set<String>) {
        if (recipients.isEmpty() || grantIds.isEmpty()) return
        cancelQueuedItems { it.recipient in recipients && it.effectiveGrantRefs.any { gid -> gid in grantIds } }
    }

    /**
     * Cancels this device's items that match [matches] and can still leave the phone (open ones, parked permanent
     * failures, messages that wait for the recipient's app update); returns the cancelled items as they were before.
     * The queue does it in its own lock order ([OutboxManager.cancelWhere]): the database first, then the queue.
     */
    private fun cancelQueuedItems(matches: (OutboxItem) -> Boolean): List<OutboxItem> {
        val cancelled = outbox.cancelWhere(matches)
        cancelled.forEach { onCancelDepositCache(it.eventId, it.recipient) }
        return cancelled
    }

    /**
     * Projections cancelled by [cancelQueuedItems] whose content is still meant for the recipient. Where the sent
     * ledger describes exactly the cancelled version, the row is marked like an expired message: the planner then
     * sends what the recipient may hold now (or a removal) with a higher version. The row is never cleared: an
     * empty hash means "removed" there, and the recipient may hold an older version. Runs under `planLock`.
     */
    private fun markCancelledForResend(cancelled: List<OutboxItem>) {
        for (item in cancelled) {
            val sent = data.inbox().sent(item.recipient, item.objectKey) ?: continue
            val removal = app.pulse4.sync.SentMarkers.decode(sent.version, sent.contentHash).contentHash == app.pulse4.sync.SentMarkers.REMOVED
            if (sent.version == item.objectVersion && !removal) {
                data.inbox().putSent(sent.copy(contentHash = app.pulse4.sync.SentMarkers.EXPIRED))
            }
        }
    }

    /**
     * Review A-04 (a member added back): a member that came back to a circle after a removal may have dropped what
     * this device shared with it while it was out ([app.pulse4.sharing.MembershipPolicy.returnedMembers]). Its sent
     * ledger is compared again, as after a new pairing, so that it gets the shared history back instead of a gap.
     */
    internal fun resendToReturnedMembers(previous: Group?, updated: Group) {
        if (previous == null) return
        val back = app.pulse4.sharing.MembershipPolicy.returnedMembers(previous, updated, selfIdProvider())
        if (back.isEmpty()) return
        back.forEach { sharePlanner.resetRecipient(it) }
        scheduleShare()
    }

    /**
     * Audit 2026-12 (3): a circle update received from a peer (membership update, handover accept) that drops
     * identities gets the same cleanup on this device as a local [removeMemberFromGroup]: queued items of the own
     * circle grants to the dropped members are cancelled and the members leave the grants' recipients. When this
     * device itself was dropped, its own circle grants are revoked (deferred: runs inside the receive transaction).
     */
    internal fun pruneAfterReceivedGroupChange(previous: Group?, updated: Group, nowMs: Long) {
        if (previous == null || previous.id != updated.id) return
        val self = selfIdProvider()
        val dropped = if (updated.dissolved) previous.members else previous.members - updated.members
        if (dropped.isEmpty()) return
        val ownGroupGrants = grants().filter { it.groupId == updated.id && it.ownerId == self }
        if (ownGroupGrants.isEmpty()) return
        if (self in dropped || updated.dissolved) {
            ownGroupGrants.filter { it.active }.forEach { deferRevoke(it.id, nowMs, RevocationReason.OWNER) }
            return
        }
        cancelQueuedToRecipients(dropped, ownGroupGrants.mapTo(HashSet()) { it.id })
        for (g in ownGroupGrants) {
            if (g.active && g.recipients.any { it in dropped }) saveGrantDirect(g.copy(recipients = g.recipients - dropped))
        }
        // Sixth audit (31): this runs without `planLock`; a plan that is running now may still enqueue for the dropped.
        recipientRecheck.note(ownGroupGrants.map { it.id })
    }

    /** Uloží kruh a ihned rozešle aktualizaci členství všem členům (a případným odebraným) + spustí synchronizaci. */
    fun saveAndBroadcastGroup(
        group: Group,
        extraRecipients: Set<String> = emptySet(),
    ) {
        saveGroup(group)
        broadcastMembershipUpdate(group, System.currentTimeMillis(), extraRecipients = extraRecipients)
    }

    internal fun broadcastMembershipUpdate(
        group: Group,
        nowMs: Long,
        extraRecipients: Set<String> = emptySet(),
        selfOverride: String? = null,
        recipients: Set<String>? = null,
    ): Boolean {
        val self = selfOverride ?: selfIdProvider()
        // A non-ADULT that is not an approved member of the circle sends no membership messages about it.
        if (!consent.mayBroadcastGroup(self, group, nowMs)) return false
        val builder = MessageBuilder(self)
        // R4-2: payload je vždy CELÝ kruh; `recipients` jen zúží, komu se pošle (re-emit chybějícím příjemcům).
        // Review B-03: the change that led to this copy travels with it, so that concurrent edits merge.
        // Review H2-V01: an admin adds the members' keys, so that members who never paired can share.
        val keys = circleKeys.vouchable(group, self)
        val payload = consent.circles.wirePayload(self, group, keys, succession.takeoverBasis(group, self))
        if (recipients == null) circleKeys.noteSent(group.id, keys)
        val targets = recipients ?: (group.members + extraRecipients)
        for (r in targets - self) {
            val msg = builder.build(
                recipient = r,
                kind = Kinds.MEMBERSHIP_UPDATE,
                objectType = "group",
                objectId = group.id,
                objectVersion = group.version,
                payload = payload,
                nowMs = nowMs,
            )
            val e = msg.envelope
            outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        }
        scheduleShare()
        return true
    }

    internal fun emitFamilyLinkRequest(
        link: FamilyLink,
        nowMs: Long = System.currentTimeMillis(),
        selfOverride: String? = null,
    ) {
        consent.emitFamilyLinkRequest(selfOverride ?: selfIdProvider(), link, nowMs)
        scheduleShare()
    }

    internal fun emitAdminHandoverRequest(
        group: Group,
        targetMemberId: String,
        nowMs: Long = System.currentTimeMillis(),
        selfOverride: String? = null,
    ) {
        val self = selfOverride ?: selfIdProvider()
        if (!consent.mayBroadcastGroup(self, group, nowMs)) return
        // Ninth audit (4): an open succession claim that this phone only shows is not sent with the offer.
        val sent = app.pulse4.sharing.CircleSuccessionCheck.outgoing(group, app.pulse4.sharing.CircleMerge.unchanged(group), self).first
        val payload = json.encodeToString(Group.serializer(), sent)
        val msg = MessageBuilder(self).build(
            recipient = targetMemberId,
            kind = Kinds.ADMIN_HANDOVER_REQUEST,
            objectType = "group",
            objectId = group.id,
            objectVersion = group.version,
            payload = payload,
            nowMs = nowMs,
        )
        val e = msg.envelope
        outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        scheduleShare()
    }

    /** Vytvoří projekce změněných dat pro každého skutečného příjemce a zařadí je do outboxu. Vrací počet zařazených. */
    fun planAndEnqueue(nowMs: Long): Int = synchronized(planLock) {
        if (identitySuspended()) return@synchronized 0
        runMigrations()
        val self = selfIdProvider()
        drainPendingRevokes(nowMs)
        runCatchingCancellable { identityMaintenance(self, nowMs) }.onFailure { e -> PLog.w("ShareService", e) { "Identity maintenance failed" } }
        consent.maintenance(self, nowMs)
        liftSourceLimits()
        contactCleanup.finishDue(nowMs)
        circleKeys.maintain(self, groups(), nowMs) { g -> broadcastMembershipUpdate(g, nowMs, selfOverride = self) }
        succession.maintain(self, groups().values, nowMs)
        // Sixth audit (2): what the signed history of an administered circle still lacks is signed and sent.
        charters.maintain(self, groups().values, nowMs).forEach { g -> broadcastMembershipUpdate(g, nowMs, selfOverride = self) }
        // Send-time enforcement: only grants that are effective (age rule + signature-verified guardian approval).
        // Porovnání s evidencí odeslaného, limity na příjemce i odebírání řeší plánovač (SharePlanning.kt).
        sharePlanner.run(self, nowMs, effectiveGrants(nowMs), groups())
    }

    /**
     * Výběr zdroje dat už sdílení nemá (rozhodl uživatel 2026-12-31): sdílí se hodnota, ať přišla odkudkoli. Omezení
     * uložená starší verzí nebo obnovená ze zálohy se tu zruší. U nezletilého zůstanou: schválil je rodič a širší
     * sdílení potřebuje jeho nový souhlas.
     */
    private fun liftSourceLimits() {
        if (ageProfile.state != AgeState.ADULT) return
        grants().filter { it.active && it.sources != null }.forEach { saveGrantDirect(it.copy(sources = null)) }
    }

    private val sharePlanner = SharePlanner(data, settings, outbox, recordSent, ownerBodyView, ownerBodyViewVersion) { grantId, recipient, key ->
        recordDeliveredKey(grantId, recipient, key)
    }
    private val contactCleanup = ContactRemovalCleanup(data, settings, outbox, onDropContactKey)

    /**
     * Audit 10 (4): [identity] stopped being a contact through a guardian succession, and one last notice still has
     * to reach it. Its key is kept the way a removed contact's is ([ContactRemovalCleanup.mark]): only that notice
     * goes out and only its ACK is taken. Database only; called inside the succession's transaction.
     */
    internal fun keepKeyForFarewell(contact: ContactRow?, identity: String, nowMs: Long) = contactCleanup.mark(contact, identity, nowMs)

    /** Sixth audit (31): grants whose queued items are checked again once no share plan is running. */
    private val recipientRecheck = RecipientRecheck(data, settings, outbox) { id, recipient -> onCancelDepositCache(id, recipient) }

    /** Review H2-V01: keys of circle members that an admin passed on, so that members need not pair with each other. */
    internal val circleKeys = CircleKeyring(data, settings, dropTransportKey = onDropContactKey)

    /** Review B-13: a member takes over a circle whose admins went silent; a sole admin is asked to name a co-admin. */
    internal val succession = CircleSuccessionService(
        data, settings, isAdult = { consent.age.state == app.pulse4.sharing.AgeState.ADULT },
        editBase = { consent.circles.editBase(it) }, save = { g, base -> consent.circles.saveLocal(selfIdProvider(), g, base) },
        broadcast = { g, nowMs -> broadcastMembershipUpdate(g, nowMs) },
        sendTo = { recipient, g, payload, nowMs ->
            if (consent.mayBroadcastGroup(selfIdProvider(), g, nowMs)) {
                consent.emit(selfIdProvider(), recipient, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, nowMs)
            }
        },
    )

    /** Review B-08: a child's phone tells its guardians who joined an approved circle; the guardian's phone keeps it. */
    internal val guardianNotices: CircleGuardianNotices = CircleGuardianNotices(consent, data) { id ->
        data.contacts().get(id)?.displayName ?: circleKeys.byIdentity()[id]?.name?.ifBlank { null }
    }

    /** Příjemci, kteří se dlouho neozvali a pro které se proto nové zprávy nevytvářejí (obrazovka sdílení se na ně ptá). */
    fun silentRecipients(nowMs: Long = System.currentTimeMillis()): List<SilentRecipient> = sharePlanner.silentRecipients(nowMs)

    /** „Zkusit znovu“ u příjemce, který se dlouho neozval: vše, co mu chybí, se vytvoří a odešle znovu. */
    fun retrySilentRecipient(recipient: String, nowMs: Long = System.currentTimeMillis()) = synchronized(planLock) {
        sharePlanner.retrySilentRecipient(recipient, nowMs)
        scheduleShare()
    }

    /** „Čekat dál“ u příjemce, který se dlouho neozval. */
    fun keepWaitingFor(recipient: String, nowMs: Long = System.currentTimeMillis()) = synchronized(planLock) {
        sharePlanner.keepWaitingFor(recipient, nowMs)
    }

    /** Protistrana po novém spárování žádá o znovuposlání všeho, co s ní sdílíme (běží uvnitř transakce příjmu). */
    internal fun onProjectionSnapshotRequest(recipient: String, nowMs: Long) {
        if (sharePlanner.onSnapshotRequest(recipient, nowMs)) scheduleShare()
    }

    /**
     * Členové kruhu, se kterými tento telefon není spárovaný a jejichž klíč mu správce nepředal (review H2-V01):
     * nic se jim neposílá a jejich data nejdou přijmout.
     */
    fun unpairedRecipients(groupId: String): List<String> {
        val group = groups()[groupId] ?: return emptyList()
        val paired = data.contacts().allNow().mapTo(HashSet()) { it.identity } + circleKeys.byIdentity().keys
        return app.pulse4.sharing.MembershipPolicy.unpairedMembers(group, selfIdProvider(), paired)
    }

    /** Příští běh plánovače porovná všechna sdílená data znovu (po změně nastavení, které mění jejich obsah). */
    fun requestFullSharePlan() = synchronized(planLock) { sharePlanner.requestFullPlan() }

    private companion object {
        const val PENDING_REVOKES_KEY = "consent.pendingRevokes"
        const val PENDING_NARROWINGS_KEY = "consent.pendingNarrowings"
        const val PENDING_NARROWINGS_CONTENT_KEY = "consent.pendingNarrowingsContent"
    }

    /**
     * Kopie sdílených plánů a odpovědi na návrhy (A-02) po přijetí zpráv nebo po úpravě plánu: stav plánů se porovná
     * s evidencí odeslaného a rozdíl se zařadí ([SharePlanner.runPlans]). Nic se nebere z paměti procesu, takže
     * odpověď na návrh ani nová verze plánu se neztratí, ani když aplikace mezitím skončí. Vrací počet zařazených zpráv.
     */
    fun flushPlanNotifications(nowMs: Long): Int {
        val queued = synchronized(planLock) {
            runMigrations()
            sharePlanner.runPlans(selfIdProvider(), nowMs, effectiveGrants(nowMs), groups())
        }
        if (queued > 0) scheduleShare()
        // Po přijetí zpráv mohl přibýt návrh, po rozhodnutí vlastníka zmizet: jeho oznámení se srovná (mimo zámek plánů).
        runCatchingCancellable { onPlanRequestsChanged() }
        return queued
    }

    private val deliveredKeysSerializer = kotlinx.serialization.builtins.MapSerializer(
        String.serializer(),
        kotlinx.serialization.builtins.SetSerializer(String.serializer())
    )

    private fun legacyDeliveredKeys(grantId: String): Map<String, Set<String>> =
        settings.getRaw("delivered_keys.$grantId")?.let {
            runCatchingCancellable { json.decodeFromString(deliveredKeysSerializer, it) }.getOrNull()
        }.orEmpty()

    /** Jednorázově přesune starý JSON grantu z nastavení do tabulky `delivered_key`. */
    private fun migrateLegacyDeliveredKeys(grantId: String, dao: app.pulse4.android.data.DeliveredKeyDao) {
        val legacy = legacyDeliveredKeys(grantId)
        if (legacy.isEmpty()) return
        data.inTransaction {
            dao.insertAll(legacy.flatMap { (r, keys) -> keys.map { app.pulse4.android.data.DeliveredKeyRow(grantId, r, it) } })
            settings.put("delivered_keys.$grantId", "{}")
        }
    }

    private fun recordDeliveredKey(grantId: String, recipient: String, objectKey: String) {
        val dao = data.deliveredKeys()
        migrateLegacyDeliveredKeys(grantId, dao)
        dao.insert(app.pulse4.android.data.DeliveredKeyRow(grantId, recipient, objectKey))
    }

    private fun deliveredKeysForGrant(grantId: String): Map<String, Set<String>> {
        val legacy = legacyDeliveredKeys(grantId)
        val rows = data.deliveredKeys().forGrant(grantId)
        if (rows.isEmpty()) return legacy
        val out = legacy.mapValues { it.value.toMutableSet() }.toMutableMap()
        for (r in rows) out.getOrPut(r.recipient) { mutableSetOf() } += r.objectKey
        return out
    }

    private fun clearDeliveredKeys(grantId: String) {
        data.deliveredKeys().deleteForGrant(grantId)
        settings.put("delivered_keys.$grantId", "{}")
    }

    /**
     * Bezpečně vyčistí již vyzvednuté a potvrzené (`ACKED`) položky z odchozí fronty.
     * Před smazáním pro jistotu zálohuje případné dřívější vazby na granty do `delivered_keys.$grantId`,
     * aby při budoucím odvolání sdílení (`revoke`) nezmizela evidence doručených klíčů.
     */
    fun clearAckedOutbox(): Int = synchronized(planLock) {
        val acked = data.outbox().heads().filter { it.state == app.pulse4.sync.DeliveryState.ACKED.name }
        for (row in acked) {
            val key = "${row.objectType}/${row.objectId}"
            for (gid in parseGrantRefs(row.grantId)) {
                recordDeliveredKey(gid, row.recipient, key)
            }
        }
        data.outbox().deleteAcked()
    }

    /**
     * Ruční vynucení znovuodeslání aktivně sdílených dat do kruhů / kontaktů:
     * zneplatní uložený `contentHash` v `sent_projection` pro příjemce aktivních grantů, ale ZACHOVÁ
     * `version`, takže následné `planAndEnqueue()` zvýší verzi (`version + 1`) a příjemce data bezpečně přijme.
     */
    fun markActiveGrantsForResend(nowMs: Long = System.currentTimeMillis()): Int = synchronized(planLock) {
        runMigrations()
        val self = selfIdProvider()
        val allGroups = groups()
        val activeRecipients = effectiveGrants(nowMs)
            .filter { it.active && it.ownerId == self }
            .flatMap { g -> app.pulse4.sharing.MembershipPolicy.effectiveRecipients(g, g.groupId?.let(allGroups::get)) }
            .toSet()
        if (activeRecipients.isEmpty()) return@synchronized 0
        var resetCount = 0
        val marker = "manual_resend_$nowMs"
        for (row in data.inbox().allSentNow()) {
            if (row.recipient in activeRecipients && (row.objectKey.startsWith("daily/") || row.objectKey.startsWith("activity/"))) {
                recordSent(row.recipient, row.objectKey, row.version, marker)
                resetCount++
            }
        }
        resetCount
    }

    /** True, pokud existuje alespoň jeden účinný aktivní grant s reálným příjemcem. */
    fun hasEffectiveSharingGrants(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(planLock) {
        val self = selfIdProvider()
        val allGroups = groups()
        effectiveGrants(nowMs).any { g ->
            g.active && g.ownerId == self &&
                app.pulse4.sharing.MembershipPolicy.effectiveRecipients(g, g.groupId?.let(allGroups::get)).isNotEmpty()
        }
    }

    /**
     * Odvolání: zruší čekající položky, odešle požadavek na odstranění už doručených kopií a vrátí plán s popisem omezení,
     * který UI musí uživateli ukázat přesně (doručená data nelze vzít zpět).
     */
    fun revoke(grantId: String, nowMs: Long, reason: RevocationReason? = null): RevocationPlan? =
        synchronized(planLock) { revokeLocked(grantId, nowMs, reason) }

    data class ContactDeleteSummary(
        val revokedGrants: Int,
        val narrowedGrants: Int,
        val updatedGroups: Int,
        val revokedLinks: Int,
        val cancelledOutbox: Int,
    )

    /**
     * A5-9 (DAT-8): Odebrání spárovaného P2P kontaktu včetně úklidu grantů, kruhů (kde jsem admin),
     * čekajících rodinných vazeb, fronty outboxu, přijatých dat a kryptografického klíče v Reticulu.
     * Dítě nesmí odebrat ověřeného zákonného zástupce (rodičovský souhlas zůstává vynucen).
     */
    fun deleteContact(identity: String, nowMs: Long = System.currentTimeMillis()): Result<ContactDeleteSummary> =
        synchronized(planLock) {
            if (identity.isBlank()) return@synchronized Result.failure(IllegalArgumentException(tr("Prázdná identita kontaktu.", "The contact's identity is empty.")))
            val self = selfIdProvider()
            if (identity == self) return@synchronized Result.failure(IllegalArgumentException(tr("Nelze odebrat vlastní identitu.", "You cannot remove your own identity.")))
            // Druhé volání pro tentýž kontakt (dvojí klepnutí v dialogu): kontakt už odebraný je a úklid po něm běží.
            // Další průchod by jeho klíč zahodil dřív, než odejdou žádosti o odebrání dat, které na něj ještě čekají.
            if (contactCleanup.underWay(identity)) return@synchronized Result.success(ContactDeleteSummary(0, 0, 0, 0, 0))
            // Review B-V08 + audit 2026-12 (8): only a minor is kept from deleting its guardian, and only a guardian
            // link (verified, child profile MINOR) counts as one; adults delete any contact.
            val hasVerifiedGuardianLink = ageState() != AgeState.ADULT && familyLinks().any {
                it.parentId == identity && GuardianConsentPolicy.isGuardianLink(it, self)
            }
            if (hasVerifiedGuardianLink) {
                return@synchronized Result.failure(
                    IllegalStateException(tr(
                        "Nelze odebrat ověřeného zákonného zástupce. Rodinnou vazbu může zrušit pouze rodič.",
                        "A verified legal guardian cannot be removed. Only the parent can cancel a family link.",
                    ))
                )
            }

            val swept = sweepContactRelations(identity, self, nowMs)
            // Žádosti o odebrání dat, zrušení vazby a změny členství, které tento úklid sám zařadil, musí ještě odejít.
            // Stejně tak propuštění z dohledu, oznámení o něm a odpověď správci kruhu, pokud na kontakt ještě čekají.
            outbox.cancelForRecipient(identity, keepKinds = Kinds.keptOnContactRemoval)
            // Audit 2026-12 (32, 42): přijatá data, řádek kontaktu a značka úklidu se mění v jedné krátké transakci
            // (jen databáze, žádná fronta ani transport). Příjem kontrolu kontaktu opakuje uvnitř své transakce, takže
            // zpráva od kontaktu se buď zapsala dřív (a tady se smaže), nebo ji příjem po smazání odmítne. Klíč kontaktu
            // se podrží, dokud úklidové zprávy neodejdou; do té doby se od něj přijímá jen jejich potvrzení.
            data.inTransaction {
                val contact = data.contacts().get(identity)
                data.inbox().removeAllFrom(identity)
                data.contacts().delete(identity)
                contactCleanup.mark(contact, identity, nowMs)
            }
            // Co příjem stihl zapsat mezi prvním úklidem a smazáním kontaktu (třeba žádost o rodinnou vazbu), uklidí
            // druhý průchod: od smazaného kontaktu už nic dalšího nepřibude.
            val late = sweepContactRelations(identity, self, nowMs)
            outbox.cancelForRecipient(identity, keepKinds = Kinds.keptOnContactRemoval)
            val cancelledRows = data.outbox().heads().filter { it.recipient == identity && it.state == app.pulse4.sync.DeliveryState.CANCELLED.name }
            for (row in cancelledRows) {
                runCatchingCancellable { onCancelDepositCache(row.eventId, identity) }
            }
            onRemoveContact(identity)
            contactCleanup.settle(identity)

            Result.success(
                ContactDeleteSummary(
                    revokedGrants = swept.revokedGrants + late.revokedGrants,
                    narrowedGrants = swept.narrowedGrants + late.narrowedGrants,
                    updatedGroups = swept.updatedGroups + late.updatedGroups,
                    revokedLinks = swept.revokedLinks + late.revokedLinks,
                    cancelledOutbox = cancelledRows.size,
                )
            )
        }

    private class ContactSweep(val revokedGrants: Int, val narrowedGrants: Int, val updatedGroups: Int, val revokedLinks: Int)

    /**
     * Vazby na kontakt [identity], které odebrání kontaktu ruší: sdílení pro něj, členství v kruzích, které spravuji,
     * rodinné vazby, žádosti o souhlas, které ho jmenují, sdílená data, která u sebe podle evidence ještě má, a návrhy
     * k plánům mezi námi. Průchod je opakovatelný; co už je zrušené, nechá být.
     */
    private fun sweepContactRelations(identity: String, self: String, nowMs: Long): ContactSweep {
        var revokedGrants = 0
        var narrowedGrants = 0
        for (g in grants().filter { it.active }) {
            if (identity !in g.recipients) continue
            if (g.recipients.size <= 1) {
                revokeLocked(g.id, nowMs)
                revokedGrants++
            } else {
                saveGrantDirect(g.copy(recipients = g.recipients - identity))
                narrowedGrants++
            }
        }
        // A pending request that names the contact is withdrawn (and the guardians are told): a later approval
        // would bring the removed contact back among the recipients.
        consent.withdrawRequestsNaming(identity, nowMs)
        // The narrowing cleanup runs now, while the contact's key is still held: the removal requests it queues for
        // the contact are among the kinds that still go out, its other items to the contact are cancelled by the caller.
        drainPendingNarrowingsLocked(nowMs)

        var updatedGroups = 0
        for (g in groups().values) {
            // Audit 2026-12: drop the identity from admins and any handover too, and act as any co-admin.
            if ((identity in g.members || identity in g.effectiveAdmins) && CircleAdminPolicy.hasAuthority(g, self)) {
                val updated = CircleAdminPolicy.withoutMember(g, identity)
                saveGroup(updated)
                broadcastMembershipUpdate(updated, nowMs, selfOverride = self)
                updatedGroups++
            }
        }

        val revokedLinks = revokeFamilyLinksWith(identity, nowMs)

        // Sixth audit (2): an invitation to a circle from this contact that still waits for the user goes with it.
        consent.circles.invitations.forgetFrom(identity)

        // Vše sdílené, co u odebraného kontaktu podle evidence zůstalo, a návrhy mezi námi: viz [ContactShareCleanup].
        // Až po odvolání a zúžení sdílení výše; opakované volání (druhý průchod) nic nepřidá.
        ContactShareCleanup.forget(data, sharePlanner, self, identity, nowMs)
        return ContactSweep(revokedGrants, narrowedGrants, updatedGroups, revokedLinks)
    }

    /** Zruší rodinné vazby (i čekající žádosti) s kontaktem [identity]; vrací, kolik jich bylo. */
    private fun revokeFamilyLinksWith(identity: String, nowMs: Long): Int =
        familyLinks()
            .filter { it.status != FamilyLinkStatus.REVOKED && (it.parentId == identity || it.childId == identity) }
            .count { consent.revokeFamilyLink(it.id, nowMs).isSuccess }

    private val pendingRevokeSerializer = kotlinx.serialization.builtins.MapSerializer(String.serializer(), String.serializer())

    private fun pendingRevokes(): Map<String, String> = settings.getRaw(PENDING_REVOKES_KEY)
        ?.let { runCatchingCancellable { json.decodeFromString(pendingRevokeSerializer, it) }.getOrNull() }.orEmpty()

    /**
     * Called from receive handlers (inside the receive transaction, no planLock): the grant is deactivated right
     * away, the heavy part of [revoke] (cancel queued items, removal requests) is queued and done by
     * [drainPendingRevokes] under `planLock` right after the transaction commits. The note is read and written in
     * one transaction, like the note of a narrowed grant ([markGrantNarrowed]).
     */
    private fun deferRevoke(grantId: String, nowMs: Long, reason: RevocationReason) {
        val row = data.grants().get(grantId) ?: return
        val g = runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), row.json) }.getOrNull() ?: return
        if (g.active) saveGrantDirect(g.copy(revokedAtMs = nowMs))
        data.inTransaction {
            settings.put(PENDING_REVOKES_KEY, json.encodeToString(pendingRevokeSerializer, pendingRevokes() + (grantId to reason.name)))
        }
    }

    /** Completes revocations queued by receive handlers (removal requests, queued items); returns how many ran. */
    fun drainPendingRevokes(nowMs: Long = System.currentTimeMillis()): Int = synchronized(planLock) {
        // Eighth audit (7): what a handler could only note inside its (rolled back) transaction is sent now.
        if (!identitySuspended()) consent.sendEndedLinkReminders(selfIdProvider(), nowMs)
        recipientRecheck.run(grants(), groups())
        val revoked = drainPendingRevokesLocked(nowMs)
        drainPendingNarrowingsLocked(nowMs)
        revoked
    }

    /**
     * A receive transaction may switch another grant off and note it while this runs (it does not wait for the plan
     * lock). So what was read at the start is not written back at the end: only the notes whose revocation ran are
     * cleared, from what is stored then. A note written again meanwhile with another reason stays for the next run.
     */
    private fun drainPendingRevokesLocked(nowMs: Long): Int {
        val pending = pendingRevokes()
        if (pending.isEmpty()) return 0
        // Audit H-1: odebíráme každý grantId z PENDING_REVOKES_KEY až po úspěšném dokončení revokeLocked().
        val completed = HashMap<String, String>()
        for ((id, reason) in pending) {
            val ok = runCatchingCancellable {
                val parsedReason = runCatchingCancellable { RevocationReason.valueOf(reason) }.getOrNull()
                revokeLocked(id, nowMs, parsedReason)
            }.isSuccess
            if (ok) completed[id] = reason
        }
        data.inTransaction {
            val remaining = pendingRevokes().filterNot { (id, reason) -> completed[id] == reason }
            settings.put(PENDING_REVOKES_KEY, json.encodeToString(pendingRevokeSerializer, remaining))
        }
        return completed.size
    }

    private val pendingNarrowingSerializer = kotlinx.serialization.builtins.ListSerializer(String.serializer())

    private fun pendingNarrowings(): List<String> = settings.getRaw(PENDING_NARROWINGS_KEY)
        ?.let { runCatchingCancellable { json.decodeFromString(pendingNarrowingSerializer, it) }.getOrNull() }.orEmpty()

    private fun pendingContentNarrowings(): List<String> = settings.getRaw(PENDING_NARROWINGS_CONTENT_KEY)
        ?.let { runCatchingCancellable { json.decodeFromString(pendingNarrowingSerializer, it) }.getOrNull() }.orEmpty()

    private fun putNarrowings(key: String, ids: List<String>) = settings.put(key, json.encodeToString(pendingNarrowingSerializer, ids))

    /**
     * Records that the active grant [grantId] was rewritten in place; [drainPendingNarrowingsLocked] cleans up.
     * [contentChanged]: its fields or sources changed, so even keys it still covers carry other content now.
     *
     * The note is read and written in one transaction. It is made under the plan lock (a change on this phone) as
     * well as inside receive transactions, which cannot take that lock: two writers that each put back the list they
     * had read would lose one of the notes.
     */
    private fun markGrantNarrowed(grantId: String, contentChanged: Boolean) = data.inTransaction {
        val pending = pendingNarrowings()
        if (grantId !in pending) putNarrowings(PENDING_NARROWINGS_KEY, pending + grantId)
        if (contentChanged) {
            val content = pendingContentNarrowings()
            if (grantId !in content) putNarrowings(PENDING_NARROWINGS_CONTENT_KEY, content + grantId)
        }
    }

    /**
     * Runs [narrowInPlaceLocked] for each grant recorded by [markGrantNarrowed]; returns how many ran.
     *
     * A receive transaction may narrow a grant and note it while this runs (it does not wait for the plan lock).
     * So nothing read at the start is written back at the end: a note is cleared only for a clean-up that ran, and
     * only while the grant still is what that clean-up started from. A grant narrowed again meanwhile keeps its
     * note (and what the note says about its content) for the next run.
     */
    private fun drainPendingNarrowingsLocked(nowMs: Long): Int {
        val pending = pendingNarrowings()
        if (pending.isEmpty()) return 0
        val cleaned = LinkedHashMap<String, String?>()
        for (id in pending) {
            // The grant and its note as one state: a change of either that commits later shows in the stored grant.
            val (seen, contentChanged) = data.inTransaction { data.grants().get(id)?.json to (id in pendingContentNarrowings()) }
            val ok = runCatchingCancellable { narrowInPlaceLocked(id, nowMs, contentChanged) }.isSuccess
            if (ok) cleaned[id] = seen
        }
        data.inTransaction {
            val done = cleaned.filter { (id, seen) -> data.grants().get(id)?.json == seen }.keys
            putNarrowings(PENDING_NARROWINGS_KEY, pendingNarrowings().filterNot { it in done })
            putNarrowings(PENDING_NARROWINGS_CONTENT_KEY, pendingContentNarrowings().filterNot { it in done })
        }
        return cleaned.size
    }

    /**
     * Audit 2026-12 (7): the cleanup for an active grant whose terms changed under the same id (global profile
     * narrowing, recipient removal, a guardian approval that replaces the grant). For every key queued or delivered
     * under this grant that no active grant covers any more for that recipient, the queued items are cancelled and
     * a projection.remove is queued, as [revokeLocked] does for a revoked grant. Keys still covered are left to
     * [planAndEnqueue]: a changed projection gets a higher version, which supersedes the queued one. An inactive or
     * missing grant needs nothing here: [revokeLocked] does the full cleanup.
     */
    private fun narrowInPlaceLocked(grantId: String, nowMs: Long, contentChanged: Boolean): Int {
        val row = data.grants().get(grantId) ?: return 0
        val g = json.decodeFromString(ShareGrant.serializer(), row.json)
        if (!g.active) return 0
        val allOutbox = data.outbox().heads()
        val grantRows = allOutbox.filter {
            grantId in parseGrantRefs(it.grantId) && it.state !in setOf("CANCELLED", "SUPERSEDED")
        }
        val delivered = deliveredForGrant(grantId, grantRows)
        if (delivered.isEmpty()) return 0
        // A key withdrawn before (the sent ledger holds a removal, confirmed or still on its way, at a version above
        // every item of this grant) is not removed again: removals carry no grant ref in the outbox, so the old upsert
        // rows would repeat them. A removal that got lost is sent again by the planner.
        val newestItem = grantRows.groupBy { it.recipient to "${it.objectType}/${it.objectId}" }
            .mapValues { (_, rows) -> rows.maxOf { it.objectVersion } }
        fun alreadyRemoved(recipient: String, key: String): Boolean {
            val sent = data.inbox().sent(recipient, key) ?: return false
            val removal = app.pulse4.sync.SentMarkers.decode(sent.version, sent.contentHash).contentHash == app.pulse4.sync.SentMarkers.REMOVED
            return removal && sent.version > (newestItem[recipient to key] ?: 0L)
        }
        val isCovered = coverageChecker(effectiveGrants(nowMs), nowMs)
        val stillRecipient = app.pulse4.sharing.MembershipPolicy.effectiveRecipients(g, g.groupId?.let(groups()::get))
        val pairs = delivered.flatMap { (recipient, keys) -> keys.map { recipient to it } }
        val (coveredPairs, notCovered) = pairs.partition { (recipient, key) ->
            // A plan copy (batch 2, A-02) is judged like a day or an activity: by what the active grants give the
            // recipient now. The recipient list of this grant alone says too little in both directions: another
            // grant may still give the plan to someone this one dropped, and a recipient who stays may have lost
            // the right to the plan.
            if (judgedByCoverage(key)) isCovered(recipient, key) else recipient in stillRecipient
        }
        // Audit 2026-12 (8): a key that stays covered may now carry fewer fields or sources. Its open upserts under
        // this grant (any open state, not only QUEUED) are cancelled, so the wider content cannot leave the phone any
        // more, and the plan sends the narrowed projection with a higher version. What the recipient already holds
        // needs no mark: the grant is part of the planner's fingerprint, so the next plan compares every key and
        // replaces each copy whose content changed.
        val covered = if (contentChanged) coveredPairs.toSet() else emptySet()
        if (covered.isNotEmpty()) {
            markCancelledForResend(
                cancelQueuedItems { r ->
                    (r.recipient to r.objectKey) in covered && r.kind == Kinds.PROJECTION_UPSERT && grantId in r.effectiveGrantRefs
                },
            )
        }
        val uncovered = notCovered.filterNot { (recipient, key) -> alreadyRemoved(recipient, key) }.toSet()
        if (uncovered.isEmpty()) return 0
        cancelQueuedItems { r ->
            (r.recipient to r.objectKey) in uncovered && r.kind != Kinds.PROJECTION_REMOVE && grantId in r.effectiveGrantRefs
        }
        val self = selfIdProvider()
        for ((recipient, key) in uncovered) {
            val existingSent = data.inbox().sent(recipient, key)
            val removeVersion = maxOf(nowMs, (existingSent?.version ?: 0L) + 1L)
            // As in [revokeLocked]: the removal is recorded as waiting for the recipient's confirmation.
            updateSentRowOnRevoke(
                existingSent, recipient, key, isCoveredByOtherGrant = false, removeVersion = removeVersion,
                tracksPeerOutcomes = outbox.tracksPeerOutcomes,
            )?.let { data.inbox().putSent(it) }
            val (type, id) = key.split('/', limit = 2)
            val msg = MessageBuilder(self).build(recipient, Kinds.PROJECTION_REMOVE, type, id, removeVersion, "{}", nowMs, grantRef = grantId)
            val e = msg.envelope
            outbox.enqueue(OutboxItem(e.eventId, recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        }
        return uncovered.size
    }

    /** The keys [coverageChecker] can judge: days, activities and copies of shared plans. */
    private fun judgedByCoverage(objectKey: String): Boolean =
        objectKey.startsWith("daily/") || objectKey.startsWith("activity/") ||
            objectKey.startsWith(app.pulse4.training.PlanPublication.PLAN_KEY_PREFIX)

    /**
     * Is (recipient, object key) still shared by one of [coveringGrants]? Daily, activity and plan-copy keys only
     * ([judgedByCoverage]); other keys are never covered. Results are cached for the returned function's lifetime.
     */
    private fun coverageChecker(coveringGrants: List<ShareGrant>, nowMs: Long): (String, String) -> Boolean {
        val allGroups = groups()
        val effectiveRecipientsByGrant = coveringGrants.associateWith { other ->
            app.pulse4.sharing.MembershipPolicy.effectiveRecipients(other, other.groupId?.let(allGroups::get))
        }
        val zones = settings.privacyZones
        val dayObsCache = HashMap<LocalDate, List<app.pulse4.domain.MetricObservation>>()
        val actCache = HashMap<String, Pair<Activity, List<TrackPoint>>?>()
        val coveredCache = HashMap<Pair<String, String>, Boolean>()
        return { recipient: String, objectKey: String ->
            coveredCache.getOrPut(recipient to objectKey) {
                coveringGrants.any { other ->
                    if (recipient !in effectiveRecipientsByGrant.getValue(other)) return@any false
                    when {
                        objectKey.startsWith("daily/") -> {
                            val date = runCatchingCancellable { LocalDate.parse(objectKey.removePrefix("daily/")) }.getOrNull()
                                ?: return@any false
                            val dayObs = dayObsCache.getOrPut(date) {
                                ownerBodyView(
                                    data.observations().forDate(date.toString()).map { it.toDomain() },
                                    date.toString(),
                                    date.toString(),
                                )
                            }
                            app.pulse4.sharing.Projector.project(other, date, dayObs, nowMs) != null
                        }
                        // Kopie plánu: kryje ji jiný grant, který příjemci k plánu dává nějaké právo (A-02).
                        objectKey.startsWith(app.pulse4.training.PlanPublication.PLAN_KEY_PREFIX) ->
                            other.planRight(objectKey.removePrefix(app.pulse4.training.PlanPublication.PLAN_KEY_PREFIX)) != null
                        objectKey.startsWith("activity/") -> {
                            val actId = objectKey.removePrefix("activity/")
                            val actAndTrack = actCache.getOrPut(actId) {
                                val actRow = data.activities().get(actId) ?: return@getOrPut null
                                val act = runCatchingCancellable { json.decodeFromString(Activity.serializer(), actRow.json) }.getOrNull()
                                    ?: return@getOrPut null
                                val track = data.activities().track(actId)?.let {
                                    runCatchingCancellable {
                                        json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer()), it.json)
                                    }.getOrNull()
                                }.orEmpty()
                                act to track
                            } ?: return@any false
                            ActivityProjector.project(other, actAndTrack.first, actAndTrack.second, emptyList<LapIn>(), zones) != null
                        }
                        else -> false
                    }
                }
            }
        }
    }

    /** Recipients and object keys queued or delivered under [grantId]: from the outbox rows and the durable ledger. */
    private fun deliveredForGrant(grantId: String, grantRows: List<OutboxHead>): Map<String, List<String>> {
        val durableDelivered = deliveredKeysForGrant(grantId)
        val allRecipients = (durableDelivered.keys + grantRows.map { it.recipient }).distinct()
        return allRecipients.associateWith { r ->
            val fromOutbox = grantRows.filter { it.recipient == r }.map { "${it.objectType}/${it.objectId}" }
            (fromOutbox + durableDelivered[r].orEmpty()).distinct()
        }.filterValues { it.isNotEmpty() }
    }

    // R4-7: běží výhradně pod `planLock` – souběžný `planAndEnqueue` nesmí přepsat ledger `(R, "")` zpět na hash.
    private fun revokeLocked(grantId: String, nowMs: Long, reason: RevocationReason? = null): RevocationPlan? {
        val row = data.grants().get(grantId) ?: return null
        val g = json.decodeFromString(ShareGrant.serializer(), row.json)
        val self = selfIdProvider()
        val allOutbox = data.outbox().heads()
        val outboxSentRows = allOutbox.filter {
            grantId in parseGrantRefs(it.grantId) && it.state !in setOf("CANCELLED", "SUPERSEDED")
        }
        val durableDelivered = deliveredKeysForGrant(grantId)
        val allRecipients = (g.recipients + durableDelivered.keys + outboxSentRows.map { it.recipient }).distinct()
        val delivered = allRecipients.associateWith { r ->
            val fromOutbox = outboxSentRows.filter { it.recipient == r }.map { "${it.objectType}/${it.objectId}" }
            val fromDurable = durableDelivered[r].orEmpty()
            (fromOutbox + fromDurable).distinct()
        }
        val inNode = allOutbox.any { grantId in parseGrantRefs(it.grantId) && it.state == "STORED_IN_PROPAGATION" }
        val plan = Revocation.plan(g, nowMs, delivered, inNode, reason)
        saveGrantDirect(plan.revokedGrant)
        outbox.cancelForGrant(plan.cancelQueuedForGrantId)
        clearDeliveredKeys(grantId)
        val otherActiveGrants = effectiveGrants(nowMs).filter { it.id != grantId }
        val isCoveredByOtherGrant = coverageChecker(otherActiveGrants, nowMs)
        // R3-3: sent_projection řádek nemažeme ani u nekrytého klíče; nastavíme version = removeVersion a contentHash = "",
        // aby následný re-grant/upsert dostal removeVersion + 1 (> vN příjemce) a čistě nahradil případný REMOVE ve frontě.
        val sentVersions = HashMap<Pair<String, String>, Long>()
        val removeVersions = HashMap<Pair<String, String>, Long>()
        for ((recipient, keys) in delivered) {
            for (key in keys) {
                val existingSent = data.inbox().sent(recipient, key)
                if (existingSent != null) sentVersions[recipient to key] = existingSent.version
                val covered = isCoveredByOtherGrant(recipient, key)
                val removeVersion = maxOf(nowMs, (existingSent?.version ?: 0L) + 1L)
                if (!covered) removeVersions[recipient to key] = removeVersion
                val updatedSent = updateSentRowOnRevoke(
                    existing = existingSent,
                    recipient = recipient,
                    objectKey = key,
                    isCoveredByOtherGrant = covered,
                    removeVersion = removeVersion,
                    tracksPeerOutcomes = outbox.tracksPeerOutcomes,
                )
                if (updatedSent != null) {
                    data.inbox().putSent(updatedSent)
                }
            }
        }
        for (rq in plan.removalRequests) {
            if (isCoveredByOtherGrant(rq.recipient, rq.objectKey)) continue
            val (type, id) = rq.objectKey.split('/', limit = 2)
            val removeVersion = removeVersions[rq.recipient to rq.objectKey]
                ?: maxOf(nowMs, (sentVersions[rq.recipient to rq.objectKey] ?: 0L) + 1L)
            val msg = MessageBuilder(self).build(rq.recipient, Kinds.PROJECTION_REMOVE, type, id, removeVersion, "{}", nowMs, grantRef = grantId)
            val e = msg.envelope
            outbox.enqueue(OutboxItem(e.eventId, rq.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        }
        return plan
    }
}

internal fun isValidChildBodyComposition(type: MetricType, value: Double): Boolean {
    if (!value.isFinite()) return false
    return when (type) {
        MetricType.WEIGHT -> value in 1.0..400.0
        MetricType.BODY_FAT -> value in 0.5..90.0
        MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS -> value in 0.1..250.0
        MetricType.BODY_WATER -> value in 0.5..90.0
        MetricType.VISCERAL_FAT -> value in 0.0..60.0
        MetricType.VASCULAR_AGE, MetricType.METABOLIC_AGE -> value in 1.0..120.0
        MetricType.PULSE_WAVE_VELOCITY -> value in 1.0..30.0
        MetricType.BMR -> value in 200.0..10000.0
        MetricType.ECG_HR -> value in 20.0..300.0
        MetricType.ECG_QTC, MetricType.ECG_QRS -> value in 10.0..1000.0
        MetricType.ECG_AFIB, MetricType.ECG -> value in 0.0..1000.0
        else -> false
    }
}

internal fun isMultisportChildActivity(act: Activity): Boolean =
    ImportService.isMultisportLegId(act.id) ||
        "multisport-leg" in act.tags ||
        act.tags.any { it.startsWith("parent:") }

internal fun mergeActivityGrantsForRecipient(matching: List<ShareGrant>): ShareGrant {
    val sorted = matching.sortedBy { it.id }
    if (sorted.size == 1) return sorted.first()
    val mergedFields = sorted.flatMap { it.fields }.toSet()
    val mergedSources = if (sorted.any { it.sources == null }) null else sorted.flatMap { it.sources.orEmpty() }.toSet()
    return sorted.first().copy(fields = mergedFields, sources = mergedSources)
}

internal fun updateSentRowOnRevoke(
    existing: SentRow?,
    recipient: String,
    objectKey: String,
    isCoveredByOtherGrant: Boolean,
    removeVersion: Long,
    /** Evidence sleduje potvrzení příjemce: odebrání se zapíše jako čekající a krytý klíč porovná plánovač sám. */
    tracksPeerOutcomes: Boolean = false,
): SentRow? = when {
    isCoveredByOtherGrant -> if (tracksPeerOutcomes) null else existing?.copy(contentHash = "")
    else -> SentRow(
        recipient = recipient, objectKey = objectKey, version = removeVersion,
        contentHash = if (tracksPeerOutcomes) app.pulse4.sync.SentMarkers.pending(app.pulse4.sync.SentMarkers.REMOVED) else "",
    )
}

/**
 * Jednorázové datové migrace při startu služeb:
 * - RE-1: přepis uložených `pulse.delivery` hashů na `lxmf.delivery` z uložených veřejných klíčů
 * - RE-5: zachování `acceptWeightFromParent = true` pro existující ověřené dětské účty
 * - NEW-12: vyčištění dříve uložených vymyšlených hodnot (`staminaPct`, `performanceCondition`, prázdný výkon apod.)
 */
object ServiceMigrations {
    private const val KEY_IDENTITY_V1 = "migration.lxmf_identity_v1"
    private const val KEY_ACCEPT_WEIGHT_V1 = "migration.accept_weight_default_v1"
    private const val KEY_R3_5_REEMIT_V1 = "migration.r3_5_reemit_v1"
    private const val KEY_GUARDIAN_CONSENT_V1 = "migration.guardian_consent_v1"
    private const val KEY_FABRICATED_CLEANUP_V1 = "migration.fabricated_activity_cleanup_v1"
    internal const val KEY_FABRICATED_CLEANUP_V2 = "migration.fabricated_activity_cleanup_v2"
    internal const val KEY_FABRICATED_CLEANUP_FAILURES = "migration.fabricated_activity_cleanup_failures"

    /** G-07: id poslední aktivity z dokončené dávky; další běh pokračuje za ní místo od začátku. */
    private const val KEY_FABRICATED_CLEANUP_CURSOR = "migration.fabricated_activity_cleanup_cursor"

    /** G-07: úklid byl po opakovaných chybách vzdán (hodnota = kurzor, kde skončil); není to totéž co „hotovo“. */
    internal const val KEY_FABRICATED_CLEANUP_ABANDONED = "migration.fabricated_activity_cleanup_abandoned"

    /** Ostatní klíče stavu úklidu; obnova starší zálohy je smaže spolu s [KEY_FABRICATED_CLEANUP_V2], aby úklid proběhl znovu. */
    internal val FABRICATED_CLEANUP_STATE_KEYS = listOf(
        KEY_FABRICATED_CLEANUP_V1, KEY_FABRICATED_CLEANUP_FAILURES, KEY_FABRICATED_CLEANUP_CURSOR, KEY_FABRICATED_CLEANUP_ABANDONED,
    )
    private const val MAX_CLEANUP_FAILURES = 3
    private const val CLEANUP_WORK_NAME = "fabricated-activity-cleanup"
    private const val CLEANUP_INITIAL_DELAY_MS = 3L * 60_000L
    internal const val CLEANUP_BATCH_YIELD_MS = 60L
    private val FOOT_SPORTS = setOf(Sport.RUNNING, Sport.WALKING, Sport.HIKING)

    private val identityMigrationLock = Any()
    private val fabricatedCleanupLock = Any()

    internal fun hasSelfIdentity(secrets: SecretStore): Boolean =
        secrets.has(SecretStore.RETICULUM_IDENTITY)

    internal fun needsDeferredMigration(sl: ServiceLocator): Boolean = needsDeferredMigration(sl.settings)

    internal fun needsDeferredMigration(settings: Settings): Boolean =
        settings.getRaw(KEY_IDENTITY_V1) == null ||
            settings.getRaw(KEY_ACCEPT_WEIGHT_V1) == null ||
            settings.getRaw(KEY_R3_5_REEMIT_V1) == null ||
            settings.getRaw(KEY_GUARDIAN_CONSENT_V1) == null

    internal fun deriveSelfIdentityFromSecrets(secrets: SecretStore): Pair<String, String>? {
        val privateKeyB64 = secrets.getString(SecretStore.RETICULUM_IDENTITY) ?: return null
        val privBytes = runCatchingCancellable { java.util.Base64.getDecoder().decode(privateKeyB64) }.getOrNull() ?: return null
        if (privBytes.size < 32) return null
        val edPriv = org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(privBytes, 0)
        val edPub = edPriv.generatePublicKey()
        val xSeed = MessageDigest.getInstance("SHA-256").digest(privBytes)
        val xPriv = org.bouncycastle.crypto.params.X25519PrivateKeyParameters(xSeed, 0)
        val xPub = xPriv.generatePublicKey()
        val pubKey64 = xPub.encoded + edPub.encoded
        val publicKeyB64 = java.util.Base64.getEncoder().encodeToString(pubKey64)
        val (lxmfHash, _) = deriveDeliveryHashes(publicKeyB64)
        return publicKeyB64 to lxmfHash
    }

    fun deriveDeliveryHashes(publicKeyB64: String): Pair<String, String> {
        val pubBytes = runCatchingCancellable { java.util.Base64.getDecoder().decode(publicKeyB64) }.getOrNull()
            ?: publicKeyB64.toByteArray(Charsets.UTF_8)
        val pub64 = if (pubBytes.size >= 64) pubBytes.copyOf(64) else ByteArray(64).also {
            System.arraycopy(pubBytes, 0, it, 0, minOf(pubBytes.size, 64))
        }
        val sha256 = MessageDigest.getInstance("SHA-256")
        val identHash = sha256.digest(pub64).copyOf(16)
        val lxmfNameHash = sha256.digest("lxmf.delivery".toByteArray(Charsets.UTF_8)).copyOf(10)
        val legacyNameHash = sha256.digest("pulse.delivery".toByteArray(Charsets.UTF_8)).copyOf(10)
        val lxmfHex = sha256.digest(lxmfNameHash + identHash).copyOf(16).joinToString("") { "%02x".format(it) }
        val legacyHex = sha256.digest(legacyNameHash + identHash).copyOf(16).joinToString("") { "%02x".format(it) }
        return lxmfHex to legacyHex
    }

    private fun rebuildQueuedPayload(
        db: AppDatabase,
        env: app.pulse4.sync.Envelope,
        fallbackPayload: String,
        mapJsonHashes: (String) -> String,
    ): String = when (env.kind) {
        Kinds.MEMBERSHIP_UPDATE, Kinds.ADMIN_HANDOVER_REQUEST, Kinds.ADMIN_HANDOVER_ACCEPT -> {
            val groupRow = db.grants().group(env.objectId)
            if (groupRow != null && groupRow.version == env.objectVersion) groupRow.json else mapJsonHashes(fallbackPayload)
        }
        Kinds.FAMILY_LINK_REQUEST, Kinds.FAMILY_LINK_RESPONSE -> {
            val linkRow = db.familyLinks().get(env.objectId)
            if (linkRow != null && linkRow.version == env.objectVersion) linkRow.json else mapJsonHashes(fallbackPayload)
        }
        // PLAN_REVISION nese kopii plánu pro konkrétního diváka (jeho právo, případné zkrácení; A-02), ne uloženou
        // revizi: přepíší se jen ID v ní (větev else).
        Kinds.PLAN_PROPOSAL -> {
            db.plans().proposal(env.objectId)?.json ?: mapJsonHashes(fallbackPayload)
        }
        else -> mapJsonHashes(fallbackPayload)
    }

    fun migrateLegacyPulseIdentities(
        db: AppDatabase,
        settings: Settings,
        selfPublicKeyB64: String,
        json: kotlinx.serialization.json.Json = Wire.json,
    ): Int = synchronized(identityMigrationLock) {
        val hashMap = LinkedHashMap<String, String>()
        val selfHashes: Pair<String, String>? = if (selfPublicKeyB64.isNotBlank()) {
            deriveDeliveryHashes(selfPublicKeyB64).also { (lxmf, legacy) ->
                if (legacy != lxmf) hashMap[legacy] = lxmf
            }
        } else null
        val contacts = db.contacts().allNow()
        for (c in contacts) {
            if (c.publicKeyB64.isBlank()) continue
            val (lxmf, legacy) = deriveDeliveryHashes(c.publicKeyB64)
            if (legacy != lxmf && (c.identity == legacy || c.identity == lxmf)) {
                hashMap[legacy] = lxmf
            }
        }
        if (hashMap.isEmpty()) {
            if (selfPublicKeyB64.isNotBlank()) {
                settings.put(KEY_IDENTITY_V1, "1")
            }
            return@synchronized 0
        }
        fun mapId(id: String): String = hashMap[id] ?: id
        fun mapJsonHashes(raw: String): String {
            var out = raw
            for ((oldH, newH) in hashMap) {
                if (oldH in out) out = out.replace("\"$oldH\"", "\"$newH\"")
            }
            return out
        }

        var migrated = 0
        db.runInTransaction {
            val contactById = HashMap<String, ContactRow>(contacts.size)
            for (c in contacts) contactById[c.identity] = c
            for (c in contacts) {
                val newId = mapId(c.identity)
                if (newId != c.identity) {
                    val existing = contactById[newId]
                    if (existing == null || c.verifiedAtMs > existing.verifiedAtMs) {
                        val updated = c.copy(identity = newId)
                        db.contacts().upsert(updated)
                        contactById[newId] = updated
                    }
                    db.contacts().delete(c.identity)
                    contactById.remove(c.identity)
                    migrated++
                }
            }
            for (row in db.grants().allNow()) {
                val g = runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), row.json) }.getOrNull() ?: continue
                val newOwner = mapId(g.ownerId)
                val newRecipients = g.recipients.mapTo(LinkedHashSet()) { mapId(it) }
                if (newOwner != g.ownerId || newRecipients != g.recipients) {
                    val updated = g.copy(ownerId = newOwner, recipients = newRecipients)
                    db.grants().upsert(row.copy(json = json.encodeToString(ShareGrant.serializer(), updated)))
                    migrated++
                }
            }
            for (row in db.grants().groupsNow()) {
                val g = runCatchingCancellable { json.decodeFromString(Group.serializer(), row.json) }.getOrNull() ?: continue
                val newOwnerId = mapId(g.ownerId)
                val newAdminId = mapId(g.adminId)
                val newMembers = g.members.mapTo(LinkedHashSet()) { mapId(it) }
                val newAdmins = g.admins.mapTo(LinkedHashSet()) { mapId(it) }
                val newHandover = g.pendingAdminHandover?.let { h ->
                    h.copy(
                        targetMemberId = mapId(h.targetMemberId),
                        initiatedBy = mapId(h.initiatedBy),
                    )
                }
                if (
                    newOwnerId != g.ownerId ||
                    newAdminId != g.adminId ||
                    newMembers != g.members ||
                    newAdmins != g.admins ||
                    newHandover != g.pendingAdminHandover
                ) {
                    val updated = g.copy(
                        ownerId = newOwnerId,
                        adminId = newAdminId,
                        members = newMembers,
                        admins = newAdmins,
                        pendingAdminHandover = newHandover,
                    )
                    db.grants().upsertGroup(row.copy(json = json.encodeToString(Group.serializer(), updated)))
                    migrated++
                }
            }
            for (row in db.familyLinks().allNow()) {
                val newP = mapId(row.parentId)
                val newC = mapId(row.childId)
                val newJson = mapJsonHashes(row.json)
                if (newP != row.parentId || newC != row.childId || newJson != row.json) {
                    db.familyLinks().upsert(row.copy(parentId = newP, childId = newC, json = newJson))
                    migrated++
                }
            }
            for (row in db.pendingRequests().allNow()) {
                val newFrom = mapId(row.fromId)
                val newTo = mapId(row.toId)
                val newJson = mapJsonHashes(row.json)
                if (newFrom != row.fromId || newTo != row.toId || newJson != row.json) {
                    db.pendingRequests().upsert(row.copy(fromId = newFrom, toId = newTo, json = newJson))
                    migrated++
                }
            }
            for (row in db.plans().allRevisions()) {
                val newJson = mapJsonHashes(row.json)
                if (newJson != row.json) {
                    db.plans().replaceRevision(row.copy(json = newJson))
                    migrated++
                }
            }
            for (row in db.plans().allProposalsNow()) {
                val newJson = mapJsonHashes(row.json)
                if (newJson != row.json) {
                    db.plans().putProposal(row.copy(json = newJson))
                    migrated++
                }
            }
            // R3-5: Čekající (QUEUED) položky s legacy ID nerušíme, ale přepíšeme z aktuálního stavu DB s platným contentHash.
            for (row in db.outbox().all()) {
                if (
                    row.state == app.pulse4.sync.DeliveryState.CANCELLED.name ||
                    row.state == app.pulse4.sync.DeliveryState.SUPERSEDED.name ||
                    row.state == app.pulse4.sync.DeliveryState.ACKED.name
                ) {
                    continue
                }
                val newRec = mapId(row.recipient)
                val decoded = runCatchingCancellable { Wire.decode(row.wire) }.getOrNull()
                val newWire = if (decoded != null) {
                    val e = decoded.envelope
                    val mappedAuthor = mapId(e.author)
                    val mappedRecipient = mapId(e.recipient)
                    val newPayload = if (row.state == app.pulse4.sync.DeliveryState.QUEUED.name) {
                        rebuildQueuedPayload(db, e, decoded.payload, ::mapJsonHashes)
                    } else {
                        decoded.payload
                    }
                    val newHash = if (newPayload != decoded.payload) Wire.hashOf(newPayload) else e.contentHash
                    if (
                        mappedAuthor != e.author ||
                        mappedRecipient != e.recipient ||
                        newPayload != decoded.payload ||
                        newHash != e.contentHash
                    ) {
                        Wire.encode(
                            decoded.copy(
                                envelope = e.copy(
                                    author = mappedAuthor,
                                    recipient = mappedRecipient,
                                    contentHash = newHash,
                                ),
                                payload = newPayload,
                            )
                        )
                    } else row.wire
                } else row.wire
                if (newRec != row.recipient || !newWire.contentEquals(row.wire)) {
                    db.outbox().update(row.copy(recipient = newRec, wire = newWire))
                    migrated++
                }
            }
            for (row in db.inbox().allSentNow()) {
                val newRec = mapId(row.recipient)
                if (newRec != row.recipient) {
                    val existing = db.inbox().sent(newRec, row.objectKey)
                    if (existing == null || row.version > existing.version) {
                        db.inbox().putSent(row.copy(recipient = newRec))
                    }
                    db.inbox().deleteSent(row.recipient, row.objectKey)
                    migrated++
                }
            }
            for (row in db.inbox().allReceivedNow()) {
                val newAuthor = mapId(row.author)
                val newPayload = mapJsonHashes(row.payload)
                if (newAuthor != row.author) {
                    val existing = db.inbox().received(newAuthor, row.objectType, row.objectId)
                    if (existing == null || row.version > existing.version) {
                        db.inbox().putObject(row.copy(author = newAuthor, payload = newPayload))
                    } else {
                        val existingPayload = mapJsonHashes(existing.payload)
                        if (existingPayload != existing.payload) {
                            db.inbox().putObject(existing.copy(payload = existingPayload))
                        }
                    }
                    db.inbox().removeObject(row.author, row.objectType, row.objectId)
                    migrated++
                } else if (newPayload != row.payload) {
                    db.inbox().putObject(row.copy(payload = newPayload))
                    migrated++
                }
            }
            for ((oldH, newH) in hashMap) {
                db.inbox().updateReceiptAuthor(oldH, newH)
                db.deliveredKeys().renameRecipient(oldH, newH)
                db.deliveredKeys().deleteForRecipient(oldH)
            }
            val childRec = db.settings().get("childRecipientIdentity")
            if (!childRec.isNullOrBlank()) {
                val mapped = mapId(childRec)
                if (mapped != childRec) {
                    db.settings().put(SettingRow("childRecipientIdentity", mapped))
                    migrated++
                }
            }
            for (s in db.settings().allNow()) {
                if (s.key.startsWith("delivered_keys.")) {
                    val newVal = mapJsonHashes(s.value)
                    if (newVal != s.value) {
                        db.settings().put(s.copy(value = newVal))
                        migrated++
                    }
                }
            }
            if (selfHashes != null && db.settings().get(Settings.KEY_OWN_PLAN_ID).isNullOrBlank()) {
                val (selfLxmf, selfLegacy) = selfHashes
                val legacyPlanId = "plan-${selfLegacy.take(8)}"
                val resolvedPlanId = if (db.plans().head(legacyPlanId) != null) {
                    legacyPlanId
                } else {
                    "plan-${selfLxmf.take(8)}"
                }
                db.settings().put(SettingRow(Settings.KEY_OWN_PLAN_ID, resolvedPlanId))
            }
        }
        settings.reloadFromDb()
        if (selfPublicKeyB64.isNotBlank()) {
            settings.put(KEY_IDENTITY_V1, "1")
        }
        return@synchronized migrated
    }

    /**
     * R4-2: Produkční napojení R3-5 re-emitu na [ShareService]. `MEMBERSHIP_UPDATE` nese vždy celý aktuální kruh
     * (stejná verze), ale posílá se jen příjemcům bez aktivní zprávy – nikdy ne zkrácený `members`.
     */
    internal fun reemitPendingControlMessages(
        db: AppDatabase,
        selfId: String,
        shareService: ShareService,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = reemitPendingControlMessages(
        db = db,
        selfId = selfId,
        nowMs = nowMs,
        emitFamilyLinkRequest = { link, ts ->
            shareService.emitFamilyLinkRequest(link, ts, selfOverride = selfId)
        },
        emitAdminHandoverRequest = { group, target, ts ->
            shareService.emitAdminHandoverRequest(group, target, ts, selfOverride = selfId)
        },
        broadcastMembershipUpdate = { group, missingRecipients, ts ->
            shareService.broadcastMembershipUpdate(group, ts, selfOverride = selfId, recipients = missingRecipients)
        },
        reemitConsentRequests = { ts -> shareService.consent.reemitPendingRequests(selfId, ts) },
    )

    /**
     * R3-5: Po migraci znovu zařadí čekající nebo dříve zrušené jednorázové řídicí zprávy
     * (`FAMILY_LINK_REQUEST`, `ADMIN_HANDOVER_REQUEST`, `MEMBERSHIP_UPDATE`) s novou adresou.
     */
    internal fun reemitPendingControlMessages(
        db: AppDatabase,
        selfId: String,
        nowMs: Long = System.currentTimeMillis(),
        emitFamilyLinkRequest: (FamilyLink, Long) -> Unit,
        emitAdminHandoverRequest: (Group, String, Long) -> Unit,
        broadcastMembershipUpdate: (Group, Set<String>, Long) -> Unit,
        reemitConsentRequests: (Long) -> Int = { 0 },
        json: kotlinx.serialization.json.Json = Wire.json,
    ): Int {
        if (selfId.isBlank()) return 0
        val activeStates = setOf(
            app.pulse4.sync.DeliveryState.QUEUED.name,
            app.pulse4.sync.DeliveryState.HANDED_TO_TRANSPORT.name,
            app.pulse4.sync.DeliveryState.STORED_IN_PROPAGATION.name,
            app.pulse4.sync.DeliveryState.ACKED.name,
        )
        val outboxRows = db.outbox().heads()
        var reemitted = 0

        // Pending link requests this device initiated (parent -> child or child -> parent).
        for (row in db.familyLinks().allNow()) {
            if (row.status != FamilyLinkStatus.PENDING.name) continue
            val link = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), row.json) }.getOrNull() ?: continue
            if (link.initiator != selfId) continue
            val hasActive = outboxRows.any {
                it.kind == Kinds.FAMILY_LINK_REQUEST &&
                    it.objectId == link.id &&
                    it.recipient == link.counterparty &&
                    it.state in activeStates
            }
            if (!hasActive) {
                emitFamilyLinkRequest(link, nowMs)
                reemitted++
            }
        }

        // PENDING guardian consent requests lacking an active outbox item (per addressed guardian).
        reemitted += reemitConsentRequests(nowMs)

        val groupsById = db.grants().groupsNow().mapNotNull { row ->
            runCatchingCancellable { json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
        }.associateBy { it.id }

        val groupsWithCancelledMembership = outboxRows
            .filter { it.kind == Kinds.MEMBERSHIP_UPDATE && it.state == app.pulse4.sync.DeliveryState.CANCELLED.name }
            .mapTo(LinkedHashSet()) { it.objectId }
        val emittedMembershipGroupIds = HashSet<String>()

        for ((groupId, group) in groupsById) {
            if (group.dissolved) continue
            val handover = group.pendingAdminHandover
            if (handover != null && handover.initiatedBy == selfId && nowMs <= handover.expiresAtMs && handover.targetMemberId in group.members) {
                val hasActiveHandover = outboxRows.any {
                    it.kind == Kinds.ADMIN_HANDOVER_REQUEST &&
                        it.objectId == group.id &&
                        it.objectVersion == group.version &&
                        it.recipient == handover.targetMemberId &&
                        it.state in activeStates
                }
                if (!hasActiveHandover) {
                    val missingMembershipRecipients = (group.members - selfId).filterTo(LinkedHashSet()) { r ->
                        outboxRows.none {
                            it.kind == Kinds.MEMBERSHIP_UPDATE &&
                                it.objectId == group.id &&
                                it.objectVersion == group.version &&
                                it.recipient == r &&
                                it.state in activeStates
                        }
                    }
                    if (missingMembershipRecipients.isNotEmpty()) {
                        broadcastMembershipUpdate(group, missingMembershipRecipients, nowMs)
                        emittedMembershipGroupIds.add(group.id)
                        reemitted++
                    }
                    emitAdminHandoverRequest(group, handover.targetMemberId, nowMs + 1L)
                    reemitted++
                }
            }
            if (groupId in groupsWithCancelledMembership && selfId in group.effectiveAdmins) {
                if (groupId !in emittedMembershipGroupIds) {
                    val missingRecipients = (group.members - selfId).filterTo(LinkedHashSet()) { r ->
                        outboxRows.none {
                            it.kind == Kinds.MEMBERSHIP_UPDATE &&
                                it.objectId == group.id &&
                                it.objectVersion == group.version &&
                                it.recipient == r &&
                                it.state in activeStates
                        }
                    }
                    if (missingRecipients.isNotEmpty()) {
                        broadcastMembershipUpdate(group, missingRecipients, nowMs)
                        emittedMembershipGroupIds.add(groupId)
                        reemitted++
                    }
                }
                outboxRows
                    .filter { it.kind == Kinds.MEMBERSHIP_UPDATE && it.objectId == groupId && it.state == app.pulse4.sync.DeliveryState.CANCELLED.name }
                    .forEach { oldRow ->
                        db.outbox().find(oldRow.eventId)?.let { db.outbox().update(it.copy(state = app.pulse4.sync.DeliveryState.SUPERSEDED.name)) }
                    }
            }
        }
        return reemitted
    }

    /**
     * One-time guardian-consent migration (`migration.guardian_consent_v1`). A legacy checkbox timestamp is never
     * evidence of a guardian's consent:
     *  - a VERIFIED legacy link where this device is the MINOR child -> MINOR (source MIGRATION, locked to that
     *    guardian); its legacy grants/circles are kept but not effective until a guardian approves them;
     *  - a stored legacy `ownAgeProfile == MINOR` stays MINOR;
     *  - a FRESH install (the database was created by this version: [AppDatabase.KEY_FRESH_INSTALL] is present)
     *    -> UNKNOWN, the first-run question is shown;
     *  - everyone else is an upgraded install (product decision: no existing user is a child) -> ADULT
     *    (source MIGRATION), no question; all existing and new sharing is effective.
     * An already stored v2 record is never overwritten.
     */
    fun migrateGuardianConsent(db: AppDatabase, settings: Settings, selfId: String, nowMs: Long = System.currentTimeMillis()) {
        if (settings.getRaw(KEY_GUARDIAN_CONSENT_V1) != null) return
        val age = settings.ageProfileManager
        if (!age.hasRecord()) {
            val guardianLinks = db.familyLinks().allNow()
                .mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }
                .filter { it.status == FamilyLinkStatus.VERIFIED && it.childId == selfId && it.childAgeProfile == AgeProfile.MINOR }
            val legacy = settings.getRaw(AgeProfileManager.KEY_LEGACY_OWN_AGE)
            val freshInstall = settings.getRaw(AppDatabase.KEY_FRESH_INSTALL) != null
            when {
                guardianLinks.isNotEmpty() -> {
                    val founder = guardianLinks.minWith(compareBy({ it.verifiedAtMs ?: Long.MAX_VALUE }, { it.id }))
                    age.initializeIfAbsent(AgeProfileRecord(AgeState.MINOR, AgeSource.MIGRATION, nowMs, founder.parentId))
                    age.markGuardianLinkVerified()
                }
                legacy == AgeProfile.MINOR.name ->
                    age.initializeIfAbsent(AgeProfileRecord(AgeState.MINOR, AgeSource.MIGRATION, nowMs))
                freshInstall ->
                    age.initializeIfAbsent(AgeProfileRecord(AgeState.UNKNOWN, AgeSource.MIGRATION, nowMs))
                else ->
                    age.initializeIfAbsent(AgeProfileRecord(AgeState.ADULT, AgeSource.MIGRATION, nowMs))
            }
        }
        settings.put(KEY_GUARDIAN_CONSENT_V1, "1")
    }

    fun migrateAcceptWeightDefaultIfVerified(db: AppDatabase, settings: Settings, selfId: String) {
        if (settings.getRaw(KEY_ACCEPT_WEIGHT_V1) != null) return
        if (settings.getRaw("acceptWeightFromParent") == null) {
            val hasVerifiedChildLink = db.familyLinks().allNow().any {
                it.status == FamilyLinkStatus.VERIFIED.name && it.childId == selfId
            }
            if (hasVerifiedChildLink) {
                settings.acceptWeightFromParent = true
            }
        }
        settings.put(KEY_ACCEPT_WEIGHT_V1, "1")
    }

    internal fun isFabricated1KmLaps(act: Activity): Boolean {
        val laps = act.laps
        if (laps.isEmpty()) return false
        val dist = act.distanceM ?: return false
        val moving = act.movingTimeS ?: return false
        if (dist < 1000.0 || moving <= 0.0) return false
        val fullKm = (dist / 1000.0).toInt().coerceIn(1, 50)
        if (laps.size != fullKm) return false
        val basePace = moving / (dist / 1000.0)
        return laps.all { lap ->
            val k = lap.index
            val expectedDur = basePace * (1.0 + kotlin.math.sin(k * 1.3) * 0.035)
            lap.distanceM == 1000.0 &&
                lap.descentM == null &&
                lap.maxSpeedMps == null &&
                lap.caloriesKcal == null &&
                kotlin.math.abs(lap.durationS - expectedDur) < 0.05
        }
    }

    fun cleanLegacyFabricatedActivity(
        act: Activity,
        track: List<TrackPoint>,
        reparsedFit: ParsedFit? = null,
    ): Pair<Activity, List<TrackPoint>> {
        var cleanedTrack = if (reparsedFit != null && reparsedFit.points.isNotEmpty()) {
            reparsedFit.points
        } else {
            track.map { pt ->
                if (pt.staminaPct != null || pt.staminaPotentialPct != null || pt.performanceCondition != null) {
                    pt.copy(staminaPct = null, staminaPotentialPct = null, performanceCondition = null)
                } else pt
            }
        }
        val cleanedAct = if (reparsedFit != null) {
            val mappedLaps = reparsedFit.laps.mapIndexed { idx, l ->
                val lDur = ((l.endMs - l.startMs) / 1000.0).coerceAtLeast(1.0)
                app.pulse4.domain.ActivityLap(
                    index = idx + 1,
                    startUtcMs = l.startMs,
                    endUtcMs = l.endMs,
                    durationS = lDur,
                    distanceM = l.distanceM,
                    avgHeartRate = l.avgHeartRate,
                    maxHeartRate = l.maxHeartRate,
                    avgSpeedMps = l.avgSpeedMps ?: l.distanceM?.let { it / lDur },
                    maxSpeedMps = l.maxSpeedMps,
                    ascentM = l.ascentM,
                    descentM = l.descentM,
                    avgCadence = l.avgCadence,
                    avgPowerW = l.avgPowerW,
                    caloriesKcal = l.caloriesKcal,
                )
            }
            act.copy(
                laps = mappedLaps,
                avgCadence = reparsedFit.avgCadence ?: act.avgCadence,
                maxCadence = reparsedFit.maxCadence ?: act.maxCadence,
                powerZoneTimesS = if (act.avgPowerW == null) emptyList() else act.powerZoneTimesS,
            )
        } else {
            val strippedLaps = if (isFabricated1KmLaps(act)) emptyList() else act.laps
            val normalizedLaps = if (
                strippedLaps.isNotEmpty() &&
                act.sport in FOOT_SPORTS &&
                act.avgCadence != null &&
                act.avgCadence!! >= 110.0
            ) {
                val lapCads = strippedLaps.mapNotNull { it.avgCadence?.takeIf { c -> c > 0.0 } }
                if (lapCads.isNotEmpty()) {
                    val avgLapCad = lapCads.average()
                    if (avgLapCad in 40.0..120.0 && kotlin.math.abs(act.avgCadence!! - avgLapCad * 2.0) <= act.avgCadence!! * 0.25) {
                        strippedLaps.map { l -> l.avgCadence?.let { c -> l.copy(avgCadence = c * 2.0) } ?: l }
                    } else strippedLaps
                } else strippedLaps
            } else strippedLaps
            if (act.sport in FOOT_SPORTS && act.avgCadence != null && act.avgCadence!! >= 110.0) {
                val trackCads = cleanedTrack.mapNotNull { it.cadence?.takeIf { c -> c > 0 } }
                if (trackCads.isNotEmpty()) {
                    val avgTrackCad = trackCads.average()
                    if (avgTrackCad in 40.0..120.0 && kotlin.math.abs(act.avgCadence!! - avgTrackCad * 2.0) <= act.avgCadence!! * 0.25) {
                        cleanedTrack = cleanedTrack.map { pt -> pt.cadence?.let { c -> pt.copy(cadence = c * 2) } ?: pt }
                    }
                }
            }
            act.copy(
                laps = normalizedLaps,
                powerZoneTimesS = if (act.avgPowerW == null) emptyList() else act.powerZoneTimesS,
            )
        }
        return cleanedAct to cleanedTrack
    }

    fun migrateLegacyFabricatedActivities(
        sl: ServiceLocator,
        batchSize: Int = 25,
        yieldBetweenBatchesMs: Long = 0L,
        isActive: () -> Boolean = { true },
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> },
    ): Int = migrateLegacyFabricatedActivities(
        db = sl.db,
        settings = sl.settings,
        fitDir = File(sl.context.noBackupFilesDir, "fit"),
        decryptFit = { sl.sealedFiles.open(it) },
        batchSize = batchSize,
        yieldBetweenBatchesMs = yieldBetweenBatchesMs,
        isActive = isActive,
        onProgress = onProgress,
        fitIndex = FabricatedCleanupFitIndex.sealedIn(File(sl.context.noBackupFilesDir, "fit"), sl.sealedFiles::seal, sl.sealedFiles::open),
    )

    private data class UnindexedFitEntry(
        val file: File,
        val sessions: List<FitSessionIndex>,
    )

    internal fun migrateLegacyFabricatedActivities(
        db: AppDatabase,
        settings: Settings,
        fitDir: File,
        decryptFit: (ByteArray) -> ByteArray,
        batchSize: Int = 25,
        yieldBetweenBatchesMs: Long = 0L,
        isActive: () -> Boolean = { true },
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> },
        fitIndex: FabricatedCleanupFitIndex = FabricatedCleanupFitIndex.inMemory(),
    ): Int = synchronized(fabricatedCleanupLock) {
        if (settings.getRaw(KEY_FABRICATED_CLEANUP_V2) != null) return@synchronized 0
        // G-07: pevné pořadí a uložený kurzor; přerušený běh (limit úlohy, konec procesu) naváže, kde skončil.
        val allIds = db.activities().allIds().sorted()
        val cursor = settings.getRaw(KEY_FABRICATED_CLEANUP_CURSOR)
        val pendingIds = if (cursor == null) allIds else allIds.filter { it > cursor }
        if (allIds.isEmpty()) {
            settings.put(KEY_FABRICATED_CLEANUP_V1, "1")
            settings.put(KEY_FABRICATED_CLEANUP_V2, "1")
            fitIndex.clear()
            return@synchronized 0
        }
        val trackSerializer = kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer())

        val referencedFitHashes = allIds.mapNotNullTo(HashSet()) { id ->
            id.removePrefix("fit-").substringBefore("-s").takeIf { id.startsWith("fit-") }
        }
        // R3-2: Lehký index pouze (startTime + sport) ze SessionMesg bez držení TrackPointů v paměti.
        // G-07: index se průběžně ukládá a zastavená úloha skončí i uprostřed indexace ([FabricatedCleanupFitIndex]).
        val unindexedByStartMs = HashMap<Long, MutableList<UnindexedFitEntry>>()
        if (pendingIds.any { it.startsWith("garmin-") } && fitDir.isDirectory) {
            val extraFitFiles = fitDir.listFiles { f ->
                f.isFile && f.name.endsWith(".fit.enc") && f.name.removeSuffix(".fit.enc") !in referencedFitHashes
            }.orEmpty().sortedBy { it.name }
            val indexed = fitIndex.build(extraFitFiles, isActive) { f ->
                try {
                    FitImporter.parseSessionIndex(decryptFit(f.readBytes()))
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    PLog.w("ServiceMigrations", t) { "Skipping unreadable FIT file ${f.name} during index" }
                    null
                }
            }
            for ((f, sessions) in indexed) {
                val first = sessions.firstOrNull() ?: continue
                unindexedByStartMs.getOrPut(first.startMs) { ArrayList(1) }.add(UnindexedFitEntry(f, sessions))
            }
        }

        fun findMatchingGarminFitFile(act: Activity, sessionIdx: Int): File? {
            if (unindexedByStartMs.isEmpty()) return null
            unindexedByStartMs[act.startUtcMs]?.firstOrNull { entry ->
                entry.sessions.getOrNull(sessionIdx)?.sport == act.sport
            }?.let { return it.file }
            for ((startMs, entries) in unindexedByStartMs) {
                if (kotlin.math.abs(startMs - act.startUtcMs) <= 2_000L) {
                    entries.firstOrNull { entry ->
                        entry.sessions.getOrNull(sessionIdx)?.sport == act.sport
                    }?.let { return it.file }
                }
            }
            return null
        }

        // Max. 1 plně rozparsovaný FIT soubor v paměti v jeden okamžik (R3-2).
        var currentParsedFile: File? = null
        var currentParsedSessions: List<ParsedFit>? = null
        fun parseSingleFitFile(f: File): List<ParsedFit>? {
            if (currentParsedFile == f) return currentParsedSessions
            currentParsedFile = null
            currentParsedSessions = null
            val parsed = try {
                val bytes = decryptFit(f.readBytes())
                (FitImporter.parse(bytes) as? FitResult.Ok)?.sessions
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                PLog.w("ServiceMigrations", t) { "Skipping corrupt or oversized FIT file ${f.name}" }
                null
            }
            if (parsed != null) {
                currentParsedFile = f
                currentParsedSessions = parsed
            }
            return parsed
        }

        var cleanedCount = 0
        var processed = allIds.size - pendingIds.size
        val effectiveBatchSize = batchSize.coerceAtLeast(1)
        for (batchIds in pendingIds.chunked(effectiveBatchSize)) {
            // G-07: zastavená úloha skončí mezi dávkami; hotové dávky drží kurzor.
            if (!isActive()) throw CancellationException("Fabricated activity cleanup stopped")
            val updatedActivities = ArrayList<ActivityRow>()
            val updatedTracks = ArrayList<TrackRow>()

            // Keystore decrypt + FIT parse probíhá vždy mimo DB transakci (N-14).
            for (id in batchIds) {
                val row = db.activities().get(id) ?: continue
                val act = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrNull() ?: continue
                val trackRow = db.activities().track(id)
                val track = trackRow?.let {
                    runCatchingCancellable { Wire.json.decodeFromString(trackSerializer, it.json) }.getOrNull()
                }.orEmpty()
                val sessionIdx = id.substringAfter("-s", "").toIntOrNull() ?: 0
                val fitHash = id.removePrefix("fit-").substringBefore("-s").takeIf { id.startsWith("fit-") }
                val targetFile = fitHash?.let { h -> File(fitDir, "$h.fit.enc").takeIf { it.exists() } }
                    ?: if (id.startsWith("garmin-")) findMatchingGarminFitFile(act, sessionIdx) else null
                val reparsed = targetFile?.let { f -> parseSingleFitFile(f)?.getOrNull(sessionIdx) }

                val (newAct, newTrack) = cleanLegacyFabricatedActivity(act, track, reparsed)
                if (newAct != act) {
                    updatedActivities.add(newAct.toRow(Wire.json.encodeToString(Activity.serializer(), newAct)))
                }
                if (trackRow != null && newTrack != track) {
                    updatedTracks.add(TrackRow(id, Wire.json.encodeToString(trackSerializer, newTrack)))
                }
            }

            // Kurzor se ukládá ve stejné transakci jako dávka.
            runMigrationStep(db, settings, "fabricatedCleanupBatch") {
                updatedActivities.forEach { db.activities().upsert(it) }
                updatedTracks.forEach { db.activities().upsertTrack(it) }
                settings.put(KEY_FABRICATED_CLEANUP_CURSOR, batchIds.last())
            }.also { committed -> check(committed) { "Fabricated activity cleanup batch was not written" } }
            cleanedCount += updatedActivities.size + updatedTracks.size
            processed += batchIds.size
            onProgress(processed, allIds.size)
            // Let foreground work (Keystore decrypts, DB reads of the UI) interleave between batches.
            if (yieldBetweenBatchesMs > 0L && processed < allIds.size) Thread.sleep(yieldBetweenBatchesMs)
        }
        currentParsedFile = null
        currentParsedSessions = null
        settings.put(KEY_FABRICATED_CLEANUP_V1, "1")
        settings.put(KEY_FABRICATED_CLEANUP_V2, "1")
        fitIndex.clear()
        return@synchronized cleanedCount
    }

    /**
     * Spustí úklid a počítá jen skutečné chyby (G-07). Dřív se čítač zvedal před každým během, takže i běh ukončený
     * limitem úlohy nebo koncem procesu byl „selhání“ a po třech se úklid zapsal jako hotový, přestože zbytek nikdy
     * neproběhl. Teď přerušený běh naváže podle kurzoru a vzdaný úklid se zapíše zvlášť ([KEY_FABRICATED_CLEANUP_ABANDONED]),
     * ne jako „hotovo“. Vrací `false`, když byl úklid vzdán.
     */
    internal fun runFabricatedCleanupWithRetryCap(
        settings: Settings,
        maxFailures: Int = MAX_CLEANUP_FAILURES,
        runCleanup: () -> Unit,
    ): Boolean {
        val closed = settings.getRaw(KEY_FABRICATED_CLEANUP_V2) != null
        if (closed || settings.getRaw(KEY_FABRICATED_CLEANUP_ABANDONED) != null) return closed
        return try {
            runCleanup()
            true
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val failures = (settings.getRaw(KEY_FABRICATED_CLEANUP_FAILURES)?.toIntOrNull() ?: 0) + 1
            PLog.w("FabricatedActivityCleanupWorker", t) { "Batched activity cleanup failed (attempt $failures/$maxFailures)" }
            runCatchingCancellable { settings.put(KEY_FABRICATED_CLEANUP_FAILURES, failures.toString()) }
            if (failures < maxFailures) throw t
            PLog.w("FabricatedActivityCleanupWorker") { "Giving up fabricated activity cleanup after $failures failed runs" }
            runCatchingCancellable {
                settings.put(KEY_FABRICATED_CLEANUP_ABANDONED, settings.getRaw(KEY_FABRICATED_CLEANUP_CURSOR) ?: "-")
            }
            false
        }
    }

    fun scheduleFabricatedActivityCleanup(context: Context) {
        runCatchingCancellable {
            // Not at app start: wait a while and do not compete with the UI when the battery is low.
            val req = androidx.work.OneTimeWorkRequestBuilder<FabricatedActivityCleanupWorker>()
                .setInitialDelay(CLEANUP_INITIAL_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(CLEANUP_WORK_NAME, androidx.work.ExistingWorkPolicy.KEEP, req)
        }.onFailure { e ->
            PLog.w("ServiceMigrations", e) { "Could not schedule fabricated activity cleanup worker" }
        }
    }

    /**
     * Jeden krok migrace: práce i příznak „hotovo“ v jedné DB transakci (žádné duplicitní re-emity po pádu mezi nimi).
     * Selhání kroku neskočí přes ostatní kroky; po rollbacku se cache nastavení znovu načte z DB (audit D-25).
     */
    internal fun runMigrationStep(db: AppDatabase, settings: Settings, name: String, block: () -> Unit): Boolean =
        try {
            db.runInTransaction { block() }
            true
        } catch (e: Exception) {
            runCatchingCancellable { settings.reloadFromDb() }
            PLog.w("ServiceMigrations", e) { "Migration step $name failed; will retry on next start" }
            false
        }

    /**
     * G-12: kroky, které hledají rodinné vazby podle vlastního LXMF id, běží až po dokončeném přemapování identit.
     * Dřív běžely i po jeho selhání: vazbu pod starým id nenašly, dítě s ověřeným opatrovníkem zapsaly natrvalo jako
     * dospělého a nastavily si příznak „hotovo“. Teď se bez přemapování odloží na další pokus. Vrací `false` při odkladu.
     */
    internal fun runIdentityDependentSteps(db: AppDatabase, settings: Settings, selfLxmf: String): Boolean {
        val remapped = settings.getRaw(KEY_IDENTITY_V1) != null
        if (remapped) {
            runMigrationStep(db, settings, "acceptWeight") { migrateAcceptWeightDefaultIfVerified(db, settings, selfLxmf) }
            runMigrationStep(db, settings, "guardianConsent") { migrateGuardianConsent(db, settings, selfLxmf) }
        } else {
            PLog.w("ServiceMigrations") { "Identity remap not finished; weight and consent steps wait for the next attempt" }
        }
        return remapped
    }

    /**
     * Znovuodeslání čekajících řídicích zpráv hledá vazby, kruhy a předání podle vlastního LXMF id, stejně jako kroky
     * v [runIdentityDependentSteps]. Bez dokončeného přemapování nenašlo nic, přesto si zapsalo „hotovo“, takže žádost
     * o vazbu nebo změna kruhu zrušená kvůli staré adrese už nikdy neodešla. Teď čeká na přemapování; `false` = odloženo.
     */
    internal fun runReemitAfterRemap(db: AppDatabase, settings: Settings, reemit: () -> Unit): Boolean {
        if (settings.getRaw(KEY_IDENTITY_V1) == null) {
            PLog.w("ServiceMigrations") { "Identity remap not finished; control-message re-emit waits for the next attempt" }
            return false
        }
        return runMigrationStep(db, settings, "reemit") {
            reemit()
            settings.put(KEY_R3_5_REEMIT_V1, "1")
        }
    }

    fun runOnce(sl: ServiceLocator) {
        synchronized(identityMigrationLock) {
            // Review I-01: a switch to a rotated identity is carried out before anything reads the identity.
            runCatchingCancellable { IdentityService.completePendingSwitch(sl.db, sl.settings, sl.identitySecrets, System.currentTimeMillis()) }
                .onFailure { e -> PLog.e("ServiceMigrations", e) { "Identity switch failed; retried at the next start" } }
            // Review G-01: so is an identity taken over from a backup.
            runCatchingCancellable { IdentityTransfer.completePendingTakeover(sl.db, sl.settings, sl.identitySecrets, System.currentTimeMillis()) }
                .onFailure { e -> PLog.e("ServiceMigrations", e) { "Identity takeover failed; retried at the next start" } }
            runCatchingCancellable {
                val needsIdentity = sl.settings.getRaw(KEY_IDENTITY_V1) == null
                val needsWeight = sl.settings.getRaw(KEY_ACCEPT_WEIGHT_V1) == null
                val needsReemit = sl.settings.getRaw(KEY_R3_5_REEMIT_V1) == null
                val needsConsent = sl.settings.getRaw(KEY_GUARDIAN_CONSENT_V1) == null
                // R3-14 F7: Nejprve zkontrolujeme příznaky migrací, teprve poté dešifrujeme tajemství z Keystoru.
                if (needsIdentity || needsWeight || needsReemit || needsConsent) {
                    val selfIdentity = deriveSelfIdentityFromSecrets(sl.secrets)
                    // R3-14 F6: Pokud selfIdentity == null (klíč ještě neexistuje nebo je nedostupný), migraci odložíme a flag nenastavíme.
                    if (selfIdentity != null) {
                        val (selfPubB64, selfLxmf) = selfIdentity
                        // Každý krok samostatně: selhání jednoho nesmí přeskočit ostatní.
                        if (needsIdentity) {
                            runMigrationStep(sl.db, sl.settings, "identity") { migrateLegacyPulseIdentities(sl.db, sl.settings, selfPubB64) }
                        }
                        if (needsWeight || needsConsent) runIdentityDependentSteps(sl.db, sl.settings, selfLxmf)
                        if (needsReemit) {
                            runReemitAfterRemap(sl.db, sl.settings) {
                                reemitPendingControlMessages(db = sl.db, selfId = selfLxmf, shareService = sl.shareService)
                            }
                        }
                    }
                }
            }.onFailure { e ->
                PLog.w("ServiceMigrations", e) { "Identity/weight migration skipped or failed" }
            }
        }
        if (sl.settings.getRaw(KEY_FABRICATED_CLEANUP_V2) == null && sl.settings.getRaw(KEY_FABRICATED_CLEANUP_ABANDONED) == null) {
            scheduleFabricatedActivityCleanup(sl.context)
        }
    }
}

class FabricatedActivityCleanupWorker(
    ctx: Context,
    params: androidx.work.WorkerParameters,
) : androidx.work.CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val sl = (applicationContext as app.pulse4.android.Pulse4App).services
        // R4-1: poškozený nebo zamčený klíč nesmí shodit worker; zkusí se znovu podle backoffu.
        if (!sl.awaitStartupReady()) return@withContext Result.retry()
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        ensureChannel(nm)
        // G-07: oznámení běhu, jehož proces systém ukončil, by jinak viselo dál („Zpracováno 812 / 2000“).
        runCatchingCancellable { nm?.cancel(NOTIFICATION_ID) }
        try {
            val completedOrSkipped = ServiceMigrations.runFabricatedCleanupWithRetryCap(sl.settings) {
                ServiceMigrations.migrateLegacyFabricatedActivities(
                    sl,
                    batchSize = 25,
                    yieldBetweenBatchesMs = ServiceMigrations.CLEANUP_BATCH_YIELD_MS,
                    isActive = { !isStopped },
                ) { processed, total ->
                    setProgressAsync(androidx.work.workDataOf("processed" to processed, "total" to total))
                    updateNotification(nm, processed, total)
                }
            }
            if (completedOrSkipped) Result.success() else Result.failure()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            PLog.w("FabricatedActivityCleanupWorker", t) { "Batched activity cleanup failed; scheduling retry" }
            Result.retry()
        } finally {
            runCatchingCancellable { nm?.cancel(NOTIFICATION_ID) }
        }
    }

    private fun ensureChannel(nm: android.app.NotificationManager?) {
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return
        runCatchingCancellable {
            val ch = android.app.NotificationChannel(
                CHANNEL_ID,
                tr("Optimalizace dat", "Data optimisation"),
                android.app.NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = tr(
                    "Jednorázová optimalizace dříve importovaných aktivit na pozadí.",
                    "One-time optimization of previously imported activities in the background.",
                )
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(nm: android.app.NotificationManager?, processed: Int, total: Int) {
        if (nm == null || total <= 0) return
        runCatchingCancellable {
            val notif = androidx.core.app.NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(app.pulse4.android.R.drawable.ic_launcher_monochrome)
                .setContentTitle(tr("Pulse4 · optimalizace aktivit", "Pulse4 · optimising activities"))
                .setContentText(tr("Zpracováno $processed / $total", "Processed $processed / $total"))
                .setProgress(total, processed.coerceAtMost(total), false)
                .setOngoing(true)
                // Zabitý proces oznámení nezruší; samo zmizí, když dlouho nepřijde další dávka.
                .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
                .setSilent(true)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
                .build()
            nm.notify(NOTIFICATION_ID, notif)
        }
    }

    private companion object {
        const val CHANNEL_ID = "pulse4_migration_progress"
        const val NOTIFICATION_ID = 4110
        const val NOTIFICATION_TIMEOUT_MS = 10L * 60_000L
    }
}
