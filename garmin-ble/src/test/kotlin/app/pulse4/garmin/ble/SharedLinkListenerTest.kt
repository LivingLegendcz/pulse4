package app.pulse4.garmin.ble

import app.pulse4.garmin.ble.sim.FakeGarminWatch
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.zip.Deflater
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Garmin Connect tu zastupuje běžná synchronizace pulse4; posluchač dostává jen kopii toho, co hodinky posílají. */
class SharedLinkListenerTest {
    private val files = listOf(FitFixtures.sleep(), FitFixtures.hrv(), FitFixtures.monitoring(), FitFixtures.activity())

    private object NoSink : GarminDataSink {
        override suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<app.pulse4.domain.MetricObservation>) = Unit
    }

    /** Pakety z hodinek během jedné synchronizace jiné aplikace. */
    private suspend fun syncByOtherApp(reliable: Boolean = false, mtu: Int = 20, corrupt: Int? = null, files: List<ByteArray> = this.files): List<ByteArray> {
        val watch = FakeGarminWatch(
            files = files.mapIndexed { i, f -> FakeGarminWatch.SimFile(128, 32, i + 1, FitFixtures.night + i, f) },
            maxWriteSize = mtu, chunkSize = 200, reliableTransport = reliable, gfdiHandle = 6, corruptChunkOnce = corrupt,
        )
        val heard = ArrayList<ByteArray>()
        val tee = object : TrafficRecorder {
            override fun rx(packet: ByteArray) { heard += packet }
        }
        val config = GfdiSessionConfig(clientId = 1, zone = ZoneId.of("Europe/Prague"))
        assertEquals(files.size, GarminDirectSync(watch, config, InMemorySyncLedger(), NoSink, "acc", tee).run().files.downloaded)
        return heard
    }

    private fun SharedLinkListener.hear(packets: List<ByteArray>, source: Int = SOURCE) = packets.flatMap { onPacket(source, it) }

    private fun assertSameFiles(expected: List<ByteArray>, actual: List<ByteArray>) {
        assertEquals(expected.map { it.toHex() }.sorted(), actual.map { it.toHex() }.sorted())
    }

    @Test fun `files synced by another app are heard whole over both transports`() = runTest {
        for (reliable in listOf(false, true)) for (mtu in listOf(20, 244)) {
            val listener = SharedLinkListener()
            assertSameFiles(files, listener.hear(syncByOtherApp(reliable, mtu)))
            assertEquals(files.size, listener.filesHeard)
            assertEquals(0, listener.filesIncomplete)
        }
    }

    @Test fun `part re-requested by the other app after a crc error does not damage the file`() = runTest {
        for (reliable in listOf(false, true)) assertSameFiles(files, SharedLinkListener().hear(syncByOtherApp(reliable, corrupt = 3)))
    }

    @Test fun `repeated and overtaken reliable packets are put back in order`() = runTest {
        val packets = syncByOtherApp(reliable = true)
        val disturbed = ArrayList<ByteArray>()
        packets.chunked(5).forEach { group ->
            // Poslední dva pakety skupiny se prohodí a první se pošle ještě jednou, jako při opakování po ztrátě.
            val swap = group.size == 5 && group.takeLast(2).all(MlrHeader::isReliable)
            disturbed += if (swap) group.take(3) + group[4] + group[3] + listOf(group[0]).filter(MlrHeader::isReliable) else group
        }
        assertSameFiles(files, SharedLinkListener().hear(disturbed))
    }

    @Test fun `own traffic is not taken for another app`() = runTest {
        val packets = syncByOtherApp()
        val own = SharedLinkListener(ownClients = setOf(1))
        assertEquals(emptyList(), own.hear(packets))
        assertEquals(0L to 0, own.messagesHeard to own.othersHeard)
        assertTrue(SharedLinkListener(ownClients = setOf(2)).also { it.hear(packets) }.othersHeard > 0)
        val refused = MultiLink.encode(MlMgmt.RegisterResponse(7, MlService.GFDI.code, MlRegisterStatus.ALREADY_IN_USE, 0x10, 0x28))
        assertEquals(1, own.also { it.onPacket(SOURCE, refused) }.othersHeard, "i odmítnutá registrace znamená, že se Garmin Connect vrátil")
    }

    @Test fun `a search for the phone that nobody confirms is passed on, a confirmed one is not`() {
        val calls = ArrayList<Int?>()
        val listener = SharedLinkListener(onUnansweredFind = { calls += it })
        listener.onPacket(SOURCE, MultiLink.encode(MlMgmt.RegisterResponse(7, MlService.GFDI.code, 0, 0x86, 1)))
        val watch = MlrChannel(6)
        fun packets(id: Int, vararg data: Byte) = watch.prepareData(GfdiCodec.toWire(GfdiMessage(id, data)), 100, 0L)
        val search = packets(GfdiId.FIND_MY_PHONE_REQUEST, 30)
        repeat(2) { listener.hear(search) }
        assertEquals(emptyList(), calls, "jedno opakování může být jen slabý signál")
        listener.hear(search)
        listener.hear(search)
        assertEquals(listOf<Int?>(30), calls, "zvonit se začne jen jednou")
        listener.hear(packets(GfdiId.FIND_MY_PHONE_CANCEL))
        assertEquals(listOf(30, null), calls)
    }

    @Test fun `joining after registration still finds the following files`() = runTest {
        for (reliable in listOf(false, true)) {
            val packets = syncByOtherApp(reliable, mtu = 100)
            val listener = SharedLinkListener()
            // Bez správy kanálů a bez začátku spojení: první soubor nemusí být celý, další ano.
            val late = packets.drop(packets.size / 3).filter { it[0].toInt() != MultiLink.MGMT_HANDLE }
            val got = listener.hear(late)
            assertTrue(got.isNotEmpty(), "spolehlivý=$reliable")
            assertTrue(got.all { g -> files.any { it.contentEquals(g) } })
            assertTrue(listener.messagesHeard > 0)
            val missed = (1..9).map { n -> SharedLinkListener().also { it.hear(packets.drop(packets.size * n / 10)) }.filesIncomplete }
            assertEquals(setOf(0, 1), missed.toSet() + 0, "zmeškaný začátek souboru je vidět na kartě: $missed")
        }
    }

    @Test fun `long outage costs only the affected file and never yields a damaged one`() = runTest {
        val random = java.util.Random(1)
        val files = List(8) { FitFixtures.envelope(ByteArray(1_000).also(random::nextBytes)) }
        for (reliable in listOf(false, true)) {
            val packets = syncByOtherApp(reliable, files = files)
            val from = packets.size / 2
            val listener = SharedLinkListener()
            val got = listener.hear(packets.take(from) + packets.drop(from + 30))
            assertTrue(got.size in files.size - 3 until files.size, "spolehlivý=$reliable: ${got.size}")
            assertTrue(got.all { g -> files.any { it.contentEquals(g) } })
        }
    }

    @Test fun `raw file channel of newer firmware ends with close and may be compressed`() {
        fun stream(content: ByteArray, prefix: ByteArray, service: Int = 0x4018): List<ByteArray> {
            val handle = 0x83
            val seq = MlrChannel(3)
            return listOf(MultiLink.encode(MlMgmt.RegisterResponse(1, service, 0, handle, 1))) +
                seq.prepareData(prefix + content, 100, 0L) +
                listOf(MultiLink.encode(MlMgmt.CloseHandleResponse(1, service, handle, 0)))
        }
        val fit = FitFixtures.monitoring()
        for (content in listOf(fit, deflate(fit, raw = false), deflate(fit, raw = true))) for (prefix in listOf(ByteArray(0), ByteArray(3))) {
            assertContentEquals(fit, SharedLinkListener().hear(stream(content, prefix)).single())
        }
        assertEquals(emptyList(), SharedLinkListener().hear(stream(ByteArray(500) { it.toByte() }, ByteArray(3))))
        // fenix 7 čísla kanálů střídá: každý další soubor jde jiným, po posledním zase od prvního.
        val rotated = listOf(0x2018, 0x4018, 0x6018, 0x8018, 0xA018, 0xC018, 0xE018, 0x2018).flatMap { stream(deflate(fit, raw = false), ByteArray(3), it) }
        assertEquals(8, SharedLinkListener().hear(rotated).size)
    }

    @Test fun `foreign channels and garbage are ignored`() {
        val listener = SharedLinkListener()
        val random = java.util.Random(7)
        val got = listener.hear(List(5_000) { ByteArray(1 + random.nextInt(40)).also(random::nextBytes) })
        assertEquals(emptyList(), got + listener.onDisconnected())
        assertEquals(0, listener.filesHeard)
        assertEquals(emptyList(), listener.onPacket(SOURCE, ByteArray(0)))
    }

    @Test fun `announcement of new data is recognized in both forms`() {
        val listener = SharedLinkListener()
        fun heard(m: GfdiMessage): Int {
            listener.onPacket(SOURCE, byteArrayOf(6) + GfdiCodec.toWire(m))
            return listener.newsHeard
        }
        fun protobuf(hex: String, id: Int = GfdiId.PROTOBUF_REQUEST) = hex.hexToBytes().let { ProtobufPacket(1, 0, it.size.toLong(), it).toMessage(id) }
        assertEquals(1, heard(GfdiMessage(GfdiId.SYNCHRONIZATION, "00080200000000000000".hexToBytes())))
        assertEquals(1, heard(GfdiMessage(GfdiId.SYNCHRONIZATION, "00080000000000000000".hexToBytes())), "nic nového")
        assertEquals(2, heard(protobuf("da02026200")))
        for (other in listOf("da02022a00", "6a041a020800", "da0262", "")) assertEquals(2, heard(protobuf(other)), other)
        assertEquals(2, heard(protobuf("da02026200", GfdiId.PROTOBUF_RESPONSE)))
    }

    @Test fun `traffic record keeps files and gfdi but not channels pulse4 does not read`() = runTest {
        val listener = SharedLinkListener()
        val gfdi = syncByOtherApp(reliable = true, mtu = 244)
        assertTrue(gfdi.all { listener.onPacket(SOURCE, it); listener.recordable(SOURCE, it) })
        listener.onPacket(SOURCE, MultiLink.encode(MlMgmt.RegisterResponse(1, 2, 0, 0x83, 1)))
        val foreign = MlrChannel(3).prepareData(ByteArray(40) { 1 }, 100, 0L)
        val unknown = MlrChannel(4).prepareData(ByteArray(40) { 1 }, 100, 0L)
        assertTrue((foreign + unknown).none { listener.onPacket(SOURCE, it); listener.recordable(SOURCE, it) })
    }

    @Test fun `disconnect drops the unfinished file and the next connection starts clean`() = runTest {
        val listener = SharedLinkListener()
        val packets = syncByOtherApp()
        listener.hear(packets.take(packets.size / 2))
        assertEquals(emptyList(), listener.onDisconnected())
        assertSameFiles(files, listener.hear(packets))
    }

    @Test fun `parts repeated many times cost only themselves and may come only from a known place`() {
        val file = FitFixtures.envelope(ByteArray(2_000_000) { (it * 31).toByte() })
        fun part(from: Int, to: Int) = FileTransferData(0, GarminCrc.of(file, 0, to), from.toLong(), file.copyOfRange(from, to))
        fun SharedLinkListener.send(m: GfdiMessage) = onPacket(SOURCE, byteArrayOf(6) + GfdiCodec.toWire(m))
        fun started() = SharedLinkListener().also {
            it.onPacket(SOURCE, MultiLink.encode(MlMgmt.RegisterResponse(1, MlService.GFDI.code, 0, 6, 0)))
            it.send(DownloadResponse.ok(file.size.toLong()).toMessage())
        }
        val chunks = (0 until file.size step 20_000).map { it to minOf(it + 20_000, file.size) }
        val listener = started()
        chunks.dropLast(1).forEach { (a, b) -> listener.send(part(a, b).toMessage()) }
        val again = chunks[chunks.size - 2]
        val short = part(again.first, again.first + 10).toMessage()
        val tookMs = kotlin.system.measureTimeMillis { repeat(20_000) { listener.send(short) } }
        assertTrue(tookMs < 5_000, "opakování trvalo $tookMs ms")
        listener.send(part(again.first, again.second).toMessage())
        assertContentEquals(file, listener.send(part(chunks.last().first, chunks.last().second).toMessage()).single())

        val odd = started()
        chunks.take(2).forEach { (a, b) -> odd.send(part(a, b).toMessage()) }
        odd.send(part(30_001, 30_011).toMessage())
        assertEquals(1, odd.filesIncomplete)
    }

    @Test fun `files waiting to be stored have a limit and free it once stored`() = runTest {
        val queue = HeardFiles(maxBytes = 100)
        assertEquals(listOf(true, true, false, true), listOf(60, 30, 20, 10).map { queue.offer(ByteArray(it)) })
        queue.close()
        val stored = ArrayList<Int>()
        queue.forEach { stored += it.size }
        assertEquals(listOf(60, 30, 10), stored)
    }

    private fun deflate(data: ByteArray, raw: Boolean): ByteArray {
        val d = Deflater(Deflater.DEFAULT_COMPRESSION, raw).apply { setInput(data); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        return out.toByteArray()
    }

    private companion object {
        const val SOURCE = 0x2810
    }
}
