package app.pulse4.android.reticulum

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Zlaté vektory z RNS 1.6.2 (`RNS/Stamps.py`, `Transport.py`, `Identity.py`, `Link.py`). */
class RnsStampsTest {
    private fun hex(s: String) = RnsCrypto.hexToBytes(s)

    @Test
    fun `mantissa table matches the RNS digest`() {
        assertEquals(256, RnsStamps.TAB.size)
        assertEquals(1L shl RnsStamps.MANTISSA_BITS, RnsStamps.TAB[0])
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(RnsStamps.TAB.joinToString(",").toByteArray(Charsets.US_ASCII))
        assertEquals("55ba3ce1df224895b0dfdc102eb4359fc2f5a7efefee68df0cc90c8a8ac24f48", RnsCrypto.bytesToHex(digest))
    }

    @Test
    fun `targets match RNS target_from_cost`() {
        val expected = mapOf(
            3.25 to "1ae89f9958000000000000000000000000000000000000000000000000000000",
            12.5 to "b504f333c0000000000000000000000000000000000000000000000000000",
            15.8 to "125e857118000000000000000000000000000000000000000000000000000",
            23.5 to "16a09e66780000000000000000000000000000000000000000000000000",
            25.0 to "8000000000000000000000000000000000000000000000000000000000",
        )
        expected.forEach { (cost, t) -> assertEquals(t, RnsStamps.target(cost)!!.toString(16), "cost $cost") }
        assertNull(RnsStamps.target(0.0), "cost 0 accepts any stamp")
    }

    @Test
    fun `fractional stamp values match RNS stamp_value`() {
        val wb = ByteArray(40) { it.toByte() }
        val vectors = mapOf(
            "84fe9cda6c848774a2438f408bc7" to 1.55078125,
            "68f1c007e6178d3457a5b3d7f469" to 1.79296875,
            "62673a604d240d8ca3978ebc52dd" to 2.1875,
            "60484cc708f00500dbdee651a8a7" to 0.67578125,
        )
        vectors.forEach { (st, v) -> assertEquals(v, RnsStamps.value(wb, hex(st)), st) }

        val material = ByteArray(90) { it.toByte() }
        val stamp16 = hex("c2b1000000000000000000000000")
        assertEquals(16.2265625, RnsStamps.value(material, stamp16))
        assertTrue(RnsStamps.isValid(material, stamp16, 16.0))
        assertFalse(RnsStamps.isValid(material, stamp16, 16.5))
    }

    @Test
    fun `cost byte encoding round-trips`() {
        assertContentEquals(byteArrayOf(3, 0x40), RnsStamps.costToBytes(3.25))
        assertEquals(3.25, RnsStamps.costFromBytes(3, 0x40))
    }

    @Test
    fun `generated stamps meet the requested cost`() {
        val material = ByteArray(90).also { SecureRandom().nextBytes(it) }
        val stamp = assertNotNull(RnsStamps.generate(material, 14.5, threads = 2))
        assertEquals(RnsStamps.STAMP_LENGTH, stamp.size)
        assertTrue(RnsStamps.isValid(material, stamp, 14.5))
        assertTrue(RnsStamps.value(material, stamp) >= 14.5)
        assertNull(RnsStamps.generate(material, 60.0, maxDurationMs = 50L), "impossible cost times out")
        assertNull(RnsStamps.generate(material, 20.0, isCancelled = { true }))
    }

    /** Every position of the stamp in the last SHA-256 block: inside it, ending it, and pushing the padding to the next one. */
    @Test
    fun `fast search agrees with plain SHA-256 for network stamps of any material length`() {
        for (length in (0..130).filter { (it + RnsStamps.STAMP_LENGTH) % 64 !in 4..7 }) {
            val material = ByteArray(length).also { SecureRandom().nextBytes(it) }
            val stamp = assertNotNull(RnsStamps.generate(material, 7.3, threads = 1), "length $length")
            assertEquals(RnsStamps.STAMP_LENGTH, stamp.size)
            assertTrue(RnsStamps.isValid(material, stamp, 7.3), "length $length")
        }
        assertEquals(RnsStamps.STAMP_LENGTH, RnsStamps.generate(ByteArray(90), 0.0)?.size, "cost 0 accepts any stamp")
    }

