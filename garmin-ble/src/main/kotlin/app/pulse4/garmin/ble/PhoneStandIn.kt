package app.pulse4.garmin.ble

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Zástup za Garmin Connect při hledání telefonu. Hodinky volají telefon jen přes relaci, kterou s ním má některá
 * aplikace; když Garmin Connect připojený není, drží ji pulse4. Jakmile se druhá aplikace ozve, pulse4 hned uhne.
 * Běží, dokud trvá jedno spojení s hodinkami.
 *
 * @param others roste s každou známkou jiné aplikace na spojení ([SharedLinkListener.othersHeard])
 * @param absent ověří u hodinek, že relaci jiná aplikace nemá (tichý Garmin Connect jinak poznat nejde)
 * @param hold drží relaci, dokud ji nikdo nezruší nebo neskončí
 */
class PhoneStandIn(
    private val others: StateFlow<Int>,
    private val absent: suspend () -> Boolean,
    private val hold: suspend () -> Unit,
    private val onError: (Exception) -> Unit,
) {
    suspend fun run() {
        var heard = 0
        var retryMs = RETRY_MS
        delay(SETTLE_MS) // Garmin Connect se po návratu hodinek připojuje taky
        while (true) {
            val before = others.value
            val held = before == heard && attempt(absent) == true && attempt { holdAlone(before) } != null
            heard = others.value
            delay(if (held && heard == before) retryMs else RECHECK_MS)
            retryMs = (retryMs * 2).coerceAtMost(RECHECK_MS) // relaci, kterou hodinky stále ruší, nevnucovat kvůli baterii
        }
    }

    private suspend fun holdAlone(before: Int) = coroutineScope {
        val holding = launch { attempt(hold) }
        val leaving = launch {
            others.first { it != before }
            holding.cancel()
        }
        holding.join()
        leaving.cancel()
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        currentCoroutineContext().ensureActive() // vypršení lhůty zástup neukončí, zrušení ano
        onError(e)
        null
    }

    companion object {
        const val SETTLE_MS = 30_000L
        const val RETRY_MS = 60_000L
        const val RECHECK_MS = 15 * 60_000L
    }
}
