package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sync.Wire
import app.pulse4.ui.SyncProvider
import app.pulse4.ui.SyncSchedule
import app.pulse4.ui.UnitSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.util.concurrent.ConcurrentHashMap

enum class NetworkMode { AUTO, LOCAL_ONLY, MANUAL }

/**
 * Mapový podklad. Názvy enum konstant (`CARTO_DARK`, `CARTO_VOYAGER`) jsou zachovány
 * kvůli zpětné kompatibilitě s již uloženým nastavením uživatelů v databázi (`mapProvider`),
 * i když dlaždice dnes obsluhuje Esri Dark Canvas resp. CyclOSM (viz [attribution]).
 */
enum class MapProvider(val title: String, val shortLabel: String, val subtitle: String, val attribution: String) {
    CARTO_DARK(
        title = "Dark Canvas (Tmavá sportovní)",
        shortLabel = "Tmavá",
        subtitle = "Kontrastní tmavý mapový podklad ideální pro čitelnost GPS trasy",
        attribution = "Tiles © Esri, HERE, Garmin, OpenStreetMap contributors"
    ),
    OSM_STANDARD(
        title = "OpenStreetMap (Klasická)",
        shortLabel = "OSM",
        subtitle = "Podrobná celosvětová mapa ulic, stezek a bodů zájmu",
        attribution = "© OpenStreetMap contributors"
    ),
    OPENTOPOMAP(
        title = "OpenTopoMap (Turistická & vrstevnice)",
        shortLabel = "Topo",
        subtitle = "Topografická mapa s vrstevnicemi, výškopisem a turistickými cestami",
        attribution = "© OpenStreetMap contributors, SRTM | © OpenTopoMap"
    ),
    CARTO_VOYAGER(
        title = "CyclOSM (Sportovní & Cyklo/Běh)",
        shortLabel = "CyclOSM",
        subtitle = "Sportovní mapa se zvýrazněním stezek, cyklotras a terénu",
        attribution = "© OpenStreetMap contributors, CyclOSM"
    ),
    ESRI_SATELLITE(
        title = "Esri World Imagery (Satelitní)",
        shortLabel = "Satelit",
        subtitle = "Letecké a satelitní snímky povrchu",
        attribution = "Tiles © Esri — Source: Esri, Maxar, Earthstar Geographics"
    ),
    CUSTOM_URL(
        title = "Vlastní MapLibre URL",
        shortLabel = "Vlastní",
        subtitle = "Vlastní JSON styl mapy zadaný v poli URL níže",
        attribution = "Vlastní zdroj dlaždic"
    ),
    OFFLINE_CANVAS(
        title = "Bez mapového podkladu (Offline plátno)",
        shortLabel = "Offline",
        subtitle = "Pouze čistá vektorová křivka trasy bez stahování dlaždic ze sítě",
        attribution = "Offline vektorové vykreslení"
    )
}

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
        _mapProviderFlow.value = runCatchingCancellable { MapProvider.valueOf(get("mapProvider", MapProvider.CARTO_DARK.name)) }.getOrDefault(MapProvider.CARTO_DARK)
        _networkModeFlow.value = runCatchingCancellable { NetworkMode.valueOf(get("networkMode", NetworkMode.AUTO.name)) }.getOrDefault(NetworkMode.AUTO)
        _backgroundServiceEnabledFlow.value = get("backgroundServiceEnabled", "true").toBoolean()
        _showChartPointsFlow.value = get("showChartPoints", "true").toBoolean()
        _showAllTodayWidgetsFlow.value = get("showAllTodayWidgets", "true").toBoolean()
        _experimentalToolsEnabledFlow.value = get("ui.experimentalTools", "false").toBoolean()
        refreshAgeFlows()
        refreshZone()
    }

    private val _unitSystemFlow = MutableStateFlow(UnitSystem.METRIC)
    val unitSystemFlow: StateFlow<UnitSystem> get() = _unitSystemFlow

    private val _mapProviderFlow = MutableStateFlow(MapProvider.CARTO_DARK)
    val mapProviderFlow: StateFlow<MapProvider> get() = _mapProviderFlow

    private val _networkModeFlow = MutableStateFlow(NetworkMode.AUTO)
    val networkModeFlow: StateFlow<NetworkMode> get() = _networkModeFlow

    private val _backgroundServiceEnabledFlow = MutableStateFlow(true)
    val backgroundServiceEnabledFlow: StateFlow<Boolean> get() = _backgroundServiceEnabledFlow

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
    }

    private val _zoneIdFlow = MutableStateFlow(java.time.ZoneId.systemDefault().id)
    val zoneIdFlow: StateFlow<String> get() = _zoneIdFlow

    var unitSystem: UnitSystem
        get() = runCatchingCancellable { UnitSystem.valueOf(get("unitSystem", UnitSystem.METRIC.name)) }.getOrDefault(UnitSystem.METRIC).also { _unitSystemFlow.value = it }
        set(v) {
            put("unitSystem", v.name)
            _unitSystemFlow.value = v
        }

    var mapProvider: MapProvider
        get() = runCatchingCancellable { MapProvider.valueOf(get("mapProvider", MapProvider.CARTO_DARK.name)) }.getOrDefault(MapProvider.CARTO_DARK).also { _mapProviderFlow.value = it }
        set(v) {
            put("mapProvider", v.name)
            _mapProviderFlow.value = v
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

    var displayName: String get() = get("displayName", "Já"); set(v) = put("displayName", v)

    // --- Bluetooth Heart Rate (ranní měření HRV) ---
    /** MAC adresa zařízení vybraného přes CompanionDeviceManager; prázdné = nevybráno. */
    var hrDeviceAddress: String? get() = getRaw("ble.hr.address")?.takeIf { it.isNotBlank() }; set(v) = put("ble.hr.address", v.orEmpty())
    var hrDeviceName: String? get() = getRaw("ble.hr.name")?.takeIf { it.isNotBlank() }; set(v) = put("ble.hr.name", v.orEmpty())
    /** ID asociace CompanionDeviceManageru (Android 13+), -1 = neznámé. */
    var hrDeviceAssociationId: Int? get() = getRaw("ble.hr.associationId")?.toIntOrNull()?.takeIf { it >= 0 }; set(v) = put("ble.hr.associationId", (v ?: -1).toString())
    /** Délka ranního měření HRV v ms. */
    var morningHrvDurationMs: Long get() = getRaw("ble.hr.morningDurationMs")?.toLongOrNull() ?: 180_000L; set(v) = put("ble.hr.morningDurationMs", v.toString())
    var accountId: String get() = get("accountId", "garmin-main"); set(v) = put("accountId", v)
    /**
     * Režim časového pásma (G-04). Starší instalace bez uloženého režimu: pásmo shodné s telefonem nebo žádné =
     * [ZoneMode.FOLLOW_PHONE], jiné = [ZoneMode.FIXED]; odvozený režim se uloží, aby se po cestě nezměnil.
     */
    var zoneMode: ZoneMode
        get() = ZoneModes.parse(getRaw(ZoneModes.KEY))
            ?: ZoneModes.inferLegacy(getRaw("zoneId"), java.time.ZoneId.systemDefault().id).also { put(ZoneModes.KEY, it.name) }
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
        get() = runCatchingCancellable { NetworkMode.valueOf(get("networkMode", NetworkMode.AUTO.name)) }.getOrDefault(NetworkMode.AUTO).also { _networkModeFlow.value = it }
        set(v) {
            put("networkMode", v.name)
            _networkModeFlow.value = v
        }
    /** Trvalý běh služby na pozadí (po startu telefonu) pro okamžitý příjem zpráv a synchronizaci dat. */
    var backgroundServiceEnabled: Boolean
        get() = get("backgroundServiceEnabled", "true").toBoolean().also { _backgroundServiceEnabledFlow.value = it }
        set(v) {
            put("backgroundServiceEnabled", v.toString())
            _backgroundServiceEnabledFlow.value = v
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

    var gatewayHost: String get() = get("gatewayHost", ""); set(v) = put("gatewayHost", v)
    var gatewayPort: Int get() = get("gatewayPort", "4242").toInt(); set(v) = put("gatewayPort", v.toString())
    /** Uložený seznam P2P uzlů (ve tvaru host:port), které lze v nastavení přepínat, přidávat i odebírat. */
    var savedGatewayNodes: List<String>
        get() = get("savedGatewayNodes", "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        set(v) = put("savedGatewayNodes", v.map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(","))
    var rnsOnboardingCompleted: Boolean
        get() {
            val saved = getRaw("rnsOnboardingCompleted")
            if (saved != null) return saved.toBoolean()
            val existingHost = getRaw("gatewayHost")
            return !existingHost.isNullOrBlank()
        }
        set(v) = put("rnsOnboardingCompleted", v.toString())
    var rnsAdvancedMode: Boolean get() = get("rnsAdvancedMode", "false").toBoolean(); set(v) = put("rnsAdvancedMode", v.toString())
    /** Current local age state; read-only here, changed solely through [ageProfileManager]. */
    val ageState: AgeState get() = ageProfileManager.state.also { _ageStateFlow.value = it; _isMinorFlow.value = it != AgeState.ADULT }
    /** Hash LXMF propagation destination; prázdné = bez schránky (jen přímá výměna). */
    var propagationNode: String get() = get("propagationNode", ""); set(v) = put("propagationNode", v.trim().lowercase())

    /** Prázdné = bez online map (jen trasa na plátně). Zdroj dlaždic a jeho licence/atribuce je volba uživatele. */
    var mapStyleUrl: String get() = get("mapStyleUrl", ""); set(v) = put("mapStyleUrl", v.trim())

    var privacyZones: List<PrivacyZone>
        get() = runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(PrivacyZone.serializer()), get("privacyZones", "[]")) }.getOrDefault(emptyList())
        set(v) = put("privacyZones", Wire.json.encodeToString(ListSerializer(PrivacyZone.serializer()), v))

    // --- Withings ---
    var withingsDirectEnabled: Boolean get() = get("withingsDirect", "true").toBoolean(); set(v) = put("withingsDirect", v.toString())
    /** Pojmenování aktivního profilu ve Withings (např. "Hlavní profil (Já)" nebo "Dětský profil – Honzík"). */
    var withingsProfileLabel: String get() = get("withingsProfileLabel", "Hlavní profil (Já)"); set(v) = put("withingsProfileLabel", v.trim())
    /** Ruční přepis siluety 3D postavy: `null` = automaticky z profilu Withings, `0` = muž, `1` = žena. */
    var body3dGenderOverride: Int?
        get() = getRaw("body3dGenderOverride")?.toIntOrNull()?.takeIf { it == 0 || it == 1 }
        set(v) = put("body3dGenderOverride", v?.toString().orEmpty())
    /** Ochranný filtr váhy proti nechtěnému započítání vážení dítěte nebo jiného člena domácnosti na společné váze. */
    var weightFilterEnabled: Boolean get() = get("weightFilterEnabled", "true").toBoolean(); set(v) = put("weightFilterEnabled", v.toString())
    var weightFilterMinKg: Double get() = get("weightFilterMinKg", "45.0").toDoubleOrNull() ?: 45.0; set(v) = put("weightFilterMinKg", v.toString())
    var weightFilterMaxKg: Double get() = get("weightFilterMaxKg", "130.0").toDoubleOrNull() ?: 130.0; set(v) = put("weightFilterMaxKg", v.toString())

    // --- Přeposílání dětské váhy z Withingsu rodiče přímo do telefonu dítěte přes P2P ---
    /** Identita (deliveryHash) spárovaného kontaktu dítěte, kterému rodič přeposílá dětskou váhu z Withingsu. */
    var childRecipientIdentity: String get() = get("childRecipientIdentity", ""); set(v) = put("childRecipientIdentity", v.trim())
    /** Automaticky přeposílat vážení z připojeného dětského profilu ve Withings (nebo z dětského váhového pásma) dítěti přes P2P. */
    var childWeightAutoForward: Boolean get() = get("childWeightAutoForward", "true").toBoolean(); set(v) = put("childWeightAutoForward", v.toString())
    var childWeightMinKg: Double get() = get("childWeightMinKg", "12.0").toDoubleOrNull() ?: 12.0; set(v) = put("childWeightMinKg", v.toString())
    var childWeightMaxKg: Double get() = get("childWeightMaxKg", "45.0").toDoubleOrNull() ?: 45.0; set(v) = put("childWeightMaxKg", v.toString())
    /** Na telefonu dítěte: přijímat vlastní váhu přeposlanou z účtu Withings rodiče přímo do mých osobních metrik. */
    var acceptWeightFromParent: Boolean get() = get("acceptWeightFromParent", "false").toBoolean(); set(v) = put("acceptWeightFromParent", v.toString())

    var healthConnectEnabled: Boolean get() = get("healthConnect", "false").toBoolean(); set(v) = put("healthConnect", v.toString())
    /** Balíčky aplikací, jejichž záznamy z Health Connect přijímáme (výchozí: aplikace Withings). Prázdné = všechny. */
    var healthConnectOrigins: Set<String> get() = get("hcOrigins", "com.withings.wiscale2").split(',').filter { it.isNotBlank() }.toSet(); set(v) = put("hcOrigins", v.joinToString(","))
    var healthConnectToken: String? get() = getRaw("hcToken"); set(v) = put("hcToken", v ?: "")
    /** Pořadí zdrojů pro trend váhy (první vyhrává u duplicit). */
    var weightPreference: List<String> get() = get("weightPref", "WITHINGS_API,MANUAL,GARMIN_PERSONAL").split(','); set(v) = put("weightPref", v.joinToString(","))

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
        const val GATEWAY_DEFAULT_NAME = "Jihlava WoD Gateway – CZE"
        const val KEY_OWN_PLAN_ID = "training.ownPlanId"
        private const val WRITER_THREAD_NAME = "pulse4-settings-writer"
    }
}
