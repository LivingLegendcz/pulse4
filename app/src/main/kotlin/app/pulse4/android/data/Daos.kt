package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class TypeDay(val type: String, val localDate: String)

data class OriginCount(val type: String, val source: String, val records: Int, val latestUtcMs: Long)

@Dao
interface ObservationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(rows: List<ObservationRow>)
    @Query("SELECT * FROM observation WHERE deleted = 0 AND localDate = :date ORDER BY startUtcMs") fun forDate(date: String): List<ObservationRow>
    @Query("SELECT * FROM observation WHERE deleted = 0 AND localDate BETWEEN :from AND :to ORDER BY startUtcMs") fun forRange(from: String, to: String): List<ObservationRow>
    @Query("SELECT * FROM observation WHERE deleted = 0 AND type = :type AND localDate BETWEEN :from AND :to ORDER BY startUtcMs") fun forTypeInRange(type: String, from: String, to: String): List<ObservationRow>
    @Query("SELECT * FROM observation WHERE deleted = 0 AND type = :type ORDER BY startUtcMs DESC LIMIT 1") fun latest(type: String): ObservationRow?
    @Query("SELECT * FROM observation WHERE deleted = 0 AND type = :type ORDER BY startUtcMs DESC LIMIT :limit") fun latestRows(type: String, limit: Int): List<ObservationRow>
    @Query("SELECT * FROM observation WHERE deleted = 0 AND type = :type ORDER BY startUtcMs DESC LIMIT :limit OFFSET :offset") fun pagedForType(type: String, limit: Int, offset: Int): List<ObservationRow>
    @Query("SELECT COUNT(*) FROM observation WHERE deleted = 0 AND type = :type") fun countForType(type: String): Int
    /** Je v telefonu aspoň jedno vlastní měření (z jakéhokoli zdroje)? Pro výzvu „Připojit zdroj“ (H2-12). */
    @Query("SELECT EXISTS(SELECT 1 FROM observation WHERE deleted = 0)") fun anyFlow(): Flow<Boolean>
    @Query("SELECT * FROM observation WHERE deleted = 0 AND type = :type AND localDate BETWEEN :from AND :to ORDER BY startUtcMs") fun series(type: String, from: String, to: String): Flow<List<ObservationRow>>
    /** Lehký reaktivní otisk změn v tabulce observation od data :from (mění se při každém vložení, aktualizaci hodnoty/času, potvrzení či smazání). */
    @Query("SELECT COUNT(*) || '|' || COALESCE(SUM(value), 0) || '|' || COALESCE(MAX(startUtcMs), 0) || '|' || COALESCE(MAX(endUtcMs), 0) || '|' || COALESCE(SUM(CASE WHEN quality = 'OK' THEN 1 ELSE 0 END), 0) FROM observation WHERE deleted = 0 AND localDate >= :from")
    fun observeRevisionSince(from: String): Flow<String>
    @Query("UPDATE observation SET deleted = 1 WHERE id IN (:ids)") fun markDeleted(ids: List<String>)
    @Query("SELECT * FROM observation WHERE id IN (:ids)") fun byIds(ids: List<String>): List<ObservationRow>
    @Query("SELECT id FROM observation WHERE provider = :provider AND deleted = 0 AND startUtcMs BETWEEN :from AND :to") fun idsIn(provider: String, from: Long, to: Long): List<String>
    @Query("SELECT id FROM observation WHERE provider = :provider AND accountId = :accountId AND (origin IS NULL OR origin NOT LIKE '%csv') AND id NOT LIKE 'family-%' AND deleted = 0 AND startUtcMs BETWEEN :from AND :to") fun idsInForAccount(provider: String, accountId: String, from: Long, to: Long): List<String>
    @Query("SELECT id FROM observation WHERE provider = :provider AND accountId = :accountId AND deleted = 0") fun idsForAccount(provider: String, accountId: String): List<String>
    @Query("SELECT * FROM observation WHERE type IN (:types) AND localDate BETWEEN :from AND :to ORDER BY startUtcMs DESC") fun ofTypesIncludingDeleted(types: List<String>, from: String, to: String): List<ObservationRow>
    @Query("UPDATE observation SET quality = 'OK' WHERE id = :id") fun confirm(id: String)
    /** Řádky jednoho zdroje včetně nezapočítaných. */
    @Query("SELECT * FROM observation WHERE provider = :provider AND type IN (:types) AND localDate BETWEEN :from AND :to") fun ofProvider(provider: String, types: List<String>, from: String, to: String): List<ObservationRow>
    /** Dny, které hlásí přímo připojený zdroj. Tep z účtu Withings je jen měření při vážení, celý den nenahradí. */
    @Query("SELECT DISTINCT type, localDate FROM observation WHERE deleted = 0 AND type IN (:types) AND localDate BETWEEN :from AND :to AND (provider IN ('GARMIN_PERSONAL', 'GARMIN_EXTENDED', 'GARMIN_DIRECT', 'WITHINGS_DIRECT', 'POLAR_DIRECT', 'COROS', 'SUUNTO_DIRECT') OR (provider = 'WITHINGS_API' AND type <> 'HEART_RATE'))")
    fun directDays(types: List<String>, from: String, to: String): List<TypeDay>
    /** Aplikace, které zapsaly řádky zdroje; původ řádku může za `|` nést další údaje. */
    @Query("SELECT type, CASE WHEN instr(origin, '|') > 0 THEN substr(origin, 1, instr(origin, '|') - 1) ELSE origin END AS source, COUNT(*) AS records, MAX(startUtcMs) AS latestUtcMs FROM observation WHERE provider = :provider AND origin IS NOT NULL AND (deleted = 0 OR type NOT IN ('WEIGHT', 'BODY_FAT')) GROUP BY 1, 2")
    fun originsOf(provider: String): List<OriginCount>
    @Query("DELETE FROM observation WHERE id IN (:ids)") fun remove(ids: List<String>)
    @Query("SELECT DISTINCT localDate FROM observation WHERE deleted = 0 AND localDate IS NOT NULL AND localDate BETWEEN :from AND :to") fun datesWithData(from: String, to: String): List<String>
    @Query("DELETE FROM observation WHERE id LIKE 'garmin-hist-%'") fun deleteSyntheticHistory()
    /** ID řádků daných typů v pořadí posledního zápisu: `REPLACE` přidělí řádku při každém zápisu nové `rowid`. */
    @Query("SELECT id FROM observation WHERE type IN (:types) ORDER BY rowid") fun idsInWriteOrder(types: List<String>): List<String>
    /** Fyzicky odstraní soft-smazaná pozorování starší než [beforeUtcMs] (slouží jen jako tombstony re-importu v posledních ~2 letech). */
    @Query("DELETE FROM observation WHERE deleted = 1 AND startUtcMs < :beforeUtcMs") fun purgeDeletedBefore(beforeUtcMs: Long): Int
}

