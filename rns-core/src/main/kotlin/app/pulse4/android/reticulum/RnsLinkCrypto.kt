package app.pulse4.android.reticulum

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

object RnsHeaderType {
    const val HEADER_1 = 0x00
    const val HEADER_2 = 0x01
}

object RnsTransportType {
    const val BROADCAST = 0x00
    const val TRANSPORT = 0x01
}

object RnsDestType {
    const val SINGLE = 0x00
    const val GROUP = 0x01
    const val PLAIN = 0x02
    const val LINK = 0x03
}

object RnsPacketType {
    const val DATA = 0x00
    const val ANNOUNCE = 0x01
    const val LINKREQUEST = 0x02
    const val PROOF = 0x03
}

object RnsContext {
    const val NONE = 0x00.toByte()
    const val RESOURCE = 0x01.toByte()
    const val RESOURCE_ADV = 0x02.toByte()
    const val RESOURCE_REQ = 0x03.toByte()
    const val RESOURCE_HMU = 0x04.toByte()
    const val RESOURCE_PRF = 0x05.toByte()
    const val RESOURCE_ICL = 0x06.toByte()
    const val RESOURCE_RCL = 0x07.toByte()
    const val REQUEST = 0x09.toByte()
    const val RESPONSE = 0x0A.toByte()
    /** Announce poslaný jako odpověď na path request (`RNS.Packet.PATH_RESPONSE`), ne živý announce cíle. */
    const val PATH_RESPONSE = 0x0B.toByte()
    const val KEEPALIVE = 0xFA.toByte()
    const val LINKIDENTIFY = 0xFB.toByte()
    const val LINKCLOSE = 0xFC.toByte()
    const val LRRTT = 0xFE.toByte()
    const val LRPROOF = 0xFF.toByte()
}

object RnsLinkMode {
    const val AES128_CBC = 0
    const val AES256_CBC = 1
}

/**
 * Reticulum (RNS 1.0–1.6+) kryptografické a paketové primitivy:
 * - HKDF-SHA256
 * - RNS Fernet (AES-256-CBC + PKCS5/7 + HMAC-SHA256)
 * - RNS Link MTU signalling (3 bajty, RNS 0.9.3+)
 * - RNS Announce parser & Ed25519 ověření (včetně RNS 0.9+ ratchet flagu)
 * - RNS Link handshake (LinkRequest -> LinkProof -> LinkRTT)
 */
object RnsCrypto {
    const val PATH_REQUEST_DEST = "6b9f66014d9853faab220fba47d02761"
    const val DEFAULT_LINK_MTU = 32768 // TCP/Wi-Fi Link MTU (RNS 0.9.3+ discovery)

    const val HDLC_FLAG = 0x7E.toByte()
    const val HDLC_ESC = 0x7D.toByte()
    const val HDLC_ESC_MASK = 0x20

    fun packetFlags(headerType: Int, transportType: Int, destType: Int, packetType: Int): Byte =
        (((headerType and 0x01) shl 6) or
            ((transportType and 0x01) shl 4) or
            ((destType and 0x03) shl 2) or
            (packetType and 0x03)).toByte()

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex string length: ${clean.length}" }
        val len = clean.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            val hi = Character.digit(clean[i], 16)
            val lo = Character.digit(clean[i + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            data[i / 2] = ((hi shl 4) + lo).toByte()
            i += 2
        }
        return data
    }

    fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun hdlcEscape(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 16)
        for (b in data) {
            val ub = b.toInt() and 0xFF
            if (b == HDLC_ESC) {
                out.write(HDLC_ESC.toInt())
                out.write(HDLC_ESC.toInt() xor HDLC_ESC_MASK)
            } else if (b == HDLC_FLAG) {
                out.write(HDLC_ESC.toInt())
                out.write(HDLC_FLAG.toInt() xor HDLC_ESC_MASK)
            } else {
                out.write(ub)
            }
        }
        return out.toByteArray()
    }

    fun hdlcUnescape(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            val b = data[i]
            if (b == HDLC_ESC && i + 1 < data.size) {
                val next = data[i + 1]
                out.write(next.toInt() xor HDLC_ESC_MASK)
                i += 2
            } else {
                out.write(b.toInt() and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }

    /** Reticulum Packet.get_hash(): SHA-256(hashable_part). */
    fun packetHash(rawPacket: ByteArray): ByteArray {
        require(rawPacket.size >= 3) { "Packet too short for hash" }
        val flags = rawPacket[0].toInt() and 0xFF
        val headerType = (flags and 0x40) shr 6
        val bodyStart = if (headerType == RnsHeaderType.HEADER_2) 18 else 2
        require(rawPacket.size > bodyStart) { "Packet too short for headerType=$headerType" }
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update((flags and 0x0F).toByte())
        sha.update(rawPacket, bodyStart, rawPacket.size - bodyStart)
        return sha.digest()
    }

    /** Reticulum Packet.getTruncatedHash(): SHA-256(hashable_part)[0:16]. */
    fun packetTruncatedHash(rawPacket: ByteArray): ByteArray = packetHash(rawPacket).copyOf(16)

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray = ByteArray(0), length: Int = 64): ByteArray {
        val actualSalt = if (salt == null || salt.isEmpty()) ByteArray(32) else salt
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    /** Reticulum kompaktní Fernet: IV (16B) + AES-256-CBC(plaintext) + HMAC-SHA256 (32B). */
    class RnsFernet(key64: ByteArray) {
        private val signingKey = key64.copyOfRange(0, 32)
        private val encryptionKey = key64.copyOfRange(32, 64)

        fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryptionKey, "AES"), IvParameterSpec(iv))
            val ct = cipher.doFinal(plaintext)
            val signedPart = iv + ct
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(signingKey, "HmacSHA256"))
            val hmac = mac.doFinal(signedPart)
            return signedPart + hmac
        }

        fun decrypt(token: ByteArray): ByteArray? = runCatching {
            if (token.size < 48) return null
            val signedLen = token.size - 32
            // The HMAC is checked over the token in place: a token for another key costs no copy (audit 2026-12-22, 9).
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(signingKey, "HmacSHA256"))
            mac.update(token, 0, signedLen)
            val expectedHmac = mac.doFinal()
            if (!MessageDigest.isEqual(expectedHmac, token.copyOfRange(signedLen, token.size))) return null

            val iv = token.copyOfRange(0, 16)
            val ct = token.copyOfRange(16, signedLen)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encryptionKey, "AES"), IvParameterSpec(iv))
            cipher.doFinal(ct)
        }.getOrNull()
    }

    internal fun isAllZeroConstantTime(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) acc = acc or (b.toInt() and 0xFF)
        return acc == 0
    }

    /**
     * Zašifruje data pro cílovou identitu (Reticulum `Identity.encrypt`). [recipientX25519Pub] je buď statický klíč
     * identity, nebo veřejný ratchet z announce; salt zůstává hash identity, stejně jako v RNS.
     */
    fun encryptForIdentity(plaintext: ByteArray, recipientX25519Pub: ByteArray, recipientIdentityHash: ByteArray): ByteArray {
        val ephSeed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val ephPriv = X25519PrivateKeyParameters(ephSeed, 0)
        ephSeed.fill(0)
        val ephPub = ephPriv.generatePublicKey().encoded
        val recPub = X25519PublicKeyParameters(recipientX25519Pub, 0)
        val agreement = X25519Agreement().apply { init(ephPriv) }
        val shared = ByteArray(agreement.agreementSize)
        return try {
            agreement.calculateAgreement(recPub, shared, 0)
            if (isAllZeroConstantTime(shared)) {
                throw IllegalArgumentException("X25519 ECDH produced an all-zero shared secret")
            }
            val derived = hkdfSha256(shared, salt = recipientIdentityHash, length = 64)
            try {
                ephPub + RnsFernet(derived).encrypt(plaintext)
            } finally {
                derived.fill(0)
            }
        } finally {
            shared.fill(0)
        }
    }

    /**
     * Dešifruje data šifrovaná pro naši identitu (Reticulum `Identity.decrypt`). Nejdřív zkusí ratchety [ratchetPrivs]
     * (nejnovější první, jako RNS), pak statický klíč identity, pokud [enforceRatchets] není zapnuté.
     */
    fun decryptForIdentity(
        ciphertext: ByteArray,
        selfX25519Priv: X25519PrivateKeyParameters,
        selfIdentityHash: ByteArray,
        ratchetPrivs: List<X25519PrivateKeyParameters> = emptyList(),
        enforceRatchets: Boolean = false,
    ): ByteArray? {
        if (ciphertext.size < 32 + 48) return null
        // Audit 2026-12-22 (9, finding 19): every key of the ring is still tried, as reference RNS does
        // (`Identity.decrypt`), since a sender may encrypt to any ratchet it has not seen replaced yet. What was paid per
        // key and need not be is gone: the ephemeral key is parsed and the body copied once, not once per key.
        val ephPub = runCatching { X25519PublicKeyParameters(ciphertext, 0) }.getOrNull() ?: return null
        val body = ciphertext.copyOfRange(32, ciphertext.size)
        for (ratchet in ratchetPrivs) {
            decryptWithKey(ephPub, body, ratchet, selfIdentityHash)?.let { return it }
        }
        if (enforceRatchets) return null
        return decryptWithKey(ephPub, body, selfX25519Priv, selfIdentityHash)
    }

    private fun decryptWithKey(
        ephPub: X25519PublicKeyParameters,
        body: ByteArray,
        priv: X25519PrivateKeyParameters,
        identityHash: ByteArray,
    ): ByteArray? = runCatching {
        val agreement = X25519Agreement().apply { init(priv) }
        val shared = ByteArray(agreement.agreementSize)
        try {
            agreement.calculateAgreement(ephPub, shared, 0)
            if (isAllZeroConstantTime(shared)) return null
            val derived = hkdfSha256(shared, salt = identityHash, length = 64)
            try {
                RnsFernet(derived).decrypt(body)
            } finally {
                derived.fill(0)
            }
        } finally {
            shared.fill(0)
        }
    }.getOrNull()

    /** RNS 0.9.3+ Link signalling bytes (3B): (mtu & 0x1FFFFF) | (((mode << 5) & 0xE0) << 16). */
    fun encodeSignalling(mtu: Int = DEFAULT_LINK_MTU, mode: Int = RnsLinkMode.AES256_CBC): ByteArray {
        val value = (mtu and 0x1FFFFF) or (((mode shl 5) and 0xE0) shl 16)
        return byteArrayOf(
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )
    }

    fun decodeSignalling(bytes: ByteArray, offset: Int = 0): Pair<Int, Int> {
        val value = ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)
        val mtu = value and 0x1FFFFF
        val mode = (value ushr 21) and 0x07
        return mtu to mode
    }

    /**
     * Path request ve formátu RNS 1.6+: `dest16 | requestorId16 | tag16 | 0xC1 | 0x00 | stamp14`.
     * RNS 1.6.2 path requesty bez stampu zahazuje. [requestorId16] je ID žadatele (RNS dává transport identity
     * instance); bez něj se použije náhodné, aby path request neprozrazoval identitu aplikace.
     * Když stamp nejde spočítat v časovém limitu, pošle se starý nestampovaný formát (projde aspoň starší uzly).
     */
    fun buildPathRequestPacket(
        targetDest16: ByteArray,
        requestorId16: ByteArray? = null,
        stampCost: Double = RnsStamps.PR_VALUE,
    ): ByteArray {
        val destBytes = hexToBytes(PATH_REQUEST_DEST)
        val tag = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val requestor = requestorId16?.takeIf { it.size == 16 } ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
        val payload = RnsStamps.stampedPathRequestData(targetDest16, requestor, tag, stampCost)
            ?: (targetDest16 + requestor + tag)
        val flags = packetFlags(RnsHeaderType.HEADER_1, RnsTransportType.BROADCAST, RnsDestType.PLAIN, RnsPacketType.DATA)
        return byteArrayOf(flags, 0x00) + destBytes + byteArrayOf(RnsContext.NONE) + payload
    }
}

