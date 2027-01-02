package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import app.pulse4.android.BuildConfig
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.android.net.OkHttpGateway
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.tr
import app.pulse4.provider.AreaResult
import app.pulse4.provider.ProviderError
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncEngine
import app.pulse4.sync.Wire
import app.pulse4.withings.CsvImportResult
import app.pulse4.withings.WithingsCsv
import app.pulse4.withings.WithingsWebClient
import app.pulse4.withings.WithingsWebConfig
import app.pulse4.withings.WithingsWebFetcher
import app.pulse4.withings.WithingsWebMapper
import app.pulse4.withings.WithingsWebSession
import app.pulse4.withings.WithingsProfiles
import app.pulse4.withings.WithingsUserProfile
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

sealed interface WithingsUiState {
    data object Idle : WithingsUiState
    data class Connected(
        val userId: String,
        val userName: String? = null,
        val isWeb: Boolean = true,
        val childName: String? = null,
        val lastSyncMs: Long? = null,
    ) : WithingsUiState
    data class Failed(val message: String) : WithingsUiState
}

/**
 * Konektor Withings:
 * 1. Přímý webový konektor (bez nutnosti developer účtu, API klíčů či serveru):
 *    Uživatel se přihlásí v nativním dialogu, konektor převezme session cookies a komunikuje přímo
 *    se `scalews.withings.com` API.
 * 2. CSV import, Health Connect a manuální zápis váhy.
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

    internal val webClient by lazy { WithingsWebClient(http) }

    fun loadWebSession(): WithingsWebSession? = storedWebSession(sl.secrets)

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
            _state.value = WithingsUiState.Idle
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
                    ?: tr("Přihlaste se prosím k Withings znovu", "Please sign in to Withings again")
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
            ?: WithingsUiState.Idle
    )
    val state: StateFlow<WithingsUiState> = _state

    fun isConnected(): Boolean = loadWebSession()?.isConnected() == true

    /** A web session was ever stored on this phone (so a keepalive makes sense); false = Withings never connected. */
    fun hasStoredWebSession(): Boolean = loadWebSession() != null
    fun childUserId(): String? = WithingsProfiles.sessionChild(loadWebSession())?.id?.toString()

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
        val ws = runCatchingCancellable { loadWebSession() }.getOrNull()
        val hasSession = ws?.isConnected() == true
        val hasKeyCookie = ws?.cookies?.contains("session_key=") == true
        val status = runCatchingCancellable { sessionCoordinator.diagnosticSummary(hasSession, hasKeyCookie) }.getOrNull()
        val interval = app.pulse4.ui.SyncSchedule.label(sl.settings.syncIntervalMinutes(app.pulse4.ui.SyncProvider.WITHINGS))
        val watch = runCatchingCancellable { sl.withingsWatch.diagnosticSummary() }.getOrNull()
        return authDiagnostics.export(statusLine = status?.let { listOfNotNull("$it, interval=$interval, verze=${BuildConfig.VERSION_NAME}", watch).joinToString("\n") })
    }

    internal fun markWatch(step: String) = authDiagnostics.mark(WithingsAuthDiagnostics.Flow.WATCH, step)

    fun clearAuthDiagnostics() = authDiagnostics.clear()

    /**
     * Příčina výsledku synchronizace pro UI (text skládá UI z prostředků). Výpadek sítě, limit služby ani chyba
     * serveru se nehlásí jako vypršelá relace a odložený nebo přeskočený běh se nehlásí jako úspěch.
     */
    fun describeSync(result: AreaResult?, nowMs: Long = System.currentTimeMillis()): app.pulse4.withings.WithingsSyncOutcome =
        app.pulse4.withings.WithingsSyncOutcomes.of(
            result = result,
            area = RoomAreaStateStore(sl.db, "withings.").get(SyncArea.WEIGHT),
            renewal = app.pulse4.withings.WithingsRenewalState(
                pausedMessage = sessionCoordinator.pausedMessage(),
                reauthCooldownUntilMs = sessionCoordinator.reauthCooldownUntilMs(),
                passwordCooldownUntilMs = sessionCoordinator.passwordCooldownUntilMs(),
            ),
            importRunning = importRunning,
            nowMs = nowMs,
        )

    /** Import celý nebo zčásti neproběhl kvůli síti; plán ho má zopakovat dřív než za celý interval. */
    fun lostToNetwork(result: AreaResult?): Boolean =
        app.pulse4.withings.WithingsSyncOutcomes.lostToNetwork(result, RoomAreaStateStore(sl.db, "withings.").get(SyncArea.WEIGHT))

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

    /** Ověření relace našlo na serveru data, která import ještě nestáhl. Vynuluje ho začátek importu. */
    @Volatile var newDataWaiting: Boolean = false
        private set

    private val sessionCoordinator by lazy {
        WithingsSessionCoordinator(
            store = authStore,
            isDirectEnabled = { sl.settings.withingsDirectEnabled },
            loadSession = ::loadWebSession,
            saveSession = ::saveWebSession,
            checkSession = { s ->
                webClient.checkSession(s, onNews = { newDataWaiting = true }).also { markSessionCheck(s, it) }
            },
            hasUsableCookies = { directAuth.hasUsableCookies() },
            trySilentSsoRefresh = { directAuth.trySilentSsoRefresh(shouldAbort = authGate::manualPending) },
            loginPassword = { email, pass ->
                directAuth.loginPassword(email, pass, background = true, shouldAbort = authGate::manualPending)
            },
            onSilentRefreshOk = ::applySilentRefreshResult,
            onAuthPaused = { _, message -> _state.value = WithingsUiState.Failed(message) },
            onLog = { msg -> PLog.i("Withings") { msg } },
            onDiag = { msg -> authDiagnostics.mark(WithingsAuthDiagnostics.Flow.REAUTH, msg) },
            shouldAbort = authGate::manualPending,
        )
    }

    fun isAutoReloginPaused(): Boolean = sessionCoordinator.isAutoReloginPaused()

    fun pendingEmail(): String? = directAuth.pendingEmail
    fun isAwaitingCode(): Boolean = directAuth.isAwaitingCode
    fun pendingCodeKind(): WithingsCodeKind = directAuth.pendingCodeKind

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
            return@manualAuth WithingsLoginResult.Error(tr("Zadejte e-mail účtu Withings.", "Enter your Withings account email."))
        }
        val pw = passwordVault.resolve(password)
            ?: return@manualAuth WithingsLoginResult.Error(tr("Zadejte heslo k účtu Withings.", "Enter your Withings account password."))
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
        hasStoredPassword = runCatchingCancellable { passwordVault.hasStoredPassword() }.getOrDefault(false),
        rememberPassword = runCatchingCancellable { passwordVault.rememberPreference() }.getOrDefault(false),
        savedEmail = runCatchingCancellable {
            sl.secrets.getString(KEY_EMAIL)?.takeIf { it.isNotBlank() }
                ?: loadWebSession()?.email?.takeIf { it.isNotBlank() }
                ?: directAuth.pendingEmail
        }.getOrNull(),
        pausedMessage = runCatchingCancellable { sessionCoordinator.pausedMessage() }.getOrNull(),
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
            seen = existing?.seen ?: app.pulse4.withings.WithingsSeen(),
            lastCheckedMs = nowMs,
            loginAtMs = nowMs,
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

    /**
     * Ověří webovou relaci Withings a neplatnou tiše obnoví. S [mayLogin] = false (pravidelné ověření na pozadí)
     * se nepřihlašuje: nové přihlášení si vyžádá až import, který ho hned využije.
     */
    fun renewSession(forceCheck: Boolean = false, manualTriggered: Boolean = false, mayLogin: Boolean = true): Boolean =
        authGate.background {
            sl.settings.withingsDirectEnabled && sessionCoordinator.renewSession(forceCheck, manualTriggered, mayLogin)
        }

    /** Výsledek ověření i stáří relace do diagnostiky: jediný doklad toho, jak dlouho relace na serveru vydrží. */
    private fun markSessionCheck(s: WithingsWebSession, check: app.pulse4.withings.WithingsSessionCheck) {
        val age = s.loginAtMs?.let { "${(System.currentTimeMillis() - it) / 60_000L}m" } ?: "?"
        val label = when (check) {
            app.pulse4.withings.WithingsSessionCheck.Alive -> if (newDataWaiting) "alive_new" else "alive"
            app.pulse4.withings.WithingsSessionCheck.Dead -> "dead"
            is app.pulse4.withings.WithingsSessionCheck.Unknown -> "unknown(${check.reason})"
        }
        authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SESSION, "$label(age=$age)")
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
            seen = existing?.seen ?: app.pulse4.withings.WithingsSeen(),
            lastCheckedMs = nowMs,
            loginAtMs = nowMs,
            email = effectiveEmail,
        )
        saveWebSession(s)
        sl.settings.withingsProfileLabel = primary.displayName
        // Ruční re-login stejného účtu nesmí resetovat kurzor na 730denní re-import:
        if (existing?.primaryUserId != primary.id) {
            runCatchingCancellable { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        }
        // Spustit počáteční import na pozadí, aby neblokoval okamžité zavření UI dialogu:
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            kotlinx.coroutines.delay(1000L)
            runCatchingCancellable { runWebImport(nowMs) }
        }
    }

    /** Přepne aktivní hlavní nebo dětský profil v rámci existující relace a spustí synchronizaci. */
    fun selectProfiles(primaryId: Long, childId: Long?, nowMs: Long = System.currentTimeMillis()): Boolean =
        // A profile switch must not be dropped, so it waits for a running import (it is always called from IO).
        importGate.runBlocking { selectProfilesLocked(primaryId, childId, nowMs) }

    private fun selectProfilesLocked(primaryId: Long, childId: Long?, nowMs: Long): Boolean = synchronized(importLock) {
        // Audit 2026-12-22 (9, finding 34): the switch is saved only if no disconnect or new login came in between.
        val startGen = authGate.generation()
        val s = loadWebSession() ?: return@synchronized false
        val profiles = s.allProfiles.ifEmpty {
            runCatchingCancellable { webClient.getUsersList(s.cookies, s.sessionToken) }.getOrDefault(emptyList())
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
        val saved = authGate.background {
            if (authGate.generation() != startGen) {
                false
            } else {
                authGate.bumpGeneration()
                saveWebSession(updated)
                true
            }
        }
        if (!saved) return@synchronized false
        sl.settings.withingsProfileLabel = primary.displayName
        runCatchingCancellable { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        runCatchingCancellable { runWebImport(nowMs) }
        return true
    }

    /** Odpojí Withings (R4-5: volat z IO, nikdy z UI vlákna). `false` = obnova na pozadí nepustila zámek včas. */
    fun disconnect(): Boolean {
        if (!clearWebSession()) return false
        runCatchingCancellable { sl.withingsWatch.forget() } // klíč hodinek patří k účtu
        runCatchingCancellable { RoomAreaStateStore(sl.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState()) }
        _state.value = WithingsUiState.Idle
        return true
    }

    fun disconnectChild() {
        // Audit 2026-12-22 (9, finding 34): a session that a concurrent disconnect deleted is not written back.
        authGate.background {
            val s = loadWebSession()
            if (s != null) saveWebSession(s.copy(childUserId = null, childUserName = null))
        }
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
                sessionCoordinator.pausedMessage() ?: tr("Přihlaste se prosím k Withings znovu", "Please sign in to Withings again")
            )
            return@synchronized null
        }
        if (authGate.manualPending()) {
            PLog.i("Withings") { "runWebImport skipped: manual login pending" }
            return@synchronized null
        }
        // Generace relace na začátku importu: pokud se mezitím uživatel ručně přihlásí, import nesmí
        // přepsat novou relaci starými cookies ani přepnout UI do stavu „vyžaduje přihlášení“.
        newDataWaiting = false
        val startGen = authGate.generation()
        val s = loadWebSession() ?: return@synchronized null
        if (!sl.settings.withingsDirectEnabled || !s.isConnected()) return@synchronized null

        runCatchingCancellable {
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
        var seen = app.pulse4.withings.WithingsSeen()
        var pendingWorkouts: List<app.pulse4.domain.Activity> = emptyList()
        val fetcher = WithingsWebFetcher(
            client = webClient,
            sessionProvider = ::loadWebSession,
            onSessionRenewed = { ext ->
                if (!authGate.saveIfCurrent(startGen) { saveWebSession(ext) }) {
                    PLog.i("Withings") { "runWebImport: dropped stale renewed session (manual login happened)" }
                }
            },
            defaultZone = sl.settings.zoneId,
            existingIds = { f, t ->
                if (activeUserId != null) db.observations().idsInForAccount(Provider.WITHINGS_API.name, activeUserId, f, t).toSet()
                else db.observations().idsIn(Provider.WITHINGS_API.name, f, t).toSet()
            },
            exclusions = sl.bodyComposition.importExclusions(),
            confirmations = sl.bodyComposition.importConfirmations(),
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
                // Audit 2026-12 (8): no silent re-login once the user disconnected or logged in anew during the import.
                // Audit 2026-12-22 (9, finding 36): the re-login runs under the gate, so a disconnect or a manual login
                // waits for it and then wins, instead of being overwritten by a session this import created.
                authGate.background {
                    if (authGate.generation() != startGen) {
                        null
                    } else if (sessionCoordinator.tryAutoReLogin() && authGate.generation() == startGen) {
                        loadWebSession()
                    } else {
                        null
                    }
                }
            },
            existingIdsByGrpIds = { _ ->
                if (activeUserId != null) db.observations().idsInForAccount(Provider.WITHINGS_API.name, activeUserId, 0L, Long.MAX_VALUE).toSet()
                else emptySet()
            },
            // Tréninky se jen odloží a uloží až v transakci dávky (sink níže) – ne mimo ni před uložením pozorování.
            onWorkouts = { workouts -> pendingWorkouts = workouts },
            subAreas = RoomWithingsSubAreaStore(db),
            onSubAreaTrace = { authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, it) },
            onSeen = { seen = it },
        )
        val engine = SyncEngine(
            fetcher = fetcher,
            sink = { _, batch ->
                val workouts = pendingWorkouts
                db.runInTransaction {
                    db.observations().upsert(batch.items.map { it.toRow() })
                    if (batch.tombstones.isNotEmpty()) {
                        db.observations().markDeleted(batch.tombstones)
                    }
                    upsertWithingsWorkouts(db, workouts)
                }
                pendingWorkouts = emptyList()
                if (workouts.isNotEmpty()) PLog.i("Withings") { "saved ${workouts.size} workouts with the batch" }
            },
            states = stateStore
        )

        // Odstranit případné syntetické záložní váhy (garmin-hist-weight-*), jakmile je Withings připojen:
        runCatchingCancellable {
            val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
            val fakeIds = db.observations()
                .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name), today.minusDays(730).toString(), today.plusDays(1).toString())
                .filter { !it.deleted && (it.id.startsWith("garmin-hist-weight-") || it.externalId?.startsWith("hist-w-") == true) }
                .map { it.id }
            if (fakeIds.isNotEmpty()) {
                db.observations().markDeleted(fakeIds)
            }
        }

        PLog.i("Withings") { "runWebImport: running engine.runArea" }
        authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, if (allowRetry) "web_start" else "web_retry")
        val result = engine.runArea(SyncArea.WEIGHT, nowMs)
        PLog.i("Withings") { "runWebImport result: $result" }
        when (result) {
            is AreaResult.Success -> {
                val missing = stateStore.get(SyncArea.WEIGHT).lastError?.takeIf { it.startsWith(app.pulse4.provider.PARTIAL_PREFIX) }
                authDiagnostics.mark(
                    WithingsAuthDiagnostics.Flow.SYNC,
                    if (missing == null) "web_ok(saved=${result.saved})"
                    else "web_partial(saved=${result.saved},${missing.removePrefix(app.pulse4.provider.PARTIAL_PREFIX)})",
                )
                // Audit 2026-12 (8): a disconnect or new login during the import wins: the sync time is saved only
                // into the same session generation, a deleted session is never written back, and nothing is forwarded.
                val current = loadWebSession()
                val stillCurrent = current != null &&
                    authGate.saveIfCurrent(startGen) { saveWebSession(current.copy(lastSyncMs = nowMs, seen = seen)) }
                val latestSession = current ?: s
                // R4-6: forward only the Withings profile firmly bound to the selected child recipient
                // (never the session's display child, and never an adult profile). The recipient is read once and
                // checked again against its binding right before queueing (audit 2026-12 (8)).
                val child = sl.settings.childRecipientIdentity.takeIf { it.isNotBlank() }
                val childUid = child?.let { childWebUidFor(it) }?.toLongOrNull()
                if (stillCurrent && child != null && childUid != null) {
                    runCatchingCancellable {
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
                        val stillBound = sl.settings.childRecipientIdentity == child && childWebUidFor(child)?.toLongOrNull() == childUid
                        // Withdrawals of groups deleted at the source follow the same rule: only to the recipient read above.
                        val sent = if (stillBound) {
                            forwardToChild(childBodyObs, child, nowMs) + retractFromChild(childMapped.deletedGroupIds, child, nowMs)
                        } else {
                            0
                        }
                        if (sent > 0) {
                            runCatchingCancellable { sl.transport.pump(nowMs, 2500L) }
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
                    if (allowRetry && !refreshFallbackAttempted && !sessionCoordinator.isAutoReloginPaused() && renewSession(forceCheck = true)) {
                        return@synchronized runWebImport(nowMs, allowRetry = false)
                    }
                    markNeedsLoginIfHumanRequired()
                }
            }
            is AreaResult.NeedsUser -> if (authGate.generation() == startGen) {
                val offline = result.action == app.pulse4.provider.RetryAction.ShowNetworkUnavailable
                authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, if (offline) "web_offline" else "web_needs_user")
                // Bez připojení se relace neobnovuje: obnova by jen selhala, počítala se jako nečitelná odpověď
                // keepalive a uživatel by byl posílán k přihlášení, přestože relace platí.
                if (!offline) {
                    if (allowRetry && !refreshFallbackAttempted && !sessionCoordinator.isAutoReloginPaused() && renewSession(forceCheck = true)) {
                        return@synchronized runWebImport(nowMs, allowRetry = false)
                    }
                    markNeedsLoginIfHumanRequired()
                }
            }
            else -> Unit
        }
        result
    }

    /** Hlavní import váhy a složení těla přes přímé webové přihlášení Withings. */
    fun runImport(nowMs: Long): AreaResult? =
        importGate.tryRun(onBusy = {
            authDiagnostics.mark(WithingsAuthDiagnostics.Flow.SYNC, "skip(busy)")
            skippedBusy("runImport")
        }) { runImportLocked(nowMs) }.also { sl.weightToGarmin.run(nowMs) }

    private fun runImportLocked(nowMs: Long): AreaResult? = synchronized(importLock) {
        if (!sl.settings.withingsDirectEnabled) return@synchronized null
        if (loadWebSession()?.isConnected() == true) {
            return@synchronized runWebImport(nowMs)
        }
        return null
    }

    /** Uloží sportovní aktivity z hodinek Withings (`v2/activity?action=getbyuserid`) se zachováním ručních poznámek. */
    /** Volá se uvnitř transakce dávky; chyba se nepolyká, aby transakce celá proběhla, nebo celá selhala. */
    private fun upsertWithingsWorkouts(db: app.pulse4.android.data.AppDatabase, workouts: List<app.pulse4.domain.Activity>) {
        if (workouts.isEmpty()) return
        for (w in workouts) {
            val existing = db.activities().get(w.id)?.let { row ->
                runCatchingCancellable { Wire.json.decodeFromString(app.pulse4.domain.Activity.serializer(), row.json) }.getOrNull()
            }
            val merged = if (existing != null) {
                w.copy(
                    notes = existing.notes ?: w.notes,
                    tags = (existing.tags + w.tags),
                    equipmentId = existing.equipmentId ?: w.equipmentId,
                    perceivedEffort = existing.perceivedEffort ?: w.perceivedEffort,
                    feel = existing.feel ?: w.feel,
                )
            } else w
            ActivityEditing.put(RoomActivityStore(db), merged)
        }
    }

    /** CSV export z aplikace Withings – nouzová a referenční cesta. Vrací přečtené i opravdu uložené řádky a chyby po řádcích. */
    fun importCsv(bytes: ByteArray): CsvImportOutcome {
        val r = WithingsCsv.parse(bytes, sl.settings.zoneId)
        val ex = sl.bodyComposition.importExclusions()
        val stored = app.pulse4.domain.ImportFilter.apply(r.items, ex)
        sl.db.runInTransaction {
            sl.db.observations().upsert(stored.map { it.toRow() })
            // Tytéž řádky uložené starší verzí pod ID odvozeným z okamžiku: nahrazeny, aby nevznikly dvojice.
            r.supersededIds.chunked(SQL_ID_CHUNK).forEach { sl.db.observations().markDeleted(it) }
        }
        return CsvImportOutcome(r, stored)
    }

    /**
     * Označí celé vážení za chybné (cizí osoba): váhu, její tuk, svaly, vodu … i kopie z jiných zdrojů. Zdroj
     * zůstane, ale do trendu ani sdílení nevstoupí ani po opakovaném importu.
     */
    fun markWrong(observationId: String, nowMs: Long) = sl.bodyComposition.reject(observationId, nowMs)

    /** Potvrdí celé vážení jako vlastní („Moje“). Rozhodnutí je trvalé – další synchronizace ho nevrátí. */
    fun confirm(observationId: String) = sl.bodyComposition.confirm(observationId)

    /**
     * Efektivní řádky složení těla: jediný zdroj pro Dnes, Metriky, detail metriky i historii (stejná pravidla
     * používá i sdílení). Bez cizích profilů, bez vyřazených vážení a bez vážení čekajících na rozhodnutí.
     */
    fun effectiveBodyRows(
        types: Collection<MetricType>,
        days: Int = 365,
        includeSuspect: Boolean = false,
    ): Map<MetricType, List<app.pulse4.domain.MetricObservation>> =
        sl.bodyComposition.effectiveRows(types, days, includeSuspect)

    /** Body trendu jednoho typu – viz [effectiveBodyRows]. */
    fun trend(type: MetricType, days: Int = 365, includeSuspect: Boolean = false): List<app.pulse4.domain.MetricObservation> =
        effectiveBodyRows(listOf(type), days, includeSuspect)[type].orEmpty()

    /** Vrací poslední platnou hodnotu pro každou metriku složení těla a ECG (za zadaný počet dní). */
    fun latestBodyComposition(days: Int = 730): Map<MetricType, app.pulse4.domain.MetricObservation> =
        sl.bodyComposition.latest(BODY_COMPOSITION_TYPES, days)

    /** Poslední platná hodnota jednoho typu (nebo `null`); náhrada za přímé čtení posledního řádku z databáze. */
    fun latestEffective(type: MetricType, days: Int = 730): app.pulse4.domain.MetricObservation? =
        sl.bodyComposition.latest(listOf(type), days)[type]

    /** Poslední platné hodnoty více typů najednou (jedno načtení). */
    fun latestEffective(types: Collection<MetricType>, days: Int = 730): Map<MetricType, app.pulse4.domain.MetricObservation> =
        sl.bodyComposition.latest(types, days)

    /** Referenční váha a poslední složení těla pro přepočty kg ↔ % (stejné pro Metriky i detail metriky). */
    fun bodyReference(days: Int): BodyReference = sl.bodyComposition.reference(days)

    /** Stav řádků historie (započítáno / čeká na rozhodnutí / nezapočítáno); cizí řádky ve výsledku chybí. */
    fun weighingStatuses(rows: List<app.pulse4.domain.MetricObservation>): Map<String, app.pulse4.domain.Weighings.Status> =
        sl.bodyComposition.statuses(rows)

    /**
     * Vážení čekající na rozhodnutí: nejednoznačná osoba podle váhy Withings nebo váha mimo ochranný filtr
     * (např. dítě / člen rodiny). Jedno vážení = jedna položka, i když přišlo z více zdrojů.
     */
    fun suspectMeasurements(days: Int = 180): List<app.pulse4.domain.MetricObservation> =
        sl.bodyComposition.pendingWeighings(days)

    /**
     * Přepošle jedno konkrétní měření váhy (např. ze seznamu nejednoznačných měření na váze rodiče nebo zadanou váhu dítěte)
     * přes šifrovaný P2P kanál Reticulum přímo do telefonu dítěte (`sl.settings.childRecipientIdentity`), kde se uloží
     * do jeho vlastních osobních metrik (`observation`). Zároveň měření vyřadí z vlastního grafu rodiče.
     */
    fun forwardSingleWeightToChild(obs: app.pulse4.domain.MetricObservation, nowMs: Long, excludeFromParent: Boolean = true): Boolean {
        val childId = sl.settings.childRecipientIdentity
        if (childId.isBlank()) return false
        // Dítěti patří celé vážení (váha i tuk, svaly, voda … ze stejné skupiny), ne jen řádek váhy.
        val weighing = (sl.bodyComposition.sameSourceRows(obs.id) + obs).distinctBy { it.id }
        val confirmed = weighing.map { it.copy(quality = app.pulse4.domain.Quality.OK) }
        val count = forwardToChild(confirmed, childId, nowMs)
        if (excludeFromParent) {
            markWrong(obs.id, nowMs)
        }
        runCatchingCancellable { sl.transport.pump(nowMs, 2500L) }
        return count > 0
    }

    /**
     * Stáhne vážení z připojeného dětského profilu ve Withings a také vážení tohoto profilu uložená v DB
     * a odešle je přes P2P do telefonu dítěte.
     */
    fun syncAndForwardChildWeights(nowMs: Long): Int {
        val childRecipient = sl.settings.childRecipientIdentity
        if (childRecipient.isBlank()) return 0
        val toForward = mutableListOf<app.pulse4.domain.MetricObservation>()
        val deletedAtSource = LinkedHashSet<Long>()
        // R4-6: dítě dostává VŽDY jen data svého pevně navázaného Withings profilu – nezávisle na tom,
        // který dětský profil je zrovna vybraný v nastavení Withings. Bez platné vazby se neposílá nic.
        val boundUid = childWebUidFor(childRecipient) ?: return 0

        // 1. Pokud má rodič připojený Web Connector: stáhneme přímo navázaný profil dítěte.
        val webSession = loadWebSession()
        val webChildId = boundUid.toLongOrNull()
        if (webChildId != null && webSession != null && webSession.isConnected()) {
            runCatchingCancellable {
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
                deletedAtSource += mapped.deletedGroupIds
            }
        }

        // 2. Vážení navázaného dětského profilu uložená v DB. Profil určuje účet, ne váhové pásmo: dřívější pevné
        //    pásmo 12–45 kg bez nastavení v UI zahazovalo vážení starších dětí (H2-11), zbývá jen kontrola věrohodnosti.
        val childWebUid = boundUid
        run {
            val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
            val recent = sl.db.observations()
                .ofTypesIncludingDeleted(listOf(MetricType.WEIGHT.name), today.minusDays(30).toString(), today.toString())
                .map { it.toDomain() }
                .filter {
                    !it.deleted &&
                        it.provider == Provider.WITHINGS_API &&
                        it.accountId == childWebUid &&
                        isValidChildBodyComposition(it.type, it.value)
                }
            recent.forEach { obs ->
                toForward += obs
                // Pokud dětské vážení leží mimo dospělý filtr rodiče, vyřadíme ho z grafu rodiče
                if (sl.settings.weightFilterEnabled && obs.value !in sl.settings.weightFilterMinKg..sl.settings.weightFilterMaxKg) {
                    markWrong(obs.id, nowMs)
                }
            }
        }

        val sentCount = forwardToChild(toForward.distinctBy { it.id }, childRecipient, nowMs) +
            retractFromChild(deletedAtSource, childRecipient, nowMs)
        if (sentCount > 0) {
            runCatchingCancellable { sl.transport.pump(nowMs, 2500L) }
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
        // Audit 2026-12-22 (9, finding 35): each request still gets the known measurements at once, but a fresh fetch
        // from Withings starts at most once per SNAPSHOT_FETCH_MIN_INTERVAL_MS and never while one is still running.
        val online = sl.settings.networkMode != app.pulse4.android.data.NetworkMode.MANUAL
        if (online && claimSnapshotFetch(nowMs)) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val synced = runCatchingCancellable { syncAndForwardChildWeights(nowMs) }.getOrDefault(0)
                    if (queued > 0 && synced == 0) {
                        runCatchingCancellable { sl.transport.pump(nowMs, 2500L) }
                    }
                } finally {
                    snapshotFetchRunning.set(false)
                }
            }
        } else if (online && queued > 0) {
            CoroutineScope(Dispatchers.IO).launch { runCatchingCancellable { sl.transport.pump(nowMs, 2500L) } }
        }
        return queued
    }

    private val snapshotFetchRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var lastSnapshotFetchMs: Long = Long.MIN_VALUE

    private fun claimSnapshotFetch(nowMs: Long): Boolean = synchronized(snapshotFetchRunning) {
        val last = lastSnapshotFetchMs
        if (last != Long.MIN_VALUE && nowMs - last in 0 until SNAPSHOT_FETCH_MIN_INTERVAL_MS) return false
        if (!snapshotFetchRunning.compareAndSet(false, true)) return false
        lastSnapshotFetchMs = nowMs
        true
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

        dbRows
            .filter {
                it.type == MetricType.WEIGHT &&
                    it.id !in tombstonedIds &&
                    it.startUtcMs >= cutoffMs &&
                    it.provider == Provider.WITHINGS_API &&
                    it.accountId == childWebUid &&
                    isValidChildBodyComposition(it.type, it.value)
            }
            .forEach { collected[it.id] = it.copy(deleted = false) }

        // Záložní obnova z předchozích položek outboxu (např. po restartu aplikace v offline režimu)
        runCatchingCancellable {
            for (row in sl.db.outbox().rowsOf(childRecipient, FAMILY_WEIGHT_PUSH_KIND)) {
                val msg = Wire.decode(row.wire) ?: continue
                val obs = Wire.json.decodeFromString(app.pulse4.domain.MetricObservation.serializer(), msg.payload)
                if (!obs.deleted && obs.startUtcMs >= cutoffMs) {
                    collected.putIfAbsent(obs.id, obs)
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

    /** Aktuálně vybraný dětský profil Withings – jen pro jednorázovou migraci. */
    private fun currentChildWebUid(): String? =
        loadWebSession()?.childUserId?.toString()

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
        return ws?.let { WithingsProfiles.children(it.allProfiles, it.primaryUserId) }.orEmpty()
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
        // Audit 2026-12 (8): only a profile the account lists as a child can be bound (never a second adult).
        val ws = loadWebSession() ?: return false
        if (WithingsProfiles.children(ws.allProfiles, ws.primaryUserId).none { it.id.toString() == normalizedUid }) return false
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
        // Audit 2026-12 (8): fail closed. Without a known profile list the uid cannot be proven a child, so nothing
        // is forwarded (the next sync with a session decides again).
        val missing = profile == null || profiles.isEmpty()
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

    /** Odvolá u dítěte dříve přeposlaná měření ze skupin, které Withings mezitím smazal. */
    private fun retractFromChild(deletedGroupIds: Set<Long>, childRecipient: String, nowMs: Long): Int {
        if (deletedGroupIds.isEmpty() || childRecipient.isBlank()) return 0
        val sent = sl.db.inbox().allSentNow()
            .filter { it.recipient == childRecipient && it.objectKey.startsWith("own_weight/") }
            .map { it.objectKey to app.pulse4.sync.SentRecord(it.version, it.contentHash) }
        val retracted = retractChildObservations(
            deletedGroupIds = deletedGroupIds, sent = sent, childRecipient = childRecipient, selfId = selfIdProvider(),
            outbox = sl.outbox, recordSent = { r, k, v, h -> sl.sentLedger.record(r, k, v, h) }, nowMs = nowMs,
        )
        if (retracted > 0) {
            val gone = sent.map { it.first.removePrefix("own_weight/") }
                .filter { id -> WITHINGS_GROUP_IN_ID.find(id)?.groupValues?.get(1)?.toLongOrNull() in deletedGroupIds }.toSet()
            cachedChildObservationsByRecipient[childRecipient]?.let { cached ->
                cachedChildObservationsByRecipient =
                    cachedChildObservationsByRecipient + (childRecipient to cached.filter { it.id !in gone })
            }
        }
        return retracted
    }

    private fun forwardToChild(
        observations: List<app.pulse4.domain.MetricObservation>,
        childRecipient: String,
        nowMs: Long,
    ): Int {
        if (observations.isEmpty() || childRecipient.isBlank()) return 0
        val self0 = selfIdProvider()
        // Audit 2026-12 (8): body data goes only to a child with a VERIFIED family link to this device.
        val linked = sl.db.familyLinks().allNow().any {
            it.status == app.pulse4.sharing.FamilyLinkStatus.VERIFIED.name && it.parentId == self0 && it.childId == childRecipient
        }
        if (!linked) return 0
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
        /** Audit 2026-12-22 (9, finding 35): the shortest time between two Withings fetches a child's request starts. */
        internal const val SNAPSHOT_FETCH_MIN_INTERVAL_MS: Long = 5L * 60 * 1000

        private const val KEY_EMAIL = WithingsSessionCoordinator.KEY_EMAIL
        val MANUAL_WAIT_TIMEOUT_MESSAGE get() =
            tr(
                "Synchronizace Withings na pozadí se stále nedokončila. Zkuste to prosím za chvíli znovu.",
                "The background Withings sync has still not finished. Please try again in a moment.",
            )

        const val WEB_SESSION_KEY = "withings.web.session"

        /** Uložená webová relace Withings (nebo `null`); čte ji i vlastníkův pohled na složení těla. */
        internal fun storedWebSession(secrets: app.pulse4.android.security.SecretStore): WithingsWebSession? =
            secrets.getString(WEB_SESSION_KEY)?.let {
                runCatchingCancellable { Wire.json.decodeFromString(WithingsWebSession.serializer(), it) }.getOrNull()
            }
        const val FAMILY_WEIGHT_PUSH_KIND = "family.weight.push"
        /** Počet ID v jednom dotazu `IN (…)` (limit proměnných SQLite). */
        private const val SQL_ID_CHUNK = 500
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

        /** Otisk v evidenci odeslaného pro měření, které bylo u dítěte odvoláno (další odvolání se už neposílá). */
        internal const val RETRACTED_HASH = "retracted"

        /** Původ přeposlaného měření: z účtu Withings rodiče, nebo ručně zadané rodičem (ne data Withings). */
        internal fun familyOrigin(provider: Provider, selfId: String): String =
            if (provider == Provider.MANUAL) "$MANUAL_FAMILY_ORIGIN_PREFIX$selfId" else "withings-family:$selfId"

        internal const val MANUAL_FAMILY_ORIGIN_PREFIX = "manual-family:"

        /**
         * Váha dítěte, kterou rodič ručně zapsal v Nastavení. Je to ruční údaj ([Provider.MANUAL], účet ručních
         * hodnot), ne měření Withings: dřív nesla `WITHINGS_API` / `withings-family`, i když ji nikdo nevážil na
         * váze Withings. Příjemce ji tak jako tak uloží jako vlastní zdroj „od rodiče“.
         */
        internal fun manualChildWeight(kg: Double, nowMs: Long, zoneId: String, localDate: String): app.pulse4.domain.MetricObservation =
            app.pulse4.domain.MetricObservation(
                id = "manual-child-weight-$nowMs",
                provider = Provider.MANUAL,
                accountId = app.pulse4.domain.Weighings.MANUAL_ACCOUNT,
                externalId = null,
                type = MetricType.WEIGHT,
                startUtcMs = nowMs,
                endUtcMs = nowMs,
                value = kg,
                zoneId = zoneId,
                localDate = localDate,
            )
        private val WITHINGS_GROUP_IN_ID = Regex("""\|id:(\d+):""")

        /**
         * Odvolá u dítěte měření, která zdroj rodiče smazal nebo přiřadil jinému profilu ([deletedGroupIds] jsou
         * skupiny, které Withings výslovně označil jako smazané). Posílá se stejný druh zprávy s `deleted = true`
         * a vyšší verzí; odvolávají se jen měření, která byla dítěti opravdu odeslána ([sent]).
         */
        internal fun retractChildObservations(
            deletedGroupIds: Set<Long>,
            sent: List<Pair<String, app.pulse4.sync.SentRecord>>,
            childRecipient: String,
            selfId: String,
            outbox: app.pulse4.sync.OutboxManager,
            recordSent: (recipient: String, key: String, version: Long, hash: String) -> Unit,
            nowMs: Long,
        ): Int {
            if (deletedGroupIds.isEmpty() || childRecipient.isBlank()) return 0
            val builder = app.pulse4.sync.MessageBuilder(selfId)
            var queued = 0
            for ((key, last) in sent) {
                if (!key.startsWith("own_weight/") || last.contentHash == RETRACTED_HASH) continue
                val obsId = key.removePrefix("own_weight/")
                val grp = WITHINGS_GROUP_IN_ID.find(obsId)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                if (grp !in deletedGroupIds) continue
                // Náhrobek nenese hodnotu: starší příjemce ho odmítne jako neplatný a nic neobnoví.
                val tombstone = app.pulse4.domain.MetricObservation(
                    id = obsId, provider = Provider.WITHINGS_API, accountId = "", externalId = null,
                    type = MetricType.WEIGHT, startUtcMs = 0L, endUtcMs = null, value = 0.0, zoneId = "UTC",
                    deleted = true, origin = "withings-family:$selfId",
                )
                val version = last.version + 1L
                val msg = builder.build(
                    recipient = childRecipient,
                    kind = FAMILY_WEIGHT_PUSH_KIND,
                    objectType = "own_weight",
                    objectId = obsId,
                    objectVersion = version,
                    payload = Wire.json.encodeToString(app.pulse4.domain.MetricObservation.serializer(), tombstone),
                    nowMs = nowMs,
                )
                val e = msg.envelope
                val item = app.pulse4.sync.OutboxItem(
                    e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs
                )
                if (outbox.enqueue(item) is app.pulse4.sync.EnqueueResult.Queued) {
                    recordSent(childRecipient, key, version, RETRACTED_HASH)
                    queued++
                }
            }
            return queued
        }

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
                    origin = familyOrigin(obs.provider, selfId),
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

/**
 * Výsledek importu CSV (H1-V11): co parser přečetl ([parsed]) a co se po uživatelových vyřazeních uložilo ([stored];
 * vyřazené řádky v něm jsou se `deleted = true`, do trendu nevstoupí).
 */
class CsvImportOutcome(val parsed: CsvImportResult, val stored: List<app.pulse4.domain.MetricObservation>) {
    val counts: app.pulse4.ui.CsvImportSummary.Counts
        get() = app.pulse4.ui.CsvImportSummary.Counts(
            storedWeighings = stored.count { !it.deleted && it.type == MetricType.WEIGHT },
            storedValues = stored.count { !it.deleted },
            excludedWeighings = stored.count { it.deleted && it.type == MetricType.WEIGHT },
            excludedValues = stored.count { it.deleted },
        )

    /** Zpráva pro uživatele: uložená vážení a hodnoty, vynechaná cizí vážení, první chybné řádky s čísly. */
    fun summary(): String =
        app.pulse4.ui.CsvImportSummary.text(counts, parsed.errors.map { app.pulse4.ui.CsvImportSummary.RowError(it.line, it.reason) })
}
