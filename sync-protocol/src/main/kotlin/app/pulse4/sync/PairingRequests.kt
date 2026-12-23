package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Jedna žádost o spárování (H2-01): ověřený pozdrav s klíčem odesílatele, nebo jen stopa, že se ozval neznámý
 * odesílatel. Zprávy samotné se nedrží (audit H-7); po spárování je odesílatel pošle znovu.
 */
@Serializable
data class PairingRequest(
    val address: String,
    /** Klíč a jméno z ověřeného pozdravu; bez nich žádost přijmout nejde (zbývá naskenovat QR kód). */
    val pub: String? = null,
    val name: String? = null,
    /** Druhy zpráv, které odesílatel poslal a které čekají na spárování; jen jeho tvrzení. */
    val kinds: List<String> = emptyList(),
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val count: Int = 1,
    /**
     * Pozdrav nesl pozvánku z kódu tohoto telefonu: odesílatel je někdo, komu uživatel svůj kód ukázal. Jen takové
     * žádosti se ohlašují oznámením a nejdou vytlačit žádostmi cizích telefonů.
     */
    val invited: Boolean = false,
    /** Čas vzniku nejnovějšího pozdravu podle hodin odesílatele; stejný pozdrav znovu je opakování, ne nová žádost. */
    val helloAtMs: Long = 0,
) {
    val verified: Boolean get() = pub != null
    val fingerprint: String? get() = pub?.let(Pairing::fingerprint)
}

/**
 * Pozdrav adresy [address], který už uživatel vyřídil spárováním. Stejný nebo starší pozdrav ([helloAtMs] podle hodin
 * odesílatele) se podruhé neukáže: zachycená kopie nesmí po odebrání kontaktu založit žádost jeho jménem.
 */
@Serializable
data class HandledHello(val address: String, val helloAtMs: Long, val atMs: Long)

/**
 * Adresa, jejíž neověřené zprávy už nezakládají stopu neznámého odesílatele: kontakt, který uživatel odebral (jeho
 * telefon o tom neví a posílá dál), nebo stopa, kterou uživatel skryl. Platí od [atMs] po [PairingRequests.MUTED_KEEP_MS].
 */
@Serializable
data class MutedSender(val address: String, val atMs: Long)

/**
 * Omezený seznam žádostí o spárování v tomto telefonu. Tři oddělené třídy, aby jedna nevytlačila druhou:
 *  - žádosti s pozvánkou z vlastního kódu (nejvýš [MAX_REQUESTS]); kdo přišel dřív, zůstává, dokud ho uživatel nevyřídí;
 *  - ověřené pozdravy bez pozvánky (nejvýš [MAX_UNINVITED], nejnovější): pošle je kdokoli, kdo zná adresu ze sítě;
 *  - stopy neznámých odesílatelů (nejvýš [MAX_TRACES], nejnovější).
 * Co se měsíc neozvalo, zmizí. Odmítnutá adresa se už znovu neukazuje; spárovat se s ní jde dál QR kódem.
 */
