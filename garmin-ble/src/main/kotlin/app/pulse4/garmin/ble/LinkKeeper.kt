package app.pulse4.garmin.ble

import app.pulse4.domain.runCatchingCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Drží čekání na zařízení, které se vrací samo (hodinky ráno po noci mimo dosah). Na návratu záleží na vteřinách:
 * Garmin Connect začne stahovat hned po spojení a soubor, jehož začátek pulse4 neslyšel, už nesloží.
 *
 * - Po odpojení se čeká znovu skoro hned a telefon do té doby neusne, protože uspaný telefon odklad protáhne.
 * - Vypnutý Bluetooth se nezkouší dokola. Jeho vypnutí ukončí i rozdělané čekání, které Android tiše zahodí, a po
 *   zapnutí se začne bez odkladu.
 * - Delší odstupy platí pro pokusy, které skončily hned a bez spojení (chybí oprávnění nebo párování), a pro spojení,
 *   která se ani po [PATIENCE] pokusech neudrží (zařízení bez dat Garminu, trvale slabý signál). Telefon pak smí spát.
 *
 * @param radioOn stav Bluetooth, první hodnota je ten současný
 * @param stayAwake nenechá telefon usnout po daný počet ms
 */
class LinkKeeper(private val radioOn: Flow<Boolean>, private val stayAwake: (Long) -> Unit, private val clockMs: () -> Long) {
    /** Opakuje [attempt], dokud platí [wanted]. Pokus zavolá `linked`, jakmile se spojí; [onEnd] dostane důvod konce. */
    suspend fun keep(wanted: () -> Boolean, onEnd: (Throwable?) -> Unit, attempt: suspend (linked: () -> Unit) -> Unit) {
        var quickEnds = 0
        while (wanted()) {
            radioOn.first { it }
            val startedMs = clockMs()
            var wasLinked = false
            val error = runCatchingCancellable {
                untilRadioOff {
                    attempt {
                        wasLinked = true
                        if (quickEnds <= PATIENCE) stayAwake(AWAKE_MS)
                    }
                }
            }.exceptionOrNull()
            onEnd(error)
            quickEnds = if (clockMs() - startedMs > STABLE_MS) 0 else quickEnds + 1
            val pauseMs = pauseMs(wasLinked, quickEnds)
            if (pauseMs <= AWAKE_MS) stayAwake(pauseMs + AWAKE_MS)
            delay(pauseMs)
        }
    }

    private suspend fun untilRadioOff(block: suspend () -> Unit) = coroutineScope {
        val off = launch {
            radioOn.first { !it }
            throw RadioOffException()
        }
        block()
        off.cancel()
    }

    companion object {
        private const val STABLE_MS = 60_000L
        private const val AWAKE_MS = 20_000L
        private const val RELINK_MS = 500L
        private const val RETRY_MS = 5_000L
        private const val MAX_SHIFT = 4

        /** Tolik krátkých spojení za sebou (kolem tří minut) se zkouší hned znovu. */
        private const val PATIENCE = 20

        /** Po spojení nebo dlouhém čekání 0,5 až 8 s, po pokusech bez spojení nebo po [PATIENCE] krátkých až 80 s. */
        fun pauseMs(wasLinked: Boolean, quickEnds: Int): Long =
            (if (quickEnds == 0 || wasLinked && quickEnds <= PATIENCE) RELINK_MS else RETRY_MS) shl quickEnds.coerceAtMost(MAX_SHIFT)
    }
}

class RadioOffException : RuntimeException("Bluetooth se vypnul")
