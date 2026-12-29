package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.withings.WithingsSessionCheck
import app.pulse4.withings.WithingsWebSession

interface WithingsAuthStateStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun delete(key: String)
}

/** Pure numbers of the re-authentication rate limiting; unit tested directly. */
object WithingsReauthPolicy {
    /**
     * Minimum gap between two background password logins, even after a success.
     * Withings rate-limits `account.withings.com/new_workflow/password_check` if it is hit every 1–2 hours,
     * which can lock out the user's web login too ("Too many failed login attempts").
     */
    const val PASSWORD_MIN_SPACING_MS = 6 * 60 * 60_000L

    /**
     * Safety floor when the user explicitly taps "Synchronizovat" in Settings: allows recovering an expired session
     * with the saved password without waiting 6 h (as long as there is no active rate-limit / failure cooldown or
     * hard pause), while preventing repeated taps from hammering `password_check`.
     */
    const val MANUAL_PASSWORD_MIN_SPACING_MS = 10 * 60_000L

    /**
     * How long a prior rate-limit hit stays remembered across background successes so an alternating
     * `RATE_LIMITED -> 2h -> Ok -> session dies -> RATE_LIMITED` cycle still escalates to 6h / 24h / pause.
     */
    const val RATE_LIMIT_DECAY_MS = 24 * 60 * 60_000L

    /** Minimum gap between two failed silent SSO attempts (`Error(OTHER)`) so SSO cannot spam while password login is spaced. */
    const val SSO_FAIL_COOLDOWN_MS = 15 * 60_000L

    /** After this many consecutive failed re-auth attempts the UI is told; background retries continue anyway. */
    const val ATTENTION_AFTER_FAILURES = 6

    /** Without a stored password, silent SSO is the only rung: give up (human needed) after this many real failures. */
    const val NO_PASSWORD_HARD_PAUSE_AFTER = 3

    /** HTTP 429 / lockout in a row before it is treated as "account locked" and the user is asked. */
    const val RATE_LIMIT_HARD_PAUSE_AFTER = 3

    /** Consecutive unreadable session checks after which a (possibly misclassified) expired session is re-authenticated. */
    const val CHECK_ESCALATE_AFTER_UNKNOWN = 3

    private val FAILURE_COOLDOWNS_MS = longArrayOf(15 * 60_000L, 60 * 60_000L, 3 * 60 * 60_000L, 6 * 60 * 60_000L)
    private val RATE_LIMIT_COOLDOWNS_MS = longArrayOf(2 * 60 * 60_000L, 6 * 60 * 60_000L, 24 * 60 * 60_000L)

    /** Cooldown after the [failures]-th consecutive failed attempt: 15 min, 1 h, 3 h, then 6 h. */
    fun failureCooldownMs(failures: Int): Long =
        FAILURE_COOLDOWNS_MS[(failures - 1).coerceIn(0, FAILURE_COOLDOWNS_MS.lastIndex)]

    /** Cooldown after the [hits]-th consecutive rate limit: 2 h, 6 h, then 24 h. */
    fun rateLimitCooldownMs(hits: Int): Long =
        RATE_LIMIT_COOLDOWNS_MS[(hits - 1).coerceIn(0, RATE_LIMIT_COOLDOWNS_MS.lastIndex)]
}

