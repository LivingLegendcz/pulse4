package app.pulse4.android.di

import androidx.room.execSQL
import androidx.room.useWriterConnection
import app.pulse4.android.brand.BrandSources
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ShareChangeLog
import app.pulse4.android.map.OfflineMaps
import app.pulse4.android.ui.KEY_HR_MAX
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

/** Co „Smazat všechna moje data“ udělá, než se uživatel rozhodne. */
data class ErasurePreview(val ownGrants: Int, val circlesToLeave: Int, val circlesToHandOver: Int)

/**
 * Jak daleko jsou žádosti o odebrání, které mazání rozeslalo.
 *
 * @param total kolik žádostí (odebrání dat, změny členství) vzniklo
 * @param waitingOnPhone ještě neopustily telefon
 * @param onTheWay odeslané nebo uložené na uzlu, příjemce je zatím nepotvrdil
 */
data class ErasureProgress(
    val startedAtMs: Long,
    val total: Int,
    val waitingOnPhone: Int,
    val onTheWay: Int,
    val recipientsWaiting: Int,
) {
    val confirmed: Int get() = (total - waitingOnPhone - onTheWay).coerceAtLeast(0)

    /** Všechny žádosti opustily telefon: po smazání místních dat se už nic neztratí. */
    val everythingLeftPhone: Boolean get() = waitingOnPhone == 0
}

/**
 * „Smazat všechna moje data“: nejdřív odvolá všechna vlastní sdílení a opustí kruhy, aby aplikace příjemců dostaly
 * žádost o odebrání toho, co už mají, a teprve potom se mažou místní data. Kdyby uživatel aplikaci rovnou
 * odinstaloval, žádná žádost by neodešla a příjemcům by jeho historie zůstala.
 */
