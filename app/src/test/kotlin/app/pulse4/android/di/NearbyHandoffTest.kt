package app.pulse4.android.di

import app.pulse4.android.ble.NearbyAdvert
import app.pulse4.android.ble.NearbyRadio
import app.pulse4.android.ble.NearbyRadioError
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.BridgeNetworkUsage
import app.pulse4.android.reticulum.NearbyChannel
import app.pulse4.android.reticulum.NearbyExchangeStats
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.android.reticulum.ReticulumTransport
import app.pulse4.android.reticulum.nearbyChannelPair
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Předání přes Bluetooth od nalezení až po potvrzené doručení. Skutečné jsou mosty, šifrování, transport, příjem a
 * databáze; nahrazené je jen rádio ([FakeAir]).
 */
class NearbyHandoffTest {
    /** Prostor, ve kterém se telefony „slyší“. */
    private class FakeAir {
        val radios = CopyOnWriteArrayList<FakeRadio>()
        val connections = AtomicInteger()

        @Volatile var refuseConnections = false

        /** Kolik bajtů projde prvním spojením, než se přeruší; 0 = bez omezení. */
        @Volatile var cutFirstAfterBytes = 0
    }

    private class FakeRadio(private val air: FakeAir, override val canScan: Boolean = true) : NearbyRadio {
        @Volatile var listener: NearbyRadio.Listener? = null
        @Volatile var advert: NearbyAdvert? = null
        @Volatile var discovering = false
        override val isVisible: Boolean get() = discovering

        override fun start(token: String, listener: NearbyRadio.Listener) {
            this.listener = listener
            advert = NearbyAdvert(canScan, 0x81, token)
            air.radios += this
            resumeDiscovery()
            thread(isDaemon = true) {
                while (this.listener === listener) {
                    if (discovering && canScan) {
                        air.radios.filter { it !== this && it.discovering }.forEach { other -> listener.onPeerSeen(peer(other)) }
                    }
                    Thread.sleep(20)
                }
            }
        }

        private fun peer(other: FakeRadio) = NearbyRadio.Peer(other.advert!!) {
            val n = air.connections.incrementAndGet()
            if (air.refuseConnections) throw IOException("refused")
            val target = other.listener ?: throw IOException("gone")
            val (mine, theirs) = nearbyChannelPair()
            target.onIncoming(theirs)
            if (n == 1 && air.cutFirstAfterBytes > 0) cutting(mine, air.cutFirstAfterBytes) else mine
        }

