package app.pulse4.android.data

import androidx.room.Transactor
import androidx.room.execSQL
import androidx.room.useWriterConnection
import kotlinx.coroutines.runBlocking

/**
 * Evidence změn podkladů sdílení: které dny (`daily/<datum>`) a aktivity (`activity/<id>`) se od posledního
 * plánování změnily. Plánovač díky ní přepočítává jen změněné objekty, ne celou historii při každém běhu.
 *
 * Záznamy píšou databázové triggery uvnitř téže transakce jako sama změna dat (import, smazání, označení měření
 * za chybné), takže žádná cesta zápisu nemůže změnu zapomenout nahlásit.
 *
 * Tabulka `share_dirty` i triggery žijí mimo schéma Room: Room je nezná a neověřuje, takže nevyžadují migraci
 * ani novou verzi databáze. Vytvoří se při prvním plánování; do té doby (a kdykoli by chyběly, třeba po obnově
 * staršího souboru databáze) plánovač přepočítá vše.
 *
 * Stav řádku: `claimed = 0` změna čeká na plánovač, `claimed = 1` plánovač ji právě zpracovává. Změna, která
 * přijde během zpracování, řádek vrátí na 0, takže se po dokončení běhu nesmaže a zpracuje se znovu.
 */
class ShareChangeLog(private val db: AppDatabase) {

    /** Vytvoří tabulku a triggery, pokud chybí. Vrací `true`, když už byly úplné (změny od minula jsou zaznamenané). */
    fun ensureInstalled(): Boolean = write { conn ->
        val tablePresent = conn.usePrepared("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$TABLE'") { st ->
            st.step() && st.getLong(0) > 0L
        }
        val triggersPresent = conn.usePrepared(
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND name LIKE '$TRIGGER_PREFIX%'",
        ) { st -> if (st.step()) st.getLong(0) else 0L }
        if (tablePresent && triggersPresent == TRIGGERS.size.toLong()) {
            true
        } else {
            conn.execSQL("CREATE TABLE IF NOT EXISTS $TABLE (objectKey TEXT NOT NULL PRIMARY KEY, claimed INTEGER NOT NULL DEFAULT 0)")
            TRIGGERS.forEach { conn.execSQL(it) }
            false
        }
    }

    /** Převezme všechny dosud zaznamenané změny a vrátí jejich klíče (včetně těch, které minulý běh nedokončil). */
    fun claim(): Set<String> = write { conn ->
        conn.execSQL("UPDATE $TABLE SET claimed = 1 WHERE claimed = 0")
        conn.usePrepared("SELECT objectKey FROM $TABLE WHERE claimed = 1") { st ->
            buildSet { while (st.step()) add(st.getText(0)) }
        }
    }

