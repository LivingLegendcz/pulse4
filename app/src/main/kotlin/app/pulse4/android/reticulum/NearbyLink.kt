package app.pulse4.android.reticulum

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Obousměrný proud bajtů mezi dvěma telefony (Bluetooth L2CAP); [close] musí odblokovat rozečtené čtení i zápis. */
class NearbyChannel(val input: InputStream, val output: OutputStream, private val onClose: () -> Unit) : Closeable {
    private val closed = AtomicBoolean(false)
    override fun close() {
        if (closed.compareAndSet(false, true)) runCatchingCancellable { onClose() }
    }
}

/** Druhý telefon si právě vyměňuje data s někým jiným; zkusit za chvíli, nejde o poruchu. */
class NearbyBusyException : IOException("peer is busy")

/** Výsledek vzájemného ověření dvou telefonů. */
sealed interface NearbyHandshake {
    /** [peerToken] je náhodné číslo relace protistrany (z jejího ohlášení), aby se s ní nespojovalo podruhé. */
    data class Verified(val link: NearbyLink, val peerToken: String) : NearbyHandshake

    /** Druhý telefon není náš kontakt (nebo my jeho): nic se nepředává a nikdo se nedozví, kdo ten druhý je. */
    data object NotContact : NearbyHandshake
}

/**
 * Spojení s jedním ověřeným kontaktem při předání přes Bluetooth.
 *
 * Bluetooth spojení je bez systémového párování, a tedy samo o sobě nedůvěryhodné. Proto:
 *  - obě strany nejdřív prokážou znalost párového klíče ([LanPeerAuth], stejný jako na místní Wi-Fi); cizí telefon
 *    dostane jen náhodně vypadající tagy a skončí;
 *  - obsah nesou výhradně obálky E2EE jako u všech ostatních cest, podepsané autorem a šifrované příjemci;
 *  - převzetí každé obálky potvrzuje příjemce tagem nad jejím obsahem.
 *
 * Formát: rámce `typ (1 B) | délka (4 B) | obsah`. Čtení, zápis a odesílání běží odděleně, takže obě strany mohou
 * naráz posílat velké zprávy a neuváznou.
 */
