package app.pulse4.provider

import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

// ---------------------------------------------------------------------------------------------
sealed class ProviderError(message: String, val errorCode: String) : Exception(message) {
    class Unauthorized : ProviderError("401", "Unauthorized")
    class Forbidden : ProviderError("403", "Forbidden")
    class RateLimited(val retryAfterS: Long?) : ProviderError("429", RATE_LIMITED_CODE)
    class Network(cause: String) : ProviderError(cause, NETWORK_CODE)
    class MfaRequired : ProviderError("MFA", "MfaRequired")
    /** Endpoint nebo přihlášení není nakonfigurováno/ověřeno podle oficiální specifikace; nic se nevolá. */
    class NotConfigured(val what: String) : ProviderError("not configured: $what", "NotConfigured")
    class Server(val code: Int) : ProviderError("HTTP $code", "Server")
    /** Odpověď po zápisu se nedoručila: výsledek je nejistý, nelze slepě opakovat. */
    class Timeout : ProviderError("timeout", "Timeout")

    companion object {
        /** [errorCode] limitu služby; ukládá se do stavu oblasti a podle něj se pozná řada limitů po sobě. */
        const val RATE_LIMITED_CODE = "RateLimited"
        const val NETWORK_CODE = "Network"
    }
}

sealed interface RetryAction {
    /** 401: nejvýše jednou zkusit nový access token ze stejného klíče. */
    data object RefreshTokenOnce : RetryAction
    /** Opakovaný 401 po obnově: osobní klíč je neplatný/odvolaný, uživatel musí vložit nový. */
    data object NeedNewApiKey : RetryAction
    data class WaitAndRetry(val delayMs: Long) : RetryAction
    /** 403: žádná přihlašovací smyčka, jen stav. */
    data object ShowForbidden : RetryAction
    data object PauseForMfa : RetryAction
    /** Chybí ověřená konfigurace: uživatel vidí, co je třeba doplnit; žádné opakování. */
    data object ShowNotConfigured : RetryAction
    data object ShowNetworkUnavailable : RetryAction
}

class RetryPolicy(
    private val random: Random = Random.Default,
    private val baseMs: Long = 30_000,
    private val maxMs: Long = 6L * 3600 * 1000,
) {
    fun decide(error: ProviderError, refreshAlreadyTried: Boolean, attempt: Int): RetryAction = when (error) {
        is ProviderError.Unauthorized -> if (refreshAlreadyTried) RetryAction.NeedNewApiKey else RetryAction.RefreshTokenOnce
        is ProviderError.Forbidden -> RetryAction.ShowForbidden
        // Retry-After se respektuje; jinak exponenciální prodleva s náhodným rozptylem.
        is ProviderError.RateLimited -> RetryAction.WaitAndRetry(error.retryAfterS?.let { it * 1000 } ?: backoff(attempt))
        is ProviderError.MfaRequired -> RetryAction.PauseForMfa
        is ProviderError.NotConfigured -> RetryAction.ShowNotConfigured
        is ProviderError.Network -> RetryAction.ShowNetworkUnavailable
        is ProviderError.Server, is ProviderError.Timeout -> RetryAction.WaitAndRetry(backoff(attempt))
    }

    fun backoff(attempt: Int): Long {
        val exp = baseMs * (1L shl min(maxOf(attempt - 1, 0), 20))
        return (min(exp, maxMs) * (0.8 + random.nextDouble() * 0.4)).toLong()
    }

    /**
     * Pořadí pokusu, kterému odpovídá prodleva [delayMs] (opak [backoff]; náhodný rozptyl ±20 % zaokrouhlení
     * spolehlivě odstraní). Díky tomu lze na odklad z minulého běhu navázat jen z uloženého času dalšího pokusu,
     * bez zvláštního počitadla selhání ve stavu oblasti.
     */
    fun attemptOf(delayMs: Long): Int {
        if (delayMs <= baseMs) return 1
        val doublings = (ln(delayMs.toDouble() / baseMs) / ln(2.0)).roundToInt()
        return doublings.coerceIn(0, MAX_DOUBLINGS) + 1
    }

    private companion object {
        const val MAX_DOUBLINGS = 20
    }
}
