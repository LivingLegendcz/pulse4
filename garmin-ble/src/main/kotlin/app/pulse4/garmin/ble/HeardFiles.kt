package app.pulse4.garmin.ble

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel

/** Zachycené soubory, které čekají na uložení. Ukládání je pomalejší než příjem, proto mají strop na počet i velikost. */
class HeardFiles(private val maxBytes: Long = MAX_BYTES) {
    private val queue = Channel<ByteArray>(MAX_FILES)
    private val waiting = AtomicLong()

    /** @return vešel se? Soubor nad strop se zahodí. */
    fun offer(file: ByteArray): Boolean {
        val fits = waiting.addAndGet(file.size.toLong()) <= maxBytes && queue.trySend(file).isSuccess
        if (!fits) waiting.addAndGet(-file.size.toLong())
        return fits
    }

    fun close() {
        queue.close()
    }

    /** Předává soubory [store] v pořadí příchodu, dokud se fronta nezavře a nevyprázdní. */
    suspend fun forEach(store: suspend (ByteArray) -> Unit) {
        for (file in queue) {
            try {
                store(file)
            } finally {
                waiting.addAndGet(-file.size.toLong())
            }
        }
    }

    private companion object {
        /** Ráno po noci mimo dosah přijde kolem desítky souborů, po delší době i desítky. */
        const val MAX_FILES = 256
        const val MAX_BYTES = 2 * SharedLinkListener.MAX_FILE_BYTES
    }
}
