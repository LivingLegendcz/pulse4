package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Query

/** Stav jedné verze objektu ve frontě, bez těla zprávy. */
data class InFlightRow(
    val recipient: String,
    val objectType: String,
    val objectId: String,
    val objectVersion: Long,
    val kind: String,
    val state: String,
)

/**
 * Dotazy plánovače sdílení nad evidencí odeslaného a frontou. Jsou tu zvlášť, aby plánovač při běžném běhu
 * nečetl celou evidenci ani těla zpráv ve frontě.
 */
@Suppress("TooManyFunctions") // jedna funkce na dotaz
@Dao
interface SharePlanDao {
    /**
     * Řádky evidence, které nejsou v klidu: zařazená verze čeká na potvrzení, nebo řádek nese značku k opětovnému
     * odeslání. V klidu je potvrzený otisk obsahu (64 znaků) a potvrzené odebrání (prázdný řetězec).
     */
    @Query("SELECT * FROM sent_projection WHERE length(contentHash) NOT IN (0, 64)")
    fun unsettled(): List<SentRow>

    @Query("SELECT * FROM sent_projection WHERE objectKey IN (:keys)")
    fun forKeys(keys: List<String>): List<SentRow>

    /** Celá evidence sdílených dní a aktivit (bez vah posílaných dítěti, ty mají vlastní pravidla). */
    @Query("SELECT * FROM sent_projection WHERE objectKey LIKE 'daily/%' OR objectKey LIKE 'activity/%'")
    fun shared(): List<SentRow>

    /** Evidence kopií sdílených plánů a odpovědí na návrhy (A-02); plánovač ji porovnává celou při každém běhu. */
    @Query("SELECT * FROM sent_projection WHERE objectKey LIKE 'plan/%' OR objectKey LIKE 'decision/%'")
    fun planLedger(): List<SentRow>

    /**
     * Příjemce o svou kopii mohl přijít: vše, co u něj podle evidence může být, se označí k opětovnému porovnání.
     * Odebrání (potvrzené `''` i čekající `'pending:'`) zůstávají, jak jsou.
     */
    @Query(
        "UPDATE sent_projection SET contentHash = :marker WHERE recipient = :recipient " +
            "AND contentHash NOT IN ('', 'pending:') AND (objectKey LIKE 'daily/%' OR objectKey LIKE 'activity/%' " +
            "OR objectKey LIKE 'plan/%' OR objectKey LIKE 'decision/%')",
    )
    fun markRecipient(recipient: String, marker: String): Int

    /** Evidence všeho sdíleného u jednoho příjemce: dny, aktivity a kopie plánů (odpovědi na návrhy se neodebírají). */
    @Query(
        "SELECT * FROM sent_projection WHERE recipient = :recipient " +
            "AND (objectKey LIKE 'daily/%' OR objectKey LIKE 'activity/%' OR objectKey LIKE 'plan/%')",
    )
    fun copiesOf(recipient: String): List<SentRow>

    /** Smaže evidenci odpovědí na návrhy příjemce, který už není kontaktem; odpovědi se nikdy neodebírají. */
    @Query("DELETE FROM sent_projection WHERE recipient = :recipient AND objectKey LIKE 'decision/%'")
    fun forgetDecisionsFor(recipient: String): Int

    /** Smaže evidenci objektů [keys] u všech příjemců (odpovědi na návrhy, které už vlastník nedrží). */
    @Query("DELETE FROM sent_projection WHERE objectKey IN (:keys)")
    fun forgetKeys(keys: List<String>): Int

    /** Zruší záznam o odložení u objektu, který se příjemci nikdy nezařadil (verze 0) a už se mu posílat nemá. */
    @Query("DELETE FROM sent_projection WHERE recipient = :recipient AND objectKey = :objectKey AND version <= 0")
    fun dropNeverSent(recipient: String, objectKey: String): Int

    @Query("DELETE FROM sent_projection WHERE recipient = :recipient AND (objectKey LIKE 'daily/%' OR objectKey LIKE 'activity/%')")
    fun forgetRecipient(recipient: String): Int

    @Query(
        "SELECT recipient, objectType, objectId, objectVersion, kind, state FROM outbox " +
            "WHERE state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION','FAILED_PERMANENT')",
    )
    fun inFlight(): List<InFlightRow>

    @Query("SELECT * FROM outbox WHERE state = 'EXPIRED_NEEDS_SNAPSHOT' AND nextAttemptAtMs = :pending")
    fun snapshotResetsPending(pending: Long): List<OutboxRow>

    @Query(
        "SELECT * FROM outbox WHERE recipient = :recipient AND objectType = :objectType AND objectId = :objectId " +
            "AND state IN ('QUEUED','HANDED_TO_TRANSPORT','STORED_IN_PROPAGATION')",
    )
    fun openFor(recipient: String, objectType: String, objectId: String): List<OutboxRow>
}
