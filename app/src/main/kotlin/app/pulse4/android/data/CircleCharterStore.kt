package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleCharter
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * What this device keeps next to one circle for its signed admin history (sixth audit, finding 2): the records and
 * the keys of their signers ([CircleCharter]), and the nonce of a circle this device founded.
 */
@Serializable
data class StoredCircleCharter(
    val keys: Map<String, String> = emptyMap(),
    val records: List<CharterRecord> = emptyList(),
    /** Set on the founder's device only: the nonce the circle id is derived from. */
    val nonce: String = "",
) {
    val charter: CircleCharter get() = CircleCharter(keys, records)
}

object CircleCharterStore {
    /**
     * Key in the settings table; the value is a JSON map from circle id to [StoredCircleCharter]. It holds the
     * identities and public keys of the admins that signed something, never anything about health.
     */
    const val KEY = "circles.charters"

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), StoredCircleCharter.serializer())

    fun decode(raw: String?): Map<String, StoredCircleCharter> =
        raw?.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    fun encode(charters: Map<String, StoredCircleCharter>): String = json.encodeToString(serializer, charters.toSortedMap())
}