        private fun cutting(channel: NearbyChannel, limit: Int): NearbyChannel {
            val written = AtomicInteger()
            val out = object : java.io.OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (written.addAndGet(len) > limit) {
                        channel.close()
                        throw IOException("out of range")
                    }
                    channel.output.write(b, off, len)
                }
                override fun flush() = channel.output.flush()
            }
            return NearbyChannel(channel.input, out) { channel.close() }
        }

        override fun pauseDiscovery() { discovering = false }
        override fun resumeDiscovery() { discovering = true }
        override fun stop() {
            discovering = false
            listener = null
            air.radios -= this
        }
    }

    private inner class Phone(val name: String, val db: AppDatabase, seed: Int, air: FakeAir, canScan: Boolean = true) {
        private val dir = Files.createTempDirectory("pulse4-nearby").toFile().also { dirs += it }
        val bridge = ReticulumBridge(
            context = null, secrets = null, settings = Settings(db), filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (seed + it).toByte() }, propagationNodeOverride = null,
            // Síť je úplně vypnutá: jediná cesta je Bluetooth.
            networkModeOverride = { NetworkMode.MANUAL },
        ).also { bridges += it }
        val info = bridge.ensureStarted()
        val outbox = OutboxManager(InMemoryOutboxStore())
        val applied = CopyOnWriteArrayList<String>()
        @Volatile var handedOver = false
        val transport = ReticulumTransport(bridge, Settings(db), db, outbox, suspended = { handedOver }, extraHandlers = {
            mapOf(Kinds.PROJECTION_UPSERT to KindHandler { env, _, _, _ -> applied += env.eventId; HandlerResult.Applied })
        }).also { t -> bridge.onEventReceived = { ev -> t.processEvent(ev) } }
        var replan: () -> Unit = {}
        val radio = FakeRadio(air, canScan)
        val handoff = NearbyHandoff(
            radio, prepare = { transport.ensureContactsRegistered() }, contactKeys = { bridge.nearbyContactKeys() },
            exchange = { link, cancelled -> transport.exchangeNearby(link, { replan() }, cancelled) },
            timing = NearbyHandoff.Timing(searchLimitMs = 4_000, handshakeLimitMs = 2_000, takeOverMs = 500, retryMs = 100, freshMs = 300, tickMs = 20),
        ).also { handoffs += it }

        fun knows(other: Phone) = db.contacts().upsert(ContactRow(other.info.deliveryHash, other.name, other.info.publicKeyB64, "fp", 0L))

        fun queue(to: Phone, count: Int, chars: Int = 200): List<String> = (1..count).map { n ->
            val msg = MessageBuilder(info.deliveryHash).build(
                recipient = to.info.deliveryHash, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = "$name-$n-$chars",
                objectVersion = 1L, payload = "{\"d\":\"" + "x".repeat(chars) + "\"}", nowMs = System.currentTimeMillis(),
            )
            outbox.enqueue(
                OutboxItem(
                    msg.envelope.eventId, to.info.deliveryHash, Kinds.PROJECTION_UPSERT, "daily", "$name-$n-$chars", 1L, null,
                    Wire.encode(msg), System.currentTimeMillis(), nextAttemptAtMs = System.currentTimeMillis() + 3_600_000L,
                ),
            )
            msg.envelope.eventId
        }

        fun resultFor(other: Phone): NearbyExchangeStats? =
            handoff.state.value.results.firstOrNull { it.contactId == other.info.deliveryHash }?.stats
    }

    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val handoffs = ArrayList<NearbyHandoff>()

    @AfterTest
    fun cleanUp() {
        handoffs.forEach { it.stop() }
        bridges.forEach { it.stop() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("$what; states: ${handoffs.map { it.state.value }}")
            }
            Thread.sleep(20)
        }
    }

    private fun twoPhones(block: (Phone, Phone, FakeAir) -> Unit) = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val air = FakeAir()
            val a = Phone("A", dbA, 0x11, air)
            val b = Phone("B", dbB, 0x52, air)
            a.knows(b)
            b.knows(a)
            block(a, b, air)
        }
    }

    @Test
    fun bothPhonesGetWhatWaitsForThemWithTheNetworkOff() = twoPhones { a, b, air ->
        val fromA = a.queue(b, 12)
        val fromB = b.queue(a, 3, chars = 60_000)
        a.handoff.start()
        b.handoff.start()
        waitFor("both finished the exchange") { a.resultFor(b)?.completed == true && b.resultFor(a)?.completed == true }
        assertEquals(fromA.toSet(), b.applied.toSet())
        assertEquals(fromB.toSet(), a.applied.toSet())
        assertTrue(fromA.all { a.outbox.stateOf(it) == DeliveryState.ACKED })
        assertTrue(fromB.all { b.outbox.stateOf(it) == DeliveryState.ACKED })
        assertEquals(12, a.resultFor(b)!!.delivered)
        assertEquals(3, a.resultFor(b)!!.received)
        assertEquals(0, a.resultFor(b)!!.pending)
        // Hotová dvojice se už znovu nespojuje.
        val before = air.connections.get()
        Thread.sleep(1_200)
        assertEquals(before, air.connections.get())
    }

    /** The idle stop of the bridge (battery) closes Bluetooth links too, so it has to wait for a running handover. */
    @Test
    fun idleStopOfTheBridgeWaitsForTheExchange() = twoPhones { a, b, _ ->
        val stops = AtomicInteger()
        var usersDuring = 0
        val usage = BridgeNetworkUsage(50, BridgeNetworkUsage.executorScheduler()) { stops.incrementAndGet(); a.bridge.stop() }
        a.transport.networkUsage = usage
        a.replan = { Thread.sleep(500); usersDuring = usage.activeUsers() }
        val fromA = a.queue(b, 3)
        val fromB = b.queue(a, 3)
        a.handoff.start()
        b.handoff.start()
        waitFor("both finished") { a.resultFor(b)?.completed == true && b.resultFor(a)?.completed == true }
        assertEquals(1, usersDuring)
        assertEquals(fromA.toSet(), b.applied.toSet())
        assertEquals(fromB.toSet(), a.applied.toSet())
        waitFor("the bridge stops afterwards") { stops.get() == 1 }
    }

    /** Review G-01: the identity lives on another phone now; this one must not send or confirm anything. */
    @Test
    fun phoneWhoseIdentityWasHandedOverNeitherSendsNorTakes() = twoPhones { a, b, _ ->
        val fromA = a.queue(b, 2)
        val fromB = b.queue(a, 2)
        a.handedOver = true
        a.handoff.start()
        b.handoff.start()
        waitFor("both gave up") { handoffs.none { it.state.value.running } }
        assertTrue(a.applied.isEmpty())
        assertTrue(b.applied.isEmpty())
        assertTrue((fromA.map(a.outbox::stateOf) + fromB.map(b.outbox::stateOf)).none { it == DeliveryState.ACKED })
    }

    @Test
    fun strangerGetsNothing() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbC ->
                val air = FakeAir()
                val a = Phone("A", dbA, 0x11, air)
                val b = Phone("B", dbB, 0x52, air)
                val stranger = Phone("C", dbC, 0x73, air)
                a.knows(b)
                // Cizí telefon náš klíč zná, my jeho ne.
                stranger.knows(a)
                val ids = a.queue(b, 2)
                a.handoff.start()
                stranger.handoff.start()
                waitFor("the stranger was turned away") { a.handoff.state.value.strangerSeen || stranger.handoff.state.value.strangerSeen }
                Thread.sleep(300)
                assertTrue(a.handoff.state.value.results.isEmpty())
                assertTrue(stranger.handoff.state.value.results.isEmpty())
                assertTrue(ids.all { a.outbox.stateOf(it) == DeliveryState.QUEUED })
            }
        }
    }

    @Test
    fun threePeopleAtOneTableAllGetTheirData() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbC ->
                val air = FakeAir()
                val phones = listOf(Phone("A", dbA, 0x11, air), Phone("B", dbB, 0x52, air), Phone("C", dbC, 0x73, air))
                for (p in phones) for (q in phones) if (p !== q) { p.knows(q); p.queue(q, 2) }
                phones.forEach { it.handoff.start() }
                waitFor("everyone met everyone", 40_000) {
                    phones.all { p -> phones.all { q -> p === q || p.resultFor(q)?.completed == true } }
                }
                phones.forEach { assertEquals(4, it.applied.toSet().size, it.name) }
            }
        }
    }

    @Test
    fun interruptedExchangeContinuesWithoutLosingAnything() = twoPhones { a, b, air ->
        air.cutFirstAfterBytes = 40_000
        val fromA = a.queue(b, 6, chars = 15_000)
        val fromB = b.queue(a, 6, chars = 15_000)
        a.handoff.start()
        b.handoff.start()
        waitFor("the exchange was finished on a second connection") {
            a.resultFor(b)?.completed == true && b.resultFor(a)?.completed == true
        }
        assertTrue(air.connections.get() >= 2)
        assertEquals(fromA.toSet(), b.applied.toSet())
        assertEquals(fromB.toSet(), a.applied.toSet())
    }

    @Test
    fun phoneThatCannotSearchIsFoundByTheOther() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val air = FakeAir()
            val old = Phone("old", dbA, 0x11, air, canScan = false)
            val new = Phone("new", dbB, 0x52, air)
            old.knows(new)
            new.knows(old)
            val ids = old.queue(new, 2)
            old.handoff.start()
            new.handoff.start()
            waitFor("data arrived") { new.applied.containsAll(ids) && old.resultFor(new)?.completed == true }
        }
    }

    /** Např. rodič schválí sdílení dítěte: co se tím uvolní, odejde ještě v témže předání. */
    @Test
    fun dataPreparedInReactionToReceivedDataGoOutInTheSameExchange() = twoPhones { a, b, _ ->
        a.queue(b, 1)
        val reaction = CopyOnWriteArrayList<String>()
        b.replan = {
            if (reaction.isEmpty()) {
                Thread.sleep(2_000) // skutečný přepočet chvíli trvá; protistrana mezitím nesmí odejít
                reaction += b.queue(a, 1, chars = 300)
            }
        }
        a.handoff.start()
        b.handoff.start()
        waitFor("both finished") { a.resultFor(b)?.completed == true && b.resultFor(a)?.completed == true }
        assertEquals(1, a.handoff.state.value.results.size)
        assertEquals(reaction.toSet(), a.applied.toSet())
        assertEquals(1, reaction.size)
    }

    @Test
    fun searchEndsOnItsOwnAndStopsTheRadio() = twoPhones { a, _, _ ->
        a.handoff.start()
        waitFor("the search gave up") { a.handoff.state.value.phase == NearbyPhase.FINISHED }
        assertFalse(a.radio.discovering)
        assertNull(a.radio.listener)
        assertTrue(a.handoff.state.value.results.isEmpty())
    }

    @Test
    fun stopDuringTheExchangeKeepsUnsentItemsQueued() = twoPhones { a, b, _ ->
        val ids = a.queue(b, 200, chars = 20_000)
        a.handoff.start()
        b.handoff.start()
        waitFor("the exchange started") { b.applied.size >= 3 }
        a.handoff.stop()
        waitFor("stopped") { a.handoff.state.value.phase == NearbyPhase.FINISHED && a.bridge.localPeerHashes().isEmpty() }
        assertFalse(a.radio.discovering)
        val open = ids.count { a.outbox.stateOf(it) in setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT) }
        assertTrue(open > 0)
        assertTrue(ids.filter { it !in b.applied }.all { a.outbox.stateOf(it) != DeliveryState.ACKED })
    }

    @Test
    fun repeatedConnectionFailuresAreReportedInsteadOfRetriedForever() = twoPhones { a, b, air ->
        air.refuseConnections = true
        a.handoff.start()
        b.handoff.start()
        waitFor("trouble reported") { a.handoff.state.value.connectionTrouble || b.handoff.state.value.connectionTrouble }
        waitFor("gave up") { handoffs.none { it.state.value.running } }
        assertTrue(air.connections.get() <= 10, "${air.connections.get()} attempts")
    }

    @Test
    fun radioProblemEndsTheSessionWithAReason() {
        val radio = object : NearbyRadio {
            override val canScan = true
            override val isVisible = false
            override fun start(token: String, listener: NearbyRadio.Listener) = listener.onError(NearbyRadioError.BLUETOOTH_OFF)
            override fun pauseDiscovery() = Unit
            override fun resumeDiscovery() = Unit
            override fun stop() = Unit
        }
        val handoff = NearbyHandoff(radio, {}, { emptyList() }, { _, _ -> NearbyExchangeStats() }).also { handoffs += it }
        handoff.start()
        waitFor("finished") { handoff.state.value.phase == NearbyPhase.FINISHED }
        assertEquals(NearbyRadioError.BLUETOOTH_OFF, handoff.state.value.error)
        // Po zapnutí Bluetooth jde začít znovu.
        handoff.start()
        waitFor("finished again") { handoff.state.value.phase == NearbyPhase.FINISHED }
    }

    @Test
    fun advertRoundTripsAndRejectsForeignData() {
        val advert = NearbyAdvert(canScan = true, psm = 0x00C1, token = "0123456789ab")
        val bytes = advert.encode()
        assertEquals(advert, NearbyAdvert.decode(bytes))
        // Ohlášení BLE má 31 bajtů: 3 příznaky + 18 hlavička služby + nejvýš 10 našich.
        assertTrue(bytes.size <= 10)
        assertNull(NearbyAdvert.decode(null))
        assertNull(NearbyAdvert.decode(bytes.copyOf(5)))
        assertNull(NearbyAdvert.decode(bytes.copyOf().also { it[0] = 9 }))
    }

    @Test
    fun exactlyOneSideConnects() {
        fun ad(token: String, scan: Boolean = true) = NearbyAdvert(scan, 1, token)
        assertTrue(NearbyHandoff.shouldCall("bb", ownVisible = true, ad("aa")))
        assertFalse(NearbyHandoff.shouldCall("aa", ownVisible = true, ad("bb")))
        assertTrue(NearbyHandoff.shouldCall("aa", ownVisible = true, ad("bb", scan = false)))
        assertTrue(NearbyHandoff.shouldCall("aa", ownVisible = false, ad("bb")))
    }
}
