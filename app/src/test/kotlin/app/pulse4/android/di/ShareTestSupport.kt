package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.Settings
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.AgeState
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.builtins.ListSerializer

/**
 * Telefony pro testy sdílení: skutečná [ShareService], fronta a příjem nad Room (JDBC SQLite). Každý telefon má
 * vlastní databázi; „doručení“ mezi nimi dělá skutečný [Receiver] na obou stranách.
 */
internal class SharePhones : AutoCloseable {
    private val open = mutableListOf<Pair<AppDatabase, File>>()

    fun phone(
        self: String,
        vararg contacts: String,
        wrapData: (PulseDataAccess) -> PulseDataAccess = { it },
    ): SharePhone {
        val file = File.createTempFile("pulse4-share-", ".db").also { it.delete() }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val db = Room.databaseBuilder(ctx, AppDatabase::class.java, file.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .allowMainThreadQueries()
            .build()
        open += db to file
        val phone = SharePhone(self, db, wrapData)
        phone.share.declareAge(AgeState.ADULT, System.currentTimeMillis())
        for (c in contacts) phone.pairWith(c)
        return phone
    }

    /** Stejná databáze po ukončení a novém startu aplikace: nic z paměti procesu nepřežije. */
    fun restarted(phone: SharePhone): SharePhone = SharePhone(phone.self, phone.db, phone.wrapData)

    override fun close() {
        for ((db, file) in open) {
            runCatching { db.close() }
            file.delete()
            File("${file.absolutePath}-wal").delete()
            File("${file.absolutePath}-shm").delete()
        }
        open.clear()
    }
}

internal class SharePhone(
    val self: String,
    val db: AppDatabase,
    val wrapData: (PulseDataAccess) -> PulseDataAccess = { it },
) {
    val settings = Settings(db)
    val outbox = OutboxManager(RoomOutboxStore(db))
    private val ledger = RoomSentLedger(db)

    /** Identity, jejichž klíč aplikace zahodila v transportní vrstvě. */
    val droppedKeys = mutableListOf<String>()

    val share = ShareService(
        data = wrapData(RoomPulseDataAccess(db)),
        settings = RealShareSettingsAccess(settings),
        outbox = outbox,
        sentLedger = ledger,
        recordSent = { r, k, v, h -> ledger.record(r, k, v, h) },
        selfIdProvider = { self },
        signDetached = { ByteArray(64) { 1 } },
        onDropContactKey = { droppedKeys += it },
    )
    val receiver = Receiver(
        selfId = self,
        store = RoomReceiverStore(db),
        handlers = BuiltInHandlers.all().withProjectionSnapshotRequests(share),
        ackSink = AckSink { from, ack -> outbox.onAck(from, ack) },
    )

    val zone: ZoneId get() = ZoneId.of(settings.zoneId)
    val today: LocalDate get() = LocalDate.now(zone)

    fun pairWith(identity: String, verifiedAtMs: Long = 1) =
        db.contacts().upsert(ContactRow(identity, identity, "pub-$identity", "FP-$identity", verifiedAtMs))

    fun weight(id: String, day: LocalDate, kg: Double) = ObservationRow(
        id = id, provider = Provider.WITHINGS_API.name, accountId = "w", externalId = id, type = "WEIGHT",
        startUtcMs = day.atTime(7, 0).atZone(zone).toInstant().toEpochMilli(), endUtcMs = null, value = kg,
        zoneId = zone.id, localDate = day.toString(), quality = "OK", sourceVersion = 1, deleted = false,
    )

    fun putWeights(vararg rows: ObservationRow) = db.observations().upsert(rows.toList())

    fun putActivity(id: String, startMs: Long, track: List<TrackPoint> = emptyList()): Activity {
        val act = Activity(
            id = id, provider = Provider.GARMIN_PERSONAL, accountId = "a", externalId = id, sport = Sport.RUNNING,
            startUtcMs = startMs, zoneId = zone.id, totalTimeS = 1800.0, distanceM = 5000.0,
        )
        db.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))
        if (track.isNotEmpty()) putTrack(id, Wire.json.encodeToString(ListSerializer(TrackPoint.serializer()), track))
        return act
    }

    fun putTrack(activityId: String, json: String) = db.activities().upsertTrack(TrackRow(activityId, json))

    /** Všechno otevřené pro [recipient] je předáno a jeho aplikace to potvrdila (co dělá transport a ACK protistrany). */
    fun ackAllTo(recipient: String, nowMs: Long, status: Ack.Status = Ack.Status.ACCEPTED, reason: String? = null) {
        for (row in db.outbox().openRows().filter { it.recipient == recipient }) {
            outbox.onTransportResult(row.eventId, TransportResult.Handed, nowMs)
            outbox.onAck(recipient, Ack(row.eventId, status, reason), nowMs)
        }
    }

    /** Všechno splatné pro [recipient] propagation uzel uložil; příjemce si nic nevyzvedl. Vrací počet nahrání. */
    fun storeDueOnNode(recipient: String, nowMs: Long): Int {
        val due = outbox.due(nowMs, recipient = recipient)
        for (item in due) {
            outbox.markAttempt(item.eventId, nowMs, 30_000L)
            outbox.onTransportResult(item.eventId, TransportResult.StoredInPropagation, nowMs)
        }
        return due.size
    }

    fun rowsTo(recipient: String, objectId: String? = null): List<OutboxRow> =
        db.outbox().all().filter { it.recipient == recipient && (objectId == null || it.objectId == objectId) }

    fun openTo(recipient: String): List<OutboxRow> = db.outbox().openRows().filter { it.recipient == recipient }

    fun receivedFrom(author: String): List<String> =
        db.inbox().allReceivedNow().filter { it.author == author }.map { it.objectId }.sorted()
}

/**
 * Skutečná výměna: každou splatnou položku [from] zpracuje příjem [to] a potvrzení zpracuje příjem [from]
 * (tedy včetně kontroly, zda [from] odesílatele potvrzení ještě zná).
 */
internal fun exchange(from: SharePhone, to: SharePhone, nowMs: Long): List<Outcome> {
    val outcomes = mutableListOf<Outcome>()
    for (item in from.outbox.due(nowMs, recipient = to.self)) {
        from.outbox.onTransportResult(item.eventId, TransportResult.Handed, nowMs)
        val outcome = to.receiver.receive(from.self, item.wire, nowMs)
        outcomes += outcome
        outcome.ack?.let { from.receiver.receive(to.self, Wire.encode(it), nowMs) }
    }
    return outcomes
}
