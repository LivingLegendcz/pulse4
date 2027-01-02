package app.pulse4.android.data

import app.pulse4.analytics.Illness
import app.pulse4.analytics.RunGoal
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sync.Wire
import app.pulse4.training.WorkoutKind
import app.pulse4.ui.Equipment
import app.pulse4.ui.MapSourcePolicy
import app.pulse4.ui.StoredMapChoice
import app.pulse4.ui.SyncProvider
import app.pulse4.ui.SyncSchedule
import app.pulse4.ui.UnitSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.util.concurrent.ConcurrentHashMap

/** Co widget na ploše ukáže: i čísla, jen slovní shrnutí, nebo jen dnešní trénink bez zmínky o zdraví. */
enum class WidgetDetail { NUMBERS, WORDS, TRAINING }

/**
 * Způsob připojení ke kruhům. `OWN_NODE` = jen uzel, který si uživatel vybral (bez ohlašování a hledání na místní
 * Wi-Fi); `MANUAL` = síť vypnutá, odesílá se jen ruční synchronizací (v UI se nenabízí). Uložené hodnoty viz
 * [NetworkModeStorage].
 */
enum class NetworkMode { AUTO, LOCAL_ONLY, MANUAL, OWN_NODE }

/**
 * Nastavení v databázi (bez tajemství). Výchozí gateway je přednastavena, ale host i port jsou změnitelné;
 * aplikace nesmí záviset na jediném uzlu. Propagation uzel je samostatná služba se svou destination – transport ID
 * ani discovery hash gateway se jako adresa schránky nikdy nepoužijí.
 */
class Settings(private val dbProvider: () -> AppDatabase) {
    constructor(db: AppDatabase) : this({ db })

