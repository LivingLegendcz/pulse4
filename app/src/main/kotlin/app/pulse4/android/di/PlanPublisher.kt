package app.pulse4.android.di

import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.LedgerReconciler
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.PlannedSend
import app.pulse4.sync.SentLedger
import app.pulse4.sync.ShareBuilder
import app.pulse4.training.PlanPublication
import app.pulse4.training.PlanStore

/**
 * Plánovač kopií sdílených plánů a odpovědí na návrhy (A-02). Požadovaný stav dává [PlanPublication]; tady se porovná
 * s evidencí odeslaného stejným pravidlem jako denní souhrny a aktivity ([LedgerReconciler]) a rozdíl se vrátí jako
 * zprávy k zařazení: nová verze kopie, odpověď autorovi návrhu, nebo odebrání kopie u toho, kdo právo k plánu ztratil.
 *
 * Volá ho [SharePlanner] v každém běhu; plánů je málo, proto se porovnává vždy vše a evidence změn není potřeba.
 */
internal object PlanPublisher {

    /** Okolnosti jednoho běhu plánovače sdílení. */
    class Context(
        val self: String,
        val nowMs: Long,
        val ledger: SentLedger,
        /** Klíče `plan/…`, které podle evidence někdo může držet: tomu, kdo je mít nemá, se pošle odebrání. */
        val heldPlanKeys: Collection<String>,
        val inFlight: (recipient: String, objectKey: String, version: Long) -> Boolean,
        /** Máme klíč příjemce (kontakt, člen kruhu s klíčem od správce nebo odebraný kontakt, po kterém se ještě uklízí)? */
        val canSendTo: (String) -> Boolean,
        /**
         * Smí příjemce dostat kopii plánu sdíleného tímto grantem? Spárovaný kontakt vždy. Člen kruhu, se kterým
         * telefon spárovaný není a jehož klíč předal správce (review H2-V01), jen plán sdílený s tím kruhem: stejné
         * pravidlo jako u dat ([app.pulse4.sync.PlanContext.mayReceiveGrant]).
         */
        val mayReceiveGrant: (ShareGrant, String) -> Boolean,
        /**
         * Smí autor návrhu dostat odpověď? Odpověď nepatří k žádnému grantu (dostane ji i ten, komu vlastník právo
         * mezitím vzal). Jde spárovanému kontaktu a členovi kruhu s klíčem od správce, dokud s námi nějaký kruh sdílí:
         * po odchodu z něj už by ji jeho telefon nepřijal a zpráva by se jen marně opakovala.
         */
        val mayReceiveAnswer: (String) -> Boolean,
        val mayResendLost: (String) -> Boolean,
    )

    /**
     * @param grants aktivní granty vlastníka (účinné podle věku a souhlasu zástupce)
     * @param recipientsOf skuteční příjemci grantu (členství v kruhu)
     */
    fun plan(store: PlanStore, grants: List<ShareGrant>, recipientsOf: (ShareGrant) -> Set<String>, ctx: Context): List<PlannedSend> {
        val desired = PlanPublication.desired(ctx.self, store, store.planIds(), grants) { g ->
            recipientsOf(g).filterTo(HashSet()) { ctx.mayReceiveGrant(g, it) }
        }.filter { it.objectType == PlanPublication.PLAN_OBJECT || ctx.mayReceiveAnswer(it.recipient) }
        val out = mutableListOf<PlannedSend>()
        val wanted = HashSet<Pair<String, String>>()
        for (d in desired) {
            wanted += d.recipient to d.objectKey
            reconcile(ctx, d.recipient, d.objectKey, d)?.let(out::add)
        }
        // Kopie u toho, kdo ji mít nemá (odvolané právo, smazaný plán, odebraný kontakt): odebrání. Odpovědi na
        // návrhy se nikdy neodebírají, patří k návrhům jejich autora.
        for (key in ctx.heldPlanKeys.filter { it.startsWith(PlanPublication.PLAN_KEY_PREFIX) }.sorted()) {
            for (r in ctx.ledger.holders(key).sorted()) {
                if (r to key !in wanted) reconcile(ctx, r, key, null)?.let(out::add)
            }
        }
        return out
    }

    private fun reconcile(ctx: Context, recipient: String, key: String, d: PlanPublication.Desired?): PlannedSend? {
        if (!ctx.canSendTo(recipient)) return null
        val last = ctx.ledger.last(recipient, key)
        val inFlight = last != null && ctx.inFlight(recipient, key, last.version)
        return when (val decision = LedgerReconciler.decide(d?.contentHash, last, inFlight, ctx.nowMs, ctx.mayResendLost(recipient))) {
            LedgerReconciler.Decision.Skip -> null
            is LedgerReconciler.Decision.Remove -> key.takeIf { it.startsWith(PlanPublication.PLAN_KEY_PREFIX) }?.let {
                ShareBuilder(ctx.self).removal(
                    recipient, PlanPublication.PLAN_OBJECT, it.removePrefix(PlanPublication.PLAN_KEY_PREFIX), decision.version, ctx.nowMs,
                )
            }
            is LedgerReconciler.Decision.Upsert -> d?.let {
                val grantRef = it.grantIds.firstOrNull()
                val message = MessageBuilder(ctx.self).build(
                    recipient, it.kind, it.objectType, it.objectId, maxOf(decision.version, it.minVersion), it.payload, ctx.nowMs,
                    grantRef = grantRef,
                )
                PlannedSend(message, grantRef.orEmpty(), key, it.contentHash, it.grantIds)
            }
        }
    }
}