/**
 * Watches the Withings web session and re-authenticates silently when it dies.
 *
 * Ladder when the session is invalid (each rung only when the previous one cannot help):
 * 1. a cheap read shows whether the session still works (never `session?action=extend`, see docs/withings.md),
 * 2. silent SSO through the long-lived `account.withings.com` cookies,
 * 3. one login with the remembered e-mail + password.
 *
 * Rungs 2 and 3 are climbed only when data are about to be read (an import or the "Synchronizovat" button). The
 * periodic check just looks: a login made by it could expire before the next import and would be wasted, while the
 * password spacing then blocks the import from logging in.
 *
 * The user is prompted only when a human is really needed: a 2FA / e-mail code is demanded
 * ([REASON_MFA_REQUIRED]), Withings rejected the password ([REASON_INVALID_CREDENTIALS]), the account stays rate
 * limited / locked for days ([REASON_RATE_LIMITED]) or there is no stored password to renew with
 * ([REASON_AUTH_ERROR]). Those are persisted "hard pauses" that only a successful manual login clears.
 *
 * Everything else is TIME-BASED and self-healing, never a permanent latch (the previous design paused for good after
 * three unclassified failures and counted skipped attempts as failures, which silently killed background renewal and
 * made the user log in by hand again and again):
 * - network / server trouble: exponential backoff 1 -> 30 min ([recordNetworkFailure]); this includes a login that
 *   account.withings.com accepted while scalews did not answer ([WithingsLoginResult.Error.loginAccepted]);
 * - a session that was never SHOWN dead (only unreadable keepalive answers: outage, rate limit, no connection) is
 *   never turned into a "log in by hand" pause because nothing silent worked or because scalews kept failing; only
 *   an explicit answer of the login host can still pause (a code is demanded, the password is rejected, the password
 *   login stays locked out);
 * - failed re-auth attempts (counted per REAL attempt only, never per skipped call): cooldown 15 min -> 1 h -> 3 h -> 6 h
 *   ([WithingsReauthPolicy.failureCooldownMs]); after [WithingsReauthPolicy.ATTENTION_AFTER_FAILURES] failures the UI is
 *   told ([needsHumanInput]) but retries continue every 6 h;
 * - HTTP 429 / lockout: cooldown 2 h -> 6 h -> 24 h, escalated to a hard pause after three in a row;
 * - password logins are spaced at least [WithingsReauthPolicy.PASSWORD_MIN_SPACING_MS] apart even after a success, so a
 *   session that keeps dying cannot turn into a login loop that hammers the account.
 */