    private val db: AppDatabase get() = dbProvider()
    private val cacheLock = Any()
    private val reloadLock = Any()
    private val cache = ConcurrentHashMap<String, String>()
    private val missingKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var warmedUp = false
    private val writeSeq = java.util.concurrent.atomic.AtomicLong(0)
    private val writeVersions = ConcurrentHashMap<String, Long>()
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, WRITER_THREAD_NAME).apply { isDaemon = true }
    }

    internal fun getRaw(k: String): String? {
        cache[k]?.let { return it }
        if (warmedUp || missingKeys.contains(k)) return null
        val v = db.settings().get(k)
        synchronized(cacheLock) {
            cache[k]?.let { return it }
            if (warmedUp || missingKeys.contains(k)) return null
            if (v != null) {
                cache[k] = v
            } else {
                missingKeys.add(k)
            }
        }
        return v
    }

    private fun get(k: String, d: String) = getRaw(k) ?: d
    internal fun put(k: String, v: String) {
        if (isMainThread()) {
            // Zápis z UI (onClick): šifrovaná DB se na hlavním vlákně nečeká (záseky / ANR v Play vitals).
            // Cache je aktualizovaná hned (optimisticky), do DB zapíše sériový writer ve stejném pořadí.
            synchronized(cacheLock) {
                cache[k] = v
                missingKeys.remove(k)
            }
            val version = writeVersions.merge(k, writeSeq.incrementAndGet()) { a, b -> maxOf(a, b) }!!
            enqueueWrite(k, v, version)
        } else {
            // Starší odložený zápis téhož klíče z UI už nesmí tuto hodnotu přepsat.
            writeVersions.merge(k, writeSeq.incrementAndGet()) { a, b -> maxOf(a, b) }
            db.settings().put(SettingRow(k, v))
            synchronized(cacheLock) {
                cache[k] = v
                missingKeys.remove(k)
            }
        }
        if (k == AgeProfileManager.KEY_AGE_V2) refreshAgeFlows()
    }

    private fun enqueueWrite(k: String, v: String, version: Long) {
        writer.execute {
            // Mezitím mohl hodnotu přepsat novější zápis (z pozadí nebo z UI) – starší hodnotu už neukládáme.
            if (writeVersions[k] != version) return@execute
            runCatchingCancellable { db.settings().put(SettingRow(k, v)) }
                .onFailure { e -> app.pulse4.domain.PLog.e("Settings", e) { "Deferred settings write failed: $k" } }
        }
    }

    /** Počká, až se zapíšou všechny odložené zápisy z UI (před čtením celé tabulky z DB). */
    internal fun flushPendingWrites() {
        if (Thread.currentThread().name == WRITER_THREAD_NAME) return
        runCatchingCancellable { writer.submit {}.get() }
    }

    private fun isMainThread(): Boolean {
        // V JVM unit testech (isReturnDefaultValues) vrací myLooper() null → vždy synchronní zápis.
        val current = android.os.Looper.myLooper() ?: return false
        return current === android.os.Looper.getMainLooper()
    }

    private fun applyRowsToCache(rows: List<SettingRow>) {
        synchronized(cacheLock) {
            val fresh = rows.associate { it.key to it.value }
            cache.keys.retainAll(fresh.keys)
            cache.putAll(fresh)
            missingKeys.clear()
            warmedUp = true
        }
        refreshFlowsFromCache()
    }

    internal fun reloadFromDb() {
        flushPendingWrites()
        synchronized(reloadLock) {
            applyRowsToCache(db.settings().allNow())
        }
    }

    internal fun invalidate(keys: Collection<String>? = null) {
        synchronized(cacheLock) {
            if (keys == null) {
                cache.clear()
                missingKeys.clear()
                warmedUp = false
            } else {
                keys.forEach { k ->
                    cache.remove(k)
                    missingKeys.remove(k)
                }
            }
        }
    }

    suspend fun warmUp() {
        withContext(Dispatchers.IO) {
            flushPendingWrites()
            synchronized(reloadLock) {
                applyRowsToCache(db.settings().allNow())
            }
        }
    }

    private fun refreshFlowsFromCache() {
        _unitSystemFlow.value = runCatchingCancellable { UnitSystem.valueOf(get("unitSystem", UnitSystem.METRIC.name)) }.getOrDefault(UnitSystem.METRIC)
        readMapChoice()
        _networkModeFlow.value = NetworkModeStorage.parse(get("networkMode", NetworkMode.AUTO.name))
        _showChartPointsFlow.value = get("showChartPoints", "true").toBoolean()
        _showAllTodayWidgetsFlow.value = get("showAllTodayWidgets", "true").toBoolean()
        _experimentalToolsEnabledFlow.value = get("ui.experimentalTools", "false").toBoolean()
        refreshAgeFlows()
        refreshZone()
        // Seznamy, které ještě nikdo nečetl, se načtou až při prvním použití.
        if (lazyRelayServers.isInitialized()) lazyRelayServers.value.value = readRelayServers()
        if (lazyMailboxes.isInitialized()) lazyMailboxes.value.value = readMailboxes()
    }

    private val _unitSystemFlow = MutableStateFlow(UnitSystem.METRIC)
    val unitSystemFlow: StateFlow<UnitSystem> get() = _unitSystemFlow

    private val _mapProviderFlow = MutableStateFlow(MapProvider.OFFLINE_CANVAS)
    /** Podklad, který se kreslí: volba uživatele, u dospělého bez volby výchozí OpenStreetMap. */
    val mapProviderFlow: StateFlow<MapProvider> get() = _mapProviderFlow

    private val _mapChoiceFlow = MutableStateFlow(StoredMapChoice.NOT_CHOSEN)
    /** Uložená volba podkladu včetně toho, zda uživatel už volil. */
    val mapChoiceFlow: StateFlow<StoredMapChoice> get() = _mapChoiceFlow

    private fun readMapChoice(): StoredMapChoice =
        runCatchingCancellable { MapProvider.fromStored(getRaw("mapProvider")) }.getOrDefault(StoredMapChoice.NOT_CHOSEN)
            .also { _mapChoiceFlow.value = it; refreshMapProvider() }

    private fun refreshMapProvider() {
        _mapProviderFlow.value = MapSourcePolicy.effective(_mapChoiceFlow.value, _isMinorFlow.value)
    }

    private val _networkModeFlow = MutableStateFlow(NetworkMode.AUTO)
    val networkModeFlow: StateFlow<NetworkMode> get() = _networkModeFlow

    private val _showChartPointsFlow = MutableStateFlow(true)
    val showChartPointsFlow: StateFlow<Boolean> get() = _showChartPointsFlow

    private val _showAllTodayWidgetsFlow = MutableStateFlow(true)
    val showAllTodayWidgetsFlow: StateFlow<Boolean> get() = _showAllTodayWidgetsFlow

    private val _experimentalToolsEnabledFlow = MutableStateFlow(false)
    /** Zapíná v release buildu experimentální Garmin BLE a záložku Diagnostika. */
    val experimentalToolsEnabledFlow: StateFlow<Boolean> get() = _experimentalToolsEnabledFlow

    private val _ageStateFlow = MutableStateFlow(AgeState.UNKNOWN)
    /** Local age state (UNKNOWN until the first-run choice / migration). Written only by [AgeProfileManager]. */
    val ageStateFlow: StateFlow<AgeState> get() = _ageStateFlow

    private val _isMinorFlow = MutableStateFlow(true)
    /** Derived: true whenever the user is not a confirmed ADULT (MINOR or still UNKNOWN). */
    val isMinorFlow: StateFlow<Boolean> get() = _isMinorFlow

    /** The one writer of the age state; all age transitions go through its policy checks. */
    val ageProfileManager: AgeProfileManager by lazy { AgeProfileManager(::getRaw, ::put) }

    private fun refreshAgeFlows() {
        val state = ageProfileManager.state
        _ageStateFlow.value = state
        _isMinorFlow.value = state != AgeState.ADULT
        refreshMapProvider()
    }

    private val _zoneIdFlow = MutableStateFlow(java.time.ZoneId.systemDefault().id)
    val zoneIdFlow: StateFlow<String> get() = _zoneIdFlow

    private val _trainingChoiceOrderFlow = MutableStateFlow<String?>(null)
    val trainingChoiceOrderFlow: StateFlow<String?> get() = _trainingChoiceOrderFlow

    /** Vlastní pořadí druhů na kartě „Dnešní trénink“ ([app.pulse4.ui.ChoiceOrder]); `null` = podle aktivit. */
    var trainingChoiceOrder: String?
        get() = getRaw(KEY_CHOICE_ORDER)?.takeIf { it.isNotBlank() }.also { _trainingChoiceOrderFlow.value = it }
        set(v) {
            put(KEY_CHOICE_ORDER, v.orEmpty())
            _trainingChoiceOrderFlow.value = v
        }

    private val _equipmentFlow = MutableStateFlow(Equipment())
    val equipmentFlow: StateFlow<Equipment> get() = _equipmentFlow

    /** Vybavení, podle kterého se navrhují cviky a váhy. Zůstává v telefonu a v záloze, s nikým se nesdílí. */
    var equipment: Equipment
        get() = Equipment.parse(getRaw(KEY_EQUIPMENT)).also { _equipmentFlow.value = it }
        set(v) {
            put(KEY_EQUIPMENT, v.format())
            _equipmentFlow.value = v
        }

    private val _illnessFlow = MutableStateFlow<Illness?>(null)
    val illnessFlow: StateFlow<Illness?> get() = _illnessFlow

    /** Kam v hodinkách patří mobilita, když vlastní aktivitu pro ni nemají; `null` = do Mobility. */
    var mobilityOnWatch: WorkoutKind?
        get() = WorkoutKind.entries.firstOrNull { it.name == getRaw(KEY_MOBILITY_ON_WATCH) }
        set(v) = put(KEY_MOBILITY_ON_WATCH, v?.name.orEmpty())

    /** Nemoc označená na kartě „Dnešní trénink“. Zůstává v telefonu a v záloze, s nikým se nesdílí. */
    var illness: Illness?
        get() = Illness.parse(getRaw(KEY_ILLNESS)).also { _illnessFlow.value = it }
        set(v) {
            put(KEY_ILLNESS, v?.toString().orEmpty())
            _illnessFlow.value = v
        }

    private val _runGoalFlow = MutableStateFlow<RunGoal?>(null)
    val runGoalFlow: StateFlow<RunGoal?> get() = _runGoalFlow

    /** Běžecký cíl; plán k němu se neukládá, počítá se z aktivit ([app.pulse4.analytics.RunPlan]). */
    var runGoal: RunGoal?
        get() = RunGoal.parse(getRaw(KEY_RUN_GOAL)).also { _runGoalFlow.value = it }
        set(v) {
            put(KEY_RUN_GOAL, v?.toString().orEmpty())
            _runGoalFlow.value = v
        }

    private val _widgetDetailFlow = MutableStateFlow(WidgetDetail.NUMBERS)
    val widgetDetailFlow: StateFlow<WidgetDetail> get() = _widgetDetailFlow

    /** Kolik toho prozradí widget na ploše; dokud si člověk nevybere, ukazuje i čísla (rozhodl uživatel). */
    var widgetDetail: WidgetDetail
        get() = (WidgetDetail.entries.firstOrNull { it.name == getRaw(KEY_WIDGET_DETAIL) } ?: WidgetDetail.NUMBERS).also { _widgetDetailFlow.value = it }
        set(v) {
            put(KEY_WIDGET_DETAIL, v.name)
            _widgetDetailFlow.value = v
        }

    var unitSystem: UnitSystem
        get() = runCatchingCancellable { UnitSystem.valueOf(get("unitSystem", UnitSystem.METRIC.name)) }.getOrDefault(UnitSystem.METRIC).also { _unitSystemFlow.value = it }
        set(v) {
            put("unitSystem", v.name)
            _unitSystemFlow.value = v
        }

    var mapProvider: MapProvider
        get() = readMapChoice().let { _mapProviderFlow.value }
        set(v) {
            put("mapProvider", v.storedName)
            readMapChoice()
        }

    var showChartPoints: Boolean
        get() = get("showChartPoints", "true").toBoolean().also { _showChartPointsFlow.value = it }
        set(v) {
            put("showChartPoints", v.toString())
            _showChartPointsFlow.value = v
        }

    var showAllTodayWidgets: Boolean
        get() = get("showAllTodayWidgets", "true").toBoolean().also { _showAllTodayWidgetsFlow.value = it }
        set(v) {
            put("showAllTodayWidgets", v.toString())
            _showAllTodayWidgetsFlow.value = v
        }

    var experimentalToolsEnabled: Boolean
        get() = get("ui.experimentalTools", "false").toBoolean().also { _experimentalToolsEnabledFlow.value = it }
        set(v) {
            put("ui.experimentalTools", v.toString())
            _experimentalToolsEnabledFlow.value = v
        }

    var displayName: String get() = get("displayName", tr("Já", "Me")); set(v) = put("displayName", v)

    // --- Bluetooth Heart Rate (ranní měření HRV) ---
    /** MAC adresa zařízení vybraného přes CompanionDeviceManager; prázdné = nevybráno. */
    var hrDeviceAddress: String? get() = getRaw("ble.hr.address")?.takeIf { it.isNotBlank() }; set(v) = put("ble.hr.address", v.orEmpty())
    var hrDeviceName: String? get() = getRaw("ble.hr.name")?.takeIf { it.isNotBlank() }; set(v) = put("ble.hr.name", v.orEmpty())
    /** ID asociace CompanionDeviceManageru (Android 13+), -1 = neznámé. */
    var hrDeviceAssociationId: Int? get() = getRaw("ble.hr.associationId")?.toIntOrNull()?.takeIf { it >= 0 }; set(v) = put("ble.hr.associationId", (v ?: -1).toString())
    /** Délka ranního měření HRV v ms. */
    var morningHrvDurationMs: Long get() = getRaw("ble.hr.morningDurationMs")?.toLongOrNull() ?: 180_000L; set(v) = put("ble.hr.morningDurationMs", v.toString())
    /** Dechové cvičení: tempo v deších za minutu (nalezené nebo ručně zvolené), délka a vibrace. */
    var breathingRate: Double? get() = getRaw(KEY_BREATHING_RATE)?.toDoubleOrNull(); set(v) = put(KEY_BREATHING_RATE, v?.toString().orEmpty())
    var breathingDurationMs: Long get() = getRaw(KEY_BREATHING_DURATION)?.toLongOrNull() ?: 300_000L; set(v) = put(KEY_BREATHING_DURATION, v.toString())
    var breathingVibration: Boolean get() = getRaw(KEY_BREATHING_VIBRATION) != "false"; set(v) = put(KEY_BREATHING_VIBRATION, v.toString())
    var accountId: String get() = get("accountId", "garmin-main"); set(v) = put("accountId", v)
    /**
     * Režim časového pásma (G-04). Starší instalace bez uloženého režimu: pásmo shodné s telefonem nebo žádné =
     * [ZoneMode.FOLLOW_PHONE], jiné = [ZoneMode.FIXED]. Režim odvozený z uloženého pásma se uloží, aby se po cestě
     * nezměnil. Bez uloženého pásma se neukládá nic (odvození je pak vždy „podle telefonu“): uložený režim tak znamená
     * volbu nebo starší instalaci, a jen kde chybí, smí obnova zálohy doplnit pevné pásmo ze starého telefonu.
     */
    var zoneMode: ZoneMode
        get() {
            ZoneModes.parse(getRaw(ZoneModes.KEY))?.let { return it }
            val stored = getRaw("zoneId")
            val inferred = ZoneModes.inferLegacy(stored, java.time.ZoneId.systemDefault().id)
            if (!stored.isNullOrBlank()) put(ZoneModes.KEY, inferred.name)
            return inferred
        }
        set(v) {
            put(ZoneModes.KEY, v.name)
            refreshZone()
        }

    /**
     * Pásmo, ve kterém aplikace počítá dny. V režimu [ZoneMode.FOLLOW_PHONE] vždy aktuální pásmo telefonu;
     * zápis pásma telefonu v tomto režimu režim nemění (uložení profilu pásmo „nezmrazí“), jiné pásmo ho zafixuje.
     */
    var zoneId: String
        get() = ZoneModes.effective(zoneMode, getRaw("zoneId"), java.time.ZoneId.systemDefault().id).also { _zoneIdFlow.value = it }
        set(v) {
            if (zoneMode == ZoneMode.FOLLOW_PHONE && v == java.time.ZoneId.systemDefault().id) return
            fixZone(v)
        }

    /** Výslovná volba pevného pásma (výběr ze seznamu), i když je shodné s pásmem telefonu. */
    fun fixZone(id: String) {
        put("zoneId", id)
        put(ZoneModes.KEY, ZoneMode.FIXED.name)
        _zoneIdFlow.value = id
    }

    /** Znovu vyhodnotí účinné pásmo (po změně pásma telefonu) a vrátí ho. */
    fun refreshZone(): String = zoneId

    var networkMode: NetworkMode
        get() = NetworkModeStorage.parse(get("networkMode", NetworkMode.AUTO.name)).also { _networkModeFlow.value = it }
        set(v) {
            put("networkMode", NetworkModeStorage.token(v))
            _networkModeFlow.value = v
        }
    /**
     * Time of the last (attempted or finished) import run, manual or automatic. Persisted so the automatic
     * schedule does not restart from zero (and sync immediately) every time the process is recreated.
     */
    var lastImportAtMs: Long?
        get() = getRaw("import.lastAtMs")?.toLongOrNull()
        set(v) { if (v != null) put("import.lastAtMs", v.toString()) }

    // --- Automatic import schedule (per provider) ---

    /**
     * Automatic import interval of [provider] in minutes; [SyncSchedule.OFF] = disabled. A missing key (fresh install
     * or an upgrade from a version without this setting) yields the provider default, so no migration is needed.
     */
    fun syncIntervalMinutes(provider: SyncProvider): Int =
        SyncSchedule.normalize(provider, getRaw(syncIntervalKey(provider))?.toIntOrNull())

    fun setSyncIntervalMinutes(provider: SyncProvider, minutes: Int) {
        put(syncIntervalKey(provider), SyncSchedule.normalize(provider, minutes).toString())
    }

    /**
     * Time of the last automatic or manual import of [provider]. Falls back to the legacy global
     * [lastImportAtMs] so the first start after an upgrade does not fire an immediate extra sync.
     */
    fun lastSyncAtMs(provider: SyncProvider): Long? =
        getRaw(syncLastKey(provider))?.toLongOrNull() ?: lastImportAtMs

    fun markSynced(provider: SyncProvider, atMs: Long) {
        put(syncLastKey(provider), atMs.toString())
    }

    /** Last attempt of the Withings session keepalive (independent of the data import interval). */
    var withingsKeepaliveAtMs: Long?
        get() = getRaw("sync.withings.keepaliveAtMs")?.toLongOrNull()
        set(v) { if (v != null) put("sync.withings.keepaliveAtMs", v.toString()) }

    /** Poslední automatická synchronizace Health Connect (vlastní kadence, nezávislá na Garminu/Withings). */
    var healthConnectAutoAtMs: Long?
        get() = getRaw("sync.hc.lastAtMs")?.toLongOrNull()
        set(v) { if (v != null) put("sync.hc.lastAtMs", v.toString()) }

    private fun syncIntervalKey(p: SyncProvider) = "sync.${p.key}.intervalMin"
    private fun syncLastKey(p: SyncProvider) = "sync.${p.key}.lastAtMs"

    private val connectionListsLock = Any()
    private val lazyRelayServers = lazy { MutableStateFlow(readRelayServers()) }
    private val lazyMailboxes = lazy { MutableStateFlow(readMailboxes()) }
    private val _relayServersFlow by lazyRelayServers
    private val _mailboxesFlow by lazyMailboxes

    /** Seznam propojovacích serverů pro obrazovky; první čtení sahá do databáze, tedy mimo hlavní vlákno. */
    val relayServersFlow: StateFlow<List<RelayServer>> get() = _relayServersFlow

    /** Seznam vlastních schránek pro obrazovky; první čtení sahá do databáze, tedy mimo hlavní vlákno. */
    val mailboxesFlow: StateFlow<List<Mailbox>> get() = _mailboxesFlow

    @Volatile private var relaysMemo: Pair<String, List<RelayServer>>? = null
    @Volatile private var mailboxesMemo: Pair<String, List<Mailbox>>? = null

    private fun readRelayServers(): List<RelayServer> {
        val raw = getRaw(KEY_RELAY_SERVERS) ?: return ConnectionLists.relaysFromLegacy(
            host = get("gatewayHost", ""),
            port = get("gatewayPort", "").toIntOrNull() ?: RelayServer.DEFAULT_PORT,
            saved = get("savedGatewayNodes", "").split(',').filter { it.isNotBlank() },
        )
        relaysMemo?.takeIf { it.first == raw }?.let { return it.second }
        return ConnectionLists.decodeRelays(raw).also { relaysMemo = raw to it }
    }

    private fun readMailboxes(): List<Mailbox> {
        val raw = getRaw(KEY_MAILBOXES)
            ?: return ConnectionLists.clean(listOf(Mailbox(get("propagationNode", "").trim().lowercase())))
        mailboxesMemo?.takeIf { it.first == raw }?.let { return it.second }
        return ConnectionLists.decodeMailboxes(raw).also { mailboxesMemo = raw to it }
    }

    /**
     * Propojovací servery v pořadí, v jakém se zkoušejí. Obsahuje jen to, co přidal uživatel; prázdný seznam = jen
     * místní Wi-Fi. Po změně zavolat `ReticulumBridge.applyPropagationNode()`.
     */
    var relayServers: List<RelayServer>
        get() = readRelayServers()
        set(v) = updateRelayServers { v }

    /** Vlastní schránky v pořadí, v jakém se používají. Prázdný seznam = bez schránky (jen přímá výměna). */
    var mailboxes: List<Mailbox>
        get() = readMailboxes()
        set(v) = updateMailboxes { v }

    fun updateRelayServers(change: (List<RelayServer>) -> List<RelayServer>) {
        synchronized(connectionListsLock) {
            val next = ConnectionLists.clean(change(readRelayServers()))
            put(KEY_RELAY_SERVERS, ConnectionLists.encodeRelays(next))
            _relayServersFlow.value = next
        }
    }

    fun updateMailboxes(change: (List<Mailbox>) -> List<Mailbox>) {
        synchronized(connectionListsLock) {
            val next = ConnectionLists.clean(change(readMailboxes()))
            put(KEY_MAILBOXES, ConnectionLists.encodeMailboxes(next))
            _mailboxesFlow.value = next
        }
    }

    /** Přidá server bez duplicit a zapne ho: [first] = používat hned jako první, jinak jako poslední zálohu. */
    fun addRelayServer(host: String, port: Int, name: String? = null, first: Boolean = true) =
        updateRelayServers { list -> ConnectionLists.add(list, RelayServer(host.trim(), port, name), first) { it.copy(enabled = true) } }

    /** Přidá vlastní schránku bez duplicit a zapne ji. */
    fun addMailbox(hash: String, name: String? = null, first: Boolean = true) =
        updateMailboxes { list -> ConnectionLists.add(list, Mailbox(hash.trim().lowercase(), name), first) { it.copy(enabled = true) } }

    /** Vypne všechny servery, ale nechá je v seznamu (volba „jen místní Wi-Fi“). */
    fun disableRelayServers() = updateRelayServers { list -> list.map { it.copy(enabled = false) } }

    /**
     * Adresa prvního zapnutého serveru (prázdná = žádný). Zápis přepíše jen tuto položku; obrazovky používají
     * [addRelayServer]. Který server se právě používá, říká `ReticulumBridge.gatewayHealth`.
     */
    var gatewayHost: String
        get() = relayServers.firstOrNull { it.enabled }?.host.orEmpty()
        set(v) = when {
            v.isBlank() -> disableRelayServers()
            gatewayHost.isBlank() -> addRelayServer(v, RelayServer.DEFAULT_PORT)
            else -> replacePrimaryRelay { it.copy(host = v.trim()) }
        }
    /** Prahové tempo zadané uživatelem (s/km); `null` = aplikace ho odhadne z vlastních běhů. */
    var trainingThresholdPaceS: Int?
        get() = getRaw(KEY_THRESHOLD_PACE)?.toIntOrNull()
        set(v) = put(KEY_THRESHOLD_PACE, v?.toString().orEmpty())

    /** Hodinový výkon na kole (FTP) zadaný uživatelem (W); `null` = aplikace ho odhadne z vlastních jízd. */
    var trainingFtpW: Int?
        get() = getRaw(KEY_FTP)?.toIntOrNull()
        set(v) = put(KEY_FTP, v?.toString().orEmpty())

    var gatewayPort: Int
        get() = relayServers.firstOrNull { it.enabled }?.port ?: RelayServer.DEFAULT_PORT
        set(v) = replacePrimaryRelay { it.copy(port = v) }

    private fun replacePrimaryRelay(change: (RelayServer) -> RelayServer) = updateRelayServers { list ->
        val current = list.firstOrNull { it.enabled }
        list.map { if (it === current) change(it) else it }
    }
    var rnsOnboardingCompleted: Boolean
        get() {
            val saved = getRaw("rnsOnboardingCompleted")
            if (saved != null) return saved.toBoolean()
            return gatewayHost.isNotBlank()
        }
        set(v) = put("rnsOnboardingCompleted", v.toString())
    /** Current local age state; read-only here, changed solely through [ageProfileManager]. */
    val ageState: AgeState get() = ageProfileManager.state.also { _ageStateFlow.value = it; _isMinorFlow.value = it != AgeState.ADULT }
    /** První zapnutá vlastní schránka; prázdné = bez schránky. Zápis nahradí celý seznam, obrazovky používají [addMailbox]. */
    var propagationNode: String
        get() = mailboxes.firstOrNull { it.enabled }?.hash.orEmpty()
        set(v) = updateMailboxes { listOf(Mailbox(v.trim().lowercase())) }

    /**
     * Vlastní zdroj mapy: adresa stylu nebo šablona dlaždic, volitelně s textem atribuce za mezerou
     * (viz `MapSourcePolicy.custom`). Prázdné nebo ne-https = jen trasa na plátně, nic se nestahuje.
     */
    var mapStyleUrl: String get() = get("mapStyleUrl", ""); set(v) = put("mapStyleUrl", v.trim())

    /** Každá zóna má tajný posun středu, zvolený jednou; zónám bez něj (starší verze) se doplní při prvním čtení. */
    var privacyZones: List<PrivacyZone>
        get() = synchronized(privacyZonesLock) {
            val stored = runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(PrivacyZone.serializer()), get("privacyZones", "[]")) }.getOrDefault(emptyList())
            PrivacyZone.cloakAll(stored).also { if (it != stored) put("privacyZones", Wire.json.encodeToString(ListSerializer(PrivacyZone.serializer()), it)) }
        }
        set(v) = synchronized(privacyZonesLock) {
            put("privacyZones", Wire.json.encodeToString(ListSerializer(PrivacyZone.serializer()), PrivacyZone.cloakAll(v)))
        }
    private val privacyZonesLock = Any()

    // --- Withings ---
    var withingsDirectEnabled: Boolean get() = get("withingsDirect", "true").toBoolean(); set(v) = put("withingsDirect", v.toString())
    /** Pojmenování aktivního profilu ve Withings (např. "Hlavní profil (Já)" nebo "Dětský profil – Honzík"). */
    var withingsProfileLabel: String get() = get("withingsProfileLabel", tr("Hlavní profil (Já)", "Main profile (Me)")); set(v) = put("withingsProfileLabel", v.trim())
    /** Ruční přepis siluety 3D postavy: `null` = automaticky z profilu Withings, `0` = muž, `1` = žena. */
    var body3dGenderOverride: Int?
        get() = getRaw("body3dGenderOverride")?.toIntOrNull()?.takeIf { it == 0 || it == 1 }
        set(v) = put("body3dGenderOverride", v?.toString().orEmpty())
    /** Ochranný filtr váhy proti nechtěnému započítání vážení dítěte nebo jiného člena domácnosti na společné váze. */
    var weightFilterEnabled: Boolean get() = get("weightFilterEnabled", "true").toBoolean(); set(v) = put("weightFilterEnabled", v.toString())
    var weightFilterMinKg: Double get() = get("weightFilterMinKg", "45.0").toDoubleOrNull() ?: 45.0; set(v) = put("weightFilterMinKg", v.toString())
    var weightFilterMaxKg: Double get() = get("weightFilterMaxKg", "130.0").toDoubleOrNull() ?: 130.0; set(v) = put("weightFilterMaxKg", v.toString())
    /** Vážení, která uživatel potvrdil jako svá („Moje“): klíče vážení, nejnovější na konci. Další synchronizace je nevrací mezi nejednoznačná. */
    var confirmedWeighings: List<String>
        get() = decodeConfirmedWeighings(getRaw("confirmedWeighings"))
        set(v) = put("confirmedWeighings", encodeConfirmedWeighings(v))

    // --- Přeposílání dětské váhy z Withingsu rodiče přímo do telefonu dítěte přes P2P ---
    /** Identita (deliveryHash) spárovaného kontaktu dítěte, kterému rodič přeposílá dětskou váhu z Withingsu. */
    var childRecipientIdentity: String get() = get("childRecipientIdentity", ""); set(v) = put("childRecipientIdentity", v.trim())
    /** Na telefonu dítěte: přijímat vlastní váhu přeposlanou z účtu Withings rodiče přímo do mých osobních metrik. */
    var acceptWeightFromParent: Boolean get() = get("acceptWeightFromParent", "false").toBoolean(); set(v) = put("acceptWeightFromParent", v.toString())

    var healthConnectEnabled: Boolean get() = get("healthConnect", "false").toBoolean(); set(v) = put("healthConnect", v.toString())
    /** Aplikace, jejichž záznamy z Health Connect uživatel nechce započítat. Výchozí prázdné = započítává se vše, co v Health Connect je. */
    var healthConnectHiddenOrigins: Set<String> get() = get("hcHiddenOrigins", "").split(',').filter { it.isNotBlank() }.toSet(); set(v) = put("hcHiddenOrigins", v.joinToString(","))
    /** Verze pravidel importu z Health Connect, se kterou proběhlo poslední čtení; při zvýšení se okno jednou načte znovu. */
    var healthConnectImportVersion: Int get() = get("hcImportVersion", "0").toIntOrNull() ?: 0; set(v) = put("hcImportVersion", v.toString())
    var healthConnectToken: String? get() = getRaw("hcToken"); set(v) = put("hcToken", v ?: "")
    /** Druhy záznamů, pro které platí [healthConnectToken]; prázdné = váha i tělesný tuk (starší verze jiný token neměly). */
    var healthConnectTokenTypes: String get() = get("hcTokenTypes", ""); set(v) = put("hcTokenTypes", v)
    /** Kam došlo čtení spánku, tepu, HRV, kroků a aktivit z Health Connect (JSON). */
    var healthConnectDailyState: String? get() = getRaw("hcDaily")?.takeIf { it.isNotBlank() }; set(v) = put("hcDaily", v ?: "")

    /** Posílání souborů z hodinek do účtu Garmin: volba a fronta (JSON, čte [app.pulse4.android.di.WatchToGarmin]). */
    var watchToGarmin: String? get() = getRaw("watchToGarmin"); set(v) = put("watchToGarmin", v ?: "")

    /** Posílání vážení z Withings do účtu Garmin: volba a co už bylo odesláno (JSON, čte [app.pulse4.android.di.WeightToGarmin]). */
    var weightToGarmin: String? get() = getRaw("weightToGarmin"); set(v) = put("weightToGarmin", v ?: "")

    /** Uživatelem definované pořadí widgetů na obrazovce Dnes. */
    var todayWidgetOrder: List<String>
        get() = get(
            "todayWidgetOrder",
            "sleep,bb,hrv,rhr,stress,steps,spo2,respiration,weight,body_fat,muscle,body_water,bone,visceral_fat,pwv,vascular_age,bmr,metabolic_age,ecg"
        )
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        set(v) = put("todayWidgetOrder", v.joinToString(","))

    fun ownPlanId(lxmfDeliveryHash: String, legacyDeliveryHash: String? = null): String {
        getRaw(KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }?.let { return it }
        val legacyPlanId = legacyDeliveryHash?.takeIf { it.isNotBlank() }?.let { "plan-${it.take(8)}" }
        val resolved = if (legacyPlanId != null && db.plans().head(legacyPlanId) != null) {
            legacyPlanId
        } else {
            "plan-${lxmfDeliveryHash.take(8)}"
        }
        put(KEY_OWN_PLAN_ID, resolved)
        return resolved
    }

    /** Nastavení běží na pozadí v pracovních vláknech; volejte mimo hlavní vlákno. */
    companion object {
        /** Ruční prahové hodnoty pro cíle tréninkových předvoleb; přenášejí se zálohou. */
        internal const val KEY_THRESHOLD_PACE = "training.thresholdPaceSPerKm"
        internal const val KEY_FTP = "training.ftpW"
        internal const val KEY_CHOICE_ORDER = "training.choiceOrder"
        internal const val KEY_EQUIPMENT = "training.equipment"
        internal const val KEY_MOBILITY_ON_WATCH = "training.mobility_on_watch"
        internal const val KEY_ILLNESS = "training.illness"
        internal const val KEY_RUN_GOAL = "training.runGoal"
        internal const val KEY_BREATHING_RATE = "breathing.rate"
        internal const val KEY_BREATHING_DURATION = "breathing.durationMs"
        internal const val KEY_BREATHING_VIBRATION = "breathing.vibration"
        internal const val KEY_WIDGET_DETAIL = "widget.detail"

        const val KEY_RELAY_SERVERS = "connection.relayServers"
        const val KEY_MAILBOXES = "connection.mailboxes"
        const val KEY_OWN_PLAN_ID = "training.ownPlanId"
        private const val WRITER_THREAD_NAME = "pulse4-settings-writer"

        /** Uložený tvar [confirmedWeighings] (jeden klíč vážení na řádek); obnova zálohy podle něj seznam sjednocuje. */
        internal fun decodeConfirmedWeighings(raw: String?): List<String> = raw.orEmpty().split('\n').filter { it.isNotBlank() }
        internal fun encodeConfirmedWeighings(keys: List<String>): String = keys.joinToString("\n")
    }
}