@Dao
interface SourceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insert(row: SourceRecordRow)
    /** Surové odpovědi slouží jen k diagnostice posledních importů; starší se mažou, aby tabulka nerostla. */
    @Query("DELETE FROM source_record WHERE importedAtMs < :before") fun purgeBefore(before: Long): Int
}

/** Vzdálenost dopočítaná uživatelem (`ActivityEdit.distanceFrom`); úpravu má jen málokterá aktivita, takže se hledá podle klíče. */
private const val DISTANCE_ESTIMATED =
    "EXISTS(SELECT 1 FROM activity_edit e WHERE e.activityId = activity.id AND e.json LIKE '%\"distanceFrom\":\"%') AS distanceEstimated"

@Dao
interface ActivityDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: ActivityRow)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsertTrackStored(row: TrackRow)

    /** Trasa se ukládá komprimovaně ([TrackCodec]); volající vždy pracují s čistým JSON. */
    fun upsertTrack(row: TrackRow) = upsertTrackStored(row.copy(json = TrackCodec.encode(row.json)))
    @Query("SELECT * FROM activity ORDER BY startUtcMs DESC") fun all(): Flow<List<ActivityRow>>
    @Query("SELECT * FROM activity ORDER BY startUtcMs DESC") fun allNow(): List<ActivityRow>
    @Query("SELECT id FROM activity ORDER BY startUtcMs DESC") fun allIds(): List<String>
    @Query("SELECT * FROM activity ORDER BY startUtcMs DESC LIMIT 1") fun latest(): ActivityRow?
    @Query("SELECT id, startUtcMs, sport, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal, aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType, (CASE WHEN title IS NULL OR durationS IS NULL THEN json ELSE NULL END) AS json, $DISTANCE_ESTIMATED FROM activity ORDER BY startUtcMs DESC") fun allSummaries(): Flow<List<ActivitySummaryRow>>
    @Query("SELECT id, startUtcMs, sport, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal, aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType, (CASE WHEN title IS NULL OR durationS IS NULL THEN json ELSE NULL END) AS json, $DISTANCE_ESTIMATED FROM activity ORDER BY startUtcMs DESC") fun allSummariesNow(): List<ActivitySummaryRow>
    @Query("SELECT id, startUtcMs, sport, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal, aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType, (CASE WHEN title IS NULL OR durationS IS NULL THEN json ELSE NULL END) AS json, $DISTANCE_ESTIMATED FROM activity ORDER BY startUtcMs DESC LIMIT :limit") fun recentSummaries(limit: Int): Flow<List<ActivitySummaryRow>>
    @Query("SELECT id, startUtcMs, sport, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal, aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType, (CASE WHEN title IS NULL OR durationS IS NULL THEN json ELSE NULL END) AS json, $DISTANCE_ESTIMATED FROM activity ORDER BY startUtcMs DESC LIMIT :limit") fun recentSummariesNow(limit: Int): List<ActivitySummaryRow>
    @Query("SELECT id, json FROM activity WHERE title IS NULL OR durationS IS NULL LIMIT :limit") fun unbackfilled(limit: Int): List<IdAndJson>
    @Query("UPDATE activity SET title = COALESCE(title, sport), durationS = COALESCE(movingTimeS, 0) WHERE id = :id") fun markBackfillFailed(id: String)
    @Query("UPDATE activity SET title = :title, distanceM = :distanceM, movingTimeS = :movingTimeS, ascentM = :ascentM, avgHeartRate = :avgHeartRate, maxHeartRate = :maxHeartRate, caloriesKcal = :caloriesKcal, aerobicTe = :aerobicTe, anaerobicTe = :anaerobicTe, trainingLoad = :trainingLoad, avgPowerW = :avgPowerW, avgCadence = :avgCadence, zoneId = :zoneId, durationS = :durationS, garminType = :garminType WHERE id = :id")
    fun updateSummary(
        id: String,
        title: String,
        distanceM: Double?,
        movingTimeS: Double?,
        ascentM: Double?,
        avgHeartRate: Int?,
        maxHeartRate: Int?,
        caloriesKcal: Double?,
        aerobicTe: Double?,
        anaerobicTe: Double?,
        trainingLoad: Double?,
        avgPowerW: Double?,
        avgCadence: Double?,
        zoneId: String?,
        durationS: Double?,
        garminType: String?,
    )
    @Query("SELECT * FROM activity WHERE startUtcMs >= :from ORDER BY startUtcMs DESC") fun since(from: Long): List<ActivityRow>
    @Query("SELECT * FROM activity WHERE id = :id") fun get(id: String): ActivityRow?
    @Query("SELECT EXISTS(SELECT 1 FROM activity WHERE id = :id)") fun exists(id: String): Boolean
    @Query("SELECT * FROM track WHERE activityId = :id") fun trackStored(id: String): TrackRow?

    fun track(id: String): TrackRow? = trackStored(id)?.let { it.copy(json = TrackCodec.decode(it.json)) }
    @Query("SELECT EXISTS(SELECT 1 FROM track WHERE activityId = :id)") fun hasTrack(id: String): Boolean
    @Query("SELECT activityId FROM track") fun trackIds(): Flow<List<String>>
    @Query("SELECT COUNT(*) FROM activity") fun count(): Int
    @Query("SELECT EXISTS(SELECT 1 FROM activity)") fun anyFlow(): Flow<Boolean>
    @Query("SELECT * FROM activity WHERE startUtcMs BETWEEN :fromMs AND :toMs") fun between(fromMs: Long, toMs: Long): List<ActivityRow>
    /** Tréninky převzaté z Health Connect. */
    /** Aktivity ze zdrojů, které ustupují Garminu ([app.pulse4.domain.ActivityCopies]). */
    @Query("SELECT * FROM activity WHERE (id GLOB 'hc-*' OR id GLOB 'suunto-*' OR id GLOB 'polar-*' OR id GLOB 'coros-*') AND startUtcMs BETWEEN :fromMs AND :toMs") fun fromOtherSources(fromMs: Long, toMs: Long): List<ActivityRow>
    @Query("SELECT * FROM activity WHERE id GLOB 'hc-*' AND startUtcMs BETWEEN :fromMs AND :toMs") fun fromHealthConnect(fromMs: Long, toMs: Long): List<ActivityRow>
    @Query("DELETE FROM activity WHERE id = :id") fun delete(id: String)
    @Query("DELETE FROM track WHERE activityId = :id") fun deleteTrack(id: String)
    @Query("DELETE FROM activity") fun deleteAll()
    @Query("DELETE FROM track") fun deleteAllTracks()
}