@Serializable
data class PairingRequests(
    val requests: List<PairingRequest> = emptyList(),
    val declined: List<String> = emptyList(),
    val handled: List<HandledHello> = emptyList(),
    /**
     * Adresy, které už nezakládají stopu neznámého odesílatele: odebrané kontakty (jejich telefon posílá dál, dokud
     * si odebrání nevšimne) a stopy, které uživatel skryl. Bez toho se karta vracela s každou další zprávou. Pozdrav
     * s klíčem (žádost o spárování) z těchto adres projde dál; ztlumení končí spárováním nebo po [MUTED_KEEP_MS].
     */
    val muted: List<MutedSender> = emptyList(),
) {
    enum class Change {
        /** Nový ověřený pozdrav (nebo stopa, která se pozdravem ověřila): uživatel může žádost přijmout. */
        NEW_REQUEST,

        /** První stopa neznámého odesílatele. */
        NEW_TRACE,

        /** Další zpráva od odesílatele, o kterém už seznam ví. */
        UPDATED,

        /** Odmítnutá adresa, opakovaný pozdrav, nebo zpráva, na kterou už v seznamu není místo. */
        IGNORED,
    }

    val pending: List<PairingRequest> get() = requests.filter { it.verified }
    val traces: List<PairingRequest> get() = requests.filterNot { it.verified }

    /**
     * Zapíše zprávu od odesílatele mimo kontakty.
     *
     * @param invited pozdrav nese pozvánku, která právě platí (posuzuje volající, který pozvánku vydal)
     */
    fun record(msg: StrangerMessage, nowMs: Long, invited: Boolean = false): Pair<PairingRequests, Change> {
        val live = expire(nowMs)
        val address = msg.address.lowercase()
        val existing = live.requests.firstOrNull { it.address == address }
        if (live.ignores(existing, msg, invited, nowMs)) return live to Change.IGNORED
        val (entry, change) = recorded(existing, msg, invited, nowMs)
        val next = live.copy(requests = bounded(listOf(entry) + live.requests.filterNot { it.address == address }))
        // Na novou žádost už není místo (plná třída): seznam zůstává, jak byl.
        return if (next.requests.any { it.address == address }) next to change else live to Change.IGNORED
    }

    /**
     * Zpráva, která se nezapisuje: od odmítnuté adresy, neověřená zpráva od ztlumené adresy, pozdrav už vyřízený,
     * nebo opakování krátce po předchozí.
     */
    private fun ignores(existing: PairingRequest?, msg: StrangerMessage, invited: Boolean, nowMs: Long): Boolean {
        val address = msg.address.lowercase()
        val stale = msg is StrangerMessage.Hello && alreadyHandled(address, msg.sentAtMs, existing)
        val silenced = address in declined || (msg is StrangerMessage.Unknown && muted.any { it.address == address })
        return silenced || stale || (existing != null && repeats(existing, msg, invited, nowMs))
    }

    /**
     * Pozdrav, který nic nového neříká: starší než ten, který žádost už nese, nebo stejný či starší než pozdrav, který
     * uživatel u této adresy vyřídil spárováním (přehraná kopie po odebrání kontaktu).
     */
    private fun alreadyHandled(address: String, sentAtMs: Long, existing: PairingRequest?): Boolean =
        handled.any { it.address == address && sentAtMs <= it.helloAtMs } ||
            (existing?.verified == true && sentAtMs < existing.helloAtMs)

    /**
     * Žádost vyřízená spárováním (přijetí nebo QR kód): zmizí, adresa přestane být odmítnutá i ztlumená a její
     * pozdrav se zapamatuje jako vyřízený.
     */
    fun paired(address: String, nowMs: Long): PairingRequests {
        val a = address.lowercase()
        val helloAtMs = requests.firstOrNull { it.address == a }?.helloAtMs ?: 0
        return copy(requests = requests.filterNot { it.address == a }, declined = declined - a, muted = muted.filterNot { it.address == a })
            .helloHandled(a, helloAtMs, nowMs)
    }

    /** Pozdrav kontaktu [address] z času [helloAtMs] je vyřízený (přijala ho žádost nebo příjem od známého kontaktu). */
    fun helloHandled(address: String, helloAtMs: Long, nowMs: Long): PairingRequests {
        val a = address.lowercase()
        val known = handled.firstOrNull { it.address == a }
        if (helloAtMs <= 0 || (known != null && known.helloAtMs >= helloAtMs)) return this
        val kept = handled.filterNot { it.address == a } + HandledHello(a, helloAtMs, nowMs)
        return copy(handled = kept.sortedBy { it.atMs }.takeLast(MAX_HANDLED))
    }

    /**
     * Skrytá stopa: zmizí a další neověřené zprávy z téže adresy už stopu nezaloží (dřív se karta vrátila s každou
     * další zprávou, takže skrýt nešla). Adresa se neblokuje: u stopy není ověřená a mohla by patřit někomu jinému,
     * proto se pozdrav s klíčem od jejího majitele ukáže jako žádost dál.
     */
    fun dismiss(address: String, nowMs: Long): PairingRequests {
        val a = address.lowercase()
        return copy(requests = requests.filterNot { it.address == a }, muted = withMuted(muted, a, nowMs))
    }

    /**
     * Kontakt [address] byl odebrán. Jeho telefon o tom neví a posílá dál; ty zprávy už nejsou „neznámý odesílatel“,
     * kterého má uživatel hledat a párovat. Žádost o spárování od něj (pozdrav s klíčem) se ukáže dál.
     */
    fun removed(address: String, nowMs: Long): PairingRequests {
        val a = address.lowercase()
        return copy(requests = requests.filterNot { it.address == a && !it.verified }, muted = withMuted(muted, a, nowMs))
    }

    fun decline(address: String): PairingRequests {
        val a = address.lowercase()
        return copy(requests = requests.filterNot { it.address == a }, declined = (declined - a + a).takeLast(MAX_DECLINED))
    }

    /**
     * Bez žádostí a stop, které se déle než [MAX_AGE_MS] neozvaly, bez vyřízených pozdravů, které už samy vypršely
     * (pozdrav platí nejdéle [ContactHello.TTL_MS], takže starší kopii odmítne už kontrola platnosti), a bez ztlumení
     * starších než [MUTED_KEEP_MS].
     */
    fun expire(nowMs: Long): PairingRequests {
        val fresh = requests.filter { nowMs - it.lastSeenMs <= MAX_AGE_MS }
        val remembered = handled.filter { nowMs - it.atMs <= HANDLED_KEEP_MS }
        val quiet = muted.filter { nowMs - it.atMs <= MUTED_KEEP_MS }
        val unchanged = fresh.size == requests.size && remembered.size == handled.size && quiet.size == muted.size
        return if (unchanged) this else copy(requests = fresh, handled = remembered, muted = quiet)
    }

    fun encode(): String = Wire.json.encodeToString(this)

    companion object {
        const val MAX_REQUESTS = 12
        const val MAX_UNINVITED = 4
        const val MAX_TRACES = 5
        const val MAX_DECLINED = 64
        const val MAX_HANDLED = 64
        const val MAX_MUTED = 64
        const val MAX_KINDS = 6

        /** Opakování téže zprávy do minuty se nezapisuje. */
        const val REPEAT_WINDOW_MS = 60_000L

        /** Žádost nebo stopa, která se tak dlouho neozvala, zmizí (stejně dlouho platí pozdrav sám). */
        const val MAX_AGE_MS: Long = ContactHello.TTL_MS

        /** Jak dlouho se pamatuje vyřízený pozdrav: o něco déle, než může platit jeho kopie. */
        const val HANDLED_KEEP_MS: Long = ContactHello.TTL_MS + 2 * ContactHello.MAX_CLOCK_SKEW_MS

        /**
         * Jak dlouho se pamatuje ztlumená adresa. Telefon odebraného kontaktu přestane tvořit nové zprávy po dvou
         * týdnech bez odpovědi a už rozeslané ještě nějakou dobu opakuje; tři měsíce to kryjí s rezervou a adresa
         * odebraného člověka v telefonu nezůstává déle, než je třeba.
         */
        const val MUTED_KEEP_MS: Long = 90L * 24 * 3600 * 1000

        fun decode(raw: String?): PairingRequests =
            raw?.let { runCatchingCancellable { Wire.json.decodeFromString<PairingRequests>(it) }.getOrNull() } ?: PairingRequests()

        private fun bounded(all: List<PairingRequest>): List<PairingRequest> {
            val verified = all.filter { it.verified }
            // Pozvaní se navzájem nevytlačují (zůstává, kdo přišel dřív); ukazují se od nejnovějšího.
            val invited = verified.filter { it.invited }.sortedBy { it.firstSeenMs }.take(MAX_REQUESTS).sortedByDescending { it.lastSeenMs }
            val uninvited = verified.filterNot { it.invited }.sortedByDescending { it.lastSeenMs }.take(MAX_UNINVITED)
            val traces = all.filterNot { it.verified }.sortedByDescending { it.lastSeenMs }.take(MAX_TRACES)
            return invited + uninvited + traces
        }
    }
}

