package app.pulse4.android.di

import app.pulse4.android.data.ActivityDao
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.AreaStateDao
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.data.FamilyLinkDao
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.GrantDao
import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.IdAndJson
import app.pulse4.android.data.InboxDao
import app.pulse4.android.data.ObservationDao
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.OutboxDao
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.PendingRequestDao
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.ReceiptRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Sport
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Envelope
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.OutboxStore
import app.pulse4.sync.Receiver
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.SentLedger
import app.pulse4.sync.SentRecord
import app.pulse4.sync.Wire
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

class PackageBEProductionTest {

    private class FakeSettings(
        override var zoneId: String = "UTC",
        override var privacyZones: List<PrivacyZone> = emptyList(),
        ageState: AgeState = AgeState.ADULT,
        override var acceptWeightFromParent: Boolean = false,
        override var childRecipientIdentity: String = "",
    ) : ShareSettingsAccess {
        val raw = LinkedHashMap<String, String>().also { seedAge(it, ageState) }
        override fun getRaw(key: String): String? = raw[key]
        override fun put(key: String, value: String) { raw[key] = value }
    }

    private class FakeDataAccess : PulseDataAccess {
        val obsList = LinkedHashMap<String, ObservationRow>()
        val actMap = LinkedHashMap<String, ActivityRow>()
        val trackMap = LinkedHashMap<String, TrackRow>()
        val areaMap = LinkedHashMap<String, AreaStateRow>()
        val grantMap = LinkedHashMap<String, GrantRow>()
        val groupMap = LinkedHashMap<String, GroupRow>()
        val outboxMap = LinkedHashMap<String, OutboxRow>()
        val sentMap = LinkedHashMap<Pair<String, String>, SentRow>()
        val receivedList = mutableListOf<ReceivedRow>()
        val receiptMap = LinkedHashMap<String, ReceiptRow>()
        val familyLinkMap = LinkedHashMap<String, FamilyLinkRow>()
        val pendingReqMap = LinkedHashMap<String, PendingRequestRow>()

        private val obsDao = object : ObservationDao {
            override fun upsert(rows: List<ObservationRow>) { rows.forEach { obsList[it.id] = it } }
            override fun forDate(date: String) = obsList.values.filter { !it.deleted && it.localDate == date }.sortedBy { it.startUtcMs }
            override fun forRange(from: String, to: String) =
                obsList.values.filter { !it.deleted && (it.localDate ?: "") in from..to }.sortedBy { it.startUtcMs }
            override fun forTypeInRange(type: String, from: String, to: String) =
                obsList.values.filter { !it.deleted && it.type == type && (it.localDate ?: "") in from..to }.sortedBy { it.startUtcMs }
            override fun latest(type: String) = obsList.values.filter { !it.deleted && it.type == type }.maxByOrNull { it.startUtcMs }
            override fun latestRows(type: String, limit: Int) =
                obsList.values.filter { !it.deleted && it.type == type }.sortedByDescending { it.startUtcMs }.take(limit)
            override fun pagedForType(type: String, limit: Int, offset: Int) = emptyList<ObservationRow>()
            override fun countForType(type: String) = obsList.values.count { !it.deleted && it.type == type }
            override fun anyFlow(): Flow<Boolean> = emptyFlow()
            override fun series(type: String, from: String, to: String): Flow<List<ObservationRow>> = emptyFlow()
            override fun observeRevisionSince(from: String): Flow<String> = emptyFlow()
            override fun markDeleted(ids: List<String>) { ids.forEach { id -> obsList[id]?.let { obsList[id] = it.copy(deleted = true) } } }
            override fun byIds(ids: List<String>) = ids.mapNotNull { obsList[it] }
            override fun idsIn(provider: String, from: Long, to: Long) = emptyList<String>()
            override fun idsInForAccount(provider: String, accountId: String, from: Long, to: Long) = emptyList<String>()
            override fun idsForAccount(provider: String, accountId: String) = emptyList<String>()
            override fun deleteLegacyCombinedEcg() = 0
            override fun ofTypesIncludingDeleted(types: List<String>, from: String, to: String) = emptyList<ObservationRow>()
            override fun confirm(id: String) {}
            override fun datesWithData(from: String, to: String) =
                obsList.values.filter { !it.deleted && it.localDate != null && it.localDate in from..to }.mapNotNull { it.localDate }.distinct()
            override fun deleteSyntheticHistory() {}
            override fun idsInWriteOrder(types: List<String>): List<String> = emptyList()
            override fun purgeDeletedBefore(beforeUtcMs: Long) = 0
        }

        private val actDao = object : ActivityDao {
            override fun upsert(row: ActivityRow) { actMap[row.id] = row }
            override fun upsertTrack(row: TrackRow) { trackMap[row.activityId] = row }
            override fun upsertTrackStored(row: TrackRow) { upsertTrack(row) }
            override fun trackStored(id: String) = track(id)
            override fun all(): Flow<List<ActivityRow>> = emptyFlow()
            override fun allNow() = actMap.values.sortedByDescending { it.startUtcMs }
            override fun latest() = actMap.values.maxByOrNull { it.startUtcMs }
            override fun allSummaries(): Flow<List<ActivitySummaryRow>> = emptyFlow()
            override fun allSummariesNow() = emptyList<ActivitySummaryRow>()
            override fun recentSummaries(limit: Int): Flow<List<ActivitySummaryRow>> = emptyFlow()
            override fun recentSummariesNow(limit: Int) = emptyList<ActivitySummaryRow>()
            override fun unbackfilled(limit: Int) = emptyList<IdAndJson>()
            override fun markBackfillFailed(id: String) {}
            override fun updateSummary(
                id: String, title: String, distanceM: Double?, movingTimeS: Double?, ascentM: Double?,
                avgHeartRate: Int?, maxHeartRate: Int?, caloriesKcal: Double?, aerobicTe: Double?,
                anaerobicTe: Double?, trainingLoad: Double?, avgPowerW: Double?, avgCadence: Double?, zoneId: String?,
            ) {}
            override fun since(from: Long) = actMap.values.filter { it.startUtcMs >= from }.sortedByDescending { it.startUtcMs }
            override fun get(id: String) = actMap[id]
            override fun allIds() = actMap.values.sortedByDescending { it.startUtcMs }.map { it.id }
            override fun track(id: String) = trackMap[id]
            override fun count() = actMap.size
            override fun anyFlow(): Flow<Boolean> = emptyFlow()
            override fun deleteAll() { actMap.clear() }
            override fun deleteAllTracks() { trackMap.clear() }
            override fun between(fromMs: Long, toMs: Long) = actMap.values.filter { it.startUtcMs in fromMs..toMs }
            override fun delete(id: String) { actMap.remove(id) }
            override fun deleteTrack(id: String) { trackMap.remove(id) }
        }

        private val areaDao = object : AreaStateDao {
            override fun put(row: AreaStateRow) { areaMap[row.area] = row }
            override fun get(area: String) = areaMap[area]
            override fun all(): Flow<List<AreaStateRow>> = emptyFlow()
        }