class WithingsSessionCoordinator(
    private val store: WithingsAuthStateStore,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val isDirectEnabled: () -> Boolean,
    private val loadSession: () -> WithingsWebSession?,
    private val saveSession: (WithingsWebSession) -> Unit,
    private val checkSession: (WithingsWebSession) -> WithingsSessionCheck,
    private val hasUsableCookies: () -> Boolean,
    private val trySilentSsoRefresh: () -> WithingsLoginResult,
    /** Background login with the remembered password; must poll [shouldAbort] between HTTP requests. */
    private val loginPassword: (email: String, password: String) -> WithingsLoginResult,
    private val onSilentRefreshOk: (WithingsLoginResult.Ok, emailFallback: String?) -> Unit,
    /**
     * Called when the UI should ask the user (hard pause, or [WithingsReauthPolicy.ATTENTION_AFTER_FAILURES] failed
     * attempts in a row). Only a hard pause is persisted and stops background renewal.
     */
    private val onAuthPaused: (reason: String, message: String) -> Unit = { _, _ -> },
    private val onLog: (String) -> Unit = {},
    /** Redacted decision trace (never secrets/emails) written to "Diagnostika Withings". */
    private val onDiag: (String) -> Unit = {},
    /** True when a manual (user) login is waiting; background renewal then stops between HTTP calls. */
    private val shouldAbort: () -> Boolean = { false },
) {
    fun pausedReason(): String? = store.getString(KEY_PAUSED_REASON)?.takeIf { it.isNotBlank() }

    fun pausedMessage(): String? = store.getString(KEY_PAUSED_MESSAGE)?.takeIf { it.isNotBlank() }

    /** True while a persisted HARD pause is active (a human is required). Timed cooldowns do not count. */
    fun isAutoReloginPaused(): Boolean = pausedReason() != null

    fun netBackoffUntilMs(): Long = store.getString(KEY_NET_BACKOFF_UNTIL_MS)?.toLongOrNull() ?: 0L

    fun reauthCooldownUntilMs(): Long = store.getString(KEY_REAUTH_COOLDOWN_UNTIL_MS)?.toLongOrNull() ?: 0L

    fun passwordCooldownUntilMs(): Long = store.getString(KEY_PASSWORD_COOLDOWN_UNTIL_MS)?.toLongOrNull() ?: 0L

    fun ssoCooldownUntilMs(): Long = store.getString(KEY_SSO_COOLDOWN_UNTIL_MS)?.toLongOrNull() ?: 0L

    fun reauthFailures(): Int = store.getString(KEY_OTHER_AUTH_FAILURES)?.toIntOrNull() ?: 0

    /** Compact redacted status line for "Diagnostika Withings" (no emails, cookies, tokens or passwords). */
    fun diagnosticSummary(hasSession: Boolean, hasKeyCookie: Boolean): String {
        val now = nowMs()
        val hasPass = !store.getString(KEY_PASSWORD).isNullOrEmpty()
        val paused = pausedReason() ?: "ne"
        val pwMin = ((passwordCooldownUntilMs() - now).coerceAtLeast(0L) + 59_999L) / 60_000L
        val ssoMin = ((ssoCooldownUntilMs() - now).coerceAtLeast(0L) + 59_999L) / 60_000L
        val cdMin = ((reauthCooldownUntilMs() - now).coerceAtLeast(0L) + 59_999L) / 60_000L
        val rlHits = store.getString(KEY_RATE_LIMIT_HITS)?.toIntOrNull() ?: 0
        return "Stav: relace=${if (hasSession) "ano" else "ne"}, key=${if (hasKeyCookie) "ano" else "ne"}, " +
            "heslo=${if (hasPass) "ano" else "ne"}, pauza=$paused, " +
            "pwWait=${pwMin}m, ssoWait=${ssoMin}m, cdWait=${cdMin}m, rlHits=$rlHits"
    }

    /**
     * Whether the UI should prompt the user: a hard pause, or silent renewal failed so many times in a row that
     * something outside our control is wrong. Plain backoff / cooldown / throttling never prompts.
     */
    fun needsHumanInput(): Boolean =
        isAutoReloginPaused() || reauthFailures() >= WithingsReauthPolicy.ATTENTION_AFTER_FAILURES

    fun clearAuthPauseAndBackoff(keepPasswordSpacing: Boolean = false) {
        val now = nowMs()
        store.delete(KEY_PAUSED_REASON)
        store.delete(KEY_PAUSED_MESSAGE)
        store.delete(KEY_OTHER_AUTH_FAILURES)
        val lastRl = store.getString(KEY_LAST_RATE_LIMIT_MS)?.toLongOrNull() ?: 0L
        val keepRateLimitMemory = keepPasswordSpacing && lastRl > 0L && (now - lastRl) in 0 until WithingsReauthPolicy.RATE_LIMIT_DECAY_MS
        if (!keepRateLimitMemory) {
            store.delete(KEY_RATE_LIMIT_HITS)
            store.delete(KEY_LAST_RATE_LIMIT_MS)
        }
        store.delete(KEY_REAUTH_COOLDOWN_UNTIL_MS)
        store.delete(KEY_SSO_COOLDOWN_UNTIL_MS)
        store.delete(KEY_LAST_PASSWORD_ATTEMPT_MS)
        if (!keepPasswordSpacing) {
            store.delete(KEY_PASSWORD_COOLDOWN_UNTIL_MS)
            store.delete(KEY_LAST_PASSWORD_OK_MS)
        }
        resetNetworkBackoff()
    }

    private fun resetNetworkBackoff() {
        store.delete(KEY_NET_FAILURES)
        store.delete(KEY_NET_BACKOFF_UNTIL_MS)
    }

    private fun pauseAutoRelogin(reason: String, message: String) {
        store.putString(KEY_PAUSED_REASON, reason)
        store.putString(KEY_PAUSED_MESSAGE, message)
        onLog("Auto-relogin paused: reason=$reason")
        onAuthPaused(reason, message)
    }

    private fun networkFailures(): Int = store.getString(KEY_NET_FAILURES)?.toIntOrNull() ?: 0

    private fun recordNetworkFailure(now: Long) {
        val failures = networkFailures() + 1
        val shift = (failures - 1).coerceIn(0, 5)
        val delayMs = (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        store.putString(KEY_NET_FAILURES, failures.toString())
        store.putString(KEY_NET_BACKOFF_UNTIL_MS, (now + delayMs).toString())
        onLog("Network failure #$failures, backoff for ${delayMs / 1000L}s")
    }

    /** True když je uložená webová relace použitelná (má cookies / token a primární profil). */
    private fun hasValidSession(): Boolean = runCatchingCancellable { loadSession()?.isConnected() == true }.getOrDefault(false)

    /**
     * Zaznamená výsledek ručního přihlášení v UI (R4-4).
     * - Úspěch odblokuje circuit-breaker.
     * - NeedsMfa / OTHER / NETWORK / ABORTED z ručního pokusu **nikdy** nepozastaví auto-relogin
     *   (zavřený dialog u kódu nebo špatný kód nesmí zastavit importy s platnou relací).
     * - INVALID_CREDENTIALS / RATE_LIMITED pozastaví auto-relogin jen tehdy, když relace není platná.
     * - Uložené heslo se smaže jen tehdy, když odmítnuté heslo [attemptedPassword] je **shodné** s uloženým
     *   (překlep v nově psaném hesle nesmaže dobré uložené heslo).
     */
    fun recordManualAuthResult(res: WithingsLoginResult, attemptedPassword: String? = null) {
        when (res) {
            is WithingsLoginResult.Ok -> clearAuthPauseAndBackoff()
            is WithingsLoginResult.NeedsMfa -> Unit
            is WithingsLoginResult.Error -> when (res.kind) {
                WithingsAuthFailureKind.INVALID_CREDENTIALS -> {
                    val stored = store.getString(KEY_PASSWORD)
                    if (!res.guessed && !attemptedPassword.isNullOrEmpty() && stored == attemptedPassword) {
                        store.delete(KEY_PASSWORD)
                        onLog("Manual login: stored password rejected, deleted")
                    }
                    if (!hasValidSession()) pauseAutoRelogin(REASON_INVALID_CREDENTIALS, res.message)
                }
                WithingsAuthFailureKind.RATE_LIMITED -> {
                    if (!hasValidSession() && !res.loginAccepted) {
                        pauseAutoRelogin(REASON_RATE_LIMITED, res.message)
                    } else {
                        // Keep existing valid session running (R4-4), but cool down background re-auth so it does not pile on.
                        // The same when the login itself was accepted and only scalews limited the profile request:
                        // the fresh login cookies let the background finish the job once the limit is over.
                        val now = nowMs()
                        store.putString(KEY_LAST_RATE_LIMIT_MS, now.toString())
                        store.putString(
                            KEY_REAUTH_COOLDOWN_UNTIL_MS,
                            (now + WithingsReauthPolicy.rateLimitCooldownMs(1)).toString(),
                        )
                    }
                }
                WithingsAuthFailureKind.OTHER,
                WithingsAuthFailureKind.NETWORK,
                WithingsAuthFailureKind.ABORTED -> Unit
            }
        }
    }

    /**
     * Session check + silent renewal entry point.
     * [mayLogin] = false for the periodic check (app start, foreground, worker): it never logs in by itself.
     * [manualTriggered] = true only when the user explicitly tapped "Synchronizovat" (may bypass the 6h background
     * password spacing if ≥ [WithingsReauthPolicy.MANUAL_PASSWORD_MIN_SPACING_MS] elapsed and no rate-limit/failure
     * cooldown or hard pause is active).
     * Returns true when a valid session exists afterwards.
     */
    fun renewSession(forceCheck: Boolean = false, manualTriggered: Boolean = false, mayLogin: Boolean = true): Boolean {
        if (!isDirectEnabled()) return false
        if (isAutoReloginPaused()) {
            onLog("renewSession skipped: paused (${pausedReason()})")
            onDiag("skip(paused=${pausedReason()})")
            return false
        }
        val now = nowMs()
        val backoffUntil = netBackoffUntilMs()
        if (!manualTriggered && now < backoffUntil) {
            onLog("renewSession skipped: network backoff until $backoffUntil")
            onDiag("skip(net_backoff=${(backoffUntil - now) / 1000L}s)")
            return false
        }

        val s = loadSession()
        onLog("renewSession: hasSession=${s != null}, isConnected=${s?.isConnected() == true}, forceCheck=$forceCheck, manual=$manualTriggered")
        if (s != null && s.isConnected()) {
            val lastCheck = s.lastCheckedMs ?: 0L
            if (!forceCheck && lastCheck > 0L && (now - lastCheck) in 0 until FRESH_CHECK_WINDOW_MS) {
                onLog("renewSession: session recently checked, skipping")
                return true
            }
            when (val check = checkSession(s)) {
                WithingsSessionCheck.Alive -> {
                    onLog("renewSession: session alive")
                    resetNetworkBackoff()
                    // A working session proves the earlier failures are history: lift the soft prompt too.
                    store.delete(KEY_OTHER_AUTH_FAILURES)
                    val lastRl = store.getString(KEY_LAST_RATE_LIMIT_MS)?.toLongOrNull() ?: 0L
                    if (lastRl <= 0L || (now - lastRl) !in 0 until WithingsReauthPolicy.RATE_LIMIT_DECAY_MS) {
                        store.delete(KEY_RATE_LIMIT_HITS)
                        store.delete(KEY_LAST_RATE_LIMIT_MS)
                    }
                    store.delete(KEY_REAUTH_COOLDOWN_UNTIL_MS)
                    store.delete(KEY_SSO_COOLDOWN_UNTIL_MS)
                    saveSession(s.copy(lastCheckedMs = now))
                    return true
                }
                is WithingsSessionCheck.Unknown -> {
                    onLog("renewSession: session check unreadable (${check.reason}), backing off")
                    recordNetworkFailure(now)
                    // A server that keeps answering with something we cannot read may be hiding a dead session:
                    // after a few failures in a row climb the ladder (it is network-aware). It may just as well be a
                    // long outage or no connection, so the session is NOT taken as dead and this climb can never
                    // end in a "log in by hand" pause.
                    if (!mayLogin || networkFailures() < WithingsReauthPolicy.CHECK_ESCALATE_AFTER_UNKNOWN) return false
                    onLog("renewSession: ${networkFailures()} unreadable session checks in a row, trying re-authentication")
                    return reauth(now, ignoreNetworkBackoff = true, manualTriggered = manualTriggered, sessionShownDead = false)
                }
                WithingsSessionCheck.Dead -> onLog("renewSession: session rejected, mayLogin=$mayLogin")
            }
        }

        if (!mayLogin) return false
        if (shouldAbort()) {
            onLog("renewSession aborted: manual login pending")
            return false
        }
        return reauth(now, ignoreNetworkBackoff = manualTriggered, manualTriggered = manualTriggered)
    }

    /** Silent re-authentication without a prior check: SSO cookies first, then the remembered password. */
    fun tryAutoReLogin(): Boolean = reauth(nowMs(), ignoreNetworkBackoff = false, manualTriggered = false)

    /**
     * [sessionShownDead] = false when the only reason to be here are unreadable keepalive answers. The stored
     * session may then still be valid, so the lack of a silent rung must not be turned into a persisted pause.
     */
    private fun reauth(
        now: Long,
        ignoreNetworkBackoff: Boolean,
        manualTriggered: Boolean,
        sessionShownDead: Boolean = true,
    ): Boolean {
        if (isAutoReloginPaused()) {
            onLog("tryAutoReLogin skipped: paused (${pausedReason()})")
            onDiag("skip(paused=${pausedReason()})")
            return false
        }
        if (!ignoreNetworkBackoff) {
            val backoffUntil = netBackoffUntilMs()
            if (now < backoffUntil) {
                onLog("tryAutoReLogin skipped: network backoff until $backoffUntil")
                onDiag("skip(net_backoff=${(backoffUntil - now) / 1000L}s)")
                return false
            }
        }
        val cooldownUntil = reauthCooldownUntilMs()
        if (now < cooldownUntil) {
            // A cooldown skip is NOT a failure: it must never count towards escalation.
            val remMin = ((cooldownUntil - now) + 59_999L) / 60_000L
            onLog("tryAutoReLogin skipped: cooldown for another $remMin min")
            onDiag("skip(reauth_cd=${remMin}m)")
            return false
        }

        val email = store.getString(KEY_EMAIL)?.takeIf { it.isNotBlank() }
        val password = store.getString(KEY_PASSWORD)?.takeIf { it.isNotEmpty() }
        val cookies = hasUsableCookies()
        var ssoFailure: WithingsLoginResult.Error? = null

        var ssoSkippedByCooldown = false
        val ssoCooldownUntil = ssoCooldownUntilMs()
        if (cookies && now >= ssoCooldownUntil) {
            if (shouldAbort()) {
                onLog("tryAutoReLogin aborted: manual login pending")
                return false
            }
            val ssoRes = try {
                trySilentSsoRefresh()
            } catch (e: Exception) {
                WithingsLoginResult.Error(e.message ?: "Network error", WithingsAuthFailureKind.NETWORK)
            }
            onLog("tryAutoReLogin SSO result: ${ssoRes::class.simpleName}")
            if (ssoRes !is WithingsLoginResult.Ok && shouldAbort()) {
                // Přerušeno kvůli ručnímu přihlášení – nepočítat jako selhání (circuit-breaker / backoff).
                onLog("tryAutoReLogin aborted after SSO attempt: manual login pending")
                return false
            }
            when (ssoRes) {
                is WithingsLoginResult.Ok -> {
                    clearAuthPauseAndBackoff(keepPasswordSpacing = true)
                    onSilentRefreshOk(ssoRes, email)
                    return true
                }
                is WithingsLoginResult.NeedsMfa -> {
                    pauseAutoRelogin(REASON_MFA_REQUIRED, ssoRes.message)
                    return false
                }
                is WithingsLoginResult.Error -> when (ssoRes.kind) {
                    WithingsAuthFailureKind.NETWORK -> {
                        recordNetworkFailure(now)
                        return false
                    }
                    WithingsAuthFailureKind.RATE_LIMITED -> {
                        // A limit on scalews after an accepted login, or any limit while the session is not shown
                        // dead, only spaces the attempts (up to 24 h); nothing was posted that could lock the account.
                        recordRateLimit(now, ssoRes.message, mayPause = sessionShownDead && !ssoRes.loginAccepted)
                        return false
                    }
                    WithingsAuthFailureKind.INVALID_CREDENTIALS -> {
                        pauseAutoRelogin(REASON_INVALID_CREDENTIALS, ssoRes.message)
                        return false
                    }
                    WithingsAuthFailureKind.OTHER -> {
                        // When a stored password is already spaced, no new SSO cookie can appear before the next
                        // password login — align SSO cooldown with password spacing so keepalive ticks every 30 min
                        // do not keep hitting account.withings.com/new_workflow/login and flooding diagnostics.
                        val pwSpacing = if (password != null && email != null) passwordCooldownUntilMs() else 0L
                        val nextSsoAt = maxOf(now + WithingsReauthPolicy.SSO_FAIL_COOLDOWN_MS, pwSpacing)
                        store.putString(KEY_SSO_COOLDOWN_UNTIL_MS, nextSsoAt.toString())
                        ssoFailure = ssoRes
                    }
                    WithingsAuthFailureKind.ABORTED -> {
                        onLog("tryAutoReLogin: SSO aborted")
                        return false
                    }
                }
            }
        } else if (cookies) {
            ssoSkippedByCooldown = true
            val remMin = ((ssoCooldownUntil - now) + 59_999L) / 60_000L
            onLog("tryAutoReLogin: SSO skipped (cooldown $remMin min left)")
        }

        if (password != null && email != null) return tryPasswordLogin(now, email, password, manualTriggered)

        // No stored password (or e-mail): if SSO was just skipped by cooldown, do not falsely hard-pause.
        if (ssoSkippedByCooldown) {
            onDiag("skip(sso_cd,no_password)")
            return false
        }

        // No stored password (or e-mail): silent SSO was the only rung and it did not help.
        val evidenceOfConnection = email != null || cookies || runCatchingCancellable { loadSession() != null }.getOrDefault(false)
        if (!evidenceOfConnection) return false
        if (!sessionShownDead) {
            // Outage, rate limit or no connection so far: nothing proves that the session expired, so the user is
            // not asked to log in. A failed silent attempt only spaces the next one (15 min .. 6 h); the keepalive
            // goes on and its first success clears the counter.
            onDiag("skip(no_password,session_not_shown_dead)")
            if (ssoFailure != null) registerFailure(now, ssoFailure.message)
            return false
        }
        if (ssoFailure == null) {
            // Not even SSO cookies and nothing to log in with: automation is impossible, a human must log in.
            onDiag("pause(no_password)")
            pauseAutoRelogin(REASON_AUTH_ERROR, MSG_NO_PASSWORD)
            return false
        }
        registerFailure(
            now,
            if (password == null) MSG_NO_PASSWORD else ssoFailure.message,
            hardPauseAt = WithingsReauthPolicy.NO_PASSWORD_HARD_PAUSE_AFTER,
        )
        return false
    }

    /** One login with the remembered password. Spaced by [WithingsReauthPolicy.PASSWORD_MIN_SPACING_MS]. */
    private fun tryPasswordLogin(now: Long, email: String, password: String, manualTriggered: Boolean): Boolean {
        val spacingUntil = passwordCooldownUntilMs()
        if (now < spacingUntil) {
            val lastOk = store.getString(KEY_LAST_PASSWORD_OK_MS)?.toLongOrNull()
                ?: (spacingUntil - WithingsReauthPolicy.PASSWORD_MIN_SPACING_MS)
            val manualAllowed = manualTriggered && (now - lastOk) >= WithingsReauthPolicy.MANUAL_PASSWORD_MIN_SPACING_MS
            if (!manualAllowed) {
                // Skipped, not failed: the session just kept dying right after a login, wait for the spacing to pass.
                val remMin = ((spacingUntil - now) + 59_999L) / 60_000L
                onLog("password login skipped: spaced ($remMin min left, manual=$manualTriggered)")
                onDiag("skip(pw_spaced=${remMin}m)")
                return false
            }
            onDiag("manual_pw_reauth")
        }
        if (shouldAbort()) {
            onLog("password login skipped: manual login pending")
            return false
        }
        val previousSpacing = store.getString(KEY_PASSWORD_COOLDOWN_UNTIL_MS)
        val res = try {
            loginPassword(email, password)
        } catch (e: Exception) {
            WithingsLoginResult.Error(e.message ?: "Network error", WithingsAuthFailureKind.NETWORK)
        }
        onLog("password login result: ${res::class.simpleName}")
        if (res is WithingsLoginResult.Error && res.kind == WithingsAuthFailureKind.ABORTED) {
            // Přerušeno před odesláním hesla (ruční přihlášení čeká): nepočítat jako pokus ani jako selhání.
            if (previousSpacing != null) store.putString(KEY_PASSWORD_COOLDOWN_UNTIL_MS, previousSpacing)
            else store.delete(KEY_PASSWORD_COOLDOWN_UNTIL_MS)
            onLog("password login aborted: manual login pending")
            return false
        }
        return when (res) {
            is WithingsLoginResult.Ok -> {
                // Enforce 6h spacing after a successful background password login so a session that keeps dying
                // every 60-90 min cannot turn into a repeated password-login loop that locks out the account.
                store.putString(KEY_LAST_PASSWORD_OK_MS, now.toString())
                store.putString(KEY_PASSWORD_COOLDOWN_UNTIL_MS, (now + WithingsReauthPolicy.PASSWORD_MIN_SPACING_MS).toString())
                clearAuthPauseAndBackoff(keepPasswordSpacing = true)
                onSilentRefreshOk(res, email)
                true
            }
            is WithingsLoginResult.NeedsMfa -> {
                // A code can only come from the human.
                pauseAutoRelogin(REASON_MFA_REQUIRED, MSG_FALLBACK_MFA)
                false
            }
            is WithingsLoginResult.Error -> {
                // Failed attempts already carry their own cooldowns (15m..6h for OTHER, 2h/6h/24h for RATE_LIMITED,
                // 1m..30m for NETWORK); keep a short 10m floor only against accidental tight loops.
                when (res.kind) {
                    WithingsAuthFailureKind.INVALID_CREDENTIALS -> if (res.guessed) {
                        // An error on the password page that is not a known "wrong password" answer: a human has
                        // to look (no more background attempts), but the stored password is not thrown away for it.
                        pauseAutoRelogin(REASON_INVALID_CREDENTIALS, MSG_FALLBACK_UNCLEAR)
                    } else {
                        store.delete(KEY_PASSWORD)
                        pauseAutoRelogin(REASON_INVALID_CREDENTIALS, MSG_FALLBACK_INVALID)
                    }
                    WithingsAuthFailureKind.RATE_LIMITED -> {
                        recordRateLimit(now, res.message, mayPause = !res.loginAccepted)
                        if (res.loginAccepted) spacePasswordLogins(now)
                    }
                    WithingsAuthFailureKind.NETWORK -> {
                        recordNetworkFailure(now)
                        if (res.loginAccepted) spacePasswordLogins(now)
                    }
                    WithingsAuthFailureKind.OTHER -> registerFailure(now, res.message)
                    WithingsAuthFailureKind.ABORTED -> Unit
                }
                false
            }
        }
    }

    /**
     * The password itself was accepted (only the follow-up request to scalews failed), so it counts as a password
     * login for the spacing: otherwise a scalews outage would post the password again at every backoff step.
     */
    private fun spacePasswordLogins(now: Long) {
        store.putString(KEY_LAST_PASSWORD_OK_MS, now.toString())
        store.putString(KEY_PASSWORD_COOLDOWN_UNTIL_MS, (now + WithingsReauthPolicy.PASSWORD_MIN_SPACING_MS).toString())
    }

    /**
     * A real, unclassified failed re-auth attempt: cooldown 15 min / 1 h / 3 h / 6 h. Never a permanent latch; after
     * [WithingsReauthPolicy.ATTENTION_AFTER_FAILURES] failures the UI is informed while retries go on.
     * [hardPauseAt] (no stored password) turns the count into a persisted hard pause.
     */
    private fun registerFailure(now: Long, message: String, hardPauseAt: Int? = null) {
        val failures = reauthFailures() + 1
        store.putString(KEY_OTHER_AUTH_FAILURES, failures.toString())
        val cooldown = WithingsReauthPolicy.failureCooldownMs(failures)
        store.putString(KEY_REAUTH_COOLDOWN_UNTIL_MS, (now + cooldown).toString())
        onLog("Re-auth failure #$failures, next attempt in ${cooldown / 60_000L} min")
        when {
            hardPauseAt != null && failures >= hardPauseAt -> pauseAutoRelogin(REASON_AUTH_ERROR, message)
            failures == WithingsReauthPolicy.ATTENTION_AFTER_FAILURES -> onAuthPaused(REASON_AUTH_ERROR, MSG_REPEATED_FAILURES)
        }
    }

    /**
     * HTTP 429 / lockout: cooldown 2 h / 6 h / 24 h; the third in a row is treated as a locked account, unless
     * [mayPause] is false (the limit says nothing about the account): then the attempts stay 24 h apart.
     */
    private fun recordRateLimit(now: Long, message: String, mayPause: Boolean = true) {
        val hits = (store.getString(KEY_RATE_LIMIT_HITS)?.toIntOrNull() ?: 0) + 1
        store.putString(KEY_RATE_LIMIT_HITS, hits.toString())
        store.putString(KEY_LAST_RATE_LIMIT_MS, now.toString())
        if (mayPause && hits >= WithingsReauthPolicy.RATE_LIMIT_HARD_PAUSE_AFTER) {
            pauseAutoRelogin(REASON_RATE_LIMITED, message)
            return
        }
        val cooldown = WithingsReauthPolicy.rateLimitCooldownMs(hits)
        store.putString(KEY_REAUTH_COOLDOWN_UNTIL_MS, (now + cooldown).toString())
        onLog("Rate limited #$hits, no re-auth attempt for ${cooldown / 60_000L} min")
    }

    companion object {
        const val KEY_EMAIL = "withings.web.email"
        const val KEY_PASSWORD = "withings.web.password"
        const val KEY_PAUSED_REASON = "withings.auth.paused_reason"
        const val KEY_PAUSED_MESSAGE = "withings.auth.paused_message"
        const val KEY_NET_FAILURES = "withings.auth.net_failures"
        const val KEY_NET_BACKOFF_UNTIL_MS = "withings.auth.net_backoff_until_ms"

        /** Consecutive failed re-auth attempts (real attempts only). Key name kept for stored-state compatibility. */
        const val KEY_OTHER_AUTH_FAILURES = "withings.auth.other_failures"
        const val KEY_REAUTH_COOLDOWN_UNTIL_MS = "withings.auth.reauth_cooldown_until_ms"
        const val KEY_SSO_COOLDOWN_UNTIL_MS = "withings.auth.sso_cooldown_until_ms"
        const val KEY_PASSWORD_COOLDOWN_UNTIL_MS = "withings.auth.password_cooldown_until_ms"
        const val KEY_LAST_PASSWORD_OK_MS = "withings.auth.last_password_ok_ms"
        const val KEY_RATE_LIMIT_HITS = "withings.auth.rate_limit_hits"
        const val KEY_LAST_RATE_LIMIT_MS = "withings.auth.last_rate_limit_ms"

        /** Legacy (6 h throttle of the old design); only deleted now. */
        const val KEY_LAST_PASSWORD_ATTEMPT_MS = "withings.auth.last_password_attempt_ms"

        val MSG_FALLBACK_MFA get() =
            tr(
                "Withings při automatickém přihlášení uloženým heslem vyžaduje ověřovací kód. Přihlaste se prosím ručně a zadejte kód.",
                "Withings asks for a verification code when signing in with the saved password. Please sign in manually and enter the code.",
            )
        val MSG_FALLBACK_INVALID get() =
            tr(
                "Withings odmítl uložené heslo. Uložené heslo bylo smazáno – přihlaste se prosím ručně.",
                "Withings rejected the saved password. The saved password was deleted – please sign in manually.",
            )
        val MSG_FALLBACK_UNCLEAR get() =
            tr(
                "Withings přihlášení uloženým heslem nepřijal. Přihlaste se prosím ručně.",
                "Withings did not accept the sign-in with the saved password. Please sign in manually.",
            )
        val MSG_NO_PASSWORD get() =
            tr(
                "Přihlášení k Withings vypršelo a není uložené heslo, kterým by se samo obnovilo. Přihlaste se prosím a ponechte zapnuté „Pamatovat heslo“.",
                "The Withings sign-in expired and there is no saved password to renew it with. Please sign in and leave “Remember password” on.",
            )
        val MSG_REPEATED_FAILURES get() =
            tr(
                "Přihlášení k Withings se opakovaně nepodařilo samo obnovit. Aplikace to zkouší dál sama, můžete se také přihlásit ručně.",
                "The Withings sign-in repeatedly failed to renew automatically. The app keeps trying, or you can sign in manually.",
            )

        const val REASON_INVALID_CREDENTIALS = "INVALID_CREDENTIALS"
        const val REASON_RATE_LIMITED = "RATE_LIMITED"
        const val REASON_MFA_REQUIRED = "MFA_REQUIRED"
        const val REASON_AUTH_ERROR = "AUTH_ERROR"

        const val FRESH_CHECK_WINDOW_MS = 5 * 60 * 1000L
        const val BASE_BACKOFF_MS = 60_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
    }
}