data class ParsedRnsAnnounce(
    val destinationHash: String,
    val identityHash: String,
    val publicKey64: ByteArray,
    val nameHash10: ByteArray,
    val ratchetPub32: ByteArray?,
    val appData: ByteArray,
    val verified: Boolean,
    /** 5B big-endian UNIX timestamp z randomHash[5..9] dle Reticulum Destination.announce (Audit M-7). */
    val announceTimestampSec: Long = 0L,
    /** RNS 1.6+ stamp z ext payloadu announce (null = announce stamp nenese). */
    val stamp: ByteArray? = null,
    val stampValue: Double? = null,
    /** Link cost ohlášený v ext payloadu (null = announce ho nenese). */
    val linkCost: Double? = null,
)

object RnsAnnounceParser {
    /**
     * Parsuje a ověří Ed25519 podpis RNS ANNOUNCE paketu (HEADER_1 i HEADER_2, s podporou RNS 0.9+ ratchet flagu).
     */
    fun parse(packet: ByteArray): ParsedRnsAnnounce? = runCatching {
        if (packet.size < 19) return null
        val flags = packet[0].toInt() and 0xFF
        val packetType = flags and 0x03
        if (packetType != RnsPacketType.ANNOUNCE) return null

        val headerType = (flags and 0x40) shr 6
        val contextFlag = (flags and 0x20) shr 5
        val destOffset = if (headerType == RnsHeaderType.HEADER_2) 18 else 2
        val payloadOffset = if (headerType == RnsHeaderType.HEADER_2) 35 else 19
        if (packet.size < payloadOffset + 64 + 10 + 10 + 64) return null

        val dest16 = packet.copyOfRange(destOffset, destOffset + 16)
        val payload = packet.copyOfRange(payloadOffset, packet.size)

        val pubKey64 = payload.copyOfRange(0, 64)
        val nameHash10 = payload.copyOfRange(64, 74)
        val randomHash10 = payload.copyOfRange(74, 84)
        val ratchetSize = if (contextFlag == 1) 32 else 0
        if (payload.size < 84 + ratchetSize + 64) return null

        val ratchetPub32 = if (ratchetSize > 0) payload.copyOfRange(84, 116) else null
        val sigOffset = 84 + ratchetSize
        val sig64 = payload.copyOfRange(sigOffset, sigOffset + 64)
        val appData = payload.copyOfRange(sigOffset + 64, payload.size)

        val sha = MessageDigest.getInstance("SHA-256")
        val identHash = sha.digest(pubKey64).copyOf(16)
        val expectedDest = sha.digest(nameHash10 + identHash).copyOf(16)
        if (!expectedDest.contentEquals(dest16)) return null

        val signedData = dest16 + pubKey64 + nameHash10 + randomHash10 + (ratchetPub32 ?: ByteArray(0)) + appData
        val edPub = Ed25519PublicKeyParameters(pubKey64, 32)
        val verifier = Ed25519Signer()
        verifier.init(false, edPub)
        verifier.update(signedData, 0, signedData.size)
        val verified = verifier.verifySignature(sig64)

        var announceTs = 0L
        for (i in 5 until 10) {
            announceTs = (announceTs shl 8) or (randomHash10[i].toLong() and 0xFFL)
        }

        // RNS 1.6+: ext payload se stampem a link cost je součástí podepsaných app-data; aplikaci ho odřízneme.
        val ext = if (verified) RnsStamps.parseAnnounceExt(appData, RnsStamps.announceMaterial(dest16, pubKey64, nameHash10)) else null

        ParsedRnsAnnounce(
            destinationHash = RnsCrypto.bytesToHex(dest16),
            identityHash = RnsCrypto.bytesToHex(identHash),
            publicKey64 = pubKey64,
            nameHash10 = nameHash10,
            ratchetPub32 = ratchetPub32,
            appData = ext?.appData ?: appData,
            verified = verified,
            announceTimestampSec = announceTs,
            stamp = ext?.stamp,
            stampValue = ext?.stampValue,
            linkCost = ext?.linkCost,
        )
    }.getOrNull()
}

/**
 * Stavová relace Reticulum Link (Initiator):
 * 1. Vytvoří LinkRequest + spočítá LinkId.
 * 2. Ověří LinkProof z cílového uzlu (vyžaduje známý Ed25519 klíč cíle) a odvodí RNS Fernet klíč.
 * 3. Odešle LinkRTT a přejde do stavu ACTIVE pro šifrované DATA / REQUEST pakety.
 */