@Dao
interface AreaStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: AreaStateRow)
    @Query("SELECT * FROM area_state WHERE area = :area") fun get(area: String): AreaStateRow?
    @Query("SELECT * FROM area_state") fun all(): Flow<List<AreaStateRow>>
}

@Dao
interface ContactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: ContactRow)
    @Query("SELECT * FROM contact ORDER BY displayName") fun all(): Flow<List<ContactRow>>
    @Query("SELECT * FROM contact") fun allNow(): List<ContactRow>
    @Query("SELECT COUNT(*) FROM contact WHERE identity = :id") fun count(id: String): Int
    @Query("SELECT * FROM contact WHERE identity = :id") fun get(id: String): ContactRow?
    @Query("DELETE FROM contact WHERE identity = :id") fun delete(id: String)
    @Query("DELETE FROM contact") fun deleteAll()
}

@Dao
interface GrantDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: GrantRow)
    @Query("SELECT * FROM share_grant") fun all(): Flow<List<GrantRow>>
    @Query("SELECT * FROM share_grant") fun allNow(): List<GrantRow>
    @Query("SELECT * FROM share_grant WHERE revoked = 0") fun activeNow(): List<GrantRow>
    @Query("SELECT * FROM share_grant WHERE id = :id") fun get(id: String): GrantRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsertGroup(row: GroupRow)
    @Query("SELECT * FROM grp") fun groups(): Flow<List<GroupRow>>
    @Query("SELECT * FROM grp") fun groupsNow(): List<GroupRow>
    @Query("SELECT * FROM grp WHERE id = :id") fun group(id: String): GroupRow?
    @Query("DELETE FROM grp") fun deleteAllGroups()
    @Query("DELETE FROM share_grant") fun deleteAllGrants()
}

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) fun insert(row: OutboxRow)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun update(row: OutboxRow)
    @Query("SELECT * FROM outbox WHERE eventId = :id") fun find(id: String): OutboxRow?
    @Query("SELECT * FROM outbox") fun all(): List<OutboxRow>
    @Query("SELECT * FROM outbox WHERE state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION')") fun openRows(): List<OutboxRow>
    /** Celá fronta bez těl zpráv; pro rozhodování podle stavu, druhu nebo objektu. */
    @Query("SELECT eventId, recipient, kind, objectType, objectId, objectVersion, grantId, createdAtMs, state, lastError FROM outbox") fun heads(): List<OutboxHead>
    @Query("SELECT * FROM outbox WHERE recipient = :recipient AND kind = :kind") fun rowsOf(recipient: String, kind: String): List<OutboxRow>
    @Query("SELECT DISTINCT kind FROM outbox WHERE state = 'QUEUED'") fun queuedKinds(): List<String>
    @Query("SELECT COALESCE(SUM(LENGTH(wire)), 0) FROM outbox WHERE state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION')") fun openBytes(): Long
    @Query("SELECT * FROM outbox WHERE state = 'FAILED_PERMANENT' OR (state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA')") fun parkedRows(): List<OutboxRow>
    /** Jen klíče položek v konečném stavu (bez BLOBu `wire`) – pro úklid cache depozitů při každém pumpu. */
    @Query("SELECT eventId, recipient FROM outbox WHERE state IN ('CANCELLED','SUPERSEDED','ACKED','FAILED_PERMANENT','REJECTED_BY_PEER')") fun terminalKeys(): List<OutboxKey>
    /** Vznik nejstarší zprávy, která ještě neodešla z telefonu; `null` = nic nečeká. */
    @Query("SELECT MIN(createdAtMs) FROM outbox WHERE state = 'QUEUED'") fun oldestWaitingInPhone(): Long?
    /** Od kdy čeká nejstarší nedoručená zpráva, pro každého příjemce. */
    @Query("SELECT recipient, MIN(createdAtMs) AS sinceMs FROM outbox WHERE state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION') GROUP BY recipient") fun oldestWaiting(): Flow<List<WaitingSince>>
    @Query("SELECT * FROM outbox ORDER BY createdAtMs DESC LIMIT 1000") fun recent(): Flow<List<OutboxRow>>
    @Query("DELETE FROM outbox WHERE state IN ('SUPERSEDED','CANCELLED') AND createdAtMs < :before") fun purge(before: Long)
    /**
     * Potvrzené a trvale/definitivně neúspěšné položky se drží jen pro přehled v UI; po [before] se mažou (outbox jinak
     * roste donekonečna). Zprávy odmítnuté jako neznámý druh čekají na aktualizaci aplikace příjemce (I-09) déle, ty maže [purgeParked].
     */
    @Query("DELETE FROM outbox WHERE state IN ('ACKED','FAILED_PERMANENT','EXPIRED_NEEDS_SNAPSHOT','REJECTED_BY_PEER') AND createdAtMs < :before AND NOT (state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA')") fun purgeFinished(before: Long): Int
    /** I-09: zprávy, které na aktualizaci aplikace příjemce čekaly déle, než by je držel propagation uzel. */
    @Query("DELETE FROM outbox WHERE state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA' AND createdAtMs < :before") fun purgeParked(before: Long): Int
    /** I-09: zprávy, které čekají na aktualizaci aplikace příjemce; při změně identity jdou s ní (review I-01). */
    @Query("SELECT * FROM outbox WHERE state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA'") fun awaitingPeerUpgrade(): List<OutboxRow>
    /** I-09: druhy zpráv (jeden řádek za zprávu), které čekají na aktualizaci aplikace příjemce (pro zprávu o stavu). */
    @Query("SELECT kind FROM outbox WHERE state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA'") fun kindsAwaitingPeerUpgrade(): List<String>
    @Query("DELETE FROM outbox WHERE state = 'ACKED'") fun deleteAcked(): Int
    @Query("DELETE FROM outbox") fun deleteAll()
}

