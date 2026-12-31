package app.pulse4.android.reticulum

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-process stand-in for a Reticulum transport node with a TCP server interface. It does what `RNS.Transport`
 * does for two clients of the same node: re-broadcasts announces as HEADER_2 with its transport id, answers path
 * requests from its announce cache, routes link requests and link packets through a link table, forwards routed
 * non-link packets, and silently drops every frame above the interface limit (`TCPInterface.check_frame_len`).
 */
internal class FakeTransportNode(
    listenPort: Int = 0,
    /** Frames above this size are dropped without any signal to the sender (HW_MTU of the interface). */
    @Volatile var maxFrameBytes: Int = 16_384,
) : AutoCloseable {

    class Frame(val packetType: Int, val destType: Int, val context: Byte, val size: Int, val destHex: String, val header2: Boolean)

    private class Client(val socket: Socket) {
        fun write(packet: ByteArray) {
            val framed = byteArrayOf(RnsCrypto.HDLC_FLAG) + RnsCrypto.hdlcEscape(packet) + byteArrayOf(RnsCrypto.HDLC_FLAG)
            runCatching {
                synchronized(socket) {
                    socket.getOutputStream().write(framed)
                    socket.getOutputStream().flush()
                }
            }
        }
    }

    val transportId = ByteArray(16) { (0xA0 + it).toByte() }

    /** The next hop has no link-MTU discovery (UDP, I2P, LoRa): the node strips the signalling of link requests. */
    @Volatile var stripLinkSignalling = false

    /** Link requests for these destinations vanish, as if the app there did not implement the responder side. */
    @Volatile var ignoreLinkRequestsTo: Set<String> = emptySet()

    /** Keep the path of a client that disconnected (a node keeps paths for days). */
    @Volatile var keepPathsOfGoneClients = false

    /** Every frame a client sent, in arrival order (including the dropped ones). */
    val received = CopyOnWriteArrayList<Frame>()
    val droppedOversize = CopyOnWriteArrayList<Frame>()

    private val server = ServerSocket(listenPort, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort
    private val clients = CopyOnWriteArrayList<Client>()
    private val announces = ConcurrentHashMap<String, Pair<Client, ByteArray>>()
    private val links = ConcurrentHashMap<String, Pair<Client, Client>>()

    init {
        Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                val client = Client(socket)
                clients += client
                // close() may have gone through the list just before this client got into it.
                if (server.isClosed) runCatching { socket.close() }
                Thread { readLoop(client) }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
    }

    val clientCount: Int get() = clients.size

    fun knowsPathTo(destHex: String): Boolean = announces.containsKey(destHex.lowercase())

    fun count(packetType: Int, destType: Int? = null): Int =
        received.count { it.packetType == packetType && (destType == null || it.destType == destType) }

    private fun readLoop(client: Client) {
        val frame = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        try {
            val input = client.socket.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    if (buf[i] == RnsCrypto.HDLC_FLAG) {
                        if (frame.size() > 0) runCatching { onPacket(client, RnsCrypto.hdlcUnescape(frame.toByteArray())) }
                        frame.reset()
                    } else {
                        frame.write(buf[i].toInt())
                    }
                }
            }
        } catch (_: Exception) {
        }
        clients -= client
        if (!keepPathsOfGoneClients) announces.entries.removeIf { it.value.first === client }
        links.entries.removeIf { it.value.first === client || it.value.second === client }
    }

    private fun onPacket(from: Client, p: ByteArray) {
        if (p.size < 19) return
        val flags = p[0].toInt() and 0xFF
        val header2 = flags and 0x40 != 0
        val packetType = flags and 0x03
        val destType = (flags shr 2) and 0x03
        val destOffset = if (header2) 18 else 2
        if (p.size < destOffset + 17) return
        val dest16 = p.copyOfRange(destOffset, destOffset + 16)
        val destHex = RnsCrypto.bytesToHex(dest16)
        val context = p[destOffset + 16]
        val data = p.copyOfRange(destOffset + 17, p.size)
        val frame = Frame(packetType, destType, context, p.size, destHex, header2)
        received += frame
        if (p.size > maxFrameBytes) {
            droppedOversize += frame
            return
        }
        val hops = ((p[1].toInt() and 0xFF) + 1).toByte()
        val forMe = header2 && p.copyOfRange(2, 18).contentEquals(transportId)
        // What the next hop receives: HEADER_1, hop count raised, same destination, context and data.
        fun lastHop(body: ByteArray = data): ByteArray = byteArrayOf((flags and 0x2F).toByte(), hops) + dest16 + byteArrayOf(context) + body
        when {
            packetType == RnsPacketType.ANNOUNCE -> {
                announces[destHex] = from to p
                clients.filter { it !== from }.forEach { it.write(rebroadcast(p, RnsContext.NONE)) }
            }
            destType == RnsDestType.PLAIN && destHex == RnsCrypto.PATH_REQUEST_DEST && data.size >= 16 -> {
                val wanted = RnsCrypto.bytesToHex(data.copyOfRange(0, 16))
                announces[wanted]?.let { (_, announce) -> from.write(rebroadcast(announce, RnsContext.PATH_RESPONSE)) }
            }
            packetType == RnsPacketType.LINKREQUEST -> {
                val target = announces[destHex]?.first
                if (!forMe || target == null || destHex in ignoreLinkRequestsTo) return
                val hashable = byteArrayOf((flags and 0x0F).toByte()) + dest16 + byteArrayOf(context) + data.copyOf(64)
                val linkId = RnsCrypto.bytesToHex(MessageDigest.getInstance("SHA-256").digest(hashable).copyOf(16))
                links[linkId] = from to target
                target.write(lastHop(linkRequestDataForNextHop(data)))
            }
            destType == RnsDestType.LINK -> links[destHex]?.let { (a, b) ->
                (if (from === a) b else a).write(byteArrayOf(p[0], hops) + p.copyOfRange(2, p.size))
            }
            packetType == RnsPacketType.DATA && destType == RnsDestType.SINGLE -> {
                // A non-link packet is forwarded only when it names this node as its next hop.
                if (forMe) announces[destHex]?.first?.write(lastHop())
            }
        }
    }

    /**
     * Link-MTU discovery (Transport.py): the signalled MTU is clamped to the interface limit, and on a next hop
     * without MTU discovery the signalling is removed, which leaves the link at the base MTU of 500 B.
     */
    private fun linkRequestDataForNextHop(data: ByteArray): ByteArray {
        if (data.size != 67) return data
        if (stripLinkSignalling) return data.copyOf(64)
        val (mtu, mode) = RnsCrypto.decodeSignalling(data, 64)
        return data.copyOf(64) + RnsCrypto.encodeSignalling(minOf(mtu, maxFrameBytes), mode)
    }

    /** Announce the way a transport node passes it on: HEADER_2 / TRANSPORT, own transport id, one more hop. */
    private fun rebroadcast(announce: ByteArray, context: Byte): ByteArray {
        val flags = announce[0].toInt() and 0xFF
        val body = if (flags and 0x40 != 0) announce.copyOfRange(18, announce.size) else announce.copyOfRange(2, announce.size)
        val hops = ((announce[1].toInt() and 0xFF) + 1).toByte()
        val out = byteArrayOf(((flags and 0x2F) or 0x50).toByte(), hops) + transportId + body
        out[34] = context
        return out
    }

    override fun close() {
        runCatching { server.close() }
        clients.forEach { runCatching { it.socket.close() } }
    }
}