/**
 * Efemérní klíče link requestu. Od RNS 1.6 musí X25519 klíč splnit „keystamp“ (link cost cíle),
 * jinak ho `Link.validate_request` na RNS 1.6.2+ odmítne. Generování může trvat, proto jde připravit předem
 * (mimo zámky) přes [prepare] a předat do [RnsLinkSession].
 */
class RnsLinkKeys private constructor(
    val ephXPriv: X25519PrivateKeyParameters,
    val ephEdPriv: Ed25519PrivateKeyParameters,
    /** Splňuje X25519 klíč požadovaný link cost? `false` jen při vypršení generování. */
    val stamped: Boolean,
) {
    companion object {
        private fun randomEd(): Ed25519PrivateKeyParameters = ByteArray(32).also { SecureRandom().nextBytes(it) }.let { seed ->
            try {
                Ed25519PrivateKeyParameters(seed, 0)
            } finally {
                seed.fill(0)
            }
        }

        private fun randomX(): X25519PrivateKeyParameters = ByteArray(32).also { SecureRandom().nextBytes(it) }.let { seed ->
            try {
                X25519PrivateKeyParameters(seed, 0)
            } finally {
                seed.fill(0)
            }
        }

        /**
         * Připraví klíče pro link na [destinationHash] s link cost [linkCost] (0 = bez keystampu).
         * Při vypršení [maxDurationMs] vrátí nestampovaný klíč ([stamped] = false).
         */
        fun prepare(
            destinationHash: String,
            linkCost: Double,
            maxDurationMs: Long = 30_000L,
            isCancelled: () -> Boolean = { false },
        ): RnsLinkKeys {
            val ed = randomEd()
            if (linkCost <= 0.0) return RnsLinkKeys(randomX(), ed, stamped = true)
            val x = RnsStamps.generateStampedX25519(
                dest16 = RnsCrypto.hexToBytes(destinationHash),
                ephEdPub32 = ed.generatePublicKey().encoded,
                cost = linkCost,
                maxDurationMs = maxDurationMs,
                isCancelled = isCancelled,
            )
            return if (x != null) RnsLinkKeys(x, ed, stamped = true) else RnsLinkKeys(randomX(), ed, stamped = false)
        }
    }
}

