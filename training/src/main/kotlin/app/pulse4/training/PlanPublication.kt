package app.pulse4.training

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.Kinds
import app.pulse4.sync.Wire
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Co má vlastník plánu u koho mít (A-02): divák kopii plánu ([replica]), autor návrhu odpověď ([decision]).
 * Obojí se odvozuje ze stavu – hlavy plánu, oprávnění v grantech a uložených návrhů –, ne z události, která stav
 * změnila. Aplikace výsledek porovná s evidencí odeslaného a pošle jen rozdíl; ztracená odpověď, ukončený proces nebo
 * vlastní úprava plánu tak dopadnou stejně jako přijatý návrh.
 */
object PlanPublication {
    /** `objectType` kopie plánu u diváka (zpráva [Kinds.PLAN_REVISION], odebrání `projection.remove`). */
    const val PLAN_OBJECT = "plan"

    /** `objectType` odpovědi na návrh ([Kinds.PLAN_DECISION]). */
    const val DECISION_OBJECT = "decision"

    /** `objectType` návrhu spolupracovníka ([Kinds.PLAN_PROPOSAL]); `objectId` je ID návrhu. */
    const val PROPOSAL_OBJECT = "proposal"

    const val PLAN_KEY_PREFIX = "plan/"
    const val DECISION_KEY_PREFIX = "decision/"
    private const val MAX_ID_LENGTH = 128

    fun planKey(planId: String): String = PLAN_KEY_PREFIX + planId
    fun decisionKey(proposalId: String): String = DECISION_KEY_PREFIX + proposalId

    /** Patří klíč evidence odeslaného k plánům (kopie nebo odpověď)? */
    fun isPlanKey(objectKey: String): Boolean = objectKey.startsWith(PLAN_KEY_PREFIX) || objectKey.startsWith(DECISION_KEY_PREFIX)

    /** ID plánu nebo návrhu, které smí putovat v obálce a sloužit jako klíč (bez dvojtečky, ta odděluje místní záznamy). */
    fun isValidId(id: String): Boolean =
        id.isNotBlank() && id.length <= MAX_ID_LENGTH && id.none { it == ':' || it.isISOControl() }

    /** Divák plánu: nejvyšší právo, které mu dávají aktivní granty vlastníka, a všechny tyto granty. */
    data class Viewer(val identity: String, val right: PlanRight, val grantIds: List<String>)

    /** Jedna položka požadovaného stavu u příjemce. */
    data class Desired(
        val recipient: String,
        val kind: String,
        val objectType: String,
        val objectId: String,
        val payload: String,
        /** Granty, které objekt příjemci dovolují (odvolání kteréhokoli z nich ho z fronty zruší). */
        val grantIds: List<String>,
        /**
         * Nejnižší verze obálky. Kopie plánu nese aspoň číslo revize: starší verze aplikace jím kopie řadily, takže
         * nová kopie u příjemce nikdy nezůstane za starou (ani po ztrátě evidence odeslaného).
         */
        val minVersion: Long = 1,
    ) {
        val objectKey: String get() = if (objectType == PLAN_OBJECT) planKey(objectId) else decisionKey(objectId)
        val contentHash: String = Wire.hashOf(payload)
    }

    /**
     * Diváci plánu [planId] podle grantů. [recipientsOf] vrací skutečné příjemce grantu (členové kruhu, spárované
     * kontakty); vlastník sám sobě nic neposílá.
     */
    fun viewers(planId: String, grants: Collection<ShareGrant>, recipientsOf: (ShareGrant) -> Set<String>): Map<String, Viewer> {
        val rights = sortedMapOf<String, PlanRight>()
        val refs = HashMap<String, MutableSet<String>>()
        for (g in grants.sortedBy { it.id }) {
            val right = g.planRight(planId) ?: continue
            for (r in recipientsOf(g)) {
                if (r == g.ownerId) continue
                rights.merge(r, right) { a, b -> if (b.ordinal > a.ordinal) b else a }
                refs.getOrPut(r) { sortedSetOf() } += g.id
            }
        }
        return rights.mapValuesTo(LinkedHashMap()) { (r, right) -> Viewer(r, right, refs.getValue(r).toList()) }
    }

    fun replica(head: PlanRevision, viewer: Viewer): Desired = Desired(
        viewer.identity, Kinds.PLAN_REVISION, PLAN_OBJECT, head.planId, PlanWire.replicaPayload(head, viewer.right), viewer.grantIds,
        minVersion = head.revision,
    )

    /**
     * Odpověď autorovi návrhu podle jeho stavu. Přijatý návrh nese číslo revize, která z něj vznikla (dokud se tato
     * revize uchovává); konflikt nese, čeho se návrh a mezitímní změny týkají; zamítnutý návrh nese důvod [rejection],
     * když ho nezamítl sám vlastník (kód [PlanRejection], žádný volný text). Odpověď nepatří k žádnému grantu:
     * týká se autorova vlastního návrhu a dorazí i tomu, komu vlastník mezitím právo odebral.
     */
    fun decision(
        p: ChangeProposal,
        status: ProposalStatus,
        head: PlanRevision,
        revisions: List<PlanRevision>,
        rejection: PlanRejection? = null,
    ): Desired {
        val d = when (status) {
            ProposalStatus.PENDING -> ProposalDecision(p.id, p.planId, status)
            ProposalStatus.REJECTED -> ProposalDecision(p.id, p.planId, status, reason = rejection?.name)
            ProposalStatus.ACCEPTED ->
                ProposalDecision(p.id, p.planId, status, newRevision = revisions.lastOrNull { it.proposalId == p.id }?.revision)
            ProposalStatus.CONFLICT -> ProposalDecision(p.id, p.planId, status, diff = PlanService.conflictDiff(p, head, revisions))
        }
        return Desired(p.authorId, Kinds.PLAN_DECISION, DECISION_OBJECT, p.id, Wire.json.encodeToString(ProposalDecision.serializer(), d), emptyList())
    }

