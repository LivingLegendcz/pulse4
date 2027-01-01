package app.pulse4.ui

/** Skupina oznámení (kanál Androidu), kterou si uživatel může v systému vypnout zvlášť. */
enum class RequestChannel { FAMILY, CONTACTS, CIRCLES }

/** Karta „Čekající žádosti“ (Sdílení a oprávnění), kam vede banner i většina oznámení. */
const val REQUESTS_ROUTE = "guardian_requests"

/** Nastavení → Rodina: odpovědi rodiče, náhrada zástupce, konec dohledu a noví členové kruhů dětí. */
const val FAMILY_ROUTE = "settings/5"

/**
 * Druh žádosti, která čeká na rozhodnutí uživatele (H2-03), s obrazovkou, kam vede klepnutí na oznámení. Cesty musí
 * být v seznamu povolených cest `MainActivity`.
 *
 * Některé druhy jsou jen zprávy na vědomí ([asksForDecision] `false`): nic se po uživateli nechce, ale má se o nich
 * dozvědět (konec dohledu, odmítnutá náhrada zástupce, kontakt s novým klíčem). Ohlašují se stejně, jednou, a jejich
 * oznámení zmizí, když přestanou být aktuální; do počtu čekajících žádostí se nepočítají.
 */
enum class RequestKind(val route: String, val channel: RequestChannel, val asksForDecision: Boolean = true) {
    /** Někdo nás naskenoval a chce se spárovat (ověřený pozdrav s otiskem klíče). */
    PAIRING(REQUESTS_ROUTE, RequestChannel.CONTACTS),

    /** Kontakt nabízí jiný propojovací server jen pro nás dva. */
    CONTACT_SERVER("groups", RequestChannel.CONTACTS),

    /** Kontakt nás chce seznámit s jiným svým kontaktem. */
    CONTACT_INTRODUCTION("groups", RequestChannel.CONTACTS),

    /** Seznámení proběhlo: nový kontakt je uložený, jen ještě není porovnaný kontrolní kód. */
    CONTACT_INTRODUCED("groups", RequestChannel.CONTACTS, asksForDecision = false),

    /** Žádost o rodinné propojení od dítěte nebo od rodiče. */
    FAMILY_LINK(REQUESTS_ROUTE, RequestChannel.FAMILY),

    /** Dítě žádá zákonného zástupce o souhlas (sdílení, kruh, další rodič). */
    GUARDIAN_CONSENT(REQUESTS_ROUTE, RequestChannel.FAMILY),

