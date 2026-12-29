package app.pulse4.withings

import app.pulse4.provider.AreaResult
import app.pulse4.provider.AreaState
import app.pulse4.provider.PARTIAL_PREFIX
import app.pulse4.provider.ProviderError
import app.pulse4.provider.RetryAction

/**
 * Výsledek ruční synchronizace Withings tak, jak ho má vidět uživatel. Nese příčinu, ne text: text skládá UI
 * z prostředků. Hlavní pravidlo: o vypršelé relaci se mluví jen tehdy, když relace opravdu vypršela; výpadek sítě,
 * limit služby ani chyba serveru nejsou důvod posílat uživatele k přihlášení.
 */
sealed interface WithingsSyncOutcome {
    /** Import proběhl; [partial] = některá dílčí oblast (spánek, kroky, EKG, tréninky) se tentokrát nestáhla. */
    data class Imported(val saved: Int, val partial: Boolean) : WithingsSyncOutcome

    /** Server není dosažitelný (telefon bez připojení, captive portal). Přihlášení tím není dotčeno. */
    data object Offline : WithingsSyncOutcome

    /** Withings omezil počet požadavků; další pokus nejdřív v [retryAtMs] (null = čas neznáme). */
    data class RateLimited(val retryAtMs: Long?) : WithingsSyncOutcome

    /** Server Withings odpověděl chybou nebo nečitelně; další pokus nejdřív v [retryAtMs] (null = čas neznáme). */
    data class ServerTrouble(val retryAtMs: Long?) : WithingsSyncOutcome

    /** Je potřeba člověk; [reason] je důvod od správce relace (kód, odmítnuté heslo, zámek účtu …), pokud ho známe. */
    data class LoginRequired(val reason: String?) : WithingsSyncOutcome

    /** Relace vypršela a aplikace ji obnovuje sama; další tichý pokus za [waitMinutes]. */
    data class SessionRenewing(val waitMinutes: Long, val wait: RenewalWait) : WithingsSyncOutcome

    /** Relace vypršela a nic dalšího o obnově nevíme. */
    data object SessionExpired : WithingsSyncOutcome

    /** Withings přístup k datům odmítl (403); přihlašovací smyčka se nespouští. */
    data object AccessDenied : WithingsSyncOutcome

    data object NotConnected : WithingsSyncOutcome
    data object AlreadyRunning : WithingsSyncOutcome
    data object NotStarted : WithingsSyncOutcome

    enum class RenewalWait {
        /** Ochranná pauza po neúspěšném pokusu nebo limitu přihlášení. */
        PROTECTIVE_PAUSE,
        /** Rozestup mezi přihlášeními uloženým heslem. */
        PASSWORD_SPACING,
    }
}

/** Co správce relace ví o obnově v okamžiku, kdy se výsledek popisuje. */
data class WithingsRenewalState(
    val pausedMessage: String? = null,
    val reauthCooldownUntilMs: Long = 0L,
    val passwordCooldownUntilMs: Long = 0L,
)

object WithingsSyncOutcomes {
    /** Výpadek sítě zmařil celý běh, nebo jen některou dílčí oblast (`Partial:ECG=Network`). */
    fun lostToNetwork(result: AreaResult?, area: AreaState): Boolean = when (result) {
        is AreaResult.NeedsUser -> result.action == RetryAction.ShowNetworkUnavailable
        is AreaResult.Success -> area.lastError?.let { it.startsWith(PARTIAL_PREFIX) && "=Network" in it } == true
        else -> false
    }