    /**
     * Uzavře převzaté změny kromě [keep] (klíče, které se tentokrát nepodařilo zpracovat, např. kvůli limitu fronty).
     * Co se mezitím změnilo znovu, zůstává.
     */
    fun release(keep: Set<String>) = write { conn ->
        conn.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
            if (keep.isNotEmpty()) {
                usePrepared("UPDATE $TABLE SET claimed = 2 WHERE objectKey = ? AND claimed = 1") { st ->
                    for (key in keep) {
                        st.bindText(1, key)
                        st.step()
                        st.reset()
                    }
                }
            }
            execSQL("DELETE FROM $TABLE WHERE claimed = 1")
            execSQL("UPDATE $TABLE SET claimed = 1 WHERE claimed = 2")
        }
    }

    /** Výslovně zaznamená klíče k dalšímu zpracování (objekty, které plánovač odložil). */
    fun mark(keys: Collection<String>) {
        if (keys.isEmpty()) return
        write { conn ->
            conn.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                usePrepared("INSERT OR REPLACE INTO $TABLE (objectKey, claimed) VALUES (?, 0)") { st ->
                    for (key in keys) {
                        st.bindText(1, key)
                        st.step()
                        st.reset()
                    }
                }
            }
        }
    }

    /** Zahodí všechny záznamy (po smazání všech dat). */
    fun clear() = write { conn ->
        val present = conn.usePrepared("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$TABLE'") { st ->
            st.step() && st.getLong(0) > 0L
        }
        if (present) conn.execSQL("DELETE FROM $TABLE")
    }

    private fun <T> write(block: suspend (Transactor) -> T): T = runBlocking { db.useWriterConnection { block(it) } }

    companion object {
        const val TABLE = "share_dirty"

        /** Verze je součástí názvu: při změně definic stačí zvýšit číslo a staré triggery zahodit. */
        private const val TRIGGER_PREFIX = "share_dirty_v1_"

        /**
         * Zápis klíče nezávislý na konfliktní politice vnějšího příkazu (`INSERT OR REPLACE` importu by ji vnutil
         * i příkazům v těle triggeru): nejdřív vrátí existující řádek mezi čekající, pak vloží chybějící.
         */
        private fun markSql(keyExpr: String, guard: String): String =
            "UPDATE $TABLE SET claimed = 0 WHERE objectKey = $keyExpr AND claimed <> 0; " +
                "INSERT INTO $TABLE (objectKey, claimed) SELECT $keyExpr, 0 WHERE $guard " +
                "AND NOT EXISTS (SELECT 1 FROM $TABLE WHERE objectKey = $keyExpr);"

        private fun trigger(name: String, event: String, body: String, condition: String? = null): String =
            "CREATE TRIGGER IF NOT EXISTS $TRIGGER_PREFIX$name $event" +
                (condition?.let { " WHEN $it" } ?: "") + " BEGIN $body END"

        private const val NEW_DAY = "'daily/' || NEW.localDate"
        private const val OLD_DAY = "'daily/' || OLD.localDate"

        /** Den řádku, který `INSERT OR REPLACE` právě přepisuje (starý řádek zmizí bez DELETE triggeru). */
        private const val REPLACED_DAY = "(SELECT 'daily/' || o.localDate FROM observation o WHERE o.id = NEW.id)"

        internal val TRIGGERS: List<String> = listOf(
            trigger(
                "obs_bi", "BEFORE INSERT ON observation",
                markSql(REPLACED_DAY, "$REPLACED_DAY IS NOT NULL"),
                condition = "EXISTS (SELECT 1 FROM observation o WHERE o.id = NEW.id AND o.localDate IS NOT NULL AND o.localDate IS NOT NEW.localDate)",
            ),
            trigger("obs_ai", "AFTER INSERT ON observation", markSql(NEW_DAY, "NEW.localDate IS NOT NULL"), condition = "NEW.localDate IS NOT NULL"),
            trigger(
                "obs_au", "AFTER UPDATE ON observation",
                markSql(OLD_DAY, "OLD.localDate IS NOT NULL") + " " + markSql(NEW_DAY, "NEW.localDate IS NOT NULL"),
            ),
            trigger("obs_ad", "AFTER DELETE ON observation", markSql(OLD_DAY, "OLD.localDate IS NOT NULL"), condition = "OLD.localDate IS NOT NULL"),
            trigger("act_ai", "AFTER INSERT ON activity", markSql("'activity/' || NEW.id", "1")),
            trigger("act_au", "AFTER UPDATE OF json, startUtcMs, sport ON activity", markSql("'activity/' || NEW.id", "1")),
            trigger("act_ad", "AFTER DELETE ON activity", markSql("'activity/' || OLD.id", "1")),
            trigger("trk_ai", "AFTER INSERT ON track", markSql("'activity/' || NEW.activityId", "1")),
            trigger("trk_au", "AFTER UPDATE ON track", markSql("'activity/' || NEW.activityId", "1")),
            trigger("trk_ad", "AFTER DELETE ON track", markSql("'activity/' || OLD.activityId", "1")),
        )
    }
}