@Dao
interface InboxDao {
    @Query("SELECT contentHash FROM receipt WHERE eventId = :id") fun receiptHash(id: String): String?
    @Query("SELECT contentHash FROM receipt WHERE eventId = :id AND author = :a") fun receiptHashBy(id: String, a: String): String?
    @Insert(onConflict = OnConflictStrategy.ABORT) fun insertReceipt(row: ReceiptRow)
    @Query("SELECT version FROM received_object WHERE author = :a AND objectType = :t AND objectId = :i") fun version(a: String, t: String, i: String): Long?
    @Query("SELECT * FROM received_object WHERE author = :a AND objectType = :t AND objectId = :i") fun received(a: String, t: String, i: String): ReceivedRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putObject(row: ReceivedRow)
    @Query("DELETE FROM received_object WHERE author = :a AND objectType = :t AND objectId = :i") fun removeObject(a: String, t: String, i: String)
    @Query("SELECT version FROM received_tombstone WHERE author = :a AND objectType = :t AND objectId = :i") fun tombstoneVersion(a: String, t: String, i: String): Long?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putTombstone(row: ReceivedTombstoneRow)
    @Query("DELETE FROM received_tombstone WHERE author = :a AND objectType = :t AND objectId = :i") fun deleteTombstone(a: String, t: String, i: String)
    @Query("DELETE FROM received_tombstone") fun deleteAllTombstones()
    @Query("SELECT * FROM received_object WHERE objectType = :t ORDER BY objectId DESC") fun objects(t: String): Flow<List<ReceivedRow>>
    @Query("SELECT * FROM received_object WHERE objectType = :t ORDER BY objectId DESC") fun objectsNow(t: String): List<ReceivedRow>
    @Query("SELECT * FROM sent_projection WHERE recipient = :r AND objectKey = :k") fun sent(r: String, k: String): SentRow?
    @Query("SELECT * FROM sent_projection") fun allSentNow(): List<SentRow>
    @Query("SELECT * FROM received_object") fun allReceivedNow(): List<ReceivedRow>
    /**
     * Audit 2026-12 (4): also moves the author-scoped receipt keys (ReceiptKey `author|eventId`) to the new author.
     * A receipt the new author already has for the same event is replaced (a person who re-sent their queue from a
     * new identity that was paired on its own): both say the same, and a clash must not abort the identity change.
     */
    @Query(
        "UPDATE OR REPLACE receipt SET author = :newAuthor, eventId = CASE WHEN substr(eventId, 1, length(:oldAuthor) + 1) = :oldAuthor || '|' " +
            "THEN :newAuthor || '|' || substr(eventId, length(:oldAuthor) + 2) ELSE eventId END WHERE author = :oldAuthor",
    )
    fun updateReceiptAuthor(oldAuthor: String, newAuthor: String)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putSent(row: SentRow)
    @Query("DELETE FROM sent_projection WHERE recipient = :r AND objectKey = :k") fun deleteSent(r: String, k: String)
    @Query("DELETE FROM received_object WHERE author = :a") fun removeAllFrom(a: String)
    @Query("SELECT MAX(appliedAtMs) FROM receipt WHERE author = :a") fun lastReceived(a: String): Long?
    /**
     * A mark that grows with every message or ACK taken from [a], whatever this phone's clock says (the row number of
     * the newest receipt). "Did this identity say anything since?" must not depend on a clock its asker can move.
     */
    @Query("SELECT MAX(rowid) FROM receipt WHERE author = :a") fun lastReceiptMark(a: String): Long?
    @Query("SELECT MAX(appliedAtMs) FROM receipt WHERE author = :a") fun lastReceivedFlow(a: String): Flow<Long?>
    /**
     * Tenth audit, follow-up: when this phone itself was last there before [beforeMs]: the newest receipt of a
     * message or an acknowledgement it took from anybody, or the newest note of [OwnPresence].
     */
    @Query("SELECT MAX(appliedAtMs) FROM receipt WHERE appliedAtMs < :beforeMs") fun lastThereBefore(beforeMs: Long): Long?
    /** A note of [OwnPresence]; a second one under the same id changes nothing. */
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun notePresence(row: ReceiptRow): Long
    @Query("DELETE FROM received_object") fun deleteAll()
    @Query("DELETE FROM receipt") fun deleteAllReceipts()
    /**
     * Prořezání záznamů přijetí starších než [before]; nejnovější záznam každého autora zůstává (čas „naposledy přijato“).
     * Opakované doručení prastaré události je i bez záznamu neškodné: objekty, kruhy i tombstony mají verze.
     */
    @Query("DELETE FROM receipt WHERE appliedAtMs < :before AND appliedAtMs < (SELECT MAX(r2.appliedAtMs) FROM receipt r2 WHERE r2.author = receipt.author)")
    fun pruneReceipts(before: Long): Int
    @Query("DELETE FROM sent_projection") fun deleteAllSent()
}

