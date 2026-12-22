package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * Dotazy přenosu identity (review G-01 / I-01): přemapování starého id na nové ([app.pulse4.android.di.IdentityRemap])
 * a oddíl identity v záloze `.p4bk` ([app.pulse4.android.di.IdentityBackup]). Čtení zálohy stránkuje podle primárního
 * klíče jako [BackupDao]; zápisy obnovy místní řádek nikdy nepřepíší (`IGNORE`).
 */
@Suppress("TooManyFunctions") // jedna funkce na dotaz
@Dao
interface IdentityDao {
    // ---- přemapování

    @Query("SELECT * FROM received_tombstone WHERE author = :author")
    fun tombstonesOf(author: String): List<ReceivedTombstoneRow>

    @Query("SELECT * FROM received_object WHERE author = :author")
    fun receivedOf(author: String): List<ReceivedRow>

    @Query("SELECT * FROM sent_projection WHERE recipient = :recipient")
    fun sentTo(recipient: String): List<SentRow>

    @Query("DELETE FROM sent_projection WHERE recipient = :recipient")
    fun deleteSentTo(recipient: String): Int

    @Query("DELETE FROM received_tombstone WHERE author = :author")
    fun deleteTombstonesOf(author: String): Int

    @Query("SELECT * FROM outbox WHERE recipient = :recipient AND state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION')")
    fun openOutboxTo(recipient: String): List<OutboxRow>

    @Query("SELECT COUNT(*) FROM contact")
    fun contactCount(): Int

    @Query("SELECT COUNT(*) FROM family_link")
    fun familyLinkCount(): Int

    @Query("SELECT COUNT(*) FROM grp")
    fun groupCount(): Int

    @Query("SELECT COUNT(*) FROM share_grant")
    fun grantCount(): Int

    @Query("SELECT COUNT(*) FROM guardian_consent")
    fun consentCount(): Int

    // ---- záloha identity (stránkování podle primárního klíče)

    @Query("SELECT * FROM contact WHERE identity > :after ORDER BY identity LIMIT :limit")
    fun contactsAfter(after: String, limit: Int): List<ContactRow>

    @Query("SELECT * FROM share_grant WHERE id > :after ORDER BY id LIMIT :limit")
    fun grantsAfter(after: String, limit: Int): List<GrantRow>

    @Query("SELECT * FROM grp WHERE id > :after ORDER BY id LIMIT :limit")
    fun groupsAfter(after: String, limit: Int): List<GroupRow>

    @Query("SELECT * FROM family_link WHERE id > :after ORDER BY id LIMIT :limit")
    fun familyLinksAfter(after: String, limit: Int): List<FamilyLinkRow>

    @Query("SELECT * FROM pending_request WHERE id > :after ORDER BY id LIMIT :limit")
    fun pendingRequestsAfter(after: String, limit: Int): List<PendingRequestRow>

    @Query("SELECT * FROM guardian_consent WHERE requestId > :after ORDER BY requestId LIMIT :limit")
    fun consentsAfter(after: String, limit: Int): List<GuardianConsentRow>

    @Query("SELECT * FROM proposal WHERE id > :after ORDER BY id LIMIT :limit")
    fun proposalsAfter(after: String, limit: Int): List<ProposalRow>

    @Query(
        "SELECT * FROM received_object WHERE author > :author OR (author = :author AND (objectType > :type OR " +
            "(objectType = :type AND objectId > :id))) ORDER BY author, objectType, objectId LIMIT :limit",
    )
    fun receivedAfter(author: String, type: String, id: String, limit: Int): List<ReceivedRow>

    @Query(
        "SELECT * FROM received_tombstone WHERE author > :author OR (author = :author AND (objectType > :type OR " +
            "(objectType = :type AND objectId > :id))) ORDER BY author, objectType, objectId LIMIT :limit",
    )
    fun tombstonesAfter(author: String, type: String, id: String, limit: Int): List<ReceivedTombstoneRow>

    @Query(
        "SELECT * FROM sent_projection WHERE recipient > :recipient OR (recipient = :recipient AND objectKey > :key) " +
            "ORDER BY recipient, objectKey LIMIT :limit",
    )
    fun sentAfter(recipient: String, key: String, limit: Int): List<SentRow>

    @Query(
        "SELECT * FROM delivered_key WHERE grantId > :grantId OR (grantId = :grantId AND (recipient > :recipient OR " +
            "(recipient = :recipient AND objectKey > :key))) ORDER BY grantId, recipient, objectKey LIMIT :limit",
    )
    fun deliveredKeysAfter(grantId: String, recipient: String, key: String, limit: Int): List<DeliveredKeyRow>

    /**
     * Zprávy na cestě a zprávy, které čekají na aktualizaci aplikace příjemce (I-09): na novém telefonu čekají dál
     * a do fronty je vrátí oznámení schopností příjemce.
     */
    @Query(
        "SELECT * FROM outbox WHERE eventId > :after AND (state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION') " +
            "OR (state = 'REJECTED_BY_PEER' AND lastError IS 'UNKNOWN_SCHEMA')) ORDER BY eventId LIMIT :limit",
    )
    fun openOutboxAfter(after: String, limit: Int): List<OutboxRow>

    @Query("SELECT * FROM receipt WHERE eventId > :after ORDER BY eventId LIMIT :limit")
    fun receiptsAfter(after: String, limit: Int): List<ReceiptRow>

    @Query("SELECT * FROM setting WHERE substr(`key`, 1, length(:prefix)) = :prefix ORDER BY `key`")
    fun settingsWithPrefix(prefix: String): List<SettingRow>

    @Query("DELETE FROM setting WHERE `key` = :key")
    fun deleteSetting(key: String): Int

    @Query("DELETE FROM setting WHERE substr(`key`, 1, length(:prefix)) = :prefix")
    fun deleteSettingsWithPrefix(prefix: String): Int

    // ---- obnova identity (nikdy nepřepíše místní řádek)

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertContact(row: ContactRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertGrant(row: GrantRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertGroup(row: GroupRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertFamilyLink(row: FamilyLinkRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertPendingRequest(row: PendingRequestRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertConsent(row: GuardianConsentRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertProposal(row: ProposalRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertReceived(row: ReceivedRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertTombstone(row: ReceivedTombstoneRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertSent(row: SentRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertDeliveredKey(row: DeliveredKeyRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertOutbox(row: OutboxRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertReceipt(row: ReceiptRow): Long
}
