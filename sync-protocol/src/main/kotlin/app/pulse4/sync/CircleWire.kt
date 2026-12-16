package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleOp
import app.pulse4.sharing.Group
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * A member's public key as an admin passes it on in a membership update (review H2-V01): the Base64 key (64 bytes,
 * X25519 + Ed25519, as in the pairing QR) and the name the member paired with the admin under. The key alone
 * proves nothing about membership; the identity is derived from it, so it can only belong to that one member.
 */
@Serializable
data class MemberKey(val pub: String, val name: String? = null)

/**
 * Payload of `membership.update`: the whole circle, as always, plus the author's change under the key [OP_KEY]
 * (review B-03) and the members' public keys under [KEYS_KEY] (review H2-V01). A peer on an older release ignores
 * both unknown keys and keeps taking the circle by version; a peer that knows them merges the change into its own
 * copy ([app.pulse4.sharing.CircleMerge]) and can reach the members it never paired with.
 */
object CircleWire {
    const val OP_KEY = "op"
    const val KEYS_KEY = "keys"

    /** At most this many member keys travel in one update (a larger circle sends the first ones by identity). */
    const val MAX_KEYS = 256

    /** The same limit as the name in a pairing QR ([Pairing.parse]). */
    const val MAX_NAME_LEN = 40
    private const val KEY_BYTES = 64
    private const val MAX_PUB_CHARS = 128
    private val IDENTITY = Regex("[0-9a-f]{32}")

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** The outcome of reading the change of a payload. */
    sealed interface OpRead {
        /** The sender does not send changes (an older release). */
        data object None : OpRead

        /** The key is there but cannot be used; the message is refused instead of being taken as a full copy. */
        data object Malformed : OpRead

        data class Present(val op: CircleOp) : OpRead
    }

    fun encode(group: Group, op: CircleOp?, keys: Map<String, MemberKey> = emptyMap()): String {
        val base = json.encodeToJsonElement(Group.serializer(), group) as JsonObject
        val extra = buildMap {
            if (op != null) put(OP_KEY, json.encodeToJsonElement(CircleOp.serializer(), op))
            val sent = keys.entries.filter { validKey(it.key, it.value) }.sortedBy { it.key }.take(MAX_KEYS)
            if (sent.isNotEmpty()) {
                put(KEYS_KEY, JsonObject(sent.associate { (id, k) -> id to json.encodeToJsonElement(MemberKey.serializer(), k.normalized()) }))
            }
        }
        return if (extra.isEmpty()) base.toString() else JsonObject(base + extra).toString()
    }

    /**
     * The member keys of a payload. Lenient on purpose: keys are an addition to the update, so a missing, oversized
     * or unreadable [KEYS_KEY] never makes the update itself fail; a single entry that is not well formed is left
     * out. Whether a key really belongs to its identity is checked by the receiver, which derives the identity from it.
     */
    @Suppress("ReturnCount")
    fun readKeys(payload: String): Map<String, MemberKey> {
        val obj = runCatchingCancellable { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return emptyMap()
        val raw = obj[KEYS_KEY] as? JsonObject ?: return emptyMap()
        if (raw.size > MAX_KEYS) return emptyMap()
        return buildMap {
            for ((id, value) in raw) {
                val key = runCatchingCancellable { json.decodeFromJsonElement<MemberKey>(value) }.getOrNull() ?: continue
                if (validKey(id, key)) put(id, key.normalized())
            }
        }
    }

    private fun validKey(id: String, key: MemberKey): Boolean =
        IDENTITY.matches(id) && key.pub.length <= MAX_PUB_CHARS &&
            runCatchingCancellable { Base64.getDecoder().decode(key.pub) }.getOrNull()?.size == KEY_BYTES

    /** A name is shown to the user: no control characters, trimmed, at most [MAX_NAME_LEN] characters, blank = none. */
    private fun MemberKey.normalized(): MemberKey {
        val clean = name?.filterNot { it.isISOControl() }?.trim()?.take(MAX_NAME_LEN)
        return copy(name = clean?.takeIf { it.isNotEmpty() })
    }

    @Suppress("ReturnCount")
    fun readOp(payload: String): OpRead {
        val obj = runCatchingCancellable { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return OpRead.None
        val raw = obj[OP_KEY] ?: return OpRead.None
        if (raw is JsonNull) return OpRead.None
        val op = runCatchingCancellable { json.decodeFromJsonElement<CircleOp>(raw) }.getOrNull()
        return if (op != null && op.wellFormed) OpRead.Present(op) else OpRead.Malformed
    }
}