        private val grantDao = object : GrantDao {
            override fun upsert(row: GrantRow) { grantMap[row.id] = row }
            override fun all(): Flow<List<GrantRow>> = emptyFlow()
            override fun allNow() = grantMap.values.toList()
            override fun activeNow() = grantMap.values.filter { !it.revoked }
            override fun get(id: String) = grantMap[id]
            override fun upsertGroup(row: GroupRow) { groupMap[row.id] = row }
            override fun groups(): Flow<List<GroupRow>> = emptyFlow()
            override fun groupsNow() = groupMap.values.toList()
            override fun group(id: String) = groupMap[id]
            override fun deleteGroup(id: String) { groupMap.remove(id) }
            override fun deleteAllGroups() { groupMap.clear() }
            override fun deleteAllGrants() { grantMap.clear() }
        }

        private val outboxDao = object : OutboxDao {
            override fun insert(row: OutboxRow) { outboxMap[row.eventId] = row }
            override fun update(row: OutboxRow) { outboxMap[row.eventId] = row }
            override fun find(id: String) = outboxMap[id]
            override fun all() = outboxMap.values.toList()
            override fun oldestWaitingInPhone(): Long? = null
            override fun recent(): Flow<List<OutboxRow>> = emptyFlow()
            override fun purge(before: Long) {}
            override fun purgeFinished(before: Long) = 0
            override fun purgeParked(before: Long) = 0
            override fun countAwaitingPeerUpgrade() = 0
            override fun awaitingPeerUpgrade() = emptyList<OutboxRow>()
            override fun openRows() = all().filter { it.state in setOf("QUEUED", "HANDED_TO_TRANSPORT", "STORED_IN_PROPAGATION") }
            override fun terminalKeys() = emptyList<app.pulse4.android.data.OutboxKey>()
            override fun deleteAcked(): Int {
                val ids = outboxMap.values.filter { it.state == "ACKED" }.map { it.eventId }
                ids.forEach { outboxMap.remove(it) }
                return ids.size
            }
            override fun deleteAll() { outboxMap.clear() }
        }

        private val inboxDao = object : InboxDao {
            override fun receiptHash(id: String) = receiptMap[id]?.contentHash
            override fun receiptHashBy(id: String, a: String) = receiptMap[id]?.takeIf { it.author == a }?.contentHash
            override fun insertReceipt(row: ReceiptRow) { receiptMap[row.eventId] = row }
            override fun version(a: String, t: String, i: String) =
                receivedList.firstOrNull { it.author == a && it.objectType == t && it.objectId == i }?.version
            override fun received(a: String, t: String, i: String) =
                receivedList.firstOrNull { it.author == a && it.objectType == t && it.objectId == i }
            override fun putObject(row: ReceivedRow) {
                receivedList.removeAll { it.author == row.author && it.objectType == row.objectType && it.objectId == row.objectId }
                receivedList += row
            }
            override fun removeObject(a: String, t: String, i: String) {
                receivedList.removeAll { it.author == a && it.objectType == t && it.objectId == i }
            }
            override fun objects(t: String): Flow<List<ReceivedRow>> = emptyFlow()
            override fun objectsNow(t: String) = receivedList.filter { it.objectType == t }
            override fun objectsOf(a: String, t: String): Flow<List<ReceivedRow>> = emptyFlow()
            override fun sent(r: String, k: String) = sentMap[r to k]
            override fun allSentNow() = sentMap.values.toList()
            override fun allReceivedNow() = receivedList.toList()
            override fun updateReceiptAuthor(oldAuthor: String, newAuthor: String) {}
            override fun putSent(row: SentRow) { sentMap[row.recipient to row.objectKey] = row }
            override fun deleteSent(r: String, k: String) { sentMap.remove(r to k) }
            override fun removeAllFrom(a: String) { receivedList.removeAll { it.author == a } }
            override fun lastReceived(a: String) = null
            override fun lastReceiptMark(a: String) = null
            override fun lastReceivedFlow(a: String): Flow<Long?> = emptyFlow()
            override fun lastThereBefore(beforeMs: Long): Long? = null
            override fun notePresence(row: ReceiptRow): Long = 0L
            override fun deleteAll() { receivedList.clear() }
            override fun deleteAllReceipts() { receiptMap.clear() }
            override fun pruneReceipts(before: Long) = 0
            override fun tombstoneVersion(a: String, t: String, i: String): Long? = null
            override fun putTombstone(row: app.pulse4.android.data.ReceivedTombstoneRow) {}
            override fun deleteTombstone(a: String, t: String, i: String) {}
            override fun pruneTombstones(before: Long) = 0
            override fun deleteAllTombstones() {}
            override fun deleteAllSent() { sentMap.clear() }
        }

        private val familyDao = object : FamilyLinkDao {
            override fun all(): Flow<List<FamilyLinkRow>> = emptyFlow()
            override fun allNow() = familyLinkMap.values.toList()
            override fun get(id: String) = familyLinkMap[id]
            override fun upsert(row: FamilyLinkRow) { familyLinkMap[row.id] = row }
            override fun delete(id: String) { familyLinkMap.remove(id) }
        }

        private val pendingDao = object : PendingRequestDao {
            override fun all(): Flow<List<PendingRequestRow>> = emptyFlow()
            override fun allNow() = pendingReqMap.values.toList()
            override fun pendingNow() = pendingReqMap.values.filter { it.status == "PENDING" }
            override fun get(id: String) = pendingReqMap[id]
            override fun upsert(row: PendingRequestRow) { pendingReqMap[row.id] = row }
            override fun delete(id: String) { pendingReqMap.remove(id) }
        }

        override fun observations() = obsDao
        override fun activities() = actDao
        override fun areaStates() = areaDao
        override fun grants() = grantDao
        override fun outbox() = outboxDao
        override fun inbox() = inboxDao
        override fun familyLinks() = familyDao
        override fun pendingRequests() = pendingDao
        val contactDao = InMemoryContactDao()
        val consentDao = InMemoryGuardianConsentDao()
        override fun contacts() = contactDao
        override fun guardianConsents() = consentDao
    }

    private fun buildOutbox(data: FakeDataAccess): OutboxManager {
        val store = object : OutboxStore {
            override fun insert(item: OutboxItem) = data.outbox().insert(item.toRow())
            override fun update(item: OutboxItem) = data.outbox().update(item.toRow())
            override fun find(eventId: String) = data.outbox().find(eventId)?.toItem()
            override fun all() = data.outbox().all().map { it.toItem() }

            private fun OutboxItem.toRow(): OutboxRow {
                val refs = effectiveGrantRefs.takeIf { it.isNotEmpty() }?.joinToString(",")
                return OutboxRow(
                    eventId, recipient, kind, objectType, objectId, objectVersion, refs, wire,
                    createdAtMs, state.name, attempts, nextAttemptAtMs, lastError,
                )
            }

            private fun OutboxRow.toItem(): OutboxItem {
                val refs = parseGrantRefs(grantId)
                return OutboxItem(
                    eventId, recipient, kind, objectType, objectId, objectVersion, refs.firstOrNull(), wire,
                    createdAtMs, DeliveryState.valueOf(state), attempts, nextAttemptAtMs, lastError, refs,
                )
            }
        }
        return OutboxManager(
            store = store,
            onPermissionDenied = { recipient, objectKey ->
                if (!objectKey.startsWith("own_weight/")) {
                    data.inbox().sent(recipient, objectKey)?.let { row ->
                        data.inbox().putSent(row.copy(contentHash = ""))
                    }
                }
            },
        )
    }

