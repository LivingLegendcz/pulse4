package app.pulse4.android.reticulum

/**
 * Kdy během jednoho spojení s bránou zopakovat vlastní announce (C-V06).
 *
 * Dřív se announce posílal jen při navázání spojení. Když se cestou ztratil (uzel ho místo rozeslání použil jako
 * odpověď na cizí dotaz na cestu) nebo záznamy o cestě v síti vypršely (nejkratší životnost v RNS je 6 hodin),
 * zůstal telefon až do dalšího připojení nedosažitelný pro přímé zprávy a neobnovoval ani ratchet.
 *
 * Opakuje se:
 * - pravidelně po [intervalMs] (referenční klienti používají hodiny),
 * - dřív, když dotaz na cestu ke kontaktu zůstal [unansweredAfterMs] bez odpovědi: kontakt je buď pryč, nebo se
 *   minuly oba announce. Pro každý kontakt nejvýš jednou za spojení a ne častěji než po [unansweredMinGapMs],
 *   aby dlouho nedostupný kontakt nevyvolával announce pořád dokola.
 */
internal class OwnAnnounceSchedule(
    private val intervalMs: Long = INTERVAL_MS,
    private val unansweredAfterMs: Long = UNANSWERED_AFTER_MS,
    private val unansweredMinGapMs: Long = UNANSWERED_MIN_GAP_MS,
) {
    private var lastAnnounceMs = 0L
    private val pendingPathRequests = HashMap<String, Long>()
    private val alreadyTriggered = HashSet<String>()

    /** Nové TCP spojení: úvodní announce se posílá vždy, stav z minulého spojení neplatí. */
    @Synchronized
    fun onConnected() {
        lastAnnounceMs = 0L
        pendingPathRequests.clear()
        alreadyTriggered.clear()
    }

    @Synchronized
    fun onAnnounceSent(nowMs: Long) {
        lastAnnounceMs = nowMs
    }

    /** Odešel dotaz na cestu ke kontaktu. Počítá se první dotaz bez odpovědi, další čas neposouvají. */
    @Synchronized
    fun onPathRequested(destHashHex: String, nowMs: Long) {
        val dest = destHashHex.lowercase()
        if (dest !in alreadyTriggered && pendingPathRequests.size < MAX_TRACKED) pendingPathRequests.putIfAbsent(dest, nowMs)
    }

    /** Přišel announce kontaktu: dotaz byl zodpovězen. */
    @Synchronized
    fun onAnnounceReceived(destHashHex: String) {
        pendingPathRequests.remove(destHashHex.lowercase())
    }

    /**
     * @return `true`, když je čas announce zopakovat. Volající ho pak pošle a ohlásí [onAnnounceSent]; kontakty,
     * jejichž nezodpovězený dotaz opakování vyvolal, se do konce spojení znovu nepočítají.
     */
    @Synchronized
    fun isDue(nowMs: Long): Boolean {
        // lastAnnounceMs == 0: úvodní announce ještě neodešel; posílá ho navázání spojení.
        val sinceLast = if (lastAnnounceMs == 0L) -1L else nowMs - lastAnnounceMs
        return when {
            sinceLast >= intervalMs -> true
            sinceLast < unansweredMinGapMs -> false
            else -> consumeUnansweredPathRequests(nowMs)
        }
    }

    private fun consumeUnansweredPathRequests(nowMs: Long): Boolean {
        val unanswered = pendingPathRequests.filterValues { nowMs - it >= unansweredAfterMs }.keys.toList()
        alreadyTriggered += unanswered
        unanswered.forEach { pendingPathRequests.remove(it) }
        return unanswered.isNotEmpty()
    }

    companion object {
        /** Pod nejkratší životností záznamu o cestě v RNS (6 h na rozhraních v režimu roaming). */
        const val INTERVAL_MS = 3L * 60 * 60_000L
        const val UNANSWERED_AFTER_MS = 30_000L
        const val UNANSWERED_MIN_GAP_MS = 15L * 60_000L
        private const val MAX_TRACKED = 256
    }
}
