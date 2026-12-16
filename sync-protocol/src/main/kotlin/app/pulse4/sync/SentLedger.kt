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
        if (!marker.startsWith(RETRY_AFTER_PREFIX)) return null
        val rest = marker.substring(RETRY_AFTER_PREFIX.length)
        val sep = rest.indexOf(':')
        if (sep <= 0) return null
        val until = rest.substring(0, sep).toLongOrNull() ?: return null
        return until to rest.substring(sep + 1)
    }

    /** Může příjemce podle evidence ještě nějakou verzi objektu držet? */
    fun mayHoldCopy(record: SentRecord): Boolean = record.contentHash != REMOVED || record.ackedVersion < record.version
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
        if (last == null) return if (desiredHash == null) Decision.Skip else Decision.Upsert(1)
        val next = last.version + 1
        val settled = last.ackedVersion >= last.version || inFlight
        if (desiredHash == null) {
            // Příjemce nemá mít nic. Odebrání se posílá vždy, když u něj podle evidence může být jakákoli verze.
            if (last.contentHash != SentMarkers.REMOVED) return Decision.Remove(next)
            return if (settled || !mayResendLost) Decision.Skip else Decision.Remove(next)
        }
        if (last.contentHash == desiredHash) {
            return if (settled || !mayResendLost) Decision.Skip else Decision.Upsert(next)
        }
        val rejected = SentMarkers.parseRetryAfter(last.contentHash)
        if (rejected != null && rejected.second == desiredHash && nowMs < rejected.first) return Decision.Skip
        return Decision.Upsert(next)
    }
}
