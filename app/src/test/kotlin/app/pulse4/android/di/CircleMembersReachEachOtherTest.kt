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
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Category
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.MemberKey
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.ui.GrantEditor
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Review H2-V01: members of a circle reach each other although each of them paired only with the admin. Every
 * device is a real [ReticulumBridge] (own identity, own LAN micro-server on loopback), a real Room database, the
 * real [ShareService] and the real [ReticulumTransport]; messages travel through the production send and receive
 * paths. The only shortcut is [Device.onSameWifiAs], which registers the LAN endpoint of a peer by hand.
 */
class CircleMembersReachEachOtherTest {
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    private val dirs = mutableListOf<File>()
    private val bridges = mutableListOf<ReticulumBridge>()
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L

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
    private inner class Device(val name: String, seedBase: Int) {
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
        )
        val transport = ReticulumTransport(bridge, settings, db, outbox) { buildGuardianConsentHandlers(share) }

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
    }

    /** Admin pairs (both ways) with Me and with Carl and creates a circle of the three. Me and Carl never met. */
    private fun circleOfThree(): Triple<Device, Device, Device> {
        val admin = Device("spravce", 1)
        val me = Device("ja", 61)
        val carl = Device("karel", 121)
        listOf(admin, me, carl).forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }
        admin.scanQrOf(me); me.scanQrOf(admin)
        admin.scanQrOf(carl); carl.scanQrOf(admin)
        admin.onSameWifiAs(me, carl); me.onSameWifiAs(admin, carl); carl.onSameWifiAs(admin, me)

        admin.share.saveAndBroadcastGroup(Group(GROUP_ID, "Běžci", admin.id, admin.id, setOf(admin.id, me.id, carl.id), 1))
        admin.pump(now)
        me.processIncoming(); carl.processIncoming()
        assertNotNull(me.share.groups()[GROUP_ID], "precondition: the circle reached Me")
        assertNotNull(carl.share.groups()[GROUP_ID], "precondition: the circle reached Carl")
        return Triple(admin, me, carl)
    }

    /** [who] turns on "Spánek" for the circle the way the circle screen does (only members it can reach). */
    private fun shareSleepToCircle(who: Device, at: Long = now): String {
        val group = assertNotNull(who.share.groups()[GROUP_ID])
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
        val unreachable = who.share.unpairedRecipients(GROUP_ID).toSet()
        val res = GrantEditor.toggleGroupCategory(
            activeGrants = emptyList(), groupId = group.id, category = Category.SLEEP, enable = true,
            targetRecipients = group.members - who.id - unreachable, ownerId = who.id, today = today, nowMs = at, sources = null,
            newGrantId = "grant-sleep-${who.name}",
        )
        who.share.saveGrantWithPolicy(assertIs<GrantEditor.GroupToggleResult.Save>(res).grant).getOrThrow()
        assertTrue(who.share.planAndEnqueue(at) > 0, "precondition: something was planned")
        return day.toString()
    }

    @Test
    fun `every member of a circle receives what another member shares to the circle`() {
        val (admin, me, carl) = circleOfThree()
        assertEquals(emptyList(), me.share.unpairedRecipients(GROUP_ID), "the admin passed Carl's key on to Me")
        assertEquals(admin.id, me.passedOnKeys().getValue(carl.id).vouchedBy)
        assertEquals("karel", me.passedOnKeys().getValue(carl.id).name)

        val day = shareSleepToCircle(me)
        me.pump(now)
        admin.processIncoming(); carl.processIncoming()
        me.processIncoming()

        assertEquals(listOf(day), admin.receivedDailyFrom(me))
        assertEquals(listOf(day), carl.receivedDailyFrom(me), "Me's outbox for Carl: ${me.outboxSummary(carl.id)}")
        assertTrue(me.db.outbox().all().filter { it.recipient == carl.id }.all { it.state == "ACKED" }, me.outboxSummary(carl.id))
    }

    @Test
    fun `a member that only the admin paired with shares back`() {
        val (admin, me, carl) = circleOfThree()
        val day = shareSleepToCircle(carl)
        carl.pump(now)
        admin.processIncoming(); me.processIncoming()
        carl.processIncoming()

        assertEquals(listOf(day), me.receivedDailyFrom(carl), "Carl's outbox for Me: ${carl.outboxSummary(me.id)}")
        assertEquals(listOf(day), admin.receivedDailyFrom(carl))
    }

    @Test
    fun `a member removed from the circle gets nothing more and is no longer heard`() {
        val (admin, me, carl) = circleOfThree()
        shareSleepToCircle(me)
        me.pump(now)
        carl.processIncoming(); me.processIncoming()

        admin.share.removeMemberFromGroup(admin.share.groups().getValue(GROUP_ID), carl.id).getOrThrow()
        admin.pump(now + 1)
        me.processIncoming(); carl.processIncoming()
        assertFalse(carl.id in me.share.groups().getValue(GROUP_ID).members, "precondition: Me took the removal")

        // A new day of Me goes to the admin only.
        val nextDay = LocalDate.now(ZoneId.of(me.settings.zoneId)).toString()
        val startMs = LocalDate.parse(nextDay).atTime(1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        me.db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-2", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-2",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + hour, value = 20_000.0,
                    zoneId = "UTC", localDate = nextDay, quality = Quality.OK,
                ).toRow(),
            ),
        )
        me.share.planAndEnqueue(now + 2)
        assertTrue(me.db.outbox().all().none { it.recipient == carl.id && it.kind == "projection.upsert" && it.objectId == nextDay }, me.outboxSummary(carl.id))

        // Carl is no longer a member: what it sends now is not taken (only the removal of what it shared would be).
        val carlUpsert = app.pulse4.sync.MessageBuilder(carl.id).build(
            me.id, app.pulse4.sync.Kinds.PROJECTION_UPSERT, "daily", nextDay, 9, "{\"sleep\":1}", now + 3,
        )
        val rx = app.pulse4.sync.Receiver(me.id, app.pulse4.android.data.RoomReceiverStore(me.db), app.pulse4.sync.BuiltInHandlers.all(), { _, _ -> })
        val outcome = rx.receive(carl.id, app.pulse4.sync.Wire.encode(carlUpsert), now + 3)
        assertEquals(app.pulse4.sync.RejectReason.UNKNOWN_CONTACT, assertIs<app.pulse4.sync.Outcome.Rejected>(outcome).reason)
        assertEquals(app.pulse4.sync.Kinds.circleCleanup, app.pulse4.android.data.RoomReceiverStore(me.db).kindsFromCircleMember(carl.id, me.id))
    }

    @Test
    fun `a circle made before keys were passed on gets them with the admin's next share run`() {
        val (admin, me, carl) = circleOfThree()
        // As if the circle had come from a release without keys: nobody knows anybody's key, nothing was sent.
        me.settings.put(CircleMemberKeys.KEY, "[]")
        carl.settings.put(CircleMemberKeys.KEY, "[]")
        admin.settings.put(CircleKeyring.KEYS_SENT_KEY, "{}")
        assertEquals(listOf(carl.id), me.share.unpairedRecipients(GROUP_ID))

        admin.share.planAndEnqueue(now + 1)
        admin.pump(now + 1)
        me.processIncoming(); carl.processIncoming()

        assertEquals(emptyList(), me.share.unpairedRecipients(GROUP_ID))
        assertEquals(emptyList(), carl.share.unpairedRecipients(GROUP_ID))
        // The next run sends nothing again: the keys did not change.
        val queued = admin.db.outbox().all().size
        admin.share.planAndEnqueue(now + 2)
        assertEquals(queued, admin.db.outbox().all().size)
    }

    @Test
    fun `only an admin vouches and only for a key that belongs to the member`() {
        val (admin, me, carl) = circleOfThree()
        val stranger = Device("cizi", 181)
        me.settings.put(CircleMemberKeys.KEY, "[]")
        val group = me.share.groups().getValue(GROUP_ID)
        fun payload(keys: Map<String, MemberKey>) = CircleWire.encode(group, CircleMerge.unchanged(group), keys)

        // Carl is a plain member: it cannot vouch for anybody.
        assertEquals(0, me.share.circleKeys.importFrom(me.id, carl.id, group, payload(mapOf(admin.id to MemberKey(admin.info.publicKeyB64))), now))
        // The admin cannot pass a stranger's key off as Carl's, nor vouch for someone outside the circle.
        assertEquals(0, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(carl.id to MemberKey(stranger.info.publicKeyB64))), now))
        assertEquals(0, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(stranger.id to MemberKey(stranger.info.publicKeyB64))), now))
        assertTrue(me.passedOnKeys().isEmpty())
        assertEquals(1, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(carl.id to MemberKey(carl.info.publicKeyB64, "Karel"))), now))

        // An invited member (a minor waiting for its guardian) is not passed on until it joins.
        val withInvited = admin.share.groups().getValue(GROUP_ID).let { it.copy(members = it.members + stranger.id, invited = setOf(stranger.id)) }
        admin.scanQrOf(stranger)
        assertEquals(setOf(me.id, carl.id), admin.share.circleKeys.vouchable(withInvited, admin.id).keys)
        assertEquals(setOf(me.id, carl.id, stranger.id), admin.share.circleKeys.vouchable(withInvited.copy(invited = emptySet()), admin.id).keys)
        assertTrue(me.share.circleKeys.vouchable(group, me.id).isEmpty(), "a plain member passes nothing on")
    }

    @Test
    fun `a member added back after its phone dropped what the others shared gets it again`() {
        val (admin, me, carl) = circleOfThree()
        val day = shareSleepToCircle(me)
        me.pump(now)
        admin.processIncoming(); carl.processIncoming()
        me.processIncoming()
        assertEquals(listOf(day), carl.receivedDailyFrom(me), "precondition: Carl got Me's day")

        // The admin removes Carl. Me is away and takes the update only later.
        admin.share.removeMemberFromGroup(admin.share.groups().getValue(GROUP_ID), carl.id).getOrThrow()
        admin.pump(now + 1)
        carl.processIncoming()
        // Two weeks later Carl's phone drops Me's key and what Me shared with it (they share no circle any more).
        val day15 = 15 * 24 * hour
        carl.share.planAndEnqueue(now + 2)
        carl.share.planAndEnqueue(now + 2 + day15)
        assertEquals(emptyList(), carl.receivedDailyFrom(me), "precondition: Carl's phone dropped Me's data with Me's key")

        // The admin adds Carl back; Me takes the removal and the return together and keeps sharing with Carl.
        val back = now + 3 + day15
        admin.share.addMemberToGroup(GROUP_ID, carl.id).getOrThrow()
        admin.pump(back)
        carl.processIncoming(); me.processIncoming()
        val narrowed = me.share.grants().single { it.id == "grant-sleep-${me.name}" }
        me.share.saveGrantWithPolicy(narrowed.copy(recipients = narrowed.recipients + carl.id)).getOrThrow()
        me.share.planAndEnqueue(back + 1)
        carl.pump(back + 1)
        me.pump(back + 1)
        carl.processIncoming()

        assertEquals(listOf(day), carl.receivedDailyFrom(me), "Carl is a member again; Me's outbox for Carl: ${me.outboxSummary(carl.id)}")
    }

    private companion object {
        const val GROUP_ID = "circle-runners"
    }
}
