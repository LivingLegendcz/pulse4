package app.pulse4.android.ui

import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.domain.Activity
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Hodnoty spočítané z tras aktivit. Rozbalit trasy stovek aktivit trvá, proto se výsledky pamatují v nastavení
 * (šifrovaná databáze; do zálohy nejdou) a znovu se počítá jen aktivita, která je nová nebo se změnila.
 */
internal class ActivityCache<V>(private val key: String, value: KSerializer<V>) {
    /** [stamp] pozná změněnou aktivitu (ořez, doplněná trasa). */
    @Serializable
    private data class Known<V>(val stamp: String, @SerialName("times") val value: V)

    private val codec = MapSerializer(String.serializer(), Known.serializer(value))

    fun remembered(settings: Settings): Map<String, V> = stored(settings).mapValues { (_, k) -> k.value }

    /** Nejdřív hned vydá, co už je spočítané, potom úplný výsledek. */
    suspend fun load(settings: Settings, stamps: Map<String, String>, compute: (String) -> V, emit: suspend (Map<String, V>) -> Unit) {
        val stored = stored(settings)
        val known = stored.filterTo(HashMap()) { (id, k) -> stamps[id] == k.stamp }
        fun save() = settings.put(key, Wire.json.encodeToString(codec, known))
        fun values() = known.mapValues { (_, k) -> k.value }

        val missing = stamps.keys.filter { it !in known }
        if (missing.isNotEmpty() && known.isNotEmpty()) emit(values())
        missing.forEachIndexed { i, id ->
            currentCoroutineContext().ensureActive()
            known[id] = Known(stamps.getValue(id), compute(id))
            if ((i + 1) % SAVE_EVERY == 0) save()
        }
        if (missing.isNotEmpty() || known.size != stored.size) save()
        emit(values())
    }

    private fun stored(settings: Settings): Map<String, Known<V>> =
        settings.getRaw(key)?.let { runCatchingCancellable { Wire.json.decodeFromString(codec, it) }.getOrNull() }.orEmpty()

    companion object {
        private const val SAVE_EVERY = 40

        fun stamp(row: ActivitySummaryRow, hasTrack: Boolean) = "${row.startUtcMs}|${row.distanceM}|${row.durationS}|$hasTrack"
    }
}

internal fun AppDatabase.readActivity(id: String): Activity? =
    activities().get(id)?.let { runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), it.json) }.getOrNull() }

internal fun AppDatabase.readTrack(id: String): List<TrackPoint> =
    runCatchingCancellable { activities().track(id)?.let { Wire.json.decodeFromString(ListSerializer(TrackPoint.serializer()), it.json) } }.getOrNull().orEmpty()