@Dao
interface DeliveredKeyDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insert(row: DeliveredKeyRow)
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertAll(rows: List<DeliveredKeyRow>)
    @Query("SELECT * FROM delivered_key WHERE grantId = :grantId") fun forGrant(grantId: String): List<DeliveredKeyRow>
    @Query("DELETE FROM delivered_key WHERE grantId = :grantId") fun deleteForGrant(grantId: String)
    @Query("UPDATE OR IGNORE delivered_key SET recipient = :newRecipient WHERE recipient = :oldRecipient") fun renameRecipient(oldRecipient: String, newRecipient: String)
    @Query("DELETE FROM delivered_key WHERE recipient = :recipient") fun deleteForRecipient(recipient: String)
    @Query("DELETE FROM delivered_key") fun deleteAll()
}

data class OutboxKey(val eventId: String, val recipient: String)

data class WaitingSince(val recipient: String, val sinceMs: Long)

@Dao
interface PlanDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) fun insertRevision(row: PlanRevisionRow)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun replaceRevision(row: PlanRevisionRow)
    @Query("SELECT * FROM plan_revision ORDER BY planId, revision") fun allRevisions(): List<PlanRevisionRow>
    @Query("SELECT * FROM plan_revision WHERE planId = :id ORDER BY revision DESC LIMIT 1") fun head(id: String): PlanRevisionRow?
    @Query("SELECT * FROM plan_revision WHERE planId = :id ORDER BY revision") fun revisions(id: String): List<PlanRevisionRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putProposal(row: ProposalRow)
    @Query("SELECT * FROM proposal WHERE id = :id") fun proposal(id: String): ProposalRow?
    @Query("SELECT * FROM proposal") fun allProposalsNow(): List<ProposalRow>
    @Query("SELECT * FROM proposal WHERE status IN ('PENDING','CONFLICT') ORDER BY id") fun openProposals(): Flow<List<ProposalRow>>
    @Query("SELECT * FROM proposal WHERE status IN ('PENDING','CONFLICT') ORDER BY id") fun openProposalsNow(): List<ProposalRow>
    @Query("SELECT DISTINCT planId FROM plan_revision ORDER BY planId") fun planIds(): List<String>
    /** Číslo hlavy plánu; mění se s každou úpravou, i s tou, kterou přinesla zpráva spolupracovníka. */
    @Query("SELECT MAX(revision) FROM plan_revision WHERE planId = :planId") fun headRevisionFlow(planId: String): Flow<Long?>
    @Query("SELECT COUNT(*) FROM plan_revision") fun revisionCount(): Flow<Int>
    /** Revize plánu starší než [below]; každá nese celý plán, proto se drží jen posledních několik ([app.pulse4.training.PlanHistory]). */
    @Query("DELETE FROM plan_revision WHERE planId = :planId AND revision < :below") fun pruneRevisions(planId: String, below: Long): Int
    @Query("SELECT * FROM proposal WHERE planId = :planId ORDER BY id") fun proposalsFor(planId: String): List<ProposalRow>
    /** Vlastní návrhy odeslané do cizích plánů (stav `OUTGOING`, viz [app.pulse4.android.di.PlanCollaboration]). */
    @Query("SELECT * FROM proposal WHERE status = 'OUTGOING' ORDER BY id") fun outgoingProposals(): Flow<List<ProposalRow>>
    @Query("SELECT * FROM proposal WHERE status = 'OUTGOING' ORDER BY id") fun outgoingProposalsNow(): List<ProposalRow>
    @Query("DELETE FROM proposal WHERE id = :id") fun deleteProposal(id: String): Int
    /** Přepíše uložený vlastní návrh; smazaný (skrytý) řádek tím nevznikne znovu. */
    @Query("UPDATE proposal SET json = :json WHERE id = :id AND status = 'OUTGOING'") fun updateOutgoing(id: String, json: String): Int
    /** Vyřízené návrhy spolupracovníků k plánu (přijaté a zamítnuté); vlastní odeslané návrhy mají stav `OUTGOING`. */
    @Query("SELECT * FROM proposal WHERE planId = :planId AND status IN ('ACCEPTED','REJECTED') ORDER BY id") fun decidedProposals(planId: String): List<ProposalRow>
    @Query("DELETE FROM proposal WHERE id IN (:ids)") fun deleteProposals(ids: List<String>): Int
    /** ID objektů druhu [type], které držíme od autora [author] (kolik kopií plánů nám kdo poslal). */
    @Query("SELECT objectId FROM received_object WHERE author = :author AND objectType = :type") fun receivedObjectIds(author: String, type: String): List<String>
    @Query("SELECT COUNT(*) FROM received_object WHERE author = :author AND objectType = :type") fun receivedObjectCount(author: String, type: String): Int
    @Query("SELECT COUNT(*) FROM received_tombstone WHERE author = :author AND objectType = :type") fun receivedTombstoneCount(author: String, type: String): Int
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putExport(row: ExportRow)
    @Query("SELECT * FROM export_record WHERE planId = :planId") fun exports(planId: String): List<ExportRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putTemplate(row: TemplateRow)
    @Query("SELECT * FROM workout_template ORDER BY name") fun templates(): Flow<List<TemplateRow>>
    @Query("SELECT * FROM workout_template WHERE id = :id") fun template(id: String): TemplateRow?
    @Query("DELETE FROM workout_template WHERE id = :id") fun deleteTemplate(id: String): Int
}