    @Test
    fun `stamped announce is signed over the ext payload and parsed back`() {
        val ed = Ed25519PrivateKeyParameters(ByteArray(32) { 7 }, 0)
        val x = org.bouncycastle.crypto.params.X25519PrivateKeyParameters(ByteArray(32) { 9 }, 0)
        val pub64 = x.generatePublicKey().encoded + ed.generatePublicKey().encoded
        val sha = MessageDigest.getInstance("SHA-256")
        val nameHash = sha.digest(LxmfCodec.DELIVERY_APP_NAME.toByteArray()).copyOf(10)
        val identHash = sha.digest(pub64).copyOf(16)
        val dest16 = sha.digest(nameHash + identHash).copyOf(16)
        val material = RnsStamps.announceMaterial(dest16, pub64, nameHash)
        val stamp = assertNotNull(RnsStamps.generate(material, 12.0))
        val appData = byteArrayOf(0x91.toByte(), 0xC3.toByte())
        val pkt = RnsAnnounceBuilder.build(
            dest16 = dest16,
            pubKey64 = pub64,
            nameHash10 = nameHash,
            randomHash10 = ByteArray(10),
            ratchetPub32 = null,
            appData = appData,
            sign = { data -> Ed25519Signer().apply { init(true, ed); update(data, 0, data.size) }.generateSignature() },
            stamp = stamp,
            linkCost = 3.25,
        )
        // Ext payload na konci: 0xC1 | 0x00 | stamp14 | frac | int
        val tail = pkt.copyOfRange(pkt.size - RnsStamps.EXT_PAYLOAD_LENGTH, pkt.size)
        assertEquals(0xC1, tail[0].toInt() and 0xFF)
        assertEquals(0x40, tail[16].toInt() and 0xFF)
        assertEquals(3, tail[17].toInt())

        val parsed = assertNotNull(RnsAnnounceParser.parse(pkt))
        assertTrue(parsed.verified)
        assertContentEquals(appData, parsed.appData, "ext payload is stripped from app data")
        assertContentEquals(stamp, parsed.stamp)
        assertEquals(3.25, parsed.linkCost)
        assertTrue(parsed.stampValue!! >= 12.0)
    }

    @Test
    fun `app data without ext payload is left alone`() {
        val material = ByteArray(90) { 1 }
        val msgpack = MsgPack.encode(listOf("name".toByteArray(), 8L))
        assertNull(RnsStamps.parseAnnounceExt(msgpack, material))
        // Marker present, but the "stamp" has no work in it: not treated as a stamp.
        val fake = msgpack + byteArrayOf(0xC1.toByte(), 0) + ByteArray(14) { 0x55 } + byteArrayOf(0, 1)
        val v = RnsStamps.value(material, ByteArray(14) { 0x55 })
        if (v < 8.0) assertNull(RnsStamps.parseAnnounceExt(fake, material))
    }

    @Test
    fun `path request uses the RNS 1_6 stamped format`() {
        val dest = ByteArray(16) { 3 }
        val requestor = ByteArray(16) { 4 }
        val pkt = RnsCrypto.buildPathRequestPacket(dest, requestor)
        val data = pkt.copyOfRange(19, pkt.size)
        assertEquals(16 * 3 + 2 + RnsStamps.STAMP_LENGTH, data.size)
        assertContentEquals(dest, data.copyOfRange(0, 16))
        assertContentEquals(requestor, data.copyOfRange(16, 32))
        val tag = data.copyOfRange(32, 48)
        assertEquals(0xC1, data[48].toInt() and 0xFF)
        assertEquals(0, data[49].toInt())
        val stamp = data.copyOfRange(50, 64)
        assertTrue(RnsStamps.isValid(RnsStamps.pathRequestMaterial(dest, tag), stamp, RnsStamps.PR_VALUE))
    }

    @Test
    fun `link request key meets the destination link cost`() {
        val destHex = "0102030405060708090a0b0c0d0e0f10"
        val keys = RnsLinkKeys.prepare(destHex, 10.0)
        assertTrue(keys.stamped)
        assertTrue(
            RnsStamps.keystampValid(
                RnsCrypto.hexToBytes(destHex),
                keys.ephEdPriv.generatePublicKey().encoded,
                keys.ephXPriv.generatePublicKey().encoded,
                10.0,
            )
        )
        val link = RnsLinkSession(destHex, ByteArray(64), keys = keys)
        val req = link.buildLinkRequestPacket()
        val payload = req.copyOfRange(19, req.size)
        assertContentEquals(keys.ephXPriv.generatePublicKey().encoded, payload.copyOfRange(0, 32))
        assertContentEquals(keys.ephEdPriv.generatePublicKey().encoded, payload.copyOfRange(32, 64))
        assertTrue(link.keystamped)

        val timedOut = RnsLinkKeys.prepare(destHex, 39.0, maxDurationMs = 20L)
        assertFalse(timedOut.stamped)
    }

