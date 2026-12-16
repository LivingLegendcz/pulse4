package app.pulse4.sync

/**
 * Co jsme příjemci u jednoho objektu naposledy zařadili ([version], [contentHash]) a kterou verzi příjemce
 * potvrdil ([ackedVersion]). Jsou to dvě různá tvrzení: podle zařazené verze se odebírá (cokoli, co mohlo opustit
 * telefon, se musí dát vzít zpět), ale přeskočit odeslání smíme jen tehdy, když je stejný obsah potvrzený nebo
 * ještě na cestě. Evidence bez potvrzení (paměťové implementace) se chová jako dřív: zařazeno = doručeno.
 */
data class SentRecord(val version: Long, val contentHash: String, val ackedVersion: Long = version)

/** Co jsme kterému příjemci naposledy odeslali (objekt = `daily/<datum>` nebo `activity/<id>`). */
interface SentLedger {
    fun last(recipient: String, objectKey: String): SentRecord?

    /**
     * Příjemci, kteří podle evidence mohou držet kopii objektu [objectKey], i když už k němu nemají žádné oprávnění.
     * Plánovač je projde také, aby jim poslal odebrání. Výchozí implementace nikoho nevrací.
     */
    fun holders(objectKey: String): Collection<String> = emptyList()
}

/** Zvláštní hodnoty `contentHash` v evidenci odeslaného. Cokoli jiného je otisk obsahu poslední zařazené verze. */
object SentMarkers {
    /** Poslední zařazená zpráva je odebrání. */
    const val REMOVED = ""

    /** Nepotvrzená zpráva vypršela nebo si příjemce řekl o snapshot: pošle se znovu. */
    const val EXPIRED = "expired"

    /** Ruční „Znovu odeslat vše“; za prefixem je čas. */
    const val MANUAL_RESEND_PREFIX = "manual_resend_"

    /** Příjemce má vyšší verzi, než evidujeme (naše evidence je pozadu): pošle se znovu s verzí nad jeho. */
    const val STALE = "stale"

    /** Příjemce o svou kopii mohl přijít (nové spárování, žádost o snapshot): pošle se znovu. */
    const val RESET = "reset"

    private const val RETRY_AFTER_PREFIX = "retry_after:"

    /** Příjemce obsah s otiskem [hash] odmítl; stejný obsah se mu do [untilMs] znovu neposílá. */
    fun retryAfter(untilMs: Long, hash: String): String = "$RETRY_AFTER_PREFIX$untilMs:$hash"

    /** Dvojice (do kdy se neposílá, otisk odmítnutého obsahu), nebo `null`, když [marker] není odklad. */
    fun parseRetryAfter(marker: String): Pair<Long, String>? {
        val rest = marker.takeIf { it.startsWith(RETRY_AFTER_PREFIX) }?.substring(RETRY_AFTER_PREFIX.length)
        val sep = rest?.indexOf(':') ?: -1
        val until = if (rest != null && sep > 0) rest.substring(0, sep).toLongOrNull() else null
        return if (rest != null && until != null) until to rest.substring(sep + 1) else null
    }

    /**
     * Uložená podoba v jednom sloupci: dokud příjemce zařazenou verzi nepotvrdil, stojí před otiskem tento prefix
     * (odebrání čekající na potvrzení je tedy samotný prefix). Hodnota bez prefixu je potvrzená; tak se čtou
     * i všechny záznamy z doby před zavedením potvrzení, takže se po aktualizaci nic neposílá znovu.
     */
    const val PENDING_PREFIX = "pending:"

    /** Zápis pro právě zařazenou verzi s obsahem [contentHash] ([REMOVED] pro odebrání). */
    fun pending(contentHash: String): String = PENDING_PREFIX + contentHash

    /**
     * Novější verze se má poslat, ale kvůli limitu zpráv na příjemce se zatím nezařadila. Prefix stojí před dosavadní
     * uloženou hodnotou a na význam záznamu nemá vliv; jen říká plánovači, že se k objektu má vrátit, až bude mít
     * příjemce volno. U objektu, který se ještě nikdy neposlal, je to záznam s verzí 0.
     */
    const val DEFERRED_PREFIX = "deferred:"

    fun deferred(stored: String): String = if (isDeferred(stored)) stored else DEFERRED_PREFIX + stored
    fun isDeferred(stored: String): Boolean = stored.startsWith(DEFERRED_PREFIX)
    fun withoutDeferral(stored: String): String = stored.removePrefix(DEFERRED_PREFIX)

    /** Uložená hodnota → záznam evidence (otisk bez prefixů a potvrzená verze). */
    fun decode(version: Long, stored: String): SentRecord {
        val value = withoutDeferral(stored)
        return if (value.startsWith(PENDING_PREFIX)) {
            SentRecord(version, value.substring(PENDING_PREFIX.length), ackedVersion = version - 1)
        } else {
            SentRecord(version, value, ackedVersion = version)
        }
    }

    /** Je uložená hodnota v klidu (potvrzený obsah nebo potvrzené odebrání), takže se k ní plánovač nemusí vracet? */
    fun isSettled(stored: String): Boolean = stored.length == SETTLED_HASH_LENGTH || stored.isEmpty()

    private const val SETTLED_HASH_LENGTH = 64

    /** Může příjemce podle evidence ještě nějakou verzi objektu držet? Verze 0 znamená, že se nikdy nic nezařadilo. */
    fun mayHoldCopy(record: SentRecord): Boolean =
        record.version > 0 && (record.contentHash != REMOVED || record.ackedVersion < record.version)
}

/**
 * Jediné pravidlo pro odesílání i odebírání: porovná, co má příjemce u objektu mít teď ([desiredHash], `null` = nic),
 * s evidencí odeslaného. Používá ho plánovač denních souhrnů i aktivit.
 */
object LedgerReconciler {
    sealed interface Decision {
        data object Skip : Decision
        data class Upsert(val version: Long) : Decision
        data class Remove(val version: Long) : Decision
    }

    /**
     * @param inFlight poslední zařazená verze je ještě ve frontě nebo na cestě
     * @param mayResendLost smí se znovu vytvořit zpráva, která se ztratila (vypršela, byla zrušena)? U příjemce,
     *   který se dlouho neozval, ne: jinak by se pro něj vše vytvářelo stále dokola.
     */
    fun decide(
        desiredHash: String?,
        last: SentRecord?,
        inFlight: Boolean,
        nowMs: Long,
        mayResendLost: Boolean = true,
    ): Decision {
        // Bez záznamu, nebo jen se záznamem o odložení (verze 0): příjemci se ještě nikdy nic nezařadilo.
        if (last == null || last.version <= 0L) return if (desiredHash == null) Decision.Skip else Decision.Upsert(1)
        // V klidu: poslední zařazená verze je potvrzená nebo na cestě, anebo se ztracené znovu vytvářet nemá.
        val quiet = last.ackedVersion >= last.version || inFlight || !mayResendLost
        val keep = if (desiredHash == null) {
            // Příjemce nemá mít nic. Odebrání se posílá vždy, když u něj podle evidence může být jakákoli verze.
            last.contentHash == SentMarkers.REMOVED && quiet
        } else if (last.contentHash == desiredHash) {
            quiet
        } else {
            val rejected = SentMarkers.parseRetryAfter(last.contentHash)
            rejected != null && rejected.second == desiredHash && nowMs < rejected.first
        }
        val next = last.version + 1
        return when {
            keep -> Decision.Skip
            desiredHash == null -> Decision.Remove(next)
            else -> Decision.Upsert(next)
        }
    }
}