@Dao
interface SettingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: SettingRow)
    @Query("SELECT value FROM setting WHERE `key` = :key") fun get(key: String): String?
    @Query("SELECT * FROM setting") fun all(): Flow<List<SettingRow>>
    @Query("SELECT * FROM setting") fun allNow(): List<SettingRow>

    /** Řádky vybraných klíčů; vydají se po každém zápisu do tabulky, i když se nezměnily (odliší si to volající). */
    @Query("SELECT * FROM setting WHERE `key` IN (:keys) ORDER BY `key`") fun observe(keys: List<String>): Flow<List<SettingRow>>
}

@Dao
interface ExclusionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: ExcludedRow)
    @Query("SELECT observationId FROM excluded_measurement") fun allIds(): List<String>
    @Query("SELECT COUNT(*) FROM excluded_measurement WHERE observationId = :id") fun count(id: String): Int
    @Query("DELETE FROM excluded_measurement WHERE observationId = :id") fun remove(id: String)
}

@Dao
interface FamilyLinkDao {
    @Query("SELECT * FROM family_link") fun all(): Flow<List<FamilyLinkRow>>
    @Query("SELECT * FROM family_link") fun allNow(): List<FamilyLinkRow>
    @Query("SELECT * FROM family_link WHERE id = :id") fun get(id: String): FamilyLinkRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: FamilyLinkRow)
    @Query("DELETE FROM family_link WHERE id = :id") fun delete(id: String)
}