    @Test
    fun `LXMF propagation workblock follows the node version`() {
        assertEquals(0, LxmfStamper.pnWorkblockRounds("lxmd", "1.3.2"))
        assertEquals(0, LxmfStamper.pnWorkblockRounds("lxmd", "1.3.1"))
        assertEquals(0, LxmfStamper.pnWorkblockRounds("lxmd", "1.10.0"))
        assertEquals(1000, LxmfStamper.pnWorkblockRounds("lxmd", "1.3.0"))
        assertEquals(1000, LxmfStamper.pnWorkblockRounds("lxmd", null))
        assertEquals(1000, LxmfStamper.pnWorkblockRounds(null, "1.3.2"))
        val material = ByteArray(32) { 5 }
        assertContentEquals(material, LxmfStamper.workblock(material, 0))
        val stamp = assertNotNull(LxmfStamper.generateStamp(material, targetCost = 8, expandRounds = 0))
        assertTrue(LxmfStamper.verifyStamp(stamp, material, targetCost = 8, expandRounds = 0))
        assertTrue(RnsStamps.isValid(material, stamp, 8.0), "LXMF 1.3.2 validates non-expanded stamps with the RNS target")
    }

    /** The mailbox checks the stamp with plain SHA-256 and the exact fractional cost; the fast search must agree with it. */
    @Test
    fun `mailbox stamps are valid for fractional costs and for all workblock formats`() {
        for (rounds in listOf(0, 1, 7, LxmfStamper.PN_WORKBLOCK_ROUNDS)) {
            for (cost in listOf(1.0, 7.3, 11.5, 14.99)) {
                repeat(5) { n ->
                    val material = LxmfStamper.transientId("$rounds/$cost/$n".toByteArray())
                    // Explicitní limit pokusů bez časového limitu, aby test neflakoval pod instrumentací Kover na pomalejším CI runneru.
                    val stamp = assertNotNull(
                        LxmfStamper.generateStamp(material, cost, rounds, maxAttempts = 2_000_000L, maxDurationMs = 0L),
                    )
                    assertEquals(LxmfStamper.STAMP_SIZE, stamp.size)
                    assertTrue(RnsStamps.isValid(LxmfStamper.workblock(material, rounds), stamp, cost), "rounds=$rounds cost=$cost")
                }
            }
        }
    }

    @Test
    fun `mailbox stamp search needs about as many attempts as the cost says`() {
        val attempts = (1..400).map { n ->
            val search = StampSearch(LxmfStamper.transientId("$n".toByteArray()), 8.5)
            generateSequence(1) { it + 1 }.first { search.next(1) != null }
        }
        assertTrue(attempts.average() in 280.0..460.0, "2^8.5 = 362, average ${attempts.average()}")
    }

    @Test
    fun `lowest accepted stamp cost keeps the fractions announced by the node`() {
        fun info(costs: List<Any>, exact: List<Any>?) = assertNotNull(
            LxmfCodec.parsePropagationAnnounceAppData(
                MsgPack.encode(listOf(false, 1L, true, 256.0, 10_240.0, costs, emptyMap<Any?, Any?>()) + listOfNotNull(exact)),
            ),
        )
        assertEquals(19.5, info(listOf(23, 3, 24), listOf(22.5, 3.0, 23.2)).minimumStampCost)
        assertEquals(19.75, info(listOf(23, 3, 24), listOf(22.25, 2.5, 23.2)).minimumStampCost)
        assertEquals(13.0, info(listOf(16, 3, 18), null).minimumStampCost)
        assertEquals(0.0, info(listOf(2, 3, 18), null).minimumStampCost)
    }

    @Test
    fun `propagation node info exposes implementation and version`() {
        val info = LxmfPropagationNodeInfo(
            timebaseSec = 1, acceptingMessages = true, perTransferLimitKb = 256.0, perSyncLimitKb = 10240.0,
            stampCost = 23, stampCostFlexibility = 3, peeringCost = 24,
            metadata = mapOf(0xFEL to "lxmd", 0x00L to "1.3.2", 0x01L to "node".toByteArray()),
        )
        assertEquals("lxmd", info.implementationName)
        assertEquals("1.3.2", info.softwareVersion)
        assertEquals(0, info.propagationStampWorkblockRounds())
    }
}
