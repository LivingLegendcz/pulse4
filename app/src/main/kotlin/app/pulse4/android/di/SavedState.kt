package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/** Malý stav uložený jako JSON v nastavení. Změny se provádějí po jedné nad právě uloženým stavem. */
internal class SavedState<T>(private val type: KSerializer<T>, private val empty: T, private val load: () -> String?, private val store: (String) -> Unit) {
    fun get(): T = load()?.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { JSON.decodeFromString(type, it) }.getOrNull() } ?: empty

    /** Vypnutí během odesílání platí: [change] dostane stav i s volbou, kterou uživatel mezitím změnil. */
    fun update(change: (T) -> T): Unit = synchronized(this) {
        val old = get()
        val new = change(old)
        if (new != old) store(JSON.encodeToString(type, new))
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