    /**
     * Celý požadovaný stav pro plány [planIds], které patří [self]: kopii pro každého diváka a odpověď na každý
     * uložený návrh spolupracovníka.
     */
    fun desired(
        self: String,
        store: PlanStore,
        planIds: Collection<String>,
        grants: Collection<ShareGrant>,
        recipientsOf: (ShareGrant) -> Set<String>,
    ): List<Desired> {
        val out = mutableListOf<Desired>()
        for (planId in planIds.distinct().sorted()) {
            val head = store.head(planId)?.takeIf { it.ownerId == self } ?: continue
            val viewers = viewers(planId, grants, recipientsOf)
            viewers.values.mapTo(out) { replica(head, it) }
            out += decisions(self, store, head)
        }
        return out
    }

    private fun decisions(self: String, store: PlanStore, head: PlanRevision): List<Desired> {
        val proposals = store.proposals(head.planId).filter { (p, _) -> p.authorId != self && isValidId(p.id) }
        if (proposals.isEmpty()) return emptyList()
        val revisions = store.revisions(head.planId)
        val rejections = store.rejections(head.planId)
        return proposals.sortedBy { it.first.id }.map { (p, status) -> decision(p, status, head, revisions, rejections[p.id]) }
    }
}

/**
 * Podoba kopie plánu na drátě: revize plánu (starší verze aplikace ji čtou beze změny) doplněná o právo diváka a
 * případně o datum, před kterým se jednotky do zprávy nevešly.
 */
object PlanWire {
    /**
     * Kolik bajtů smí kopie plánu zabrat jako řetězec v obálce. Limit celé události je 128 KiB
     * ([app.pulse4.sync.ProtocolLimits.maxEventBytes]); zbytek pokryje obálka.
     */
    const val REPLICA_BUDGET_BYTES = 100 * 1024
    private const val RIGHT_KEY = "right"
    private const val TRIMMED_KEY = "trimmedBefore"

    /** Přijatá kopie plánu. */
    data class Replica(
        val revision: PlanRevision,
        /** Právo, které vlastník příjemci dal; `null` u zprávy ze starší verze aplikace. */
        val right: PlanRight?,
        /** Jednotky s datem před tímto dnem se do kopie nevešly; `null` = kopie je úplná. */
        val trimmedBefore: String?,
    )

    /**
     * Kopie hlavy plánu pro diváka s právem [right]. Když by se celý plán do zprávy nevešel, vynechají se nejstarší
     * jednotky (budoucí a nedávné mají přednost); výsledek je pro stejnou hlavu vždy stejný. Jako autor revize je
     * v kopii vždy vlastník plánu.
     */
    fun replicaPayload(head: PlanRevision, right: PlanRight, budgetBytes: Int = REPLICA_BUDGET_BYTES): String {
        // Divák dostane plán, ne jeho zákulisí: kdo ze spolupracovníků hlavu vytvořil a z kterého návrhu, mu nepatří
        // (byla by to identita třetí osoby rozeslaná všem divákům).
        val base = head.copy(touchedIds = emptySet(), authorId = head.ownerId, proposalId = null)
        val full = encode(base, right, null)
        if (fits(full, budgetBytes) || base.workouts.isEmpty()) return full
        val oldestFirst = base.workouts.sortedWith(compareBy<ScheduledWorkout>({ it.date }, { it.id }))
        fun dropping(n: Int): String {
            val kept = oldestFirst.drop(n)
            val ids = kept.mapTo(HashSet()) { it.id }
            return encode(base.copy(workouts = base.workouts.filter { it.id in ids }), right, kept.firstOrNull()?.date ?: oldestFirst.last().date)
        }
        var lo = 1
        var hi = oldestFirst.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (fits(dropping(mid), budgetBytes)) hi = mid else lo = mid + 1
        }
        return dropping(lo)
    }

    fun decodeReplica(payload: String): Replica? = runCatchingCancellable {
        val obj = Wire.json.parseToJsonElement(payload).jsonObject
        val revision = Wire.json.decodeFromJsonElement(PlanRevision.serializer(), obj)
        val right = (obj[RIGHT_KEY] as? JsonPrimitive)?.contentOrNull?.let { name -> PlanRight.entries.firstOrNull { it.name == name } }
        Replica(revision, right, (obj[TRIMMED_KEY] as? JsonPrimitive)?.contentOrNull)
    }.getOrNull()

    private fun encode(revision: PlanRevision, right: PlanRight, trimmedBefore: String?): String {
        val base = Wire.json.encodeToJsonElement(PlanRevision.serializer(), revision).jsonObject
        val extra = buildMap {
            put(RIGHT_KEY, JsonPrimitive(right.name))
            if (trimmedBefore != null) put(TRIMMED_KEY, JsonPrimitive(trimmedBefore))
        }
        return JsonObject(base + extra).toString()
    }

    private fun fits(payload: String, budgetBytes: Int): Boolean =
        Wire.json.encodeToString(String.serializer(), payload).toByteArray(Charsets.UTF_8).size <= budgetBytes
}
