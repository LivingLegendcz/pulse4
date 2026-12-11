@file:Suppress("TooGenericExceptionCaught") // záměr: náhrada runCatching chytá vše kromě zrušení

package app.pulse4.domain

import kotlin.coroutines.cancellation.CancellationException

/**
 * Náhrada za `runCatching` (bod 42 analýzy).
 *
 * Standardní `runCatching` chytá i [CancellationException], takže zrušená korutina
 * (zavřená obrazovka, ukončený worker) pokračuje dál a zrušení se ztratí.
 * Tato varianta zrušení vždy propaguje a ostatní chyby zaloguje na úrovni DEBUG
 * (v release se nic nevypíše), aby se tiše zahozené chyby daly najít při ladění.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        PLog.d("SafeCall") { "Swallowed ${PLog.formatThrowable(e)}" }
        Result.failure(e)
    }

/**
 * Jako [runCatchingCancellable], ale chybu zaloguje jako varování s popisem operace.
 * Pro místa, kde selhání znamená ztracená data nebo nefunkční funkci.
 */
inline fun <T> runCatchingLogged(tag: String, operation: String, block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        PLog.w(tag, e) { "$operation failed" }
        Result.failure(e)
    }