@Dao
interface PendingRequestDao {
    @Query("SELECT * FROM pending_request ORDER BY createdAtMs DESC") fun all(): Flow<List<PendingRequestRow>>
    @Query("SELECT * FROM pending_request ORDER BY createdAtMs DESC") fun allNow(): List<PendingRequestRow>
    @Query("SELECT * FROM pending_request WHERE status = 'PENDING' ORDER BY createdAtMs DESC") fun pendingNow(): List<PendingRequestRow>
    @Query("SELECT * FROM pending_request WHERE id = :id") fun get(id: String): PendingRequestRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: PendingRequestRow)
    @Query("DELETE FROM pending_request WHERE id = :id") fun delete(id: String)
}

@Dao
interface GuardianConsentDao {
    @Query("SELECT * FROM guardian_consent ORDER BY createdAtMs DESC") fun all(): Flow<List<GuardianConsentRow>>
    @Query("SELECT * FROM guardian_consent ORDER BY createdAtMs") fun allNow(): List<GuardianConsentRow>
    @Query("SELECT * FROM guardian_consent WHERE role = :role ORDER BY createdAtMs") fun byRole(role: String): List<GuardianConsentRow>
    @Query("SELECT * FROM guardian_consent WHERE requestId = :id") fun get(id: String): GuardianConsentRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsert(row: GuardianConsentRow)
}