    /**
     * [result] je výsledek běhu (null = import se nespustil), [area] stav oblasti po běhu (kód poslední chyby a čas
     * dalšího pokusu), [renewal] stav obnovy relace.
     */
    fun of(
        result: AreaResult?,
        area: AreaState,
        renewal: WithingsRenewalState,
        importRunning: Boolean,
        nowMs: Long,
    ): WithingsSyncOutcome = when (result) {
        is AreaResult.Success ->
            WithingsSyncOutcome.Imported(result.saved, partial = area.lastError?.startsWith(PARTIAL_PREFIX) == true)
        is AreaResult.Deferred -> waiting(area.lastError, result.untilMs)
        // Běh uvnitř čekací doby po minulém selhání: nic se nevolalo, důvod i čas jsou ve stavu oblasti.
        AreaResult.Skipped -> waiting(area.lastError, area.retryNotBeforeMs)
        is AreaResult.NeedsUser -> needsUser(result.action, renewal, nowMs)
        is AreaResult.Failed -> failed(result.error, area, renewal, nowMs)
        null -> notRun(renewal, importRunning)
    }

    private fun needsUser(action: RetryAction, renewal: WithingsRenewalState, nowMs: Long): WithingsSyncOutcome =
        when (action) {
            RetryAction.ShowNetworkUnavailable -> WithingsSyncOutcome.Offline
            RetryAction.ShowForbidden -> WithingsSyncOutcome.AccessDenied
            RetryAction.ShowNotConfigured -> WithingsSyncOutcome.NotConnected
            RetryAction.NeedNewApiKey, RetryAction.PauseForMfa, RetryAction.RefreshTokenOnce,
            is RetryAction.WaitAndRetry -> session(renewal, nowMs)
        }

    private fun failed(error: ProviderError, area: AreaState, renewal: WithingsRenewalState, nowMs: Long): WithingsSyncOutcome =
        when (error) {
            is ProviderError.Unauthorized, is ProviderError.MfaRequired -> session(renewal, nowMs)
            is ProviderError.Network -> WithingsSyncOutcome.Offline
            is ProviderError.RateLimited -> WithingsSyncOutcome.RateLimited(area.retryNotBeforeMs)
            is ProviderError.Server, is ProviderError.Timeout -> WithingsSyncOutcome.ServerTrouble(area.retryNotBeforeMs)
            is ProviderError.Forbidden -> WithingsSyncOutcome.AccessDenied
            is ProviderError.NotConfigured -> WithingsSyncOutcome.NotConnected
        }

    private fun notRun(renewal: WithingsRenewalState, importRunning: Boolean): WithingsSyncOutcome = when {
        importRunning -> WithingsSyncOutcome.AlreadyRunning
        // Trvalá pauza obnovy import vůbec nepustí; uživatel má vidět proč.
        !renewal.pausedMessage.isNullOrBlank() -> WithingsSyncOutcome.LoginRequired(renewal.pausedMessage)
        else -> WithingsSyncOutcome.NotStarted
    }

    private fun waiting(lastError: String?, retryAtMs: Long?): WithingsSyncOutcome =
        if (lastError == ProviderError.RATE_LIMITED_CODE) WithingsSyncOutcome.RateLimited(retryAtMs)
        else WithingsSyncOutcome.ServerTrouble(retryAtMs)

    private fun session(renewal: WithingsRenewalState, nowMs: Long): WithingsSyncOutcome = when {
        !renewal.pausedMessage.isNullOrBlank() -> WithingsSyncOutcome.LoginRequired(renewal.pausedMessage)
        nowMs < renewal.reauthCooldownUntilMs -> WithingsSyncOutcome.SessionRenewing(
            minutesUntil(renewal.reauthCooldownUntilMs, nowMs), WithingsSyncOutcome.RenewalWait.PROTECTIVE_PAUSE,
        )
        nowMs < renewal.passwordCooldownUntilMs -> WithingsSyncOutcome.SessionRenewing(
            minutesUntil(renewal.passwordCooldownUntilMs, nowMs), WithingsSyncOutcome.RenewalWait.PASSWORD_SPACING,
        )
        else -> WithingsSyncOutcome.SessionExpired
    }

    private const val MINUTE_MS = 60_000L

    /** Zbývající minuty zaokrouhlené nahoru („ještě 1 min“ i pro pár vteřin). */
    private fun minutesUntil(untilMs: Long, nowMs: Long): Long = ((untilMs - nowMs) + MINUTE_MS - 1) / MINUTE_MS
}