class RnsLinkSession private constructor(
    val destinationHash: String,
    val destinationPubKey64: ByteArray?,
    val offeredMtu: Int,
    private val linkKeys: RnsLinkKeys,
    /** Jen role příjemce: údaje z příchozího LINKREQUEST. `null` = my jsme iniciátor. */
    private val inbound: InboundRequest?,
) {
    /** Relace v roli iniciátora: odchozí link na [destinationHash]. */
    constructor(
        destinationHash: String,
        destinationPubKey64: ByteArray?,
        offeredMtu: Int = RnsCrypto.DEFAULT_LINK_MTU,
        /** Link cost cíle (RNS 1.6+ keystamp). Použije se jen bez [keys]. */
        linkCost: Double = 0.0,
        keys: RnsLinkKeys? = null,
    ) : this(
        destinationHash = destinationHash,
        destinationPubKey64 = destinationPubKey64,
        offeredMtu = offeredMtu,
        linkKeys = keys ?: RnsLinkKeys.prepare(destinationHash, linkCost),
        inbound = null,
    )

    enum class State { PENDING, ACTIVE, CLOSED }

    /** Údaje příchozího link requestu (role příjemce, `Link.validate_request`). */
    private class InboundRequest(
        val linkId: ByteArray,
        val peerXPub32: ByteArray,
        /** Efemérní Ed25519 klíč iniciátora: podepisuje jím důkazy doručení našich paketů. */
        val peerSigPub32: ByteArray,
        /** Ed25519 klíč identity naší destinace: podepisuje LRPROOF a naše důkazy doručení. */
        val identityEdPriv: Ed25519PrivateKeyParameters,
        val mtu: Int,
    )

    /** Přijatý link request: relace v roli příjemce a LRPROOF paket, který se má poslat zpět. */
    class Accepted(val session: RnsLinkSession, val proofPacket: ByteArray)

    companion object {
        const val KEEPALIVE_MAX_RTT_SEC = 1.75
        const val KEEPALIVE_MAX_SEC = 360.0
        const val KEEPALIVE_MIN_SEC = 5.0

        /** RTT, které o sobě tvrdí iniciátor v LRRTT, se bere nejvýš do této hodnoty (jinak by natáhl naše timeouty). */
        private const val MAX_PEER_RTT_SEC = 60.0
        private const val MS_PER_SEC = 1000.0

        /** Výchozí MTU linku bez signalizace (`RNS.Reticulum.MTU`). */
        private const val BASE_MTU = 500

        /** Data link requestu: 32B X25519 + 32B Ed25519 (`Link.ECPUBSIZE`), volitelně + 3B signalizace MTU a režimu. */
        private const val LR_KEYS_SIZE = 64
        private const val LR_KEY_SIZE = 32
        private const val LR_SIGNALLED_SIZE = LR_KEYS_SIZE + 3
        private const val PUB64_SIZE = 64
        private const val SIG_SIZE = 64
        private const val BYTE_MASK = 0xFF
        private const val PACKET_TYPE_MASK = 0x03
        private const val DEST_TYPE_SHIFT = 2
        private const val HEADER_TYPE_BIT = 0x40
        private const val HASHABLE_FLAGS_MASK = 0x0F
        private const val HEADER_1_DEST_OFFSET = 2
        private const val HEADER_2_DEST_OFFSET = 18
        private const val DEST_SIZE = 16

        /**
         * Role příjemce (`Link.validate_request` + `Link.prove`): z příchozího LINKREQUEST paketu [requestPacket]
         * na naši destinaci [ownDestinationHash] odvodí klíč linku a sestaví LRPROOF podepsaný klíčem identity
         * destinace [identityEdPriv]. Vrací `null`, když paket není platný link request na tuto destinaci.
         *
         * Link je po přijetí ve stavu PENDING; ACTIVE je až po LRRTT od iniciátora ([handleLinkRtt]).
         * Keystamp se nevynucuje: pulse4 ohlašuje link cost 0.
         */
        fun accept(
            requestPacket: ByteArray,
            ownDestinationHash: String,
            identityEdPriv: Ed25519PrivateKeyParameters,
            maxMtu: Int = RnsCrypto.DEFAULT_LINK_MTU,
        ): Accepted? = runCatching {
            val request = parseLinkRequest(requestPacket, ownDestinationHash, maxMtu)
            val session = request?.let {
                RnsLinkSession(
                    destinationHash = ownDestinationHash,
                    destinationPubKey64 = null,
                    offeredMtu = it.mtu,
                    linkKeys = RnsLinkKeys.prepare(ownDestinationHash, 0.0),
                    inbound = InboundRequest(it.linkId, it.peerXPub32, it.peerSigPub32, identityEdPriv, it.mtu),
                )
            }
            val proof = session?.takeIf { it.state != State.CLOSED }?.buildLinkProofPacket()
            if (session != null && proof != null) Accepted(session, proof) else null
        }.getOrNull()

        private class ParsedLinkRequest(
            val linkId: ByteArray,
            val peerXPub32: ByteArray,
            val peerSigPub32: ByteArray,
            val mtu: Int,
        )

        /** Rozebere LINKREQUEST (HEADER_1 i HEADER_2) na SINGLE destinaci [ownDestinationHash]; `null` = neplatný. */
        private fun parseLinkRequest(packet: ByteArray, ownDestinationHash: String, maxMtu: Int): ParsedLinkRequest? {
            val flags = (packet.firstOrNull()?.toInt() ?: 0) and BYTE_MASK
            val isHeader2 = (flags and HEADER_TYPE_BIT) != 0
            val destOffset = if (isHeader2) HEADER_2_DEST_OFFSET else HEADER_1_DEST_OFFSET
            val dataOffset = destOffset + DEST_SIZE + 1
            val data = if (packet.size > dataOffset) packet.copyOfRange(dataOffset, packet.size) else ByteArray(0)
            val dest16 = if (packet.size > dataOffset) packet.copyOfRange(destOffset, destOffset + DEST_SIZE) else ByteArray(0)
            val wellFormed = (flags and PACKET_TYPE_MASK) == RnsPacketType.LINKREQUEST &&
                ((flags shr DEST_TYPE_SHIFT) and PACKET_TYPE_MASK) == RnsDestType.SINGLE &&
                (data.size == LR_KEYS_SIZE || data.size == LR_SIGNALLED_SIZE) &&
                MessageDigest.isEqual(dest16, RnsCrypto.hexToBytes(ownDestinationHash))
            val mtu = if (wellFormed) signalledMtu(data, maxMtu) else null
            if (mtu == null) return null
            // Link ID = SHA-256(hashable část bez hops, transport ID a signalizace)[0:16] (Link.link_id_from_lr_packet).
            val hashable = byteArrayOf((flags and HASHABLE_FLAGS_MASK).toByte()) + dest16 +
                byteArrayOf(packet[destOffset + DEST_SIZE]) + data.copyOf(LR_KEYS_SIZE)
            return ParsedLinkRequest(
                linkId = MessageDigest.getInstance("SHA-256").digest(hashable).copyOf(DEST_SIZE),
                peerXPub32 = data.copyOfRange(0, LR_KEY_SIZE),
                peerSigPub32 = data.copyOfRange(LR_KEY_SIZE, LR_KEYS_SIZE),
                mtu = mtu,
            )
        }

        /**
         * MTU linku ze signalizace link requestu: bez signalizace (odřízl ji hop bez MTU discovery) nebo s nulou
         * výchozích 500, jinak hodnota sražená na [maxMtu]. `null` = nepodporovaný režim šifrování (jen AES-256-CBC).
         */
        private fun signalledMtu(data: ByteArray, maxMtu: Int): Int? {
            if (data.size != LR_SIGNALLED_SIZE) return BASE_MTU
            val (rawMtu, mode) = RnsCrypto.decodeSignalling(data, LR_KEYS_SIZE)
            return when {
                mode != RnsLinkMode.AES256_CBC -> null
                rawMtu <= 0 -> BASE_MTU
                else -> rawMtu.coerceIn(BASE_MTU, maxMtu.coerceAtLeast(BASE_MTU))
            }
        }
    }

    /** `true` = link jsme navázali my (iniciátor); `false` = přijatý link request na naši destinaci. */
    val isInitiator: Boolean get() = inbound == null

    @Volatile
    var state: State = State.PENDING
        private set
    @Volatile
    var negotiatedMtu: Int = 500
        private set
    val sdu: Int
        get() = (negotiatedMtu - 36).coerceAtLeast(464)
    val mdu: Int
        get() = (((negotiatedMtu - 1 - 19 - 48) / 16) * 16 - 1).coerceAtLeast(431)
    @Volatile
    var identified: Boolean = false
        private set
    @Volatile
    var rttSec: Double = 0.05
        private set
    val linkRttMs: Long
        get() = (rttSec * 1000.0).toLong().coerceAtLeast(0L)

    fun setRttSecForTest(rtt: Double) {
        rttSec = rtt
    }
    @Volatile
    var keepaliveIntervalMs: Long = 30_000L
        private set
    @Volatile
    var lastActivityMs: Long = System.currentTimeMillis()
        private set
    @Volatile
    var lastInboundMs: Long = System.currentTimeMillis()
        private set

    private val ephXPriv: X25519PrivateKeyParameters = linkKeys.ephXPriv
    private val ephXPub32 = ephXPriv.generatePublicKey().encoded
    private val ephEdPriv: Ed25519PrivateKeyParameters = linkKeys.ephEdPriv
    private val ephEdPub32 = ephEdPriv.generatePublicKey().encoded

    /** Splňuje link request keystamp cíle? */
    val keystamped: Boolean get() = linkKeys.stamped
    private val signalling3 = RnsCrypto.encodeSignalling(offeredMtu, mode = RnsLinkMode.AES256_CBC)
    private val createdAtMs = System.currentTimeMillis()
    @Volatile
    private var fernet: RnsCrypto.RnsFernet? = null
    // Audit M-6: per-link LRU replay cache přes HMAC tagy příchozích Fernet tokenů.
    private val replayCacheLock = Any()
    private val seenMacTags = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 1024
    }

    val linkIdBytes: ByteArray
    val linkIdHex: String

    init {
        if (inbound != null) {
            linkIdBytes = inbound.linkId.copyOf()
        } else {
            val dest16 = RnsCrypto.hexToBytes(destinationHash)
            // Reticulum LinkId = SHA-256(hashable_part_without_hops_and_signalling)[0:16]
            val hashableFlags = byteArrayOf(RnsPacketType.LINKREQUEST.toByte())
            val hashable = hashableFlags + dest16 + byteArrayOf(RnsContext.NONE) + ephXPub32 + ephEdPub32
            linkIdBytes = MessageDigest.getInstance("SHA-256").digest(hashable).copyOf(16)
        }
        linkIdHex = RnsCrypto.bytesToHex(linkIdBytes)
        if (inbound != null) {
            // Příjemce zná oba efemérní klíče hned (Link.handshake); bez platného klíče link nevznikne.
            if (deriveLinkKey(inbound.peerXPub32)) negotiatedMtu = inbound.mtu else state = State.CLOSED
        }
    }

    /** X25519 výměna s [peerXPub32] + HKDF (salt = link ID) → Fernet klíč linku. `false` při neplatném klíči. */
    private fun deriveLinkKey(peerXPub32: ByteArray): Boolean {
        val agreement = X25519Agreement().apply { init(ephXPriv) }
        val shared = ByteArray(agreement.agreementSize)
        try {
            agreement.calculateAgreement(X25519PublicKeyParameters(peerXPub32, 0), shared, 0)
            if (RnsCrypto.isAllZeroConstantTime(shared)) return false
            val derived = RnsCrypto.hkdfSha256(shared, salt = linkIdBytes, length = 64)
            try {
                fernet = RnsCrypto.RnsFernet(derived)
            } finally {
                derived.fill(0)
            }
        } finally {
            shared.fill(0)
        }
        return true
    }

    private fun updateKeepaliveFromRtt() {
        keepaliveIntervalMs = (rttSec * (KEEPALIVE_MAX_SEC / KEEPALIVE_MAX_RTT_SEC))
            .coerceIn(KEEPALIVE_MIN_SEC, KEEPALIVE_MAX_SEC)
            .toLong() * 1000L
    }

    /** Podpis Ed25519 klíčem [key] nad [data]. */
    private fun sign(key: Ed25519PrivateKeyParameters, data: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, key)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    /** Role příjemce: LRPROOF = podpis(link_id + náš X25519 + Ed25519 identity + signalizace) + náš X25519 + signalizace. */
    private fun buildLinkProofPacket(): ByteArray? {
        val req = inbound?.takeIf { fernet != null } ?: return null
        val signalling = RnsCrypto.encodeSignalling(negotiatedMtu, mode = RnsLinkMode.AES256_CBC)
        val identityEdPub32 = req.identityEdPriv.generatePublicKey().encoded
        val sig64 = sign(req.identityEdPriv, linkIdBytes + ephXPub32 + identityEdPub32 + signalling)
        val flags = RnsCrypto.packetFlags(
            RnsHeaderType.HEADER_1,
            RnsTransportType.BROADCAST,
            RnsDestType.LINK,
            RnsPacketType.PROOF,
        )
        return byteArrayOf(flags, 0x00) + linkIdBytes + byteArrayOf(RnsContext.LRPROOF) + sig64 + ephXPub32 + signalling
    }

    /**
     * Role příjemce: LRRTT od iniciátora dokončí handshake (`Link.rtt_packet`) a link přejde do ACTIVE.
     * RTT = větší z naměřeného a hlášeného (hlášené omezeno, ať cizí strana nenatáhne naše timeouty).
     */
    fun handleLinkRtt(ciphertext: ByteArray): Boolean {
        val plain = if (inbound != null && state == State.PENDING) {
            decryptLinkPayload(ciphertext, enforceReplayProtection = true)
        } else {
            null
        }
        val peerRtt = plain?.let { runCatching { MsgPack.decode(it).first }.getOrNull() as? Number }?.toDouble()
        if (peerRtt == null || peerRtt.isNaN() || peerRtt < 0.0) return false
        val measured = (System.currentTimeMillis() - createdAtMs).coerceAtLeast(1L) / MS_PER_SEC
        rttSec = maxOf(measured, minOf(peerRtt, MAX_PEER_RTT_SEC))
        updateKeepaliveFromRtt()
        state = State.ACTIVE
        return true
    }

    /**
     * Role příjemce: ověří LINKIDENTIFY (`veřejný klíč 64B + podpis(link_id + klíč)`, Link.py `identify`)
     * a vrátí 64B veřejný klíč identity, kterou se iniciátor prokázal; jinak `null`.
     */
    fun verifyLinkIdentify(ciphertext: ByteArray): ByteArray? {
        val plain = if (inbound != null && state == State.ACTIVE) {
            decryptLinkPayload(ciphertext, enforceReplayProtection = true)
        } else {
            null
        }
        if (plain == null || plain.size != PUB64_SIZE + SIG_SIZE) return null
        val pub64 = plain.copyOfRange(0, PUB64_SIZE)
        val signed = linkIdBytes + pub64
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(pub64, LR_KEY_SIZE))
        verifier.update(signed, 0, signed.size)
        return pub64.takeIf { verifier.verifySignature(plain.copyOfRange(PUB64_SIZE, plain.size)) }
    }

    /**
     * Explicitní důkaz doručení přijatého link paketu (`Link.prove_packet`): hash paketu + podpis klíčem naší
     * strany linku (příjemce = klíč identity destinace, iniciátor = efemérní klíč z link requestu).
     */
    fun buildPacketProof(packetHash32: ByteArray): ByteArray? {
        if (state != State.ACTIVE || packetHash32.size != LR_KEY_SIZE) return null
        val sig64 = sign(inbound?.identityEdPriv ?: ephEdPriv, packetHash32)
        return buildUnencryptedLinkPacket(RnsPacketType.PROOF, RnsContext.NONE, packetHash32 + sig64)
    }

    fun buildLinkRequestPacket(transportId16: ByteArray? = null): ByteArray {
        val dest16 = RnsCrypto.hexToBytes(destinationHash)
        val payload = ephXPub32 + ephEdPub32 + signalling3
        return if (transportId16 != null) {
            val flags = RnsCrypto.packetFlags(
                RnsHeaderType.HEADER_2,
                RnsTransportType.TRANSPORT,
                RnsDestType.SINGLE,
                RnsPacketType.LINKREQUEST,
            )
            byteArrayOf(flags, 0x00) + transportId16 + dest16 + byteArrayOf(RnsContext.NONE) + payload
        } else {
            val flags = RnsCrypto.packetFlags(
                RnsHeaderType.HEADER_1,
                RnsTransportType.BROADCAST,
                RnsDestType.SINGLE,
                RnsPacketType.LINKREQUEST,
            )
            byteArrayOf(flags, 0x00) + dest16 + byteArrayOf(RnsContext.NONE) + payload
        }
    }

    /** Zpracuje příchozí LRPROOF (context = 0xFF) a vrátí paket LRRTT pro dokončení handshake. */
    fun handleLinkProof(proofPayload: ByteArray): ByteArray? {
        if (inbound != null || state != State.PENDING) return null
        if (proofPayload.size < 64 + 32) return null
        val pub64 = destinationPubKey64 ?: return null
        if (pub64.size < 64) return null

        val sig64 = proofPayload.copyOfRange(0, 64)
        val peerXPub32 = proofPayload.copyOfRange(64, 96)
        val peerSigBytes = if (proofPayload.size >= 99) proofPayload.copyOfRange(96, 99) else null
        // Audit M-5: ověřit Ed25519 podpis a cipher mode PŘED jakoukoli mutací stavu linku.
        val candidateMtu = if (peerSigBytes != null) {
            val (rawMtu, mode) = RnsCrypto.decodeSignalling(peerSigBytes)
            if (mode != RnsLinkMode.AES256_CBC) return null
            rawMtu.coerceIn(500, offeredMtu.coerceAtLeast(500))
        } else {
            500
        }

        // Ověříme Ed25519 podpis nad linkId + peerXPub + peerEdPub + signalling
        val peerEdPub32 = pub64.copyOfRange(32, 64)
        val signed = linkIdBytes + peerXPub32 + peerEdPub32 + (peerSigBytes ?: ByteArray(0))
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(peerEdPub32, 0))
        verifier.update(signed, 0, signed.size)
        if (!verifier.verifySignature(sig64)) return null

        if (!deriveLinkKey(peerXPub32)) return null
        negotiatedMtu = candidateMtu
        state = State.ACTIVE
        val now = System.currentTimeMillis()
        lastActivityMs = now
        lastInboundMs = now

        rttSec = ((lastActivityMs - createdAtMs).coerceAtLeast(1L)) / 1000.0
        updateKeepaliveFromRtt()
        val rttPayload = MsgPack.encode(rttSec)
        return buildEncryptedLinkPacket(context = RnsContext.LRRTT, plaintext = rttPayload)
    }

    fun buildEncryptedLinkPacket(context: Byte, plaintext: ByteArray): ByteArray? {
        val f = fernet ?: return null
        val ct = f.encrypt(plaintext)
        val flags = RnsCrypto.packetFlags(
            RnsHeaderType.HEADER_1,
            RnsTransportType.BROADCAST,
            RnsDestType.LINK,
            RnsPacketType.DATA,
        )
        val pkt = byteArrayOf(flags, 0x00) + linkIdBytes + byteArrayOf(context) + ct
        if (pkt.size > negotiatedMtu) {
            return null
        }
        lastActivityMs = System.currentTimeMillis()
        return pkt
    }

    /** Reticulum KEEPALIVE (0xFA) se na linku posílá nešifrovaný (Packet.py:209). */
    fun buildKeepalivePacket(): ByteArray? {
        if (state != State.ACTIVE) return null
        val flags = RnsCrypto.packetFlags(
            RnsHeaderType.HEADER_1,
            RnsTransportType.BROADCAST,
            RnsDestType.LINK,
            RnsPacketType.DATA,
        )
        lastActivityMs = System.currentTimeMillis()
        return byteArrayOf(flags, 0x00) + linkIdBytes + byteArrayOf(RnsContext.KEEPALIVE, 0xFF.toByte())
    }

    fun buildKeepaliveResponsePacket(): ByteArray? {
        if (state != State.ACTIVE) return null
        val flags = RnsCrypto.packetFlags(
            RnsHeaderType.HEADER_1,
            RnsTransportType.BROADCAST,
            RnsDestType.LINK,
            RnsPacketType.DATA,
        )
        lastActivityMs = System.currentTimeMillis()
        return byteArrayOf(flags, 0x00) + linkIdBytes + byteArrayOf(RnsContext.KEEPALIVE, 0xFE.toByte())
    }

    fun buildLinkClosePacket(): ByteArray? {
        if (state != State.ACTIVE) return null
        return buildEncryptedLinkPacket(context = RnsContext.LINKCLOSE, plaintext = linkIdBytes)
    }

    fun verifyAndHandleLinkClose(ciphertext: ByteArray): Boolean {
        val decrypted = decryptLinkPayload(ciphertext, enforceReplayProtection = true) ?: return false
        if (!decrypted.contentEquals(linkIdBytes)) return false
        close()
        return true
    }

    fun verifyPacketProof(proofPayload: ByteArray, expectedPacketHash32: ByteArray): Boolean {
        if (proofPayload.size < 32 + 64) return false
        // Důkaz podepisuje protistrana linku: cíl klíčem své identity, iniciátor efemérním klíčem z link requestu.
        val peerEdPub32 = inbound?.peerSigPub32
            ?: destinationPubKey64?.takeIf { it.size >= 64 }?.copyOfRange(32, 64)
            ?: return false
        val packetHash32 = proofPayload.copyOfRange(0, 32)
        if (!MessageDigest.isEqual(packetHash32, expectedPacketHash32)) return false
        val sig64 = proofPayload.copyOfRange(32, 96)
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(peerEdPub32, 0))
        verifier.update(packetHash32, 0, packetHash32.size)
        val ok = verifier.verifySignature(sig64)
        if (ok) touchInbound()
        return ok
    }

    fun encryptLinkPayload(plaintext: ByteArray): ByteArray? = fernet?.encrypt(plaintext)?.also {
        lastActivityMs = System.currentTimeMillis()
    }

    fun buildUnencryptedLinkPacket(packetType: Int, context: Byte, payload: ByteArray): ByteArray? {
        if (state != State.ACTIVE) return null
        val flags = RnsCrypto.packetFlags(
            RnsHeaderType.HEADER_1,
            RnsTransportType.BROADCAST,
            RnsDestType.LINK,
            packetType,
        )
        val pkt = byteArrayOf(flags, 0x00) + linkIdBytes + byteArrayOf(context) + payload
        if (pkt.size > negotiatedMtu) {
            return null
        }
        lastActivityMs = System.currentTimeMillis()
        return pkt
    }

    fun decryptLinkPayload(ciphertext: ByteArray, enforceReplayProtection: Boolean = false): ByteArray? {
        val f = fernet ?: return null
        if (ciphertext.size < 48) return null
        val macTagHex = if (enforceReplayProtection) {
            RnsCrypto.bytesToHex(ciphertext.copyOfRange(ciphertext.size - 32, ciphertext.size))
        } else null
        if (macTagHex != null) {
            synchronized(replayCacheLock) {
                if (seenMacTags.containsKey(macTagHex)) return null
            }
        }
        val plain = f.decrypt(ciphertext) ?: return null
        if (macTagHex != null) {
            synchronized(replayCacheLock) {
                if (seenMacTags.put(macTagHex, true) != null) return null
            }
        }
        touchInbound()
        return plain
    }

    fun touchInbound() {
        val now = System.currentTimeMillis()
        lastActivityMs = now
        lastInboundMs = now
    }

    fun buildIdentifyPacket(pubKey64: ByteArray, edPriv: Ed25519PrivateKeyParameters): ByteArray? {
        if (inbound != null || state != State.ACTIVE || pubKey64.size != 64) return null
        val sig64 = sign(edPriv, linkIdBytes + pubKey64)
        val pkt = buildEncryptedLinkPacket(context = RnsContext.LINKIDENTIFY, plaintext = pubKey64 + sig64) ?: return null
        identified = true
        return pkt
    }

    fun buildRequestPacket(path: String, data: Any?): Pair<ByteArray, ByteArray>? {
        val pathHash = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8)).copyOf(16)
        val reqTime = System.currentTimeMillis() / 1000.0
        val packed = MsgPack.encode(listOf(reqTime, pathHash, data))
        val pkt = buildEncryptedLinkPacket(context = RnsContext.REQUEST, plaintext = packed) ?: return null
        val reqId = RnsCrypto.packetTruncatedHash(pkt)
        return reqId to pkt
    }

    fun close() {
        state = State.CLOSED
    }
}
