package app.pulse4.android.di

import android.content.Context
import app.pulse4.android.BuildConfig
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.android.net.OkHttpGateway
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.MeasurementExclusions
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.TrendSelector
import app.pulse4.provider.AreaResult
import app.pulse4.provider.ProviderError
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncEngine
import app.pulse4.sync.Wire
import app.pulse4.withings.AuthResult
import app.pulse4.withings.CsvImportResult
import app.pulse4.withings.HcChange
import app.pulse4.withings.HcRecord
import app.pulse4.withings.HealthConnectMapper
import app.pulse4.withings.PendingAuth
import app.pulse4.withings.PendingAuthStore
import app.pulse4.withings.TokenVault
import app.pulse4.withings.WithingsApi
import app.pulse4.withings.WithingsConfig
import app.pulse4.withings.WithingsCredentials
import app.pulse4.withings.WithingsCsv
import app.pulse4.withings.WithingsFetcher
import app.pulse4.withings.WithingsOAuth
import app.pulse4.withings.WithingsSession
import app.pulse4.withings.WithingsTokens
import app.pulse4.withings.WithingsWebClient
import app.pulse4.withings.WithingsWebConfig
import app.pulse4.withings.WithingsWebFetcher
import app.pulse4.withings.WithingsWebMapper
import app.pulse4.withings.WithingsWebSession
import app.pulse4.withings.WithingsProfiles
import app.pulse4.withings.WithingsUserProfile
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Tokeny Withings: zapečetěné Keystorem, zápis atomicky (viz [SecretStore.put]); do zálohy a diagnostiky se nikdy nedostanou. */
class SecretTokenVault(private val secrets: SecretStore, private val keyName: String = "withings.tokens") : TokenVault {
    override fun load(): WithingsTokens? = secrets.getString(keyName)?.let { runCatching { Wire.json.decodeFromString(WithingsTokens.serializer(), it) }.getOrNull() }
    override fun save(t: WithingsTokens) = secrets.putString(keyName, Wire.json.encodeToString(WithingsTokens.serializer(), t))
    override fun clear() = secrets.delete(keyName)
}

class SecretPendingStore(private val secrets: SecretStore, private val keyName: String = "withings.pending") : PendingAuthStore {
    override fun put(p: PendingAuth) = secrets.putString(keyName, "${p.state}|${p.createdAtMs}|${p.redirectUri}")
    override fun get(): PendingAuth? = secrets.getString(keyName)?.split('|', limit = 3)?.takeIf { it.size == 3 }?.let { PendingAuth(it[0], it[1].toLongOrNull() ?: 0, it[2]) }
    override fun clear() = secrets.delete(keyName)
}

sealed interface WithingsUiState {
    data object Idle : WithingsUiState
    data object WaitingForBrowser : WithingsUiState
    data class Connected(
        val userId: String,
        val userName: String? = null,
        val isWeb: Boolean = false,
        val childName: String? = null,
        val lastSyncMs: Long? = null,
    ) : WithingsUiState
    data class Failed(val message: String) : WithingsUiState
}

/**
 * Konektor Withings:
 * 1. Webový konektor (doporučený, bez nutnosti developer účtu, API klíčů či serveru):
 *    Uživatel se přihlásí v nativním dialogu, konektor převezme session cookies a komunikuje přímo
 *    se scalews.withings.com API.
 * 2. OAuth API (záložní cesta pro vývojářské účty s Client ID a Secretem).
 * 3. CSV import a manuální zápis váhy.
 * Podporuje jak hlavní profil rodiče, tak volbu dětského profilu a automatické přeposílání
 * dětských měření přes šifrovaný P2P kanál Reticulum přímo do telefonu dítěte.
 */