class NearbyLink private constructor(
    val peerHash: String,
    private val pairKey: ByteArray,
    private val channel: NearbyChannel,
    private val input: DataInputStream,
    private val output: DataOutputStream,
) : Closeable {
    private class Frame(val type: Int, val payload: ByteArray)

    private val open = AtomicBoolean(true)
    private val started = AtomicBoolean(false)
    private val outgoing = LinkedBlockingQueue<Frame>(MAX_QUEUED_FRAMES)
    private val nextSeq = AtomicInteger()
    private val awaiting = ConcurrentHashMap<Int, CompletableFuture<String?>>()
    private val sendLock = Any()

    val isOpen: Boolean get() = open.get()

    /** Protistrana ohlásila, že už nemá co poslat. */
    @Volatile
    var remoteDone: Boolean = false
        private set

    /** Kdy naposledy po spojení přišel nebo odešel obsah. */
    @Volatile
    var lastDataMs: Long = System.currentTimeMillis()
        private set

    /** Spustí příjem; [onEnvelope] vrací `true`, když obálku ověřil a převzal. Volá se na čtecím vlákně. */
    fun start(onEnvelope: (ByteArray) -> Boolean) {
        if (!started.compareAndSet(false, true)) return
        thread(name = "pulse4-nearby-read", isDaemon = true) { guarded { readLoop(onEnvelope) } }
        thread(name = "pulse4-nearby-write", isDaemon = true) { guarded { writeLoop() } }
    }

    /** Pošle obálku a počká na potvrzení převzetí. `false` = nepředáno, volající zkusí jinou cestu. */
    fun send(envelope: ByteArray, timeoutMs: Long = SEND_TIMEOUT_MS): Boolean {
        if (!isOpen || envelope.size > MAX_ENVELOPE_BYTES) return false
        val seq = nextSeq.incrementAndGet()
        val reply = CompletableFuture<String?>()
        synchronized(sendLock) {
            awaiting[seq] = reply
            try {
                if (!isOpen || !outgoing.offer(Frame(TYPE_DATA, seq.toBytes() + envelope))) return false
                val tag = runCatchingCancellable { reply.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrElse {
                    // Bez odpovědi se neví, v jakém stavu protistrana je; spojení ukončit, zpráva zůstává ve frontě.
                    close()
                    null
                }
                return LanPeerAuth.tagsEqual(LanPeerAuth.ackTag(pairKey, envelope), tag)
            } finally {
                awaiting.remove(seq)
            }
        }
    }

    /** Ohlásí, že z naší strany je vše odesláno ([done]), nebo že se ještě něco připravuje (`false`). */
    fun announceDone(done: Boolean) {
        if (isOpen) outgoing.offer(Frame(TYPE_DONE, byteArrayOf(if (done) 1 else 0)))
    }

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        channel.close()
        awaiting.values.forEach { it.complete(null) }
        outgoing.clear()
        outgoing.offer(Frame(TYPE_STOP, ByteArray(0)))
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            // Konec spojení (protistrana skončila nebo odešla z dosahu) je běžný stav.
            PLog.d(TAG) { "Spojení skončilo: ${e.javaClass.simpleName}" }
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            PLog.w(TAG, e) { "Chyba spojení přes Bluetooth" }
        } finally {
            close()
        }
    }

    private fun readLoop(onEnvelope: (ByteArray) -> Boolean) {
        while (isOpen) {
            val frame = readFrame(input, MAX_ENVELOPE_BYTES + SEQ_BYTES)
            when (frame.first) {
                TYPE_DATA -> {
                    if (frame.second.size <= SEQ_BYTES) throw IOException("short data frame")
                    lastDataMs = System.currentTimeMillis()
                    val body = frame.second.copyOfRange(SEQ_BYTES, frame.second.size)
                    val accepted = runCatchingCancellable { onEnvelope(body) }.getOrDefault(false)
                    val tag = if (accepted) LanPeerAuth.ackTag(pairKey, body) else ""
                    val answer = frame.second.copyOf(SEQ_BYTES) + tag.toByteArray(Charsets.US_ASCII)
                    if (!outgoing.offer(Frame(TYPE_RESULT, answer))) throw IOException("peer floods the link")
                }
                TYPE_RESULT -> {
                    if (frame.second.size < SEQ_BYTES) throw IOException("short result frame")
                    lastDataMs = System.currentTimeMillis()
                    val tag = String(frame.second, SEQ_BYTES, frame.second.size - SEQ_BYTES, Charsets.US_ASCII)
                    awaiting[frame.second.toInt()]?.complete(tag)
                }
                TYPE_DONE -> remoteDone = frame.second.firstOrNull() == 1.toByte()
                // Neznámý typ z novější verze přeskočit, ať jde protokol rozšiřovat.
                else -> Unit
            }
        }
    }

    private fun writeLoop() {
        while (isOpen) {
            val frame = outgoing.take()
            if (frame.type == TYPE_STOP) return
            writeFrame(output, frame.type, frame.payload)
        }
    }

    companion object {
        private const val TAG = "NearbyLink"
        const val TOKEN_BYTES = 6
        internal const val MAX_ENVELOPE_BYTES = ReticulumBridge.MAX_LOCAL_EVENT_BYTES
        private const val SEQ_BYTES = 4
        private const val MAX_QUEUED_FRAMES = 64

        /** Největší zpráva (256 kB) musí projít i pomalým spojením (kolem 10 kB/s). */
        private const val SEND_TIMEOUT_MS = 45_000L

        private const val TYPE_STOP = 0
        private const val TYPE_HELLO = 1
        private const val TYPE_TAGS = 2
        private const val TYPE_PROOF = 3
        private const val TYPE_READY = 4
        private const val TYPE_DATA = 5
        private const val TYPE_RESULT = 6
        private const val TYPE_DONE = 7
        private const val TYPE_BUSY = 8

        private val MAGIC = "P4BT".toByteArray(Charsets.US_ASCII)
        private const val PROTOCOL_VERSION = 1
        private const val NONCE_BYTES = 16
        private val HELLO_BYTES = MAGIC.size + 1 + NONCE_BYTES + TOKEN_BYTES
        private const val MAX_HANDSHAKE_FRAME = 8 * 1024
        private const val TAG_GROUP = 8
        private const val ROLE_ACCEPTING = "accepting"
        private const val ROLE_CONNECTING = "connecting"

        private val random = SecureRandom()

        fun newToken(): String = RnsCrypto.bytesToHex(ByteArray(TOKEN_BYTES).also(random::nextBytes))

        /**
         * Vzájemné ověření. [connecting] = my jsme se připojili. Časový limit hlídá volající zavřením [channel].
         * Připojující se strana se prokáže až poté, co v odpovědi pozná kontakt; příjemce tak cizímu telefonu
         * neprozradí nic a sám se dozví, kdo volá, jen když ho zná.
         */
        fun handshake(channel: NearbyChannel, connecting: Boolean, ownToken: String, contacts: List<Pair<String, ByteArray>>): NearbyHandshake {
            val input = DataInputStream(channel.input.buffered())
            val output = DataOutputStream(channel.output.buffered())
            val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
            val ownHello = MAGIC + PROTOCOL_VERSION.toByte() + nonce + RnsCrypto.hexToBytes(ownToken)
            require(ownHello.size == HELLO_BYTES) { "Invalid session token" }

            fun verified(peer: Pair<String, ByteArray>, peerHello: ByteArray) = NearbyHandshake.Verified(
                NearbyLink(peer.first, peer.second, channel, input, output),
                RnsCrypto.bytesToHex(peerHello.copyOfRange(HELLO_BYTES - TOKEN_BYTES, HELLO_BYTES)),
            )

            if (connecting) {
                writeFrame(output, TYPE_HELLO, ownHello)
                val peerHello = readHello(input)
                val transcript = ownHello + peerHello
                val offered = LanPeerAuth.parseTags(expect(input, TYPE_TAGS).toString(Charsets.US_ASCII))
                val peer = contacts.firstOrNull { (_, key) ->
                    val expected = LanPeerAuth.nearbyTag(key, ROLE_ACCEPTING, transcript)
                    offered.any { LanPeerAuth.tagsEqual(expected, it) }
                }
                val proof = peer?.let { LanPeerAuth.nearbyTag(it.second, ROLE_CONNECTING, transcript) } ?: LanPeerAuth.decoyTag()
                writeFrame(output, TYPE_PROOF, proof.toByteArray(Charsets.US_ASCII))
                if (peer == null) return NearbyHandshake.NotContact
                expect(input, TYPE_READY)
                return verified(peer, peerHello)
            }

            val peerHello = readHello(input)
            writeFrame(output, TYPE_HELLO, ownHello)
            val transcript = peerHello + ownHello
            writeFrame(output, TYPE_TAGS, offeredTags(contacts, transcript).joinToString("\n").toByteArray(Charsets.US_ASCII))
            val proof = expect(input, TYPE_PROOF).toString(Charsets.US_ASCII)
            val peer = contacts.firstOrNull { (_, key) ->
                LanPeerAuth.tagsEqual(LanPeerAuth.nearbyTag(key, ROLE_CONNECTING, transcript), proof)
            } ?: return NearbyHandshake.NotContact
            writeFrame(output, TYPE_READY, ByteArray(0))
            return verified(peer, peerHello)
        }

        /** Odpověď volajícímu, když už probíhá jiné předání. Spojení pak zavře volající. */
        fun refuseBusy(channel: NearbyChannel) = writeFrame(DataOutputStream(channel.output.buffered()), TYPE_BUSY, ByteArray(0))

        /** Tagy pro kontakty doplněné náhodnou výplní na násobek osmi a zamíchané. */
        private fun offeredTags(contacts: List<Pair<String, ByteArray>>, transcript: ByteArray): List<String> {
            val real = contacts.shuffled(random).take(LanPeerAuth.MAX_TAGS).map { (_, key) -> LanPeerAuth.nearbyTag(key, ROLE_ACCEPTING, transcript) }
            val total = ((real.size + TAG_GROUP - 1) / TAG_GROUP).coerceAtLeast(1) * TAG_GROUP
            return (real + List(total - real.size) { LanPeerAuth.decoyTag() }).shuffled(random)
        }

        private fun readHello(input: DataInputStream): ByteArray {
            val hello = expect(input, TYPE_HELLO)
            if (hello.size != HELLO_BYTES || !hello.copyOf(MAGIC.size).contentEquals(MAGIC) || hello[MAGIC.size].toInt() != PROTOCOL_VERSION) {
                throw IOException("unsupported nearby protocol")
            }
            return hello
        }

        private fun expect(input: DataInputStream, type: Int): ByteArray {
            val (actual, payload) = readFrame(input, MAX_HANDSHAKE_FRAME)
            if (actual == TYPE_BUSY) throw NearbyBusyException()
            if (actual != type) throw IOException("unexpected frame $actual")
            return payload
        }

        private fun readFrame(input: DataInputStream, maxBytes: Int): Pair<Int, ByteArray> {
            val type = input.readUnsignedByte()
            val length = input.readInt()
            if (length < 0 || length > maxBytes) throw IOException("frame of $length bytes")
            return type to ByteArray(length).also(input::readFully)
        }

        private fun writeFrame(output: DataOutputStream, type: Int, payload: ByteArray) {
            output.writeByte(type)
            output.writeInt(payload.size)
            output.write(payload)
            output.flush()
        }

        private fun Int.toBytes(): ByteArray = java.nio.ByteBuffer.allocate(SEQ_BYTES).putInt(this).array()
        private fun ByteArray.toInt(): Int = java.nio.ByteBuffer.wrap(this).int
    }
}