    private fun buildShareService(
        data: FakeDataAccess,
        settings: FakeSettings,
        outbox: OutboxManager,
        selfId: String = "alice",
    ): ShareService {
        val ledger = object : SentLedger {
            override fun last(recipient: String, objectKey: String) =
                data.inbox().sent(recipient, objectKey)?.let { SentRecord(it.version, it.contentHash) }
        }
        // Sdílí se jen se spárovanými kontakty; příjemci použití v testech proto musí mezi kontakty být.
        for (id in listOf("bob", "parent-1")) data.contacts().upsert(app.pulse4.android.data.ContactRow(id, id, "pub-$id", "FP-$id", 1L))
        return ShareService(
            data = data,
            settings = settings,
            outbox = outbox,
            sentLedger = ledger,
            recordSent = { r, k, v, h -> data.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { selfId },
        )
    }

    private val dummyReceiverStore = object : ReceiverStore {
        override fun <T> inTransaction(block: () -> T): T = block()
        override fun isVerifiedContact(identity: String) = true
        override fun receiptHash(eventId: String): String? = null
        override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) {}
        override fun objectVersion(author: String, objectType: String, objectId: String): Long? = null
        override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) {}
        override fun removeObject(author: String, objectType: String, objectId: String, version: Long) {}
        override fun group(groupId: String): Group? = null
        override fun putGroup(group: Group) {}
    }

    private fun obsRow(
        id: String,
        type: MetricType,
        value: Double,
        date: LocalDate,
        hour: Int = 8,
        provider: Provider = Provider.GARMIN_PERSONAL,
        quality: Quality = Quality.OK,
    ): ObservationRow {
        val ms = date.atTime(hour, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        return MetricObservation(
            id = id,
            provider = provider,
            accountId = "acc",
            externalId = id,
            type = type,
            startUtcMs = ms,
            endUtcMs = ms + 3600_000L,
            value = value,
            zoneId = "UTC",
            localDate = date.toString(),
            quality = quality,
        ).toRow()
    }

    private fun ackAllDue(outbox: OutboxManager, nowMs: Long) {
        for (item in outbox.due(nowMs)) {
            outbox.onAck(item.recipient, Ack(item.eventId, Ack.Status.ACCEPTED))
        }
    }

    @Test
    fun `N-1 revoke g1 sends REMOVE for sleep-only day and ACT_EXACT_TIME-only key while resending merged day vN+1`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC")
        val outbox = buildOutbox(data)
        val service = buildShareService(data, settings, outbox, selfId = "alice")

        val today = LocalDate.now(ZoneId.of("UTC"))
        val sleepOnlyDay = today.minusDays(2)
        val bothDay = today.minusDays(1)
        val now = today.atTime(12, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()

        data.observations().upsert(
            listOf(
                obsRow("s1", MetricType.SLEEP_DURATION, 25_200.0, sleepOnlyDay),
                obsRow("s2", MetricType.SLEEP_DURATION, 26_000.0, bothDay),
                obsRow("w2", MetricType.WEIGHT, 72.5, bothDay),
            )
        )
        val actMs = bothDay.atTime(10, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val act = Activity(
            id = "act-1", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "act-1",
            sport = Sport.RUNNING, startUtcMs = actMs, zoneId = "UTC", totalTimeS = 1800.0, distanceM = 5000.0,
        )
        data.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))

        val g1SleepAndAct = ShareGrant(
            id = "g1", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION, Field.ACT_SUMMARY),
            scope = TimeScope.continuousFrom(today.minusDays(10)), createdAtMs = now,
        )
        val g2WeightAndExactTime = ShareGrant(
            id = "g2", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.WEIGHT, Field.ACT_EXACT_TIME),
            scope = TimeScope.continuousFrom(today.minusDays(10)), createdAtMs = now,
        )
        service.saveGrantWithPolicy(g1SleepAndAct).getOrThrow()
        service.saveGrantWithPolicy(g2WeightAndExactTime).getOrThrow()

        service.planAndEnqueue(now)
        val initialDue = outbox.due(now)
        assertEquals(
            setOf("daily/$sleepOnlyDay", "daily/$bothDay", "activity/act-1"),
            initialDue.map { it.objectKey }.toSet(),
        )
        // N-6: merged daily/$bothDay carries BOTH contributing grantRefs
        val mergedDailyItem = initialDue.first { it.objectKey == "daily/$bothDay" }
        assertEquals(setOf("g1", "g2"), mergedDailyItem.effectiveGrantRefs)
        // Sleep-only day only had g1 contributing
        val sleepOnlyItem = initialDue.first { it.objectKey == "daily/$sleepOnlyDay" }
        assertEquals(setOf("g1"), sleepOnlyItem.effectiveGrantRefs)
        ackAllDue(outbox, now)

        // Revoke g1:
        // - daily/sleepOnlyDay has only g2 (WEIGHT) left -> WEIGHT projects null on sleep-only day -> PROJECTION_REMOVE MUST be queued!
        // - activity/act-1 has only g2 (ACT_EXACT_TIME-only, no ACT_SUMMARY) left -> ActivityProjector returns null -> PROJECTION_REMOVE MUST be queued!
        // - daily/bothDay still has WEIGHT -> NO PROJECTION_REMOVE; subsequent planAndEnqueue emits upsert version 2 without SLEEP_DURATION!
        val t2 = now + 5_000L
        service.revoke("g1", t2)

        val dueAfterRevoke = outbox.due(t2)
        val removes = dueAfterRevoke.filter { it.kind == Kinds.PROJECTION_REMOVE }
        assertEquals(setOf("daily/$sleepOnlyDay", "activity/act-1"), removes.map { it.objectKey }.toSet())

        service.planAndEnqueue(t2 + 1_000L)
        val dueAfterReplan = outbox.due(t2 + 1_000L)
        val bothUpsert = dueAfterReplan.single { it.kind == Kinds.PROJECTION_UPSERT && it.objectKey == "daily/$bothDay" }
        assertEquals(2L, bothUpsert.objectVersion)
        val payloadStr = Wire.decode(bothUpsert.wire)!!.payload
        assertTrue(payloadStr.contains("WEIGHT"))
        assertFalse(payloadStr.contains("SLEEP_DURATION"))
    }

    @Test
    fun `N-1 and N-6 revoking non-primary grant updates merged daily and activity and cancelForGrant works`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC")
        val outbox = buildOutbox(data)
        val service = buildShareService(data, settings, outbox, selfId = "alice")

        val today = LocalDate.now(ZoneId.of("UTC"))
        val day = today.minusDays(1)
        val now = today.atTime(12, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()

        data.observations().upsert(
            listOf(
                obsRow("s1", MetricType.SLEEP_DURATION, 24_000.0, day),
                obsRow("w1", MetricType.WEIGHT, 70.0, day),
            )
        )
        val actMs = day.atTime(9, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val act = Activity(
            id = "act-route", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "act-route",
            sport = Sport.CYCLING, startUtcMs = actMs, zoneId = "UTC", totalTimeS = 3600.0, distanceM = 20_000.0,
        )
        data.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))

        // Alphabetically: "g1" < "g2", so "g2" is non-primary
        val g1 = ShareGrant(
            id = "g1", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION, Field.ACT_SUMMARY),
            scope = TimeScope.continuousFrom(today.minusDays(10)), createdAtMs = now,
        )
        val g2 = ShareGrant(
            id = "g2", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.WEIGHT, Field.ACT_CHARTS),
            scope = TimeScope.continuousFrom(today.minusDays(10)), createdAtMs = now,
        )
        service.saveGrantWithPolicy(g1).getOrThrow()
        service.saveGrantWithPolicy(g2).getOrThrow()

        service.planAndEnqueue(now)
        val actItem = outbox.due(now).first { it.objectKey == "activity/act-route" }
        assertEquals(setOf("g1", "g2"), actItem.effectiveGrantRefs)
        assertTrue(settings.getRaw("delivered_keys.g2")?.contains("daily/$day") == true)
        assertTrue(settings.getRaw("delivered_keys.g2")?.contains("activity/act-route") == true)

        // Revoke non-primary grant BEFORE delivery -> queued merged items referencing g2 are cancelled, then replan sends g1-only
        service.revoke("g2", now + 100L)
        assertEquals(DeliveryState.CANCELLED, data.outbox().find(actItem.eventId)?.let { DeliveryState.valueOf(it.state) })

        // Re-grant g2 and deliver, then revoke non-primary g2 AFTER ACK -> daily/day gets v2 without WEIGHT
        val g2b = g2.copy(id = "g2b")
        service.saveGrantWithPolicy(g2b).getOrThrow()
        service.planAndEnqueue(now + 200L)
        ackAllDue(outbox, now + 200L)
        val prevVer = data.inbox().sent("bob", "daily/$day")!!.version

        service.revoke("g2b", now + 500L)
        assertTrue(outbox.due(now + 500L).none { it.kind == Kinds.PROJECTION_REMOVE })
        service.planAndEnqueue(now + 600L)
        val updatedDaily = outbox.due(now + 600L).single { it.objectKey == "daily/$day" }
        assertEquals(prevVer + 1L, updatedDaily.objectVersion)
        val payload = Wire.decode(updatedDaily.wire)!!.payload
        assertTrue(payload.contains("SLEEP_DURATION"))
        assertFalse(payload.contains("WEIGHT"))
    }

    @Test
    fun `N-2 global profile edit adding category emits zero REMOVEs and supersedes pending remove`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC")
        val outbox = buildOutbox(data)
        val service = buildShareService(data, settings, outbox, selfId = "alice")

        val today = LocalDate.now(ZoneId.of("UTC"))
        val day = today.minusDays(1)
        val now = today.atTime(12, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        data.observations().upsert(
            listOf(
                obsRow("s1", MetricType.SLEEP_DURATION, 25_000.0, day),
                obsRow("w1", MetricType.WEIGHT, 75.0, day),
            )
        )
        val oldGrant = ShareGrant(
            id = "direct-1", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION), scope = TimeScope.continuousFrom(today.minusDays(7)), createdAtMs = now,
        )
        service.saveGrantWithPolicy(oldGrant).getOrThrow()
        service.planAndEnqueue(now)
        ackAllDue(outbox, now)

        val expandedGrant = oldGrant.copy(
            id = "direct-2",
            fields = setOf(Field.SLEEP_DURATION, Field.WEIGHT),
            createdAtMs = now + 1000L,
        )
        val res = service.saveGlobalDirectProfile(expandedGrant, listOf(oldGrant), nowMs = now + 1000L)
        assertTrue(res.isSuccess)
        assertTrue(data.grants().get("direct-1")!!.revoked)
        assertFalse(data.grants().get("direct-2")!!.revoked)

        val allDue = outbox.due(now + 1000L)
        assertTrue(allDue.none { it.kind == Kinds.PROJECTION_REMOVE }, "Adding a category must emit zero PROJECTION_REMOVEs")
        val dailyUpsert = allDue.single { it.objectKey == "daily/$day" }
        assertEquals(2L, dailyUpsert.objectVersion)
        val payload = Wire.decode(dailyUpsert.wire)!!.payload
        assertTrue(payload.contains("SLEEP_DURATION"))
        assertTrue(payload.contains("WEIGHT"))
    }

    @Test
    fun `N-2 and RE-7 minor narrows global profile succeeds while unapproved expansion creates a request without revoking existing`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC", ageState = AgeState.MINOR)
        val outbox = buildOutbox(data)
        val service = buildShareService(data, settings, outbox, selfId = "child-1")

        val link = FamilyLinkPolicy.respond(
            FamilyLinkPolicy.createRequest("link-1", "parent-1", "child-1", AgeProfile.MINOR, 100L),
            responderId = "child-1", accept = true, nowMs = 200L,
        )
        data.familyLinks().upsert(
            FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link))
        )

        val today = LocalDate.now(ZoneId.of("UTC"))
        val now = 10_000L
        // A legacy grant (stored before guardian approvals existed): kept in the DB, not effective, never evidence.
        val existing = ShareGrant(
            id = "g-minor-1", ownerId = "child-1", recipients = setOf("parent-1"),
            fields = setOf(Field.SLEEP_DURATION, Field.WEIGHT),
            scope = TimeScope.continuousFrom(today.minusDays(7)), createdAtMs = now,
        )
        data.grants().upsert(GrantRow(existing.id, false, Wire.json.encodeToString(ShareGrant.serializer(), existing)))
        assertTrue(service.effectiveGrants(now).isEmpty())

        // Expand: not saved, nothing revoked, a PENDING guardian request is created and queued for the guardian.
        val expanded = existing.copy(id = "g-minor-expand", fields = setOf(Field.SLEEP_DURATION, Field.WEIGHT, Field.HRV_DAILY))
        val failExpand = service.saveGlobalDirectProfile(expanded, listOf(existing), nowMs = now + 100L)
        assertTrue(failExpand.isFailure)
        assertTrue(failExpand.exceptionOrNull() is ConsentPendingException)
        assertFalse(data.grants().get("g-minor-1")!!.revoked)
        assertNull(data.grants().get("g-minor-expand"))
        assertEquals(listOf("PENDING"), data.consentDao.map.values.map { it.status })
        assertEquals(listOf("parent-1"), outbox.due(now + 100L).filter { it.kind == Kinds.GUARDIAN_CONSENT_REQUEST }.map { it.recipient })

        // Narrow: saved immediately without any approval (the approval id of the covering grant is reused).
        val narrowed = existing.copy(id = "g-minor-narrow", fields = setOf(Field.SLEEP_DURATION))
        val okNarrow = service.saveGlobalDirectProfile(narrowed, listOf(existing), nowMs = now + 200L)
        assertTrue(okNarrow.isSuccess)
        assertEquals("g-minor-1", okNarrow.getOrThrow()!!.id)
        assertFalse(data.grants().get("g-minor-1")!!.revoked)
        assertEquals(
            setOf(Field.SLEEP_DURATION),
            Wire.json.decodeFromString(ShareGrant.serializer(), data.grants().get("g-minor-1")!!.json).fields,
        )
        assertNull(data.grants().get("g-minor-narrow"))
    }

    @Test
    fun `RE-5 and R3-4 NOT_PERMITTED preserves hash across 3x syncs and SNAPSHOT_REQUEST immediately resends`() {
        val parentData = FakeDataAccess()
        val parentSettings = FakeSettings(zoneId = "UTC", childRecipientIdentity = "child-1")
        val parentOutbox = buildOutbox(parentData)

        val link = FamilyLinkPolicy.respond(
            FamilyLinkPolicy.createRequest("link-1", "parent-1", "child-1", AgeProfile.MINOR, 100L),
            responderId = "child-1", accept = true, nowMs = 200L,
        )
        parentData.familyLinks().upsert(
            FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link))
        )

        val weightSuspect = MetricObservation(
            "m-weight", Provider.WITHINGS_API, "w", "m-weight", MetricType.WEIGHT,
            5_000L, null, 41.2, "UTC", "2026-11-18", Quality.SUSPECT,
        )
        val stepsDisallowed = MetricObservation(
            "m-steps", Provider.WITHINGS_API, "w", "m-steps", MetricType.STEPS,
            5_000L, null, 8000.0, "UTC", "2026-11-18", Quality.OK,
        )
        val outOfRangeWeight = MetricObservation(
            "m-bad", Provider.WITHINGS_API, "w", "m-bad", MetricType.WEIGHT,
            5_000L, null, 999.0, "UTC", "2026-11-18", Quality.OK,
        )
        val parentWithingsObservations = listOf(weightSuspect, stepsDisallowed, outOfRangeWeight)

        val queued = WithingsService.forwardChildObservations(
            observations = parentWithingsObservations,
            childRecipient = "child-1",
            selfId = "parent-1",
            outbox = parentOutbox,
            lastSent = { r, k -> parentData.inbox().sent(r, k)?.let { SentRecord(it.version, it.contentHash) } },
            recordSent = { r, k, v, h -> parentData.inbox().putSent(SentRow(r, k, v, h)) },
            nowMs = 10_000L,
        )
        assertEquals(1, queued)
        val sentItem = parentOutbox.due(10_000L).single()
        assertEquals("own_weight/m-weight", sentItem.objectKey)

        // Child with acceptWeightFromParent=false rejects (NOT_PERMITTED) and never flips opt-in to true
        val childData = FakeDataAccess()
        childData.familyLinks().upsert(
            FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link))
        )
        val childSettings = FakeSettings(acceptWeightFromParent = false)
        val childHandlers = buildFamilyAndWeightHandlers(childData, childSettings)
        val msg = Wire.decode(sentItem.wire)!!
        val resDenied = childHandlers.getValue(WithingsService.FAMILY_WEIGHT_PUSH_KIND)
            .handle(msg.envelope, msg.payload, dummyReceiverStore, 11_000L)
        assertEquals(HandlerResult.Rejected(RejectReason.NOT_PERMITTED), resDenied)
        assertFalse(childSettings.acceptWeightFromParent)

        // R3-4: Parent receives NOT_PERMITTED ACK -> CANCELLED and sent_projection.contentHash MUST remain intact
        assertTrue(parentOutbox.onAck("child-1", Ack(sentItem.eventId, Ack.Status.REJECTED, RejectReason.NOT_PERMITTED.name)))
        assertEquals(DeliveryState.CANCELLED, DeliveryState.valueOf(parentData.outbox().find(sentItem.eventId)!!.state))
        val sentAfterDeny = parentData.inbox().sent("child-1", "own_weight/m-weight")!!
        assertEquals(1L, sentAfterDeny.version)
        assertTrue(sentAfterDeny.contentHash.isNotEmpty(), "R3-4: contentHash must stay non-empty on NOT_PERMITTED")
        assertTrue(parentOutbox.expireStale(12_000L).isEmpty())

        // R3-4: 3x Withings syncs while child opt-in is OFF -> 0 new outbound messages
        repeat(3) { idx ->
            val syncQueued = WithingsService.forwardChildObservations(
                observations = parentWithingsObservations,
                childRecipient = "child-1",
                selfId = "parent-1",
                outbox = parentOutbox,
                lastSent = { r, k -> parentData.inbox().sent(r, k)?.let { SentRecord(it.version, it.contentHash) } },
                recordSent = { r, k, v, h -> parentData.inbox().putSent(SentRow(r, k, v, h)) },
                nowMs = 12_100L + idx * 1_000L,
            )
            assertEquals(0, syncQueued, "R3-4: sync #${idx + 1} with child opt-in OFF must emit 0 new messages")
        }
        assertTrue(parentOutbox.due(15_000L).isEmpty())

        // Child turns toggle ON -> sends SNAPSHOT_REQUEST to verified parent
        childSettings.acceptWeightFromParent = true
        val childOutbox = buildOutbox(childData)
        val childService = buildShareService(childData, childSettings, childOutbox, selfId = "child-1")
        assertEquals(1, childService.sendFamilyWeightResyncRequests(16_000L))
        val reqMsg = Wire.decode(childOutbox.due(16_000L).single().wire)!!

        // R3-4: Parent handles SNAPSHOT_REQUEST -> clears own_weight/* hashes AND immediately triggers forwardChildObservations
        val parentHandlers = buildFamilyAndWeightHandlers(
            data = parentData,
            settings = parentSettings,
            onSnapshotRequest = { childId, ts ->
                WithingsService.forwardChildObservations(
                    observations = parentWithingsObservations,
                    childRecipient = childId,
                    selfId = "parent-1",
                    outbox = parentOutbox,
                    lastSent = { r, k -> parentData.inbox().sent(r, k)?.let { SentRecord(it.version, it.contentHash) } },
                    recordSent = { r, k, v, h -> parentData.inbox().putSent(SentRow(r, k, v, h)) },
                    nowMs = ts,
                )
            },
        )
        parentData.inbox().putSent(SentRow("child-1", "own_weight/m-old", 3L, "oldhash"))
        assertEquals(
            HandlerResult.Applied,
            parentHandlers.getValue(Kinds.SNAPSHOT_REQUEST).handle(reqMsg.envelope, reqMsg.payload, dummyReceiverStore, 16_500L),
        )
        assertEquals("", parentData.inbox().sent("child-1", "own_weight/m-old")!!.contentHash)

        // Immediately enqueued at version 2 without waiting for next Withings sync; child applies and preserves Quality.SUSPECT
        val resendItem = parentOutbox.due(16_500L).single()
        assertEquals(2L, resendItem.objectVersion)
        val resendMsg = Wire.decode(resendItem.wire)!!
        val resApplied = childHandlers.getValue(WithingsService.FAMILY_WEIGHT_PUSH_KIND)
            .handle(resendMsg.envelope, resendMsg.payload, dummyReceiverStore, 17_000L)
        assertEquals(HandlerResult.Applied, resApplied)
        val savedObs = childData.observations().latest(MetricType.WEIGHT.name)!!.toDomain()
        assertEquals(41.2, savedObs.value)
        assertEquals(Quality.SUSPECT, savedObs.quality)
    }

    @Test
    fun `R3-3 revoke then re-grant before REMOVE is sent keeps monotonic version and real receiver accepts new content`() {
        val aliceData = FakeDataAccess()
        val aliceSettings = FakeSettings(zoneId = "UTC")
        val aliceOutbox = buildOutbox(aliceData)
        val aliceService = buildShareService(aliceData, aliceSettings, aliceOutbox, selfId = "alice")

        val bobData = FakeDataAccess()
        val bobStore = object : ReceiverStore {
            override fun <T> inTransaction(block: () -> T): T = block()
            override fun isVerifiedContact(identity: String) = identity == "alice"
            override fun receiptHash(eventId: String) = bobData.inbox().receiptHash(eventId)
            override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) =
                bobData.inbox().insertReceipt(ReceiptRow(eventId, contentHash, author, appliedAtMs))
            override fun objectVersion(author: String, objectType: String, objectId: String) =
                bobData.inbox().version(author, objectType, objectId)
            override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) =
                bobData.inbox().putObject(ReceivedRow(author, objectType, objectId, version, payload))
            override fun removeObject(author: String, objectType: String, objectId: String, version: Long) =
                bobData.inbox().removeObject(author, objectType, objectId)
            override fun group(groupId: String): Group? = null
            override fun putGroup(group: Group) {}
        }
        val bobReceiver = Receiver(
            selfId = "bob",
            store = bobStore,
            handlers = BuiltInHandlers.all(),
            ackSink = AckSink { _, _ -> },
            builder = MessageBuilder("bob"),
        )

        val today = LocalDate.now(ZoneId.of("UTC"))
        val day = today.minusDays(1)
        val t0 = today.atTime(10, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        aliceData.observations().upsert(listOf(obsRow("s1", MetricType.SLEEP_DURATION, 24_000.0, day)))

        val g1 = ShareGrant(
            id = "g1", ownerId = "alice", recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION), scope = TimeScope.continuousFrom(today.minusDays(7)), createdAtMs = t0,
        )
        aliceService.saveGrantWithPolicy(g1).getOrThrow()
        aliceService.planAndEnqueue(t0)

        // Deliver v1 -> Bob has v1
        val itemV1 = aliceOutbox.due(t0).single()
        val outV1 = bobReceiver.receive("alice", itemV1.wire, t0 + 100L)
        assertTrue(outV1 is Outcome.Applied)
        aliceOutbox.onAck("bob", Ack(itemV1.eventId, Ack.Status.ACCEPTED))

        // Update sleep -> deliver v2 -> Bob now has v2
        val t1 = t0 + 5_000L
        aliceData.observations().upsert(listOf(obsRow("s1", MetricType.SLEEP_DURATION, 25_200.0, day)))
        aliceService.planAndEnqueue(t1)
        val itemV2 = aliceOutbox.due(t1).single()
        assertEquals(2L, itemV2.objectVersion)
        val outV2 = bobReceiver.receive("alice", itemV2.wire, t1 + 100L)
        assertTrue(outV2 is Outcome.Applied)
        aliceOutbox.onAck("bob", Ack(itemV2.eventId, Ack.Status.ACCEPTED))
        assertEquals(2L, bobData.inbox().version("alice", "daily", day.toString()))

        // Offline: Alice revokes g1 -> PROJECTION_REMOVE is QUEUED (not delivered yet), sent_projection MUST NOT be deleted
        val tRevoke = t1 + 5_000L
        aliceService.revoke("g1", tRevoke)
        val queuedRemove = aliceOutbox.due(tRevoke).single { it.objectKey == "daily/$day" }
        assertEquals(Kinds.PROJECTION_REMOVE, queuedRemove.kind)
        val sentAfterRevoke = assertNotNull(aliceData.inbox().sent("bob", "daily/$day"))
        assertEquals(queuedRemove.objectVersion, sentAfterRevoke.version)
        assertEquals("", sentAfterRevoke.contentHash)

        // Before REMOVE leaves outbox, Alice updates sleep and re-grants g2
        val tRegrant = tRevoke + 1_000L
        aliceData.observations().upsert(listOf(obsRow("s1", MetricType.SLEEP_DURATION, 28_800.0, day)))
        val g2 = g1.copy(id = "g2", createdAtMs = tRegrant)
        aliceService.saveGrantWithPolicy(g2).getOrThrow()
        aliceService.planAndEnqueue(tRegrant)

        // Queued REMOVE was superseded; new UPSERT has removeVersion + 1 (> Bob's v2) and new content
        assertEquals(
            DeliveryState.SUPERSEDED,
            DeliveryState.valueOf(aliceData.outbox().find(queuedRemove.eventId)!!.state),
        )
        val regrantUpsert = aliceOutbox.due(tRegrant).single { it.objectKey == "daily/$day" }
        assertEquals(Kinds.PROJECTION_UPSERT, regrantUpsert.kind)
        assertEquals(queuedRemove.objectVersion + 1L, regrantUpsert.objectVersion)

        // Real receiver accepts the new version with new content (NOT Stale!)
        val outRegrant = bobReceiver.receive("alice", regrantUpsert.wire, tRegrant + 100L)
        assertTrue(outRegrant is Outcome.Applied, "Expected Applied, got $outRegrant")
        val bobStored = assertNotNull(bobData.inbox().received("alice", "daily", day.toString()))
        assertEquals(regrantUpsert.objectVersion, bobStored.version)
        assertTrue(bobStored.payload.contains("28800"))
    }

    @Test
    fun `R3-6 filterTopLevelGroupActivities excludes multisport legs by id and parent tag`() {
        val parent = ActivitySummaryRow(
            id = "garmin-100", startUtcMs = 1_000L, sport = Sport.OTHER.name, title = "Triatlon",
            distanceM = 10_000.0, movingTimeS = 3600.0, ascentM = 50.0, avgHeartRate = 150,
            maxHeartRate = 175, caloriesKcal = 600.0, aerobicTe = 3.5, anaerobicTe = 1.0,
            trainingLoad = 120.0, avgPowerW = null, avgCadence = null, zoneId = "UTC", json = null,
        )
        val legById = parent.copy(id = "garmin-100-s1", sport = Sport.SWIMMING.name, title = "Plavání")
        val legAct = Activity(
            id = "custom-leg", provider = Provider.GARMIN_PERSONAL, accountId = "a", externalId = "custom-leg",
            sport = Sport.CYCLING, startUtcMs = 1_100L, zoneId = "UTC", totalTimeS = 1800.0, tags = setOf("multisport-leg", "parent:garmin-100"),
        )
        val legByTag = parent.copy(
            id = "custom-leg",
            title = null,
            json = Wire.json.encodeToString(Activity.serializer(), legAct),
        )

        val filtered = app.pulse4.android.ui.filterTopLevelGroupActivities(listOf(parent, legById, legByTag))
        assertEquals(listOf("garmin-100"), filtered.map { it.id })
    }

    @Test
    fun `SEC-2 FAMILY_LINK_REQUEST blocks UUID hijack and VERIFIED downgrade and RESPONSE requires PENDING`() {
        val data = FakeDataAccess()
        val settings = FakeSettings()
        val handlers = buildGuardianConsentHandlers(buildShareService(data, settings, buildOutbox(data), selfId = "unused"))
        val reqHandler = handlers.getValue(Kinds.FAMILY_LINK_REQUEST)
        val respHandler = handlers.getValue(Kinds.FAMILY_LINK_RESPONSE)

        // 1. Parent sends link-1 -> Applied (PENDING)
        val link1 = FamilyLinkPolicy.createRequest("link-1", "parent-1", "child-1", AgeProfile.MINOR, 1_000L)
        val mReq1 = MessageBuilder("parent-1").build(
            "child-1", Kinds.FAMILY_LINK_REQUEST, "family_link", link1.id, link1.version,
            Wire.json.encodeToString(FamilyLink.serializer(), link1), 1_000L,
        )
        assertEquals(HandlerResult.Applied, reqHandler.handle(mReq1.envelope, mReq1.payload, dummyReceiverStore, 1_000L))
        assertEquals(FamilyLinkStatus.PENDING.name, data.familyLinks().get("link-1")!!.status)

        // 2. Stranger attempts UUID hijack on link-1 -> NOT_PERMITTED
        val spoofed = link1.copy(parentId = "attacker", version = 2L)
        val mHijack = MessageBuilder("attacker").build(
            "child-1", Kinds.FAMILY_LINK_REQUEST, "family_link", spoofed.id, spoofed.version,
            Wire.json.encodeToString(FamilyLink.serializer(), spoofed), 1_500L,
        )
        assertEquals(
            HandlerResult.Rejected(RejectReason.NOT_PERMITTED),
            reqHandler.handle(mHijack.envelope, mHijack.payload, dummyReceiverStore, 1_500L),
        )
        assertEquals("parent-1", data.familyLinks().get("link-1")!!.parentId)

        // 3. Verify link-1 on child + parent side, then parent sends link-1 request again -> must NOT downgrade VERIFIED -> PENDING
        val verified1 = FamilyLinkPolicy.respond(link1, responderId = "child-1", accept = true, nowMs = 2_000L)
        data.familyLinks().upsert(
            FamilyLinkRow(verified1.id, verified1.parentId, verified1.childId, verified1.status.name, verified1.version, Wire.json.encodeToString(FamilyLink.serializer(), verified1))
        )
        val downgradeAttempt = link1.copy(version = verified1.version + 1L)
        val mDowngrade = MessageBuilder("parent-1").build(
            "child-1", Kinds.FAMILY_LINK_REQUEST, "family_link", downgradeAttempt.id, downgradeAttempt.version,
            Wire.json.encodeToString(FamilyLink.serializer(), downgradeAttempt), 2_500L,
        )
        assertEquals(
            HandlerResult.Rejected(RejectReason.NOT_PERMITTED),
            reqHandler.handle(mDowngrade.envelope, mDowngrade.payload, dummyReceiverStore, 2_500L),
        )
        assertEquals(FamilyLinkStatus.VERIFIED.name, data.familyLinks().get("link-1")!!.status)

        // 4. Child cannot transition REVOKED -> VERIFIED without a fresh parent request
        val revoked2 = link1.copy(id = "link-2", status = FamilyLinkStatus.REVOKED, version = 2L)
        data.familyLinks().upsert(
            FamilyLinkRow(revoked2.id, revoked2.parentId, revoked2.childId, revoked2.status.name, revoked2.version, Wire.json.encodeToString(FamilyLink.serializer(), revoked2))
        )
        val badVerify = revoked2.copy(status = FamilyLinkStatus.VERIFIED, version = 3L, verifiedAtMs = 3_500L)
        val mBadResp = MessageBuilder("child-1").build(
            "parent-1", Kinds.FAMILY_LINK_RESPONSE, "family_link", badVerify.id, badVerify.version,
            Wire.json.encodeToString(FamilyLink.serializer(), badVerify), 3_500L,
        )
        assertEquals(
            HandlerResult.Rejected(RejectReason.NOT_PERMITTED),
            respHandler.handle(mBadResp.envelope, mBadResp.payload, dummyReceiverStore, 3_500L),
        )
        assertEquals(FamilyLinkStatus.REVOKED.name, data.familyLinks().get("link-2")!!.status)

        // 5. Re-opening an already REVOKED link UUID is rejected (Audit M-10: REVOKED/REJECTED are terminal)
        val reopenRevoked = revoked2.copy(status = FamilyLinkStatus.PENDING, version = 4L)
        val mReopenRevoked = MessageBuilder("parent-1").build(
            "child-1", Kinds.FAMILY_LINK_REQUEST, "family_link", reopenRevoked.id, reopenRevoked.version,
            Wire.json.encodeToString(FamilyLink.serializer(), reopenRevoked), 4_000L,
        )
        assertEquals(
            HandlerResult.Rejected(RejectReason.NOT_PERMITTED),
            reqHandler.handle(mReopenRevoked.envelope, mReopenRevoked.payload, dummyReceiverStore, 4_000L),
        )
        assertEquals(FamilyLinkStatus.REVOKED.name, data.familyLinks().get("link-2")!!.status)

        // 6. A fresh parent request with a new UUID transitions PENDING -> VERIFIED
        val freshReq = revoked2.copy(id = "link-3", status = FamilyLinkStatus.PENDING, version = 1L)
        val mFreshReq = MessageBuilder("parent-1").build(
            "child-1", Kinds.FAMILY_LINK_REQUEST, "family_link", freshReq.id, freshReq.version,
            Wire.json.encodeToString(FamilyLink.serializer(), freshReq), 4_100L,
        )
        assertEquals(HandlerResult.Applied, reqHandler.handle(mFreshReq.envelope, mFreshReq.payload, dummyReceiverStore, 4_100L))
        assertEquals(FamilyLinkStatus.PENDING.name, data.familyLinks().get("link-3")!!.status)

        val goodResp = freshReq.copy(status = FamilyLinkStatus.VERIFIED, version = 2L, verifiedAtMs = 4_500L)
        val mGoodResp = MessageBuilder("child-1").build(
            "parent-1", Kinds.FAMILY_LINK_RESPONSE, "family_link", goodResp.id, goodResp.version,
            Wire.json.encodeToString(FamilyLink.serializer(), goodResp), 4_500L,
        )
        assertEquals(HandlerResult.Applied, respHandler.handle(mGoodResp.envelope, mGoodResp.payload, dummyReceiverStore, 4_500L))
        assertEquals(FamilyLinkStatus.VERIFIED.name, data.familyLinks().get("link-3")!!.status)
    }

    @Test
    fun `clearAckedOutbox deletes ACKED rows while preserving pending rows and revoke tracking`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC")
        val outbox = buildOutbox(data)
        val svc = buildShareService(data, settings, outbox, selfId = "alice")

        val today = LocalDate.now(ZoneId.of("UTC"))
        val grant = ShareGrant(
            id = "g-clear",
            ownerId = "alice",
            recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION),
            scope = TimeScope.continuousFrom(today.minusDays(10)),
            createdAtMs = 1_000L,
        )
        svc.saveGrantWithPolicy(grant).getOrThrow()

        // Legacy ACKED row (without prior delivered_keys entry) + QUEUED row + STORED row
        data.outbox().insert(
            OutboxRow(
                eventId = "ev-acked", recipient = "bob", kind = Kinds.PROJECTION_UPSERT,
                objectType = "daily", objectId = "2026-11-20", objectVersion = 1L,
                grantId = "g-clear", wire = ByteArray(4), createdAtMs = 2_000L,
                state = DeliveryState.ACKED.name, attempts = 1, nextAttemptAtMs = 0L, lastError = null,
            )
        )
        data.outbox().insert(
            OutboxRow(
                eventId = "ev-queued", recipient = "bob", kind = Kinds.PROJECTION_UPSERT,
                objectType = "daily", objectId = "2026-11-21", objectVersion = 1L,
                grantId = "g-clear", wire = ByteArray(4), createdAtMs = 2_100L,
                state = DeliveryState.QUEUED.name, attempts = 0, nextAttemptAtMs = 0L, lastError = null,
            )
        )
        data.outbox().insert(
            OutboxRow(
                eventId = "ev-stored", recipient = "bob", kind = Kinds.PROJECTION_UPSERT,
                objectType = "daily", objectId = "2026-11-19", objectVersion = 1L,
                grantId = "g-clear", wire = ByteArray(4), createdAtMs = 1_900L,
                state = DeliveryState.STORED_IN_PROPAGATION.name, attempts = 1, nextAttemptAtMs = 0L, lastError = null,
            )
        )

        val removed = svc.clearAckedOutbox()
        assertEquals(1, removed)
        assertNull(data.outbox().find("ev-acked"))
        assertEquals(DeliveryState.QUEUED.name, data.outbox().find("ev-queued")?.state)
        assertEquals(DeliveryState.STORED_IN_PROPAGATION.name, data.outbox().find("ev-stored")?.state)

        // Revoking the grant after clearing ACKED must still issue PROJECTION_REMOVE for daily/2026-11-20
        val plan = svc.revoke("g-clear", nowMs = 3_000L)
        assertNotNull(plan)
        val removals = data.outbox().all().filter { it.kind == Kinds.PROJECTION_REMOVE && it.recipient == "bob" }
        assertTrue(removals.any { it.objectId == "2026-11-20" }, "Revoke must still remove previously ACKED key: $removals")
    }

    @Test
    fun `markActiveGrantsForResend invalidates contentHash while keeping version so planAndEnqueue bumps version`() {
        val data = FakeDataAccess()
        val settings = FakeSettings(zoneId = "UTC")
        val outbox = buildOutbox(data)
        val svc = buildShareService(data, settings, outbox, selfId = "alice")

        val today = LocalDate.now(ZoneId.of("UTC"))
        val todayStr = today.toString()
        val grant = ShareGrant(
            id = "g-resend",
            ownerId = "alice",
            recipients = setOf("bob"),
            fields = setOf(Field.SLEEP_DURATION),
            scope = TimeScope.continuousFrom(today.minusDays(7)),
            createdAtMs = 1_000L,
        )
        svc.saveGrantWithPolicy(grant).getOrThrow()
        data.observations().upsert(listOf(obsRow("obs-1", MetricType.SLEEP_DURATION, 26_000.0, today, provider = Provider.WITHINGS_API)))

        // First plan enqueues version 1
        assertEquals(1, svc.planAndEnqueue(nowMs = 2_000L))
        assertEquals(1L, data.inbox().sent("bob", "daily/$todayStr")?.version)
        // Second plan without changes enqueues 0
        assertEquals(0, svc.planAndEnqueue(nowMs = 2_500L))

        // Force resend invalidates hash while preserving version=1 -> next planAndEnqueue enqueues version 2
        val reset = svc.markActiveGrantsForResend(nowMs = 3_000L)
        assertEquals(1, reset)
        assertEquals(1L, data.inbox().sent("bob", "daily/$todayStr")?.version)
        assertEquals(1, svc.planAndEnqueue(nowMs = 3_100L))
        assertEquals(2L, data.inbox().sent("bob", "daily/$todayStr")?.version)
    }

    @Test
    fun `formatCircleSyncFeedback reports offline node, missing grants, and concrete delivery counts`() {
        val offlineMsg = app.pulse4.android.ui.formatCircleSyncFeedback(
            CircleSyncSummary(
                resetLedger = 0, enqueued = 0, retried = 0, sent = 0, received = 0, rejected = 0,
                pendingLocal = 0, storedOnNode = 0, gatewayOnline = false, localPeersCount = 0,
                hasActiveGrants = true, propagationConfigured = true,
            ),
            mode = app.pulse4.android.data.NetworkMode.AUTO,
            forceResendAll = false,
        )
        assertTrue(offlineMsg.contains("propojovací server neodpovídá"), offlineMsg)

        val sentMsg = app.pulse4.android.ui.formatCircleSyncFeedback(
            CircleSyncSummary(
                resetLedger = 2, enqueued = 2, retried = 1, sent = 3, received = 1, rejected = 0,
                pendingLocal = 0, storedOnNode = 2, gatewayOnline = true, localPeersCount = 0,
                hasActiveGrants = true, propagationConfigured = true,
            ),
            mode = app.pulse4.android.data.NetworkMode.AUTO,
            forceResendAll = true,
        )
        assertTrue(sentMsg.contains("zařazeno 2") && sentMsg.contains("odesláno 3") && sentMsg.contains("přijato 1") && sentMsg.contains("ve schránce 2"), sentMsg)

        val noGrantMsg = app.pulse4.android.ui.formatCircleSyncFeedback(
            CircleSyncSummary(
                resetLedger = 0, enqueued = 0, retried = 0, sent = 0, received = 0, rejected = 0,
                pendingLocal = 0, storedOnNode = 0, gatewayOnline = true, localPeersCount = 0,
                hasActiveGrants = false, propagationConfigured = true,
            ),
            mode = app.pulse4.android.data.NetworkMode.AUTO,
            forceResendAll = false,
        )
        assertTrue(noGrantMsg.contains("nemáte zapnuté žádné aktivní sdílení"), noGrantMsg)
    }
}
