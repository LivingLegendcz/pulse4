package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toRow
import app.pulse4.android.reticulum.BridgeEvent
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.android.reticulum.ReticulumTransport
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.Category
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.ui.GrantEditor
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phones for circle tests that go through the real transport: every [Device] is a real [ReticulumBridge] (own
 * identity, own LAN micro-server on loopback), a real Room database, the real [ShareService] and the real
 * [ReticulumTransport]; messages travel through the production send and receive paths. The only shortcut is
 * [Device.onSameWifiAs], which registers the LAN endpoint of a peer by hand.
 */
abstract class CircleBridgeWorld {
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    private val dirs = mutableListOf<File>()
    private val bridges = mutableListOf<ReticulumBridge>()
    protected val now = System.currentTimeMillis()
    protected val hour = 3_600_000L

    @AfterTest
    fun tearDown() {
        bridges.forEach { b -> runCatching { b.stop() } }
        openDbs.forEach { (db, f) ->
            runCatching { db.close() }
            f.delete()
            File("${f.absolutePath}-wal").delete()
            File("${f.absolutePath}-shm").delete()
        }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun newDb(): AppDatabase {
        val dbFile = File.createTempFile("pulse4-circle-keys-", ".db").also { it.delete() }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val db = Room.databaseBuilder(ctx, AppDatabase::class.java, dbFile.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .allowMainThreadQueries()
            .build()
        openDbs += db to dbFile
        return db
    }

    private fun newDir(tag: String): File = Files.createTempDirectory("pulse4-circle-keys-$tag").toFile().also { dirs += it }

    /** A full device: identity + bridge + database + sharing service + transport. */
    protected inner class Device(val name: String, seedBase: Int) {
        private val seed = ByteArray(32) { (it + seedBase).toByte() }
        val bridge = ReticulumBridge(
            context = null,
            secrets = null,
            settings = null,
            filesDirOverride = newDir(name),
            identitySeedOverride = seed,
            propagationNodeOverride = { "" },
            networkModeOverride = { NetworkMode.MANUAL },
        ).also { bridges += it }
        val info = bridge.ensureStarted()
        val id: String = info.deliveryHash
        val db = newDb()
        val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val share = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = outbox,
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { id },
            signDetached = { E2eeCrypto.signDetached(seed, it) },
            onDropContactKey = { bridge.removeContact(it) },
            ownPublicKey = { info.publicKeyB64 },
        )
        val transport = ReticulumTransport(
            bridge, settings, db, outbox,
            // As ServiceLocator wires it: what handlers left for after their transaction is done right away.
            afterReceive = { share.drainPendingRevokes() },
        ) { buildGuardianConsentHandlers(share) }

        fun contactRow() = ContactRow(id, name, info.publicKeyB64, Pairing.fingerprint(info.publicKeyB64), now)

        /** "Přidat kontakt" in the pairing dialog: changes this device only. */
        fun scanQrOf(other: Device) {
            bridge.addContact(other.info.publicKeyB64)
            db.contacts().upsert(other.contactRow())
        }

        fun onSameWifiAs(vararg others: Device) = others.forEach {
            bridge.registerLocalPeer(it.id, "http://127.0.0.1:${it.info.localPort}")
        }

        fun pump(at: Long) = transport.pump(at, windowMs = 0)

        /** What `bridge.onEventReceived = { transport.processEvent(it) }` does in ServiceLocator. */
        fun processIncoming(): Int {
            val events = bridge.drainEvents()
            events.forEach { transport.processEvent(it) }
            return events.count { it is BridgeEvent.Message }
        }

        fun outboxSummary(recipient: String): String = db.outbox().all().filter { it.recipient == recipient }
            .joinToString("; ") { "${it.kind} ${it.objectType}/${it.objectId} state=${it.state} lastError=${it.lastError}" }
            .ifEmpty { "(no item)" }

        fun receivedDailyFrom(author: Device) =
            db.inbox().allReceivedNow().filter { it.author == author.id && it.objectType == "daily" }.map { it.objectId }

        fun passedOnKeys() = CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).associateBy { it.identity }

        /** An adult user; both devices scanned each other's QR code and sit on the same Wi-Fi. */
        fun pairedWith(vararg others: Device) = others.forEach { other ->
            scanQrOf(other); other.scanQrOf(this)
            onSameWifiAs(other); other.onSameWifiAs(this)
        }

        /** Sends what is queued, lets [others] take it, and takes their acknowledgements. */
        fun sendTo(at: Long, vararg others: Device) {
            pump(at)
            others.forEach { it.processIncoming() }
            others.forEach { it.pump(at) }
            processIncoming()
        }
    }

    /**
     * Lets [devices] exchange what they have queued for each other until nothing arrives any more. A newer version
     * of an object goes out only after the older one was acknowledged, so one round is often not enough.
     */
    protected fun settle(at: Long, vararg devices: Device) {
        repeat(SETTLE_ROUNDS) { round ->
            devices.forEach { it.pump(at + round) }
            if (devices.sumOf { it.processIncoming() } == 0) return
        }
    }

    /** [who] turns on "Spánek" for the circle [groupId] the way the circle screen does (only members it can reach). */
    protected fun shareSleepToCircle(who: Device, groupId: String, at: Long = now): String {
        val group = assertNotNull(who.share.groups()[groupId])
        val today = LocalDate.now(ZoneId.of(who.settings.zoneId))
        val day = today.minusDays(1)
        val startMs = day.atTime(6, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        who.db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-${who.name}", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-${who.name}",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + hour, value = 25_200.0,
                    zoneId = "UTC", localDate = day.toString(), quality = Quality.OK,
                ).toRow(),
            ),
        )
        val unreachable = who.share.unpairedRecipients(groupId).toSet()
        val res = GrantEditor.toggleGroupCategory(
            activeGrants = emptyList(), groupId = group.id, category = Category.SLEEP, enable = true,
            targetRecipients = group.members - who.id - unreachable, ownerId = who.id, today = today, nowMs = at, sources = null,
            newGrantId = "grant-sleep-${who.name}",
        )
        who.share.saveGrantWithPolicy(assertIs<GrantEditor.GroupToggleResult.Save>(res).grant).getOrThrow()
        assertTrue(who.share.planAndEnqueue(at) > 0, "precondition: something was planned")
        return day.toString()
    }

    private companion object {
        const val SETTLE_ROUNDS = 8
    }
}
