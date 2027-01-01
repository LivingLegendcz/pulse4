package app.pulse4.ui

import app.pulse4.sync.RelayAddress

/** Kudy smí telefon posílat data, bez ohledu na to, jestli už má vybraný propojovací server. */
enum class RelayReach { INTERNET, WIFI_ONLY, OFF }

/**
 * Co telefon ví o posílání na dálku.
 *
 * @param current vybraný propojovací server; `null` = žádný
 * @param postponed uživatel už jednou odpověděl „Rozhodnu se později“
 * @param waitingForParent účet dítěte čeká na potvrzení rodiče: Nastavení je zamčené a server vybírá rodič
 */
data class RelayState(
    val reach: RelayReach,
    val current: RelayAddress?,
    val postponed: Boolean = false,
    val waitingForParent: Boolean = false,
)

/** Na co se dialog párování zeptá po uložení kontaktu. */
enum class RelayQuestion {
    /** Na nic: server už je vybraný, uživatel volbu odložil, nebo chce jen Wi-Fi. */
    NONE,

    /** Kde si chcete posílat data? */
    WHERE,

    /** Kontakt má v kódu server a tento telefon žádný nemá. */
    USE_SAME,

    /** Kontakt používá jiný server než tento telefon. */
    DIFFERENT,

    /** Dítě bez serveru, rodič v kódu také žádný nemá: vybrat ho má rodič na svém telefonu. */
    ASK_PARENT,
}

/** Řádek o způsobu posílání v Kruzích. */
enum class RelayLine {
    /** Není co říct: server je vybraný, síť je vypnutá, nebo ještě není s kým sdílet. */
    NONE,

    /** Uživatel si vybral jen společnou Wi-Fi. */
    WIFI_CHOSEN,

    /** Server chybí a uživatel se zatím nerozhodl (nebo volbu odložil). */
    UNDECIDED,
}

/**
 * Kdy a na co se ptát kvůli propojovacímu serveru. Server si vždy vybírá uživatel: nic z toho žádný nenastaví ani
 * nepředvybere, rozhoduje se jen o otázce.
 */
object RelayChoice {
    /** Jak dlouho mají data ležet v telefonu, než je jednorázová karta připomene. */
    const val REMIND_AFTER_MS: Long = 24L * 60 * 60 * 1000

    /** Otázka po uložení kontaktu; [offered] je server z jeho párovacího kódu. */
    fun afterPairing(state: RelayState, offered: RelayAddress?): RelayQuestion = when {
        // Kdo chce jen Wi-Fi nebo má síť vypnutou, rozhodl se; cizí kód na tom nic nemění.
        state.reach != RelayReach.INTERNET -> RelayQuestion.NONE
        state.current != null -> if (offered == null || offered == state.current) RelayQuestion.NONE else RelayQuestion.DIFFERENT
        offered != null -> RelayQuestion.USE_SAME
        state.waitingForParent -> RelayQuestion.ASK_PARENT
        state.postponed -> RelayQuestion.NONE
        else -> RelayQuestion.WHERE
    }

    fun line(state: RelayState, hasContacts: Boolean): RelayLine = when {
        !hasContacts || state.reach == RelayReach.OFF -> RelayLine.NONE
        state.reach == RelayReach.WIFI_ONLY -> RelayLine.WIFI_CHOSEN
        state.current == null -> RelayLine.UNDECIDED
        else -> RelayLine.NONE
    }

    /**
     * Připomenout volbu serveru, protože data nemají kudy odejít? Jen tomu, kdo se nerozhodl, a jen jednou
     * ([alreadyShown]). [oldestWaitingAtMs] je vznik nejstarší zprávy, která čeká v telefonu; `null` = žádná.
     */
    fun remind(line: RelayLine, oldestWaitingAtMs: Long?, alreadyShown: Boolean, nowMs: Long): Boolean =
        line == RelayLine.UNDECIDED && !alreadyShown && oldestWaitingAtMs != null && nowMs - oldestWaitingAtMs >= REMIND_AFTER_MS
}

/** Jediná odpověď stránky Připojení na otázku „funguje posílání?“; u každé je nejvýš jeden další krok. */
enum class RemoteHealth {
    /** Síť je vypnutá. */
    OFF,
    WIFI_ONLY,
    NO_SERVER,
    CONNECTING,

    /** Telefon není na síti, kterou smí použít. */
    WAITING_FOR_NETWORK,
    SERVER_DOWN,

    /** Zprávy projdou, jen když jsou oba telefony připojené zároveň. */
    NO_MAILBOX,
    MAILBOX_DOWN,
    WORKS,
    ;

    companion object {
        /**
         * @param connected telefon je připojený k některému serveru; [failed] = poslední pokus nevyšel
         * @param mailboxReady některá z vlastních schránek se dá právě použít; `null` = žádná není nastavená
         */
        fun of(state: RelayState, connected: Boolean, waiting: Boolean, failed: Boolean, mailboxReady: Boolean?): RemoteHealth = when {
            state.reach == RelayReach.OFF -> OFF
            state.reach == RelayReach.WIFI_ONLY -> WIFI_ONLY
            state.current == null -> NO_SERVER
            !connected -> if (waiting) WAITING_FOR_NETWORK else if (failed) SERVER_DOWN else CONNECTING
            mailboxReady == null -> NO_MAILBOX
            mailboxReady -> WORKS
            else -> MAILBOX_DOWN
        }
    }
}
