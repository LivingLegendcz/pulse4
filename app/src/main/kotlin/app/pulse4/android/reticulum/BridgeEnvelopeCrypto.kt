package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.ContactHello
import app.pulse4.sync.DecryptedEnvelope
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.E2eeEnvelope
import app.pulse4.sync.PeerKeys
import app.pulse4.sync.StrangerMessage
import java.util.Base64
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Pure-JVM E2EE v3 + SEC-3 envelope adapter used by [ReticulumBridge].
 *
 * Outbound messages always use E2EE v3 (ephemeral X25519 + HKDF-SHA256 + AES-256-GCM + 256B
 * padded inner envelope with outer `sender`/`recipient`/`mac` omitted per SEC-3).
 * Inbound decryption accepts only E2EE v3; legacy v2 is rejected (security audit M7).
 */
internal object BridgeEnvelopeCrypto {

    fun decodePeerKeys64(pubKeyB64: String): PeerKeys? = runCatchingCancellable {
        val raw = Base64.getDecoder().decode(pubKeyB64)
        if (raw.size != 64) return null
        PeerKeys(
            x25519Pub32 = raw.copyOfRange(0, 32),
            ed25519Pub32 = raw.copyOfRange(32, 64),
        )
    }.getOrNull()

    fun encrypt(
        sender: String,
        recipient: String,
        content: String,
        eventId: String,
        edPriv: Ed25519PrivateKeyParameters,
        recipientPubKeyB64: String,
        recipientRatchetPub32: ByteArray? = null,
    ): E2eeEnvelope {
        val recipientKeys = decodePeerKeys64(recipientPubKeyB64)
            ?: throw IllegalStateException("Unknown or invalid recipient public key for E2EE v3")
        val edBytes = edPriv.encoded
        return try {
            E2eeCrypto.encrypt(
                senderId = sender,
                recipientId = recipient,
                content = content,
                eventId = eventId,
                senderEd25519Priv32 = edBytes,
                recipientX25519Pub32 = recipientKeys.x25519Pub32,
                includeOuterRecipient = false,
                paddingBlockBytes = E2eeCrypto.DEFAULT_PADDING_BLOCK_BYTES,
                recipientRatchetPub32 = recipientRatchetPub32,
            )
        } finally {
            edBytes.fill(0)
        }
    }

    fun encode(envelope: E2eeEnvelope): String = E2eeCrypto.encodeEnvelope(envelope)

    fun decrypt(
        envelope: E2eeEnvelope,
        xPriv: X25519PrivateKeyParameters,
        expectedRecipients: Set<String>,
        lookupContactPubKeyB64: (String) -> String?,
        minVersionForSender: (String) -> Int = { E2eeCrypto.VERSION_V3 },
        ratchetPrivForId: (String) -> ByteArray? = { null },
    ): DecryptedEnvelope? {
        if (expectedRecipients.isEmpty()) return null
        val xBytes = xPriv.encoded
        return try {
            E2eeCrypto.decrypt(
                envelope = envelope,
                recipientX25519Priv32 = xBytes,
                lookupPeerKeys = { senderId -> lookupContactPubKeyB64(senderId)?.let(::decodePeerKeys64) },
                expectedRecipients = expectedRecipients,
                minVersionForSender = minVersionForSender,
                ratchetPrivForId = ratchetPrivForId,
            )
        } finally {
            xBytes.fill(0)
        }
    }

    /** H2-01: obálka od odesílatele mimo kontakty: ověřený pozdrav, nebo jen stopa ([ContactHello.triage]). */
    fun triageUnknownSender(
        rawJson: String,
        xPriv: X25519PrivateKeyParameters,
        expectedRecipients: Set<String>,
        nowMs: Long,
        addressOf: (pubB64: String) -> String,
        ratchetPrivForId: (String) -> ByteArray? = { null },
    ): StrangerMessage? {
        val xBytes = xPriv.encoded
        return try {
            ContactHello.triage(rawJson, xBytes, expectedRecipients, nowMs, addressOf, ratchetPrivForId)
        } finally {
            xBytes.fill(0)
        }
    }

    fun decryptToBridgeMessage(
        rawJson: String,
        xPriv: X25519PrivateKeyParameters,
        expectedRecipients: Set<String>,
        lookupContactPubKeyB64: (String) -> String?,
        normalizeSource: (String) -> String = { it },
        minVersionForSender: (String) -> Int = { E2eeCrypto.VERSION_V3 },
        ratchetPrivForId: (String) -> ByteArray? = { null },
    ): Pair<DecryptedEnvelope, BridgeEvent.Message>? {
        if (expectedRecipients.isEmpty()) return null
        val xBytes = xPriv.encoded
        val dec = try {
            E2eeCrypto.decryptJson(
                rawJson = rawJson,
                recipientX25519Priv32 = xBytes,
                lookupPeerKeys = { senderId -> lookupContactPubKeyB64(senderId)?.let(::decodePeerKeys64) },
                expectedRecipients = expectedRecipients,
                minVersionForSender = minVersionForSender,
                ratchetPrivForId = ratchetPrivForId,
            )
        } finally {
            xBytes.fill(0)
        } ?: return null
        val normalizedSource = normalizeSource(dec.sender)
        return dec to BridgeEvent.Message(
            source = normalizedSource,
            validated = true,
            content = dec.content,
        )
    }
}
