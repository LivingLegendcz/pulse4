package app.pulse4.ui

/** Skupina oznámení (kanál Androidu), kterou si uživatel může v systému vypnout zvlášť. */
enum class RequestChannel { FAMILY, CONTACTS, CIRCLES }

/** Karta „Čekající žádosti“ (Sdílení a oprávnění), kam vede banner i většina oznámení. */
const val REQUESTS_ROUTE = "guardian_requests"

/**
 * Druh žádosti, která čeká na rozhodnutí uživatele (H2-03), s obrazovkou, kam vede klepnutí na oznámení. Cesty musí
 * být v seznamu povolených cest `MainActivity`.
 */
enum class RequestKind(val route: String, val channel: RequestChannel) {
    /** Někdo nás naskenoval a chce se spárovat (ověřený pozdrav s otiskem klíče). */
    PAIRING(REQUESTS_ROUTE, RequestChannel.CONTACTS),

    /** Žádost o rodinné propojení od dítěte nebo od rodiče. */
    FAMILY_LINK(REQUESTS_ROUTE, RequestChannel.FAMILY),

    /** Dítě žádá zákonného zástupce o souhlas (sdílení, kruh, další rodič). */
    GUARDIAN_CONSENT(REQUESTS_ROUTE, RequestChannel.FAMILY),

    /** Pozvánka do kruhu, která čeká na rozhodnutí (u nezletilého na žádost o souhlas rodiče). */
    CIRCLE_INVITATION("groups", RequestChannel.CIRCLES),

    /** Nový člen kruhu: sdílení do kruhu se na něj rozšíří, až to vlastník dat potvrdí. */
    CIRCLE_MEMBER(REQUESTS_ROUTE, RequestChannel.CIRCLES),

    /** Nabídka převzít správu kruhu. */
    ADMIN_HANDOVER(REQUESTS_ROUTE, RequestChannel.CIRCLES),

    /** Návrh změny společného tréninkového plánu. */
    PLAN_PROPOSAL("training", RequestChannel.CIRCLES),
}

/**
 * Jedna čekající žádost. [key] ji určuje v rámci druhu (id žádosti, adresa, id kruhu); [from] a [subject] jsou jen
 * pro text oznámení (jméno kontaktu, název kruhu nebo plánu), nikdy zdravotní údaje.
 */
data class IncomingRequest(
    val kind: RequestKind,
    val key: String,
    val from: String? = null,
    val subject: String? = null,
) {
    val tag: String get() = IncomingRequestPlanner.tag(kind, key)
}

/** Co udělat s oznámeními: [post] nové, [cancel] značky vyřízených a [shown] nový seznam ukázaných značek. */
data class NotificationPlan(val post: List<IncomingRequest>, val cancel: List<String>, val shown: List<String>)

/**
 * Čistá logika oznámení o žádostech. Každá žádost se ohlásí jednou (ani po restartu telefonu ne znovu, ani když
 * oznámení uživatel smetl); když žádost zmizí (vyřízená, odvolaná, prošlá), její oznámení se zruší. Druhy, které
 * žádný zdroj nespravuje, se při srovnání nechávají být: jejich oznámení ruší jen ten, kdo je vystavil.
 */
object IncomingRequestPlanner {
    /** Kolik ukázaných značek si telefon pamatuje; starší vypadnou. */
    const val MAX_SHOWN = 200

    /**
     * Kolik čekajících žádostí jednoho druhu smí být ohlášeno najednou. Další se ohlásí, až se některá z ohlášených
     * vyřídí: příval žádostí (třeba od jednoho kontaktu) tak nezahltí telefon oznámeními a seznam ukázaných značek
     * pojme všechny čekající žádosti (jinak by vytlačené značky každé srovnání ohlásilo znovu).
     */
    const val MAX_ANNOUNCED_PER_KIND = 24

    private val UNSAFE = Regex("[\\p{Cntrl}]")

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
        for (request in current.distinctBy { it.tag }) {
            if (request.kind !in managed || request.tag in keptSet) continue
            val soFar = announced[request.kind] ?: 0
            if (soFar >= MAX_ANNOUNCED_PER_KIND) continue
            announced[request.kind] = soFar + 1
            post += request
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