    /** Dítě: rodič odpověděl na žádost, nebo souhlas odvolal. Zpráva na vědomí, zmizí sama po dni. */
    GUARDIAN_ANSWER(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Pozvánka do kruhu, která čeká na rozhodnutí (u nezletilého na žádost o souhlas rodiče). */
    CIRCLE_INVITATION("groups", RequestChannel.CIRCLES),

    /** Nový člen kruhu: sdílení do kruhu se na něj rozšíří, až to vlastník dat potvrdí. */
    CIRCLE_MEMBER(REQUESTS_ROUTE, RequestChannel.CIRCLES),

    /** Správce kruhu žádá členy, aby v něm sdíleli některá data; každý si vybírá sám. */
    CIRCLE_SHARING("groups", RequestChannel.CIRCLES),

    /** Někdo pochválil vlastní aktivitu. */
    PRAISE("activities", RequestChannel.CIRCLES, asksForDecision = false),

    /** Nabídka převzít správu kruhu. */
    ADMIN_HANDOVER(REQUESTS_ROUTE, RequestChannel.CIRCLES),

    /** Návrh změny společného tréninkového plánu. */
    PLAN_PROPOSAL("training", RequestChannel.CIRCLES),

    /** Člen chce převzít správu kruhu, jehož správci se dlouho neozvali; správce si roli může ponechat (B-13). */
    ADMIN_CLAIM("groups", RequestChannel.CIRCLES),

    /** Zástupce: do kruhu, který dítěti schválil, přibyli další členové (B-08). */
    CHILD_CIRCLE_MEMBERS(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Zástupce: dítě nahrazuje telefon zástupce novým; dokud běží lhůta, lze to odmítnout (B-05). */
    GUARDIAN_SUCCESSION(FAMILY_ROUTE, RequestChannel.FAMILY),

    /** Dítě: zástupce náhradu odmítl. */
    GUARDIAN_SUCCESSION_REFUSED(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Zástupce: dítě náhradu dokončilo, ačkoli ji tento telefon odmítl nebo na odmítnutí neměl celou lhůtu (audit 10, nález 4). */
    GUARDIAN_SUCCESSION_UNEXPECTED(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Zástupce: telefon dítěte hlásí plnoletost podle data narození; dokud běží lhůta, lze vznést námitku (B-05). */
    MAJORITY_CLAIM(FAMILY_ROUTE, RequestChannel.FAMILY),

    /** Zástupce: dohled nad dítětem skončil podle data narození. */
    MAJORITY_RELEASED(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Dítě: zástupce s koncem dohledu nesouhlasí. */
    MAJORITY_OBJECTED(FAMILY_ROUTE, RequestChannel.FAMILY, asksForDecision = false),

    /** Kontakt přešel na nový klíč identity a telefon ho následoval (I-01). */
    CONTACT_KEY_CHANGED("groups", RequestChannel.CONTACTS, asksForDecision = false),
}

/**
 * Jedna čekající žádost. [key] ji určuje v rámci druhu (id žádosti, adresa, id kruhu); [from] a [subject] jsou jen
 * pro text oznámení (jméno kontaktu, název kruhu nebo plánu), nikdy zdravotní údaje.
 *
 * [fromCircleMember]: odesílatel není mezi vlastními kontakty, je to člen společného kruhu a [from] je jméno, které
 * předal správce kruhu (review H2-V01). To jméno si člen zvolil sám, třeba stejné, jako má některý kontakt, proto ho
 * oznámení neukáže bez poznámky, odkud je.
 */
data class IncomingRequest(
    val kind: RequestKind,
    val key: String,
    val from: String? = null,
    val subject: String? = null,
    val fromCircleMember: Boolean = false,
    /**
     * Devátý audit (11): žádost, za kterou stojí víc lidí najednou (noví členové kruhu). Každý má své jméno a svou
     * poznámku, odkud jméno je; když seznam není prázdný, oznámení jmenuje je a [from] nepoužije.
     */
    val senders: List<RequestSender> = emptyList(),
) {
    val tag: String get() = IncomingRequestPlanner.tag(kind, key)
}

/** Jeden z lidí za žádostí: [name] a [circleMember] znamenají totéž co [IncomingRequest.from] a [IncomingRequest.fromCircleMember]. */
data class RequestSender(val name: String?, val circleMember: Boolean)

/** Co udělat s oznámeními: [post] nové, [cancel] značky vyřízených a [shown] nový seznam ukázaných značek. */
data class NotificationPlan(val post: List<IncomingRequest>, val cancel: List<String>, val shown: List<String>)

/**
 * Čistá logika oznámení o žádostech. Každá žádost se ohlásí jednou (ani po restartu telefonu ne znovu, ani když
 * oznámení uživatel smetl); když žádost zmizí (vyřízená, odvolaná, prošlá), její oznámení se zruší. Druhy, které
 * žádný zdroj nespravuje, se při srovnání nechávají být: jejich oznámení ruší jen ten, kdo je vystavil.
 */
object IncomingRequestPlanner {
    /**
     * Kolik ukázaných značek si telefon pamatuje; starší vypadnou. Musí pojmout [MAX_ANNOUNCED_PER_KIND] žádostí
     * každého druhu (hlídá to test), proto roste s počtem druhů.
     */
    const val MAX_SHOWN = 504

    /**
     * Kolik čekajících žádostí jednoho druhu smí být ohlášeno najednou. Další se ohlásí, až se některá z ohlášených
     * vyřídí: příval žádostí (třeba od jednoho kontaktu) tak nezahltí telefon oznámeními a seznam ukázaných značek
     * pojme všechny čekající žádosti (jinak by vytlačené značky každé srovnání ohlásilo znovu).
     */
    const val MAX_ANNOUNCED_PER_KIND = 24

    /** Nejdelší jméno nebo název, které se do textu oznámení vloží (i seznam jmen nových členů kruhu). */
    const val MAX_TEXT_CHARS = 120

    private val UNSAFE = Regex("[\\p{Cntrl}]")
    private val DIRECTION = Regex("""[\x{061C}\x{200E}\x{200F}\x{202A}-\x{202E}\x{2066}-\x{2069}]""")
    private val BREAK_OR_SPACE = Regex("""[\p{Cc}\p{Zl}\p{Zp}\p{Zs}\s]+""")

    /**
     * Jméno nebo název pro text oznámení: jeden řádek bez řídicích znaků a bez znaků měnících směr textu, nejvýš
     * [MAX_TEXT_CHARS] znaků; `null`, když nic nezbude. Název kruhu píše jeho správce a jméno člena, jehož klíč
     * předal správce, taky někdo jiný: zalomení by v oznámení předstíralo další řádek (třeba cizí zprávu) a obrácení
     * směru by přepsalo text za jménem.
     */
    fun displayLine(raw: String?): String? {
        val line = raw.orEmpty().replace(DIRECTION, "").replace(BREAK_OR_SPACE, " ").trim()
        // Znak mimo základní rovinu (emoji) se na hranici délky nepůlí.
        val cut = if (line.length > MAX_TEXT_CHARS && line[MAX_TEXT_CHARS - 1].isHighSurrogate()) MAX_TEXT_CHARS - 1 else MAX_TEXT_CHARS
        return line.take(cut).trim().takeIf { it.isNotEmpty() }
    }

    fun tag(kind: RequestKind, key: String): String = kind.name + ":" + key.replace(UNSAFE, "")

    fun kindOf(tag: String): RequestKind? = RequestKind.entries.firstOrNull { tag.startsWith(it.name + ":") }

    /**
     * Srovná oznámení s žádostmi [current], které právě čekají. [managed] jsou druhy, za které [current] mluví celé
     * (jejich zdroj se dal přečíst); [posted] říká, která oznámení systém opravdu přijal (bez povolení k oznámením se
     * žádost ohlásí, až to půjde).
     */
    fun reconcile(
        current: Collection<IncomingRequest>,
        managed: Set<RequestKind>,
        shown: List<String>,
    ): NotificationPlan {
        val currentTags = current.mapTo(HashSet()) { it.tag }
        val cancel = shown.filter { tag -> kindOf(tag) in managed && tag !in currentTags }
        val kept = shown - cancel.toSet()
        val keptSet = kept.toHashSet()
        // Ohlášené žádosti, které pořád čekají, podle druhu: strop platí pro ně, ne pro počet oznámení na obrazovce
        // (smetené oznámení se podruhé neukazuje).
        val announced = kept.filter { it in currentTags }.groupingBy { kindOf(it) }.eachCountTo(HashMap())
        val post = ArrayList<IncomingRequest>()
        for (request in current.distinctBy { it.tag }.filter { it.kind in managed && it.tag !in keptSet }) {
            val soFar = announced[request.kind] ?: 0
            if (soFar < MAX_ANNOUNCED_PER_KIND) {
                announced[request.kind] = soFar + 1
                post += request
            }
        }
        return NotificationPlan(post, cancel, bounded(kept + post.map { it.tag }, keep = currentTags))
    }

    /** Jedna žádost ohlášená přímo (bez zdroje): jen pokud ještě nebyla ukázaná. */
    fun announce(request: IncomingRequest, shown: List<String>): NotificationPlan =
        if (request.tag in shown) {
            NotificationPlan(emptyList(), emptyList(), shown)
        } else {
            // Přímo ohlášené žádosti nikdo nesrovnává: nejstarší značky téhož druhu nad stropem se zapomenou, aby
            // nevytlačily značky žádostí, které hlídají zdroje.
            val older = shown.filter { kindOf(it) == request.kind }.dropLast(MAX_ANNOUNCED_PER_KIND - 1)
            NotificationPlan(listOf(request), emptyList(), bounded(shown - older.toSet() + request.tag))
        }

    fun withdraw(kind: RequestKind, key: String, shown: List<String>): NotificationPlan {
        val t = tag(kind, key)
        return NotificationPlan(emptyList(), listOf(t), shown - t)
    }

    /** Žádosti, které systém nepřijal, se ze seznamu ukázaných vrátí, aby se ohlásily příště. */
    fun notPosted(plan: NotificationPlan, failed: Collection<IncomingRequest>): List<String> =
        plan.shown - failed.mapTo(HashSet()) { it.tag }

    /** Počet žádostí pro banner: ty, které ukazuje karta „Čekající žádosti“, každá jednou. */
    fun bannerCount(requests: Collection<IncomingRequest>): Int =
        requests.filter { it.kind.route == REQUESTS_ROUTE }.distinctBy { it.tag }.size

    fun encode(shown: List<String>): String = shown.joinToString("\n")

    fun decode(raw: String?): List<String> = raw?.split('\n')?.filter { kindOf(it) != null }.orEmpty()

    /** Nejvýš [MAX_SHOWN] značek; vypadávají nejstarší, značky žádostí [keep] (právě čekají) až jako poslední. */
    private fun bounded(tags: List<String>, keep: Set<String> = emptySet()): List<String> {
        val unique = tags.distinct()
        val excess = unique.size - MAX_SHOWN
        if (excess <= 0) return unique
        val dropped = (unique.filter { it !in keep } + unique.filter { it in keep }).take(excess).toHashSet()
        return unique.filter { it !in dropped }
    }
}