class WithingsService internal constructor(
    private val context: Context,
    private val sl: ServiceLocator,
    private val http: app.pulse4.provider.HttpGateway,
    private val selfIdProvider: () -> String,
) {
    constructor(context: Context, sl: ServiceLocator) : this(
        context = context,
        sl = sl,
        http = OkHttpGateway(),
        selfIdProvider = { sl.bridge.ensureStarted().deliveryHash },
    )

    private val vault = SecretTokenVault(sl.secrets, "withings.tokens")
    private val childVault = SecretTokenVault(sl.secrets, "withings.child.tokens")
    private val webClient by lazy {
        WithingsWebClient(http).apply {
            onExtendTrace = { msg -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.EXTEND, msg) }
        }
    }

    fun loadWebSession(): WithingsWebSession? =
        sl.secrets.getString(WEB_SESSION_KEY)?.let {
            runCatching { Wire.json.decodeFromString(WithingsWebSession.serializer(), it) }.getOrNull()
        }

    fun saveWebSession(s: WithingsWebSession) {
        sl.secrets.putString(WEB_SESSION_KEY, Wire.json.encodeToString(WithingsWebSession.serializer(), s))
        sl.settings.withingsDirectEnabled = true
        _state.value = WithingsUiState.Connected(
            userId = s.primaryUserId.toString(),
            userName = s.primaryUserName,
            isWeb = true,
            childName = WithingsProfiles.sessionChild(s)?.displayName,
            lastSyncMs = s.lastSyncMs
        )
    }

    /**
     * Smaže webovou relaci, uložené heslo a cookies (R4-5). Nikdy nevolat z hlavního vlákna.
     * Zámek autentizace se bere s předností a timeoutem [WithingsAuthGate.DISCONNECT_WAIT_TIMEOUT_MS]:
     * obnova na pozadí dostane signál k přerušení mezi HTTP požadavky. Vrací `false`, když se zámek
     * nepodařilo včas získat (nic se nesmazalo, UI nabídne opakování).
     */
    fun clearWebSession(): Boolean {
        val r = authGate.manual(WithingsAuthGate.DISCONNECT_WAIT_TIMEOUT_MS) {
            authGate.bumpGeneration()
            sl.secrets.delete(WEB_SESSION_KEY)
            sl.secrets.delete(WithingsPasswordVault.KEY_PASSWORD)
            sl.secrets.delete("withings.web.cookiejar")
            sessionCoordinator.clearAuthPauseAndBackoff()
            directAuth.clearPersistedCookies()
            val oauth = vault.load()
            if (oauth != null) {
                _state.value = WithingsUiState.Connected(oauth.userId)
            } else {
                _state.value = WithingsUiState.Idle
            }
        }
        if (r is WithingsAuthGate.GateResult.TimedOut) {
            PLog.w("Withings") { "clearWebSession: auth gate busy, timed out" }
            return false
        }
        return true
    }

    private val _state = MutableStateFlow<WithingsUiState>(
        sl.secrets.getString(WithingsSessionCoordinator.KEY_PAUSED_REASON)?.takeIf { it.isNotBlank() }?.let {
            WithingsUiState.Failed(
                sl.secrets.getString(WithingsSessionCoordinator.KEY_PAUSED_MESSAGE)
                    ?: "Relace Withings vyžaduje ruční přihlášení"
            )
        }
            // Soft prompt: silent renewal kept failing (the app keeps retrying, but the user should know).
            ?: (sl.secrets.getString(WithingsSessionCoordinator.KEY_OTHER_AUTH_FAILURES)?.toIntOrNull() ?: 0)
                .takeIf { it >= WithingsReauthPolicy.ATTENTION_AFTER_FAILURES }
                ?.let { WithingsUiState.Failed(WithingsSessionCoordinator.MSG_REPEATED_FAILURES) }
            ?: loadWebSession()?.let {
                WithingsUiState.Connected(
                    userId = it.primaryUserId.toString(),
                    userName = it.primaryUserName,
                    isWeb = true,
                    childName = WithingsProfiles.sessionChild(it)?.displayName,
                    lastSyncMs = it.lastSyncMs
                )
            }
            ?: vault.load()?.let { WithingsUiState.Connected(it.userId) }
            ?: WithingsUiState.Idle
    )
    val state: StateFlow<WithingsUiState> = _state
    @Volatile private var pendingForChild: Boolean = false

    private fun config() = WithingsConfig(redirectUri = BuildConfig.WITHINGS_REDIRECT)
    private fun creds(): WithingsCredentials? {
        val id = sl.settings.withingsClientId; val secret = sl.secrets.getString(CLIENT_SECRET)
        return if (id.isNotBlank() && !secret.isNullOrBlank()) WithingsCredentials(id, secret) else null
    }
    private val session by lazy { WithingsSession(config(), ::creds, http, vault) }
    private val oauth by lazy { WithingsOAuth(config(), ::creds, http, vault, SecretPendingStore(sl.secrets, "withings.pending")) }

    private val childSession by lazy { WithingsSession(config(), ::creds, http, childVault) }
    private val childOAuth by lazy { WithingsOAuth(config(), ::creds, http, childVault, SecretPendingStore(sl.secrets, "withings.child.pending")) }

    fun saveCredentials(clientId: String, secret: String) { sl.settings.withingsClientId = clientId; sl.secrets.putString(CLIENT_SECRET, secret.trim()) }
    fun hasCredentials() = creds() != null
    fun isConnected(): Boolean = loadWebSession()?.isConnected() == true || session.isConnected()

    /** A web session was ever stored on this phone (so a keepalive makes sense); false = Withings never connected. */
    fun hasStoredWebSession(): Boolean = loadWebSession() != null
    fun childUserId(): String? = WithingsProfiles.sessionChild(loadWebSession())?.id?.toString() ?: childVault.load()?.userId

    /**
     * Single source of truth for the child shown in the Withings card. Follows the R4-6 fixed binding of the
     * selected child recipient (the profile that is really forwarded); without a binding it falls back to the
     * validated session child. Only provable children are ever returned (never an adult profile).
     */
    fun displayedChild(): WithingsUserProfile? {
        val ws = loadWebSession()
        val recipient = sl.settings.childRecipientIdentity
        val boundUid = if (recipient.isNotBlank()) boundChildWebUid(recipient) else null
        if (boundUid != null) {
            return ws?.let { WithingsProfiles.children(it.allProfiles, it.primaryUserId) }
                ?.firstOrNull { it.id.toString() == boundUid }
        }
        return WithingsProfiles.sessionChild(ws)
    }

    /** Ověří cookies a načte seznam profilů účtu pro dialog výběru profilu */
    fun verifyWebCookies(cookies: String, sessionToken: String? = null): List<WithingsUserProfile> {
        return webClient.getUsersList(cookies, sessionToken)
    }

    /**
     * Zámek datového importu (runWebImport / runImport / selectProfiles). Ruční přihlášení ho nikdy nebere,
     * aby nečekalo na dlouhý import; autentizační stav chrání [authGate].
     * Pořadí zámků: importLock → authGate (nikdy obráceně).
     */
    private val importLock = Any()

    /**
     * Single-flight guard in front of [importLock]: a UI- or worker-initiated import that arrives while another
     * import is running returns immediately (null = skipped) instead of queueing a waiter thread behind it.
     * Order: importGate -> importLock -> authGate.
     */
    internal val importGate = ImportGate()

    /** True while a Withings import is in progress (UI shows "sync already running" instead of "not connected"). */
    val importRunning: Boolean get() = importGate.isBusy
    internal val authGate = WithingsAuthGate()
    @Volatile private var lastExtendFailedAtMs: Long = 0L
    private val authDiagnostics by lazy {
        WithingsAuthDiagnostics(
            load = { sl.secrets.getString(WithingsAuthDiagnostics.STORE_KEY) },
            persist = { sl.secrets.putString(WithingsAuthDiagnostics.STORE_KEY, it) },
        )
    }
    private val directAuth by lazy {
        WithingsDirectAuth(
            webClient = webClient,
            loadPersistedCookies = { sl.secrets.getString("withings.web.cookiejar") },
            savePersistedCookies = { sl.secrets.putString("withings.web.cookiejar", it) },
            diagnostics = authDiagnostics,
        )
    }

    /** Redigovaný záznam posledních pokusů o přihlášení / tiché obnovení (bez cookies, hesel, tokenů a e-mailu). */
    fun authDiagnosticsText(): String {
        val ws = runCatching { loadWebSession() }.getOrNull()
        val hasSession = ws?.isConnected() == true
        val hasKeyCookie = ws?.cookies?.contains("session_key=") == true
        val status = runCatching { sessionCoordinator.diagnosticSummary(hasSession, hasKeyCookie) }.getOrNull()
        return authDiagnostics.export(statusLine = status)
    }

    fun clearAuthDiagnostics() = authDiagnostics.clear()

    /** Čitelný důvod pro UI, když synchronizace skončila stavem `NeedsUser`. */
    fun syncNeedsUserMessage(): String {
        val paused = sessionCoordinator.pausedMessage()
        if (!paused.isNullOrBlank()) return paused
        val now = System.currentTimeMillis()
        val cdUntil = sessionCoordinator.reauthCooldownUntilMs()
        if (now < cdUntil) {
            val min = ((cdUntil - now) + 59_999L) / 60_000L
            return "Relace Withings vypršela (ochranná pauza ještě $min min). Můžete se přihlásit ručně."
        }
        val pwUntil = sessionCoordinator.passwordCooldownUntilMs()
        if (now < pwUntil) {
            val min = ((pwUntil - now) + 59_999L) / 60_000L
            return "Relace Withings vypršela (automatická obnova za $min min). Zkuste synchronizaci znovu za chvíli nebo se přihlaste ručně."
        }
        return "Relace Withings vypršela – přihlaste se prosím znovu."
    }

    /**
     * Spustí ruční (uživatelskou) operaci přihlášení s předností před obnovou na pozadí.
     * Čeká nejvýše [WithingsAuthGate.MANUAL_WAIT_TIMEOUT_MS]; při čekání zavolá [onWaiting].
     */
    private fun manualAuth(onWaiting: () -> Unit, block: () -> WithingsLoginResult): WithingsLoginResult =
        when (val g = authGate.manual(WithingsAuthGate.MANUAL_WAIT_TIMEOUT_MS, onWaiting, block)) {
            is WithingsAuthGate.GateResult.Done -> g.value
            WithingsAuthGate.GateResult.TimedOut -> {
                PLog.w("Withings") { "manual login: auth gate busy, timed out" }
                WithingsLoginResult.Error(MANUAL_WAIT_TIMEOUT_MESSAGE, WithingsAuthFailureKind.NETWORK)
            }
        }

    private val authStore = object : WithingsAuthStateStore {
        override fun getString(key: String): String? = sl.secrets.getString(key)
        override fun putString(key: String, value: String) = sl.secrets.putString(key, value)
        override fun delete(key: String) = sl.secrets.delete(key)
    }
    private val passwordVault = WithingsPasswordVault(authStore)

    private val sessionCoordinator by lazy {
        WithingsSessionCoordinator(
            store = authStore,
            isDirectEnabled = { sl.settings.withingsDirectEnabled },
            loadSession = ::loadWebSession,
            saveSession = ::saveWebSession,
            extendSession = { cookies, token ->
                val res = webClient.extendSessionDetailed(cookies, token)
                lastExtendFailedAtMs = if (res is app.pulse4.withings.WithingsExtendResult.Success) 0L else System.currentTimeMillis()
                res
            },
            hasUsableCookies = { directAuth.hasUsableCookies() },
            trySilentSsoRefresh = { directAuth.trySilentSsoRefresh(shouldAbort = authGate::manualPending) },
            loginPassword = { email, pass ->
                directAuth.loginPassword(email, pass, background = true, shouldAbort = authGate::manualPending)
            },
            onSilentRefreshOk = { res, emailFallback ->
                lastExtendFailedAtMs = 0L
                applySilentRefreshResult(res, emailFallback)
            },
            onAuthPaused = { _, message -> _state.value = WithingsUiState.Failed(message) },
            onLog = { msg -> PLog.i("Withings") { msg } },
            onDiag = { msg -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.REAUTH, msg) },
            shouldAbort = authGate::manualPending,
        )
    }

    fun isAutoReloginPaused(): Boolean = sessionCoordinator.isAutoReloginPaused()
    fun authPausedMessage(): String? = sessionCoordinator.pausedMessage()

    fun pendingEmail(): String? = directAuth.pendingEmail
    fun isAwaitingCode(): Boolean = directAuth.isAwaitingCode
    fun pendingCodeKind(): WithingsCodeKind = directAuth.pendingCodeKind

    /**
     * Vyžádá zaslání 8místného přihlašovacího kódu na e-mail v pozadí (pro účty Google, Apple i účty bez hesla).
     */
    fun requestDirectEmailCode(email: String, onWaiting: () -> Unit = {}): WithingsLoginResult = manualAuth(onWaiting) {
        val em = email.trim()
        sl.secrets.putString(KEY_EMAIL, em)
        val r = directAuth.requestEmailCode(em)
        if (r is WithingsLoginResult.Ok) {
            sessionCoordinator.clearAuthPauseAndBackoff()
            val existing = loadWebSession()
            val primary = existing?.primaryUserId?.let { pid -> r.profiles.firstOrNull { it.id == pid } }
                ?: r.profiles.firstOrNull { it.isPrimary }
                ?: r.profiles.first()
            val child = WithingsProfiles.resolveChild(r.profiles, primary.id, currentChildId = existing?.childUserId)
            completeWebLogin(
                cookies = r.session.cookies,
                primary = primary,
                child = child,
                sessionToken = r.session.sessionToken,
                allProfiles = r.profiles,
                email = em
            )
        }
        r
    }

    /** Znovu odešle 8místný přihlašovací kód na e-mail v pozadí. */
    fun resendDirectEmailCode(emailFallback: String? = null, onWaiting: () -> Unit = {}): WithingsLoginResult = manualAuth(onWaiting) {
        directAuth.resendEmailCode(emailFallback)
    }

    /**
     * Nativní přihlášení e-mailem a heslem v pozadí (stejně jako u Garminu).
     * [password] `null` = použít heslo uložené v SecretStore (UI ho nikdy nezobrazuje, R4-9).
     */
    fun loginDirectPassword(
        email: String,
        password: String?,
        rememberPassword: Boolean = true,
        onWaiting: () -> Unit = {},
    ): WithingsLoginResult = manualAuth(onWaiting) {
        val em = email.trim()
        if (em.isBlank()) {
            return@manualAuth WithingsLoginResult.Error("Zadejte e-mail účtu Withings.")
        }
        val pw = passwordVault.resolve(password)
            ?: return@manualAuth WithingsLoginResult.Error("Zadejte heslo k účtu Withings.")
        val r = directAuth.loginPassword(em, pw)
        sessionCoordinator.recordManualAuthResult(r, attemptedPassword = pw)
        // E-mail si pamatujeme vždy (i když Withings ještě vyžaduje kód), aby přežil restart procesu.
        if (r !is WithingsLoginResult.Error) sl.secrets.putString(KEY_EMAIL, em)
        if (r is WithingsLoginResult.Ok) {
            val existing = loadWebSession()
            val primary = existing?.primaryUserId?.let { pid -> r.profiles.firstOrNull { it.id == pid } }
                ?: r.profiles.firstOrNull { it.isPrimary }
                ?: r.profiles.first()
            val child = WithingsProfiles.resolveChild(r.profiles, primary.id, currentChildId = existing?.childUserId)
            passwordVault.onLoginSucceeded(pw, rememberPassword)
            completeWebLogin(
                cookies = r.session.cookies,
                primary = primary,
                child = child,
                sessionToken = r.session.sessionToken,
                allProfiles = r.profiles,
                email = em
            )
        }
        r
    }

    /**
     * Dokončení dvoufázového ověření (kód z e-mailu, SMS nebo ověřovací aplikace TOTP).
     * [password] = heslo z předchozího kroku (`null` = uložené heslo / přihlášení jen kódem).
     */
    fun resumeDirectMfa(
        code: String,
        emailFallback: String? = null,
        password: String? = null,
        rememberPassword: Boolean = true,
        onWaiting: () -> Unit = {},
    ): WithingsLoginResult = manualAuth(onWaiting) {
        val r = directAuth.resumeMfa(code, emailFallback)
        if (r is WithingsLoginResult.Ok) {
            sessionCoordinator.clearAuthPauseAndBackoff()
            val existing = loadWebSession()
            val primary = existing?.primaryUserId?.let { pid -> r.profiles.firstOrNull { it.id == pid } }
                ?: r.profiles.firstOrNull { it.isPrimary }
                ?: r.profiles.first()
            val child = WithingsProfiles.resolveChild(r.profiles, primary.id, currentChildId = existing?.childUserId)
            val em = emailFallback?.trim()?.takeIf { it.isNotBlank() }
                ?: directAuth.pendingEmail?.takeIf { it.isNotBlank() }
                ?: existing?.email
                ?: sl.secrets.getString(KEY_EMAIL)
            if (!em.isNullOrBlank()) sl.secrets.putString(KEY_EMAIL, em)
            passwordVault.onLoginSucceeded(passwordVault.resolve(password), rememberPassword)
            completeWebLogin(
                cookies = r.session.cookies,
                primary = primary,
                child = child,
                sessionToken = r.session.sessionToken,
                allProfiles = r.profiles,
                email = em
            )
        } else if (r is WithingsLoginResult.Error) {
            sessionCoordinator.recordManualAuthResult(r)
        }
        r
    }

    /** Stav formuláře: je uložené heslo? Pamatovat? (R4-9 – heslo samotné UI nikdy nedostane). */
    data class LoginPrefs(
        val hasStoredPassword: Boolean,
        val rememberPassword: Boolean,
        val savedEmail: String? = null,
        val pausedMessage: String? = null,
        val awaitingCode: Boolean = false,
        val codeKind: WithingsCodeKind = WithingsCodeKind.EMAIL,
    )

    /**
     * Bezpečné čtení stavu formuláře pro UI – volat **mimo hlavní vlákno** (SecretStore / Keystore).
     * Keystore chyba = žádné uložené heslo / e-mail.
     */
    fun loginPrefs(): LoginPrefs = LoginPrefs(
        hasStoredPassword = runCatching { passwordVault.hasStoredPassword() }.getOrDefault(false),
        rememberPassword = runCatching { passwordVault.rememberPreference() }.getOrDefault(false),
        savedEmail = runCatching {
            sl.secrets.getString(KEY_EMAIL)?.takeIf { it.isNotBlank() }
                ?: loadWebSession()?.email?.takeIf { it.isNotBlank() }
                ?: directAuth.pendingEmail
        }.getOrNull(),
        pausedMessage = runCatching { sessionCoordinator.pausedMessage() }.getOrNull(),
        awaitingCode = directAuth.isAwaitingCode,
        codeKind = directAuth.pendingCodeKind,
    )

    /** Uloží volbu „Pamatovat heslo“; vypnutí uložené heslo hned smaže. */
    fun setRememberPassword(remember: Boolean) = passwordVault.setRememberPreference(remember)

    private fun applySilentRefreshResult(r: WithingsLoginResult.Ok, emailFallback: String? = null) {
        val nowMs = System.currentTimeMillis()
        val existing = loadWebSession()
        val primary = existing?.primaryUserId?.let { pid -> r.profiles.firstOrNull { it.id == pid } }
            ?: r.profiles.firstOrNull { it.isPrimary }
            ?: r.profiles.first()
        val child = WithingsProfiles.resolveChild(r.profiles, primary.id, currentChildId = existing?.childUserId)
        val updated = WithingsWebSession(
            cookies = r.session.cookies,
            sessionToken = r.session.sessionToken ?: existing?.sessionToken,
            primaryUserId = primary.id,
            primaryUserName = primary.displayName,
            primaryUserTimezone = primary.timezone,
            childUserId = child?.id,
            childUserName = child?.displayName,
            allProfiles = r.profiles.ifEmpty { existing?.allProfiles.orEmpty() },
            lastSyncMs = existing?.lastSyncMs,
            lastExtendedMs = nowMs,
            email = emailFallback ?: existing?.email ?: sl.secrets.getString(KEY_EMAIL),
        )
        updated.email?.takeIf { it.isNotBlank() }?.let { sl.secrets.putString(KEY_EMAIL, it) }
        saveWebSession(updated)
        sl.settings.withingsProfileLabel = primary.displayName
    }

    /**
     * Automatické tiché obnovení relace ze zapečetěného úložiště bez zásahu uživatele:
     * 1. Tiché SSO přes dlouhodobé cookies `account.withings.com` (funguje i bez hesla).
     * 2. Tiché znovupřihlášení e-mailem a heslem (pouze pokud není aktivní circuit-breaker / backoff).
     */
    fun tryAutoReLogin(): Boolean = authGate.background {
        sessionCoordinator.tryAutoReLogin()
    }

    /** Prodlouží existující webovou relaci Withings nebo provede automatické tiché znovupřihlášení. */
    fun renewSession(forceExtend: Boolean = false, manualTriggered: Boolean = false): Boolean = authGate.background {
        if (sl.settings.withingsDirectEnabled) {
            return@background sessionCoordinator.renewSession(forceExtend, manualTriggered = manualTriggered)
        }
        if (session.isConnected()) {
            return@background runCatching { session.accessToken(); true }.getOrDefault(false)
        }
        false
    }

    /** Dokončí přihlášení vybraných profilů a spustí počáteční import */
    fun completeWebLogin(
        cookies: String,
        primary: WithingsUserProfile,
        child: WithingsUserProfile? = null,
        sessionToken: String? = null,
        allProfiles: List<WithingsUserProfile> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        email: String? = null,
    ) = authGate.background {
        authGate.bumpGeneration()
        lastExtendFailedAtMs = 0L
        sessionCoordinator.clearAuthPauseAndBackoff()
        val existing = loadWebSession()
        val profiles = allProfiles.ifEmpty { existing?.allProfiles.orEmpty() }
        val effectiveEmail = email?.trim()?.takeIf { it.isNotBlank() } ?: existing?.email ?: sl.secrets.getString(KEY_EMAIL)
        effectiveEmail?.takeIf { it.isNotBlank() }?.let { sl.secrets.putString(KEY_EMAIL, it) }
        // Only a provable child may be stored (never the second adult), even if the caller passed one.
        val validChild = child?.takeIf { c -> WithingsProfiles.children(profiles, primary.id).any { it.id == c.id } }
        val s = WithingsWebSession(
            cookies = cookies,
            sessionToken = sessionToken ?: existing?.sessionToken,
            primaryUserId = primary.id,
            primaryUserName = primary.displayName,
            primaryUserTimezone = primary.timezone,
            childUserId = validChild?.id,
            childUserName = validChild?.displayName,
            allProfiles = profiles,
            lastSyncMs = existing?.lastSyncMs,
            lastExtendedMs = nowMs,
            email = effectiveEmail,
        )
        saveWebSession(s)
        sl.settings.withingsProfileLabel = primary.displayName
        // Ruční re-login stejného účtu nesmí resetovat kurzor na 730denní re-import:
        if (existing?.primaryUserId != primary.id) {
            runCatching { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        }
        // Spustit počáteční import na pozadí, aby neblokoval okamžité zavření UI dialogu:
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            kotlinx.coroutines.delay(1000L)
            runCatching { runWebImport(nowMs) }
        }
    }

    /** Přepne aktivní hlavní nebo dětský profil v rámci existující relace a spustí synchronizaci. */
    fun selectProfiles(primaryId: Long, childId: Long?, nowMs: Long = System.currentTimeMillis()): Boolean =
        // A profile switch must not be dropped, so it waits for a running import (it is always called from IO).
        importGate.runBlocking { selectProfilesLocked(primaryId, childId, nowMs) }

    private fun selectProfilesLocked(primaryId: Long, childId: Long?, nowMs: Long): Boolean = synchronized(importLock) {
        val s = loadWebSession() ?: return@synchronized false
        val profiles = s.allProfiles.ifEmpty {
            runCatching { webClient.getUsersList(s.cookies, s.sessionToken) }.getOrDefault(emptyList())
        }
        val primary = profiles.firstOrNull { it.id == primaryId } ?: return@synchronized false
        // childId == null means "no preference": keep the current child (if still a provable child), else auto-bind.
        // A non-child id (e.g. the second adult) is never accepted.
        val child = WithingsProfiles.resolveChild(
            profiles, primary.id, requestedChildId = childId, currentChildId = s.childUserId,
        )
        val updated = s.copy(
            primaryUserId = primary.id,
            primaryUserName = primary.displayName,
            primaryUserTimezone = primary.timezone,
            childUserId = child?.id,
            childUserName = child?.displayName,
            allProfiles = profiles
        )
        authGate.background {
            authGate.bumpGeneration()
            saveWebSession(updated)
        }
        sl.settings.withingsProfileLabel = primary.displayName
        runCatching { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        runCatching { runWebImport(nowMs) }
        return true
    }

    /** URL pro systémový prohlížeč – záložní OAuth přihlášení. */
    fun beginLogin(nowMs: Long): String {
        pendingForChild = false
        val u = oauth.begin(nowMs)
        _state.value = WithingsUiState.WaitingForBrowser
        return u
    }

    /** URL pro připojení dětského profilu z rodinného účtu Withings přes OAuth. */
    fun beginChildLogin(nowMs: Long): String {
        pendingForChild = true
        return childOAuth.begin(nowMs)
    }

    /** Voláno z `MainActivity` při návratu přes App Link. */
    fun handleCallback(url: String, receivedAtMs: Long) {
        if (pendingForChild) {
            pendingForChild = false
            childOAuth.complete(url, receivedAtMs, System.currentTimeMillis(), childSession)
            return
        }
        _state.value = when (val r = oauth.complete(url, receivedAtMs, System.currentTimeMillis(), session)) {
            is AuthResult.Connected -> WithingsUiState.Connected(r.userId)
            is AuthResult.Failed -> WithingsUiState.Failed(r.reason.name)
        }
    }

    /** Odpojí Withings (R4-5: volat z IO, nikdy z UI vlákna). `false` = obnova na pozadí nepustila zámek včas. */
    fun disconnect(): Boolean {
        if (!clearWebSession()) return false
        vault.clear()
        runCatching { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        _state.value = WithingsUiState.Idle
        return true
    }

    fun disconnectChild() {
        val s = loadWebSession()
        if (s != null) {
            saveWebSession(s.copy(childUserId = null, childUserName = null))
        }
        childVault.clear()
    }

    /** Import dat přes webový konektor (váha, tuk, svaly, kosti, voda, beztuková hmota, viscerální tuk, cévní věk, PWV, BMR, tep, ECG). */
    fun runWebImport(nowMs: Long, allowRetry: Boolean = true): AreaResult? =
        importGate.tryRun(onBusy = { skippedBusy("runWebImport") }) { runWebImportLocked(nowMs, allowRetry) }

    /**
     * Switches the UI to "log in" ONLY when a human is really required (hard pause: code, changed password, locked
     * account, no stored password; or silent renewal failed repeatedly). A plain expired session that the background
     * ladder is still working on (cooldown / backoff) is not an error the user can fix, so it stays out of their face;
     * the failed import is still visible as the last sync error.
     */
    private fun markNeedsLoginIfHumanRequired() {
        if (sessionCoordinator.needsHumanInput()) {
            _state.value = WithingsUiState.Failed(
                sessionCoordinator.pausedMessage() ?: WithingsSessionCoordinator.MSG_REPEATED_FAILURES
            )
        }
    }

    private fun skippedBusy(what: String): AreaResult? {
        PLog.i("Withings") { "$what skipped: another import is already running" }
        return null
    }

    private fun runWebImportLocked(nowMs: Long, allowRetry: Boolean): AreaResult? = synchronized(importLock) {
        if (sessionCoordinator.isAutoReloginPaused()) {
            _state.value = WithingsUiState.Failed(
                sessionCoordinator.pausedMessage() ?: "Relace Withings vyžaduje ruční přihlášení"
            )
            return@synchronized null
        }
        if (authGate.manualPending()) {
            PLog.i("Withings") { "runWebImport skipped: manual login pending" }
            return@synchronized null
        }
        // Generace relace na začátku importu: pokud se mezitím uživatel ručně přihlásí, import nesmí
        // přepsat novou relaci starými cookies ani přepnout UI do stavu „vyžaduje přihlášení“.
        val startGen = authGate.generation()
        val s = loadWebSession() ?: return@synchronized null
        if (!sl.settings.withingsDirectEnabled || !s.isConnected()) return@synchronized null

        runCatching {
            val freshProfiles = webClient.getUsersList(s.cookies, s.sessionToken)
            if (freshProfiles.isNotEmpty()) authGate.saveIfCurrent(startGen) {
                val cur = loadWebSession() ?: s
                // Keeps a valid stored child, drops a stale non-child (e.g. second adult saved by an older
                // version) and auto-binds a genuine child when none is bound.
                val newChild = WithingsProfiles.resolveChild(
                    freshProfiles, cur.primaryUserId, currentChildId = cur.childUserId,
                )
                val newChildId = newChild?.id
                val newChildName = newChild?.displayName

                if (cur.allProfiles != freshProfiles || cur.childUserId != newChildId || cur.childUserName != newChildName) {
                    saveWebSession(cur.copy(
                        allProfiles = freshProfiles,
                        childUserId = newChildId,
                        childUserName = newChildName
                    ))
                }
            }
        }

        val db = sl.db
        val stateStore = RoomAreaStateStore(db, "withings.")
        // Jednorázová migrace pro dotažení nových metrik (viscerální tuk, ECG, segmenty) – nikdy neopakovat při každém syncu:
        if (sl.secrets.getString("withings.full_backfill_v2") == null) {
            val latestEcg = db.observations().latest(MetricType.ECG.name)
            val latestMuscle = db.observations().latest(MetricType.MUSCLE_MASS.name)
            if (db.observations().latest(MetricType.VISCERAL_FAT.name) == null ||
                latestEcg == null ||
                latestEcg.value < 30.0 ||
                latestMuscle?.origin?.contains("|segm:") != true
            ) {
                stateStore.put(SyncArea.WEIGHT, app.pulse4.provider.AreaState())
            }
            sl.secrets.putString("withings.full_backfill_v2", "1")
        }
        if (sl.secrets.getString("withings.ecg_typed_v2") == null) {
            val legacyEcgIds = db.observations().latestRows(MetricType.ECG.name, 500)
                .filter { it.provider == Provider.WITHINGS_API.name }
                .map { it.id }
            if (legacyEcgIds.isNotEmpty()) {
                db.observations().markDeleted(legacyEcgIds)
            }
            // Jednorázový reset kurzoru Withings, aby se historie ECG znovu naimportovala do typovaných ECG_* řádků.
            stateStore.put(SyncArea.WEIGHT, app.pulse4.provider.AreaState())
            sl.secrets.putString("withings.ecg_typed_v2", "1")
        }
        val activeUserId = loadWebSession()?.primaryUserId?.toString()
        var refreshFallbackAttempted = false
        val fetcher = WithingsWebFetcher(
            client = webClient,
            sessionProvider = ::loadWebSession,
            onSessionExtended = { ext ->
                if (!authGate.saveIfCurrent(startGen) { saveWebSession(ext) }) {
                    PLog.i("Withings") { "runWebImport: dropped stale extended session (manual login happened)" }
                }
            },
            defaultZone = sl.settings.zoneId,
            existingIds = { f, t ->
                if (activeUserId != null) db.observations().idsInForAccount(Provider.WITHINGS_API.name, activeUserId, f, t).toSet()
                else db.observations().idsIn(Provider.WITHINGS_API.name, f, t).toSet()
            },
            exclusions = MeasurementExclusions { db.exclusions().count(it) > 0 },
            nowMs = { nowMs },
            config = WithingsWebConfig(),
            existingHeartRates = {
                val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
                db.observations()
                    .ofTypesIncludingDeleted(listOf(MetricType.HEART_RATE.name), today.minusDays(730).toString(), today.plusDays(1).toString())
                    .filter { !it.deleted && it.provider == Provider.WITHINGS_API.name }
                    .associate { (it.startUtcMs / 1000L) to it.value }
            },
            onRefreshFallback = {
                refreshFallbackAttempted = true
                // WithingsWebFetcher už extendSession() zkusil před okamžikem – další extend by byl jen duplicitní POST.
                if (sessionCoordinator.tryAutoReLogin()) loadWebSession() else null
            },
            existingIdsByGrpIds = { _ ->
                if (activeUserId != null) db.observations().idsInForAccount(Provider.WITHINGS_API.name, activeUserId, 0L, Long.MAX_VALUE).toSet()
                else emptySet()
            },
            onWorkouts = { workouts -> saveWithingsWorkouts(db, workouts) },
            recentlyFailedExtend = {
                val failedAt = lastExtendFailedAtMs
                failedAt > 0L && (System.currentTimeMillis() - failedAt) in 0 until 60_000L
            },
            onExtendOutcome = { ok, atMs ->
                lastExtendFailedAtMs = if (ok) 0L else atMs
            },
        )
        val engine = SyncEngine(
            fetcher = fetcher,
            sink = { _, batch ->
                db.runInTransaction {
                    db.observations().upsert(batch.items.map { it.toRow() })
                    if (batch.tombstones.isNotEmpty()) {
                        db.observations().markDeleted(batch.tombstones)
                    }
                }
            },
            states = stateStore
        )

        // Odstranit případné syntetické záložní váhy (garmin-hist-weight-*), jakmile je Withings připojen:
        runCatching {
            val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
            val fakeIds = db.observations()
                .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name), today.minusDays(730).toString(), today.plusDays(1).toString())
                .filter { !it.deleted && (it.id.startsWith("garmin-hist-weight-") || it.externalId?.startsWith("hist-w-") == true) }
                .map { it.id }
            if (fakeIds.isNotEmpty()) {
                db.observations().markDeleted(fakeIds)
            }
        }

        PLog.i("Withings") { "runWebImport: running engine.runArea for user ${s.primaryUserId}" }
        authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, if (allowRetry) "web_start" else "web_retry")
        val result = engine.runArea(SyncArea.WEIGHT, nowMs)
        PLog.i("Withings") { "runWebImport result: $result" }
        when (result) {
            is AreaResult.Success -> {
                authDiagnostics.mark(
                    WithingsAuthDiagnostics.Flow.SYNC,
                    "web_ok(saved=${result.saved})",
                )
                val latestSession = authGate.background {
                    (loadWebSession() ?: s).copy(lastSyncMs = nowMs).also { saveWebSession(it) }
                }
                // R4-6: forward only the Withings profile firmly bound to the selected child recipient
                // (never the session's display child, and never an adult profile):
                val childUid = sl.settings.childRecipientIdentity.takeIf { it.isNotBlank() }
                    ?.let { childWebUidFor(it) }?.toLongOrNull()
                if (childUid != null && sl.settings.childRecipientIdentity.isNotBlank()) {
                    runCatching {
                        val fromSec = (nowMs / 1000L) - 60L * 86_400L
                        val childGroups = webClient.getMeasures(
                            cookies = latestSession.cookies,
                            userId = childUid,
                            startDateSec = fromSec,
                            endDateSec = nowMs / 1000L,
                            sessionToken = latestSession.sessionToken
                        )
                        val childMapped = WithingsWebMapper.map(childGroups, childUid, sl.settings.zoneId)
                        val childBodyObs = childMapped.items.filter {
                            it.type in CHILD_ACCEPTED_TYPES && isValidChildBodyComposition(it.type, it.value)
                        }
                        val sent = forwardToChild(childBodyObs, sl.settings.childRecipientIdentity, nowMs)
                        if (sent > 0) {
                            runCatching { sl.transport.pump(nowMs, 2500L) }
                        }
                    }
                }
            }
            is AreaResult.Failed -> {
                authDiagnostics.mark(
                    WithingsAuthDiagnostics.Flow.SYNC,
                    "web_fail(${result.error::class.java.simpleName})",
                )
                if (result.error is ProviderError.Unauthorized && authGate.generation() == startGen) {
                    if (allowRetry && !refreshFallbackAttempted && !sessionCoordinator.isAutoReloginPaused() && renewSession(forceExtend = true)) {
                        return@synchronized runWebImport(nowMs, allowRetry = false)
                    }
                    markNeedsLoginIfHumanRequired()
                }
            }
            is AreaResult.NeedsUser -> if (authGate.generation() == startGen) {
                authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "web_needs_user")
                if (allowRetry && !refreshFallbackAttempted && !sessionCoordinator.isAutoReloginPaused() && renewSession(forceExtend = true)) {
                    return@synchronized runWebImport(nowMs, allowRetry = false)
                }
                markNeedsLoginIfHumanRequired()
            }
            else -> Unit
        }
        result
    }

    /** Hlavní import váhy a složení těla: upřednostňuje přímé webové přihlášení, jako zálohu používá OAuth. */
    fun runImport(nowMs: Long): AreaResult? =
        importGate.tryRun(onBusy = {
            authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "skip(busy)")
            skippedBusy("runImport")
        }) { runImportLocked(nowMs) }

    private fun runImportLocked(nowMs: Long): AreaResult? = synchronized(importLock) {
        if (!sl.settings.withingsDirectEnabled) return@synchronized null
        if (loadWebSession()?.isConnected() == true) {
            return@synchronized runWebImport(nowMs)
        }
        if (!session.isConnected()) return@synchronized null
        authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "oauth_start")
        val db = sl.db
        val fetcher = WithingsFetcher(
            config(), WithingsApi(config(), session, http), session, { vault.load()!!.userId }, sl.settings.zoneId,
            existingIds = { f, t -> db.observations().idsIn(Provider.WITHINGS_API.name, f, t).toSet() },
            exclusions = MeasurementExclusions { db.exclusions().count(it) > 0 }, nowMs = { nowMs },
            onWorkouts = { workouts -> saveWithingsWorkouts(db, workouts) },
        )
        val engine = SyncEngine(fetcher, { _, b ->
            db.runInTransaction {
                db.observations().upsert(b.items.map { it.toRow() })
                if (b.tombstones.isNotEmpty()) db.observations().markDeleted(b.tombstones)
            }
        }, RoomAreaStateStore(db, "withings."))
        val res = runCatching { engine.runArea(SyncArea.WEIGHT, nowMs) }.getOrElse { AreaResult.Failed(it as? ProviderError ?: ProviderError.Server(0)) }
        when (res) {
            is AreaResult.Success -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "oauth_ok(saved=${res.saved})")
            is AreaResult.Failed -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "oauth_fail(${res.error::class.java.simpleName})")
            is AreaResult.NeedsUser -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "oauth_needs_user")
            else -> Unit
        }
        return res
    }

    /** Uloží sportovní aktivity z hodinek Withings (`v2/measure?action=getworkouts`) se zachováním ručních poznámek. */
    private fun saveWithingsWorkouts(db: app.pulse4.android.data.AppDatabase, workouts: List<app.pulse4.domain.Activity>) {
        if (workouts.isEmpty()) return
        runCatching {
            db.runInTransaction {
                for (w in workouts) {
                    val existing = db.activities().get(w.id)?.let { row ->
                        runCatching { Wire.json.decodeFromString(app.pulse4.domain.Activity.serializer(), row.json) }.getOrNull()
                    }
                    val merged = if (existing != null) {
                        w.copy(
                            notes = existing.notes ?: w.notes,
                            tags = (existing.tags + w.tags),
                            equipmentId = existing.equipmentId ?: w.equipmentId,
                            perceivedEffort = existing.perceivedEffort ?: w.perceivedEffort,
                        )
                    } else w
                    db.activities().upsert(merged.toRow(Wire.json.encodeToString(app.pulse4.domain.Activity.serializer(), merged)))
                }
            }
            PLog.i("Withings") { "saveWithingsWorkouts: saved ${workouts.size} workouts" }
        }.onFailure {
            PLog.w("Withings", it) { "saveWithingsWorkouts failed" }
        }
    }

    /** CSV export z aplikace Withings – nouzová a referenční cesta. Vrací počet přijatých záznamů a chyby po řádcích. */
    fun importCsv(bytes: ByteArray): CsvImportResult {
        val r = WithingsCsv.parse(bytes, sl.settings.zoneId)
        val ex = MeasurementExclusions { sl.db.exclusions().count(it) > 0 }
        sl.db.runInTransaction { sl.db.observations().upsert(app.pulse4.domain.ImportFilter.apply(r.items, ex).map { it.toRow() }) }
        return r
    }

    /** Označí měření za chybné (cizí osoba): zdroj zůstane, ale do trendu nevstoupí ani po opakovaném importu. */
    fun markWrong(observationId: String, nowMs: Long) = sl.db.runInTransaction {
        sl.db.exclusions().put(ExcludedRow(observationId, nowMs)); sl.db.observations().markDeleted(listOf(observationId))
    }

    /** Potvrdí podezřelé měření (nejednoznačná osoba), čímž vstoupí do trendu. */
    fun confirm(observationId: String) = sl.db.observations().confirm(observationId)

    /** Body trendu váhy/tuku: jedno měření na shluk duplicit podle zvolené priority zdrojů a ochranného filtru rodinných/dětských vážení. */
    fun trend(type: MetricType, days: Int = 365, includeSuspect: Boolean = false): List<app.pulse4.domain.MetricObservation> {
        val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
        val activeWithingsUid = loadWebSession()?.primaryUserId?.takeIf { it > 0 }?.toString()
        val allRows = sl.db.observations()
            .ofTypesIncludingDeleted(listOf(type.name), today.minusDays(days.toLong()).toString(), today.toString())
            .map { it.toDomain() }
            .filter { obs ->
                obs.provider != Provider.WITHINGS_API ||
                    activeWithingsUid == null ||
                    obs.accountId == activeWithingsUid ||
                    obs.accountId == "withings-csv"
            }
        val hasRealWeights = type != MetricType.WEIGHT || isConnected() || allRows.any { !it.deleted && !it.id.startsWith("garmin-hist-weight-") }
        val rawRows = if (type == MetricType.WEIGHT && hasRealWeights) {
            allRows.filterNot { it.id.startsWith("garmin-hist-weight-") }
        } else {
            allRows
        }
        val filterEnabled = sl.settings.weightFilterEnabled
        val minKg = sl.settings.weightFilterMinKg
        val maxKg = sl.settings.weightFilterMaxKg
        val rows = if (type == MetricType.WEIGHT && filterEnabled) {
            rawRows.map { obs ->
                if (obs.value !in minKg..maxKg) obs.copy(quality = app.pulse4.domain.Quality.SUSPECT) else obs
            }
        } else {
            rawRows
        }
        val pref = sl.settings.weightPreference.mapNotNull { runCatching { Provider.valueOf(it) }.getOrNull() }
        val effectiveIncludeSuspect = includeSuspect || type != MetricType.WEIGHT
        return TrendSelector.points(rows, pref, effectiveIncludeSuspect).sortedBy { it.startUtcMs }
    }

    /** Vrací poslední známou hodnotu pro každou metriku složení těla a ECG z Withings (za zadaný počet dní). */
    fun latestBodyComposition(days: Int = 730): Map<MetricType, app.pulse4.domain.MetricObservation> {
        val result = linkedMapOf<MetricType, app.pulse4.domain.MetricObservation>()
        val activeWithingsUid = loadWebSession()?.primaryUserId?.takeIf { it > 0 }?.toString()
        val filterEnabled = sl.settings.weightFilterEnabled
        val minKg = sl.settings.weightFilterMinKg
        val maxKg = sl.settings.weightFilterMaxKg
        val pref = sl.settings.weightPreference.mapNotNull { runCatching { Provider.valueOf(it) }.getOrNull() }

        for (type in BODY_COMPOSITION_TYPES) {
            val candidates = sl.db.observations().latestRows(type.name, 10).map { it.toDomain() }
                .filter { !it.deleted && (it.provider != Provider.WITHINGS_API || activeWithingsUid == null || it.accountId == activeWithingsUid) }
            val valid = candidates.filter { obs ->
                if (type == MetricType.WEIGHT && filterEnabled && (minKg != null || maxKg != null)) {
                    val inRange = obs.value in (minKg ?: Double.MIN_VALUE)..(maxKg ?: Double.MAX_VALUE)
                    inRange && obs.quality != app.pulse4.domain.Quality.SUSPECT
                } else {
                    type != MetricType.WEIGHT || obs.quality != app.pulse4.domain.Quality.SUSPECT
                }
            }
            if (valid.isNotEmpty()) {
                val zone = runCatching { ZoneId.of(sl.settings.zoneId) }.getOrElse { ZoneId.systemDefault() }
                val best = if (pref.isNotEmpty()) {
                    valid.sortedWith(
                        compareByDescending<app.pulse4.domain.MetricObservation> {
                            java.time.Instant.ofEpochMilli(it.startUtcMs).atZone(zone).toLocalDate()
                        }.thenByDescending {
                            pref.indexOf(it.provider).let { idx -> if (idx >= 0) 100 - idx else 0 }
                        }.thenByDescending { it.startUtcMs }
                    ).first()
                } else {
                    valid.maxByOrNull { it.startUtcMs }
                }
                if (best != null) {
                    result[type] = best
                    continue
                }
            }

            val pts = trend(type, days = days, includeSuspect = type != MetricType.WEIGHT)
            if (pts.isNotEmpty()) {
                result[type] = pts.last()
            } else {
                sl.db.observations().latest(type.name)?.toDomain()?.takeIf { obs ->
                    !obs.deleted && (obs.provider != Provider.WITHINGS_API || activeWithingsUid == null || obs.accountId == activeWithingsUid)
                }?.let {
                    result[type] = it
                }
            }
        }
        return result
    }

    /** Vrací nejednoznačná měření (attrib z váhy Withings nebo měření mimo váhový filtr profilu, např. dítě/člen rodiny) čekající na rozhodnutí. */
    fun suspectMeasurements(days: Int = 180): List<app.pulse4.domain.MetricObservation> {
        val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
        val rawRows = sl.db.observations()
            .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name), today.minusDays(days.toLong()).toString(), today.toString())
            .map { it.toDomain() }
            .filter { !it.deleted }
        val filterEnabled = sl.settings.weightFilterEnabled
        val minKg = sl.settings.weightFilterMinKg
        val maxKg = sl.settings.weightFilterMaxKg
        return rawRows.mapNotNull { obs ->
            val outOfBounds = filterEnabled && obs.value !in minKg..maxKg
            if (obs.quality == app.pulse4.domain.Quality.SUSPECT || outOfBounds) {
                obs.copy(quality = app.pulse4.domain.Quality.SUSPECT)
            } else null
        }.sortedByDescending { it.startUtcMs }
    }

    /**
     * Přepošle jedno konkrétní měření váhy (např. ze seznamu nejednoznačných měření na váze rodiče nebo zadanou váhu dítěte)
     * přes šifrovaný P2P kanál Reticulum přímo do telefonu dítěte (`sl.settings.childRecipientIdentity`), kde se uloží
     * do jeho vlastních osobních metrik (`observation`). Zároveň měření vyřadí z vlastního grafu rodiče.
     */
    fun forwardSingleWeightToChild(obs: app.pulse4.domain.MetricObservation, nowMs: Long, excludeFromParent: Boolean = true): Boolean {
        val childId = sl.settings.childRecipientIdentity
        if (childId.isBlank()) return false
        val confirmedObs = obs.copy(quality = app.pulse4.domain.Quality.OK)
        val count = forwardToChild(listOf(confirmedObs), childId, nowMs)
        if (excludeFromParent) {
            markWrong(obs.id, nowMs)
        }
        runCatching { sl.transport.pump(nowMs, 2500L) }
        return count > 0
    }

    /**
     * Stáhne vážení z připojeného dětského profilu ve Withings (`childVault`) a také zkontroluje dětská vážení
     * zachycená v dětském váhovém pásmu (`childWeightMinKg..childWeightMaxKg`) a odešle je přes P2P do telefonu dítěte.
     */
    fun syncAndForwardChildWeights(nowMs: Long): Int {
        val childRecipient = sl.settings.childRecipientIdentity
        if (childRecipient.isBlank()) return 0
        val toForward = mutableListOf<app.pulse4.domain.MetricObservation>()
        // R4-6: dítě dostává VŽDY jen data svého pevně navázaného Withings profilu – nezávisle na tom,
        // který dětský profil je zrovna vybraný v nastavení Withings. Bez platné vazby se neposílá nic.
        val boundUid = childWebUidFor(childRecipient) ?: return 0

        // 1. Pokud má rodič připojený Web Connector: stáhneme přímo navázaný profil dítěte.
        val webSession = loadWebSession()
        val webChildId = boundUid.toLongOrNull()
        if (webChildId != null && webSession != null && webSession.isConnected()) {
            runCatching {
                val fromSec = (nowMs - 30L * 86_400_000L) / 1000L
                val childGroups = webClient.getMeasures(
                    cookies = webSession.cookies,
                    userId = webChildId,
                    startDateSec = fromSec,
                    sessionToken = webSession.sessionToken
                )
                val mapped = WithingsWebMapper.map(
                    groups = childGroups,
                    userId = webChildId,
                    defaultZone = sl.settings.zoneId
                )
                toForward += mapped.items.filter {
                    it.type in CHILD_ACCEPTED_TYPES && isValidChildBodyComposition(it.type, it.value)
                }
            }
        }

        // 2. Pokud má rodič připojený OAuth token přímo pro dětský profil ve Withingsu (`childVault`):
        val cUid = childVault.load()?.userId
        if (cUid != null && childSession.isConnected() && cUid.toString() == boundUid) {
            runCatching {
                val api = WithingsApi(config(), childSession, http)
                val from = nowMs - 30L * 86_400_000L
                val mapped = app.pulse4.withings.WithingsMapper.map(
                    api.getMeasures(WithingsApi.Filter.DATE_WINDOW, from, nowMs),
                    cUid,
                    sl.settings.zoneId,
                    config()
                )
                toForward += mapped.items.filter {
                    it.type in CHILD_ACCEPTED_TYPES && isValidChildBodyComposition(it.type, it.value)
                }
            }
        }

        // 3. Pokud je zapnuté automatické přeposílání dětského váhového pásma z Withings (např. 12–45 kg):
        val childWebUid = boundUid
        if (sl.settings.childWeightAutoForward) {
            val cMin = sl.settings.childWeightMinKg
            val cMax = sl.settings.childWeightMaxKg
            val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
            val recent = sl.db.observations()
                .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name), today.minusDays(30).toString(), today.toString())
                .map { it.toDomain() }
                .filter {
                    !it.deleted &&
                        it.provider == Provider.WITHINGS_API &&
                        it.accountId == childWebUid &&
                        it.value in cMin..cMax
                }
            recent.forEach { obs ->
                toForward += obs
                // Pokud dětské vážení leží mimo dospělý filtr rodiče, vyřadíme ho z grafu rodiče
                if (sl.settings.weightFilterEnabled && obs.value !in sl.settings.weightFilterMinKg..sl.settings.weightFilterMaxKg) {
                    markWrong(obs.id, nowMs)
                }
            }
        }

        val sentCount = forwardToChild(toForward.distinctBy { it.id }, childRecipient, nowMs)
        if (sentCount > 0) {
            runCatching { sl.transport.pump(nowMs, 2500L) }
        }
        return sentCount
    }

    @Volatile
    private var cachedChildObservationsByRecipient: Map<String, List<app.pulse4.domain.MetricObservation>> = emptyMap()

    /**
     * Okamžité přeposlání známých dětských měření po přijetí `SNAPSHOT_REQUEST` od dítěte (R3-4),
     * bez čekání na příští Withings synchronizaci. Synchronně zařadí do outboxu známá/cachovaná měření
     * a na IO vlákně spustí odeslání + případný čerstvý Withings fetch.
     */
    internal fun onFamilyWeightSnapshotRequest(childRecipient: String, nowMs: Long): Int {
        // R4-6: jen aktuálně nastavené dítě (handler to ověřuje také; zde obrana do hloubky).
        if (childRecipient.isBlank() || childRecipient != sl.settings.childRecipientIdentity) return 0
        val candidates = collectCachedChildObservations(childRecipient, nowMs)
        val queued = forwardToChild(candidates, childRecipient, nowMs)
        if (sl.settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL) {
            CoroutineScope(Dispatchers.IO).launch {
                val synced = runCatching { syncAndForwardChildWeights(nowMs) }.getOrDefault(0)
                if (queued > 0 && synced == 0) {
                    runCatching { sl.transport.pump(nowMs, 2500L) }
                }
            }
        }
        return queued
    }

    internal fun collectCachedChildObservations(
        childRecipient: String,
        nowMs: Long,
    ): List<app.pulse4.domain.MetricObservation> {
        // R4-6: bez platné vazby (odebrané dítě, profil zmizel z účtu) se neposílá nic – ani z cache či outboxu.
        val childWebUid = childWebUidFor(childRecipient) ?: return emptyList()
        val cutoffMs = nowMs - 30L * 86_400_000L
        val collected = LinkedHashMap<String, app.pulse4.domain.MetricObservation>()
        cachedChildObservationsByRecipient[childRecipient].orEmpty()
            .filter { !it.deleted && it.startUtcMs >= cutoffMs }
            .forEach { collected[it.id] = it }

        // R4-6: DB je zdroj pravdy – cache ani outbox nesmí přebít smazání v DB. Smazaný řádek BEZ záznamu ve vyřazených
        // (tombstone z Withings / Health Connect, úklid) se neposílá. Vyřazená měření (markWrong = „není moje“, typicky
        // dětská vážení vyřazená z grafu rodiče) zůstávají platnými daty dítěte.
        val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
        val excludedIds = sl.db.exclusions().allIds().toHashSet()
        val dbRows = sl.db.observations()
            .ofTypesIncludingDeleted(CHILD_ACCEPTED_TYPES.map { it.name }, today.minusDays(31).toString(), today.plusDays(1).toString())
            .map { it.toDomain() }
        val tombstonedIds = dbRows.filter { it.deleted && it.id !in excludedIds }.mapTo(HashSet()) { it.id }

        if (sl.settings.childWeightAutoForward) {
            val cMin = sl.settings.childWeightMinKg
            val cMax = sl.settings.childWeightMaxKg
            dbRows
                .filter {
                    it.type == MetricType.WEIGHT &&
                        it.id !in tombstonedIds &&
                        it.startUtcMs >= cutoffMs &&
                        it.provider == Provider.WITHINGS_API &&
                        it.accountId == childWebUid &&
                        it.value in cMin..cMax
                }
                .forEach { collected[it.id] = it.copy(deleted = false) }
        }

        // Záložní obnova z předchozích položek outboxu (např. po restartu aplikace v offline režimu)
        runCatching {
            for (row in sl.db.outbox().all()) {
                if (row.recipient == childRecipient && row.kind == FAMILY_WEIGHT_PUSH_KIND) {
                    val msg = Wire.decode(row.wire) ?: continue
                    val obs = Wire.json.decodeFromString(app.pulse4.domain.MetricObservation.serializer(), msg.payload)
                    if (!obs.deleted && obs.startUtcMs >= cutoffMs) {
                        collected.putIfAbsent(obs.id, obs)
                    }
                }
            }
        }
        if (tombstonedIds.isNotEmpty()) {
            tombstonedIds.forEach { collected.remove(it) }
            cachedChildObservationsByRecipient[childRecipient]?.let { cached ->
                cachedChildObservationsByRecipient =
                    cachedChildObservationsByRecipient + (childRecipient to cached.filter { it.id !in tombstonedIds })
            }
        }
        return collected.values.toList()
    }

    // ───────────── R4-6: pevná vazba dítě (RNS identita) ↔ dětský Withings profil (uid) ─────────────
    // Vazba se nastaví jednou při přidání dítěte a automaticky se NIKDY nemění. Změna = odebrat dítě a přidat znovu.

    /** Aktuálně vybraný dětský profil Withings (web konektor nebo OAuth) – jen pro jednorázovou migraci. */
    private fun currentChildWebUid(): String? =
        loadWebSession()?.childUserId?.toString() ?: childVault.load()?.userId?.toString()

    /**
     * Jednorázová migrace stávajících instalací: přesně jedno nastavené dítě + vybraný dětský profil → vazba.
     * Po jejím proběhnutí (flag) se už nic automaticky neváže.
     */
    private fun migrateChildBindingOnce() {
        if (sl.settings.getRaw(KEY_CHILD_BINDING_MIGRATION) != null) return
        val child = sl.settings.childRecipientIdentity
        val uid = currentChildWebUid()
        if (child.isNotBlank() && uid != null && boundUidRaw(child) == null) {
            sl.settings.put(childWebUidKey(child), uid)
        }
        sl.settings.put(KEY_CHILD_BINDING_MIGRATION, "1")
    }

    private fun boundUidRaw(childRecipient: String): String? =
        sl.settings.getRaw(childWebUidKey(childRecipient))?.takeIf { it.isNotBlank() }

    /** Withings uid pevně navázané na dítě [childRecipient] (nebo `null`). */
    internal fun boundChildWebUid(childRecipient: String): String? {
        if (childRecipient.isBlank()) return null
        migrateChildBindingOnce()
        return boundUidRaw(childRecipient)
    }

    /** Dětské Withings profily, ze kterých rodič vybírá při přidání dítěte. */
    fun childProfileCandidates(): List<WithingsUserProfile> {
        val ws = loadWebSession()
        val fromWeb = ws?.let { WithingsProfiles.children(it.allProfiles, it.primaryUserId) }.orEmpty()
        if (fromWeb.isNotEmpty()) return fromWeb
        val oauthUid = childVault.load()?.userId ?: return emptyList()
        return listOf(WithingsUserProfile(id = oauthUid.toLongOrNull() ?: return emptyList(), firstName = "", lastName = ""))
    }

    /**
     * Přidání dítěte: naváže [childRecipient] na Withings profil [withingsUid] a nastaví ho jako příjemce.
     * Existující jinou vazbu NEpřepisuje (vrací `false`) – nejdřív je nutné dítě odebrat.
     */
    fun addChild(childRecipient: String, withingsUid: String): Boolean {
        if (childRecipient.isBlank() || withingsUid.isBlank()) return false
        val existing = boundChildWebUid(childRecipient)
        if (existing != null && existing != withingsUid) return false
        // A5-18: Jeden Withings profil smí být navázán jen na jedno dítě.
        val normalizedUid = withingsUid.trim()
        val ownKey = childWebUidKey(childRecipient)
        val boundToOtherChild = sl.db.settings().allNow().any { row ->
            row.key.startsWith(CHILD_WEB_UID_KEY_PREFIX) &&
                row.key != ownKey &&
                row.value.trim() == normalizedUid
        }
        if (boundToOtherChild) return false
        sl.settings.put(ownKey, normalizedUid)
        sl.settings.childRecipientIdentity = childRecipient
        return true
    }

    /** Přepne příjemce mezi už přidanými dětmi; vazbu nemění. */
    fun selectChildRecipient(childRecipient: String): Boolean {
        if (boundChildWebUid(childRecipient) == null) return false
        sl.settings.childRecipientIdentity = childRecipient
        return true
    }

    /** Odebrání dítěte: smaže vazbu na Withings profil, cache a případně zruší výběr příjemce. */
    fun removeChild(childRecipient: String) {
        if (childRecipient.isBlank()) return
        migrateChildBindingOnce()
        sl.settings.put(childWebUidKey(childRecipient), "")
        cachedChildObservationsByRecipient = cachedChildObservationsByRecipient - childRecipient
        if (sl.settings.childRecipientIdentity == childRecipient) sl.settings.childRecipientIdentity = ""
    }

    enum class ChildBindingStatus { UNBOUND, OK, PROFILE_MISSING }

    data class ChildWithingsBinding(
        val childRecipient: String,
        val withingsUid: String?,
        val profileName: String?,
        val status: ChildBindingStatus,
    )

    /** Stav vazby pro UI rodinného nastavení (jméno profilu, varování při zmizelém profilu). */
    fun childBinding(childRecipient: String): ChildWithingsBinding {
        val uid = boundChildWebUid(childRecipient)
            ?: return ChildWithingsBinding(childRecipient, null, null, ChildBindingStatus.UNBOUND)
        val ws = loadWebSession()
        val profiles = ws?.allProfiles.orEmpty()
        // Only a provable child may be forwarded; a bound adult profile (e.g. a stale migrated binding) counts as missing.
        val profile = ws?.let { WithingsProfiles.children(it.allProfiles, it.primaryUserId) }
            ?.firstOrNull { it.id.toString() == uid }
        val oauthUid = childVault.load()?.userId
        // Profil ověřujeme proti seznamu profilů účtu; bez známého seznamu (a bez OAuth) nelze posoudit → OK.
        val missing = profile == null && oauthUid != uid && profiles.isNotEmpty()
        return ChildWithingsBinding(
            childRecipient = childRecipient,
            withingsUid = uid,
            profileName = profile?.displayName,
            status = if (missing) ChildBindingStatus.PROFILE_MISSING else ChildBindingStatus.OK,
        )
    }

    /** uid, jehož data smí dostat [childRecipient]; `null` = nic nepřeposílat (bez vazby nebo profil zmizel z účtu). */
    internal fun childWebUidFor(childRecipient: String): String? {
        val b = childBinding(childRecipient)
        return when (b.status) {
            ChildBindingStatus.OK -> b.withingsUid
            ChildBindingStatus.PROFILE_MISSING -> {
                PLog.w("Withings") { "Bound child Withings profile no longer on the account; not forwarding" }
                null
            }
            ChildBindingStatus.UNBOUND -> null
        }
    }

    private fun forwardToChild(
        observations: List<app.pulse4.domain.MetricObservation>,
        childRecipient: String,
        nowMs: Long,
    ): Int {
        if (observations.isEmpty() || childRecipient.isBlank()) return 0
        val merged = LinkedHashMap<String, app.pulse4.domain.MetricObservation>()
        cachedChildObservationsByRecipient[childRecipient].orEmpty().forEach { merged[it.id] = it }
        observations.forEach { merged[it.id] = it }
        cachedChildObservationsByRecipient = cachedChildObservationsByRecipient + (childRecipient to merged.values.toList())
        val self = selfIdProvider()
        return forwardChildObservations(
            observations = observations,
            childRecipient = childRecipient,
            selfId = self,
            outbox = sl.outbox,
            lastSent = { r, k -> sl.sentLedger.last(r, k) },
            recordSent = { r, k, v, h -> sl.sentLedger.record(r, k, v, h) },
            nowMs = nowMs,
        )
    }

    companion object {
        private const val KEY_EMAIL = WithingsSessionCoordinator.KEY_EMAIL
        const val MANUAL_WAIT_TIMEOUT_MESSAGE =
            "Synchronizace Withings na pozadí se stále nedokončila. Zkuste to prosím za chvíli znovu."

        private const val CLIENT_SECRET = "withings.clientsecret"
        const val WEB_SESSION_KEY = "withings.web.session"
        const val FAMILY_WEIGHT_PUSH_KIND = "family.weight.push"
        private const val CHILD_WEB_UID_KEY_PREFIX = "family.child_withings_uid."
        private const val KEY_CHILD_BINDING_MIGRATION = "migration.child_withings_uid_v1"

        internal fun childWebUidKey(childRecipient: String): String = CHILD_WEB_UID_KEY_PREFIX + childRecipient

        val BODY_COMPOSITION_TYPES = listOf(
            MetricType.WEIGHT,
            MetricType.BODY_FAT,
            MetricType.MUSCLE_MASS,
            MetricType.FAT_FREE_MASS,
            MetricType.BODY_WATER,
            MetricType.BONE_MASS,
            MetricType.VISCERAL_FAT,
            MetricType.VASCULAR_AGE,
            MetricType.PULSE_WAVE_VELOCITY,
            MetricType.BMR,
            MetricType.METABOLIC_AGE,
            MetricType.ECG_HR,
            MetricType.ECG_QTC,
            MetricType.ECG_QRS,
            MetricType.ECG_AFIB,
            MetricType.ECG,
        )

        val CHILD_ACCEPTED_TYPES: Set<MetricType> = BODY_COMPOSITION_TYPES.toSet()

        internal fun forwardChildObservations(
            observations: List<app.pulse4.domain.MetricObservation>,
            childRecipient: String,
            selfId: String,
            outbox: app.pulse4.sync.OutboxManager,
            lastSent: (recipient: String, key: String) -> app.pulse4.sync.SentRecord?,
            recordSent: (recipient: String, key: String, version: Long, hash: String) -> Unit,
            nowMs: Long,
        ): Int {
            if (observations.isEmpty() || childRecipient.isBlank()) return 0
            val builder = app.pulse4.sync.MessageBuilder(selfId)
            var queued = 0
            for (obs in observations) {
                if (obs.type !in CHILD_ACCEPTED_TYPES || !isValidChildBodyComposition(obs.type, obs.value)) continue
                val cleanObs = obs.copy(
                    deleted = false,
                    origin = "withings-family:$selfId"
                )
                val payload = Wire.json.encodeToString(app.pulse4.domain.MetricObservation.serializer(), cleanObs)
                val hash = Wire.sha256Hex(payload.toByteArray())
                val key = "own_weight/${cleanObs.id}"
                val last = lastSent(childRecipient, key)
                if (last?.contentHash == hash) continue
                val version = (last?.version ?: 0L) + 1L
                val msg = builder.build(
                    recipient = childRecipient,
                    kind = FAMILY_WEIGHT_PUSH_KIND,
                    objectType = "own_weight",
                    objectId = cleanObs.id,
                    objectVersion = version,
                    payload = payload,
                    nowMs = nowMs
                )
                val e = msg.envelope
                val item = app.pulse4.sync.OutboxItem(
                    e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs
                )
                if (outbox.enqueue(item) is app.pulse4.sync.EnqueueResult.Queued) {
                    recordSent(childRecipient, key, version, hash)
                    queued++
                }
            }
            return queued
        }
    }
}