private const val MAX_COUNT = 9_999

/** Záznam odesílatele po zprávě [msg] (dosud [existing]) a co se tím pro uživatele změnilo. */
private fun recorded(existing: PairingRequest?, msg: StrangerMessage, invited: Boolean, nowMs: Long): Pair<PairingRequest, PairingRequests.Change> {
    val seen = (existing ?: PairingRequest(msg.address.lowercase(), firstSeenMs = nowMs, lastSeenMs = nowMs))
        .copy(lastSeenMs = nowMs, count = minOf((existing?.count ?: 0) + 1, MAX_COUNT))
    return when (msg) {
        is StrangerMessage.Hello ->
            seen.copy(
                // Audit 2026-12-23 (10, finding 18): přednost pozvaného platí jen pro pozdrav, který pozvánku platnou právě
                // teď nese. Po výměně pozvánky (nebo s pozdravem bez ní) se žádost řadí zase mezi nepozvané.
                pub = msg.pub, name = msg.name, invited = invited, helloAtMs = maxOf(seen.helloAtMs, msg.sentAtMs),
                // Mezi pozvané se řadí od chvíle, kdy pozvánku předložil: dřívější stopa mu nedá přednost před ostatními.
                firstSeenMs = if (invited && !seen.invited) nowMs else seen.firstSeenMs,
            ) to if (existing?.verified == true) PairingRequests.Change.UPDATED else PairingRequests.Change.NEW_REQUEST
        is StrangerMessage.Unknown ->
            seen.copy(kinds = withKind(seen.kinds, msg.kind)) to
                if (existing == null) PairingRequests.Change.NEW_TRACE else PairingRequests.Change.UPDATED
    }
}

private fun withKind(kinds: List<String>, kind: String?): List<String> =
    kind?.let { (kinds - it + it).takeLast(PairingRequests.MAX_KINDS) } ?: kinds

/** Seznam ztlumených adres s [address] na konci; nejstarší nad mez vypadnou. */
private fun withMuted(muted: List<MutedSender>, address: String, nowMs: Long): List<MutedSender> =
    (muted.filterNot { it.address == address } + MutedSender(address, nowMs)).takeLast(PairingRequests.MAX_MUTED)

/** Stejná zpráva od téhož odesílatele krátce po předchozí nic nového neříká; zápis se vynechá (záplava zpráv). */
private fun repeats(existing: PairingRequest, msg: StrangerMessage, invited: Boolean, nowMs: Long): Boolean {
    val same = when (msg) {
        is StrangerMessage.Hello -> existing.pub == msg.pub && existing.name == msg.name && (existing.invited || !invited)
        is StrangerMessage.Unknown -> msg.kind == null || msg.kind in existing.kinds
    }
    return same && nowMs - existing.lastSeenMs in 0 until PairingRequests.REPEAT_WINDOW_MS
}
