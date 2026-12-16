package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleOp
import app.pulse4.sharing.Group
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Payload of `membership.update`: the whole circle, as always, plus the author's change under the key [OP_KEY]
 * (review B-03). A peer on an older release ignores the unknown key and keeps taking the circle by version; a peer
 * that knows it merges the change into its own copy ([app.pulse4.sharing.CircleMerge]).
 */
object CircleWire {
    const val OP_KEY = "op"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** The outcome of reading the change of a payload. */
    sealed interface OpRead {
        /** The sender does not send changes (an older release). */
        data object None : OpRead

        /** The key is there but cannot be used; the message is refused instead of being taken as a full copy. */
        data object Malformed : OpRead

        data class Present(val op: CircleOp) : OpRead
    }

    fun encode(group: Group, op: CircleOp?): String {
        val base = json.encodeToJsonElement(Group.serializer(), group) as JsonObject
        if (op == null) return base.toString()
        return JsonObject(base + (OP_KEY to json.encodeToJsonElement(CircleOp.serializer(), op))).toString()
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