class DataErasure internal constructor(
    private val share: ShareService,
    private val outbox: OutboxManager,
    private val getRaw: (String) -> String?,
    private val put: (String, String) -> Unit,
    private val selfId: () -> String,
) {
    @Serializable
    private data class State(val startedAtMs: Long, val total: Int)

    fun preview(): ErasurePreview {
        val self = selfId()
        val circles = share.groups().values.filter { !it.dissolved && self in it.members }
        val (leave, handOver) = circles.partition { CircleAdminPolicy.canLeaveDirectly(it, self) }
        return ErasurePreview(share.grants().count { it.active && it.ownerId == self }, leave.size, handOver.size)
    }

    /**
     * Odvolá vlastní sdílení a opustí kruhy. Kruh, kde je uživatel posledním správcem, předá jinému členovi a teprve
     * pak ho opustí (review B-13: kruh přežije ztrátu správce; dřív se rozpustil všem). Volání lze opakovat; co je
     * hotové, se přeskočí.
     *
     * @return chyby jednotlivých kroků (prázdné = vše proběhlo)
     */
    fun begin(nowMs: Long): List<String> {
        val self = selfId()
        val failures = mutableListOf<String>()
        for (group in share.groups().values.filter { !it.dissolved && self in it.members }) {
            val result = share.leaveCircle(group.id, handOver = true)
            result.exceptionOrNull()?.let { failures += "${group.name}: ${it.message}" }
        }
        for (grant in share.grants().filter { it.active && it.ownerId == self }) {
            runCatchingCancellable { share.revoke(grant.id, nowMs) }.exceptionOrNull()?.let { failures += "${grant.id}: ${it.message}" }
        }
        // Plánovač dorovná evidenci odeslaného: odebrání dostane i ten, kdo data drží bez platného oprávnění.
        runCatchingCancellable { share.planAndEnqueue(nowMs) }.exceptionOrNull()?.let { failures += it.message ?: it.toString() }
        val open = openRequests()
        val before = state()
        put(KEY, Wire.json.encodeToString(State.serializer(), State(before?.startedAtMs ?: nowMs, maxOf(before?.total ?: 0, open.size))))
        return failures
    }

    /** `null`, dokud mazání nezačalo. */
    fun progress(): ErasureProgress? {
        val state = state() ?: return null
        val open = openRequests()
        val waiting = open.filter { it.state == DeliveryState.QUEUED }
        return ErasureProgress(
            startedAtMs = state.startedAtMs,
            total = maxOf(state.total, open.size),
            waitingOnPhone = waiting.size,
            onTheWay = open.size - waiting.size,
            recipientsWaiting = open.mapTo(HashSet()) { it.recipient }.size,
        )
    }

    /** Uživatel si mazání rozmyslel. Odvolaná sdílení a opuštěné kruhy se tím nevracejí. */
    fun forget() = put(KEY, "")

    private fun state(): State? = getRaw(KEY)?.takeIf { it.isNotBlank() }?.let {
        runCatchingCancellable { Wire.json.decodeFromString(State.serializer(), it) }.getOrNull()
    }

    private fun openRequests() = outbox.inFlight().filter { it.kind in Kinds.control && it.state in OPEN }

    companion object {
        const val KEY = "erasure.state"
        private val OPEN = setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION)

        /**
         * Tabulky s vlastními i přijatými zdravotními daty a s frontou. Zůstávají kontakty, kruhy, rodinné vazby,
         * souhlasy zástupce a nastavení: u účtu nezletilého nesmí mazání dat zrušit věkový zámek ani vazbu na rodiče.
         *
         * Zůstává také evidence odebraných sdílených objektů (`received_tombstone`). Nenese žádný obsah, jen verzi,
         * kterou odesílatel svá data odvolal. Záznamy přijetí časem vyprší a starou zprávu doručenou znovu pak zastaví
         * už jen tato verze ([app.pulse4.android.data.DbMaintenance] ji proto nikdy nemaže); bez ní by se odvolaná
         * data po smazání mohla do telefonu vrátit.
         */
        private val HEALTH_TABLES = listOf(
            "observation", "source_record", "activity", "track", "activity_edit", "area_state", "excluded_measurement",
            "received_object", "sent_projection", "delivered_key", "outbox",
            "plan_revision", "proposal", "export_record", "workout_template",
        )

        /**
         * Zdravotní údaje uložené v nastavení; mažou se s daty: rozhodnutí nad jednotlivými měřeními (stejně jako
         * vyloučení měření) a osobní maximální tep, který uživatel zadal (F-06).
         */
        private val HEALTH_SETTINGS = listOf(BackupContent.CONFIRMED_WEIGHINGS, KEY_HR_MAX)

        /**
         * Složky se zdravotními daty mimo databázi: zapečetěné soubory aktivit z importu, kopie souborů a záznamy
         * provozu z hodinek ([GarminDirectService]), připravená nebo rozpracovaná záloha ([BackupController]) a
         * diagnostické balíčky ([DiagnosticsService]). Evidence souborů už stažených z hodinek zůstává, aby je příští
         * synchronizace nepřinesla zpět.
         */
        fun healthDataDirs(noBackupDir: File, cacheDir: File): List<File> = listOf(
            File(noBackupDir, "fit"),
            File(noBackupDir, "garmin-ble/fit"),
            File(noBackupDir, "garmin-ble/logs"),
            File(noBackupDir, "garmin-ble/partial"), // rozpracovaná stažení z hodinek (začátky FIT souborů)
            File(noBackupDir, WithingsWatchService.DIR), // surové záznamy z hodinek Withings
            File(noBackupDir, BrandSources.DIR),
            OfflineMaps.dir(noBackupDir), // uložené oblasti prozrazují, kde uživatel sportuje
            File(cacheDir, "backup"),
            File(cacheDir, "diagnostics"),
        )

        /**
         * Odhlásí účty zdrojů (volat z IO, před [wipeHealthData]): s platným přihlášením by další automatický import
         * smazaná data stáhl znovu.
         */
        fun signOutSources(sl: ServiceLocator) {
            runCatchingCancellable { sl.withings.disconnect() }
            runCatchingCancellable { sl.garminExt.logout() }
            runCatchingCancellable { sl.brandSources.forgetAll() }
        }

        /**
         * Smaže zdravotní data, frontu a obsah složek [dataDirs] (viz [healthDataDirs]), nic dalšího. Volající potom
         * znovu načte nastavení z databáze. Vrací tabulky, které se smazat nepodařilo.
         */
        fun wipeHealthData(db: AppDatabase, dataDirs: List<File>): List<String> {
            // Audit 2026-12-23 (10, finding 25): a plain DELETE only marks the pages free, so the erased rows stay in
            // the file (and in the WAL) until SQLite happens to reuse them. secure_delete overwrites them as they are
            // freed; the checkpoint and VACUUM then rewrite the file without the old pages.
            runCatchingCancellable { runBlocking { db.useWriterConnection { it.execSQL("PRAGMA secure_delete = ON") } } }
            val failed = HEALTH_TABLES.filter { table ->
                runCatchingCancellable { runBlocking { db.useWriterConnection { it.execSQL("DELETE FROM $table") } } }.isFailure
            }
            runCatchingCancellable { db.backup().deleteSettings(HEALTH_SETTINGS) }
            runCatchingCancellable { ShareChangeLog(db).clear() }
            for (dir in dataDirs) runCatchingCancellable { dir.listFiles()?.forEach { it.deleteRecursively() } }
            runCatchingCancellable {
                runBlocking {
                    db.useWriterConnection {
                        it.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
                        it.execSQL("VACUUM")
                        it.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
                    }
                }
            }
            return failed
        }
    }
}
