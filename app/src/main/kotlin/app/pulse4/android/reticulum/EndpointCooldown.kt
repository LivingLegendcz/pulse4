package app.pulse4.android.reticulum

import java.util.concurrent.ConcurrentHashMap

/**
 * Nedávno neúspěšné servery a schránky. Po dobu [cooldownMs] se místo nich zkouší další v pořadí; pak se uživatelem
 * preferovaná položka zkusí znovu. Jen v paměti: po restartu aplikace platí zase pořadí uživatele.
 */
internal class EndpointCooldown(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val failedUntil = ConcurrentHashMap<String, Long>()

    fun markFailed(key: String) {
        failedUntil[key] = clock() + cooldownMs
    }

    fun markOk(key: String) {
        failedUntil.remove(key)
    }

    /** Do kdy se položka přeskakuje, nebo `null`, když se smí použít. */
    fun failedUntilMs(key: String): Long? {
        val until = failedUntil[key] ?: return null
        if (until > clock()) return until
        failedUntil.remove(key, until)
        return null
    }

    fun isCooling(key: String): Boolean = failedUntilMs(key) != null

    fun clear() = failedUntil.clear()

    companion object {
        /** Stejná doba, jakou používá Columba. */
        const val DEFAULT_COOLDOWN_MS = 10L * 60_000L
    }
}
