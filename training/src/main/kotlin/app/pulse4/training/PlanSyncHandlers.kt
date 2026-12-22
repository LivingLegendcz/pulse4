package app.pulse4.training

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire

/**
 * Napojení plánů na příjem zpráv.
 *  - u vlastníka: PLAN_PROPOSAL → [PlanService.submit]. Handler jen mění stav; odpověď autorovi i novou verzi pro
 *    diváky odvodí ze stavu [PlanPublication] při dalším běhu plánovače sdílení, takže nic nezávisí na paměti procesu.
 *  - u spolupracovníka: PLAN_REVISION / PLAN_DECISION → místní kopie plánu a odpovědi na vlastní návrhy.
 *
 * @param awaitsDecision čekáme od vlastníka `owner` odpověď na návrh `proposalId`? Aplikace odpovídá podle vlastních
 *   odeslaných návrhů; odpověď na návrh, který jsme neposlali (nebo už skryli), se neukládá.
 */
class PlanSyncHandlers(
    private val service: PlanService,
    private val awaitsDecision: (owner: String, proposalId: String) -> Boolean = { _, _ -> true },
) {

    val proposal = KindHandler { env, payload, _, nowMs ->
        val p = runCatchingCancellable { Wire.json.decodeFromString<ChangeProposal>(payload) }.getOrNull()
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        // Autor návrhu musí být ověřený odesílatel; cizí jménem nikdo navrhovat nemůže.
        if (p.authorId != env.author) return@KindHandler HandlerResult.Rejected(RejectReason.AUTHOR_MISMATCH)
        if (p.id != env.objectId) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        // Návrh přijímá jen vlastník plánu, tedy příjemce zprávy.
        when (val r = service.submit(p, nowMs, authority = env.recipient)) {
            is SubmitResult.Rejected ->
                HandlerResult.Rejected(if (r.notPermitted) RejectReason.NOT_PERMITTED else RejectReason.INVALID_PAYLOAD)
            is SubmitResult.Accepted, is SubmitResult.Pending, is SubmitResult.Conflict -> HandlerResult.Applied
        }
    }

    /**
     * Kopie plánu u příjemce: zpráva nese úplný stav a starší verze nikdy nevrací zpět. Autorem musí být vlastník
     * plánu. Pořadí určuje verze obálky (vlastník ji vede v evidenci odeslaného a nikdy nesnižuje); starší verze
     * aplikace posílaly jako verzi číslo revize, takže se s nimi pořadí nemění. Od jednoho kontaktu se drží nejvýš
     * [MAX_PLANS_PER_OWNER] plánů, aby nám nikdo nezaplnil úložiště kopiemi vymyšlených plánů.
     */
    val revision = KindHandler { env, payload, store, _ ->
        val rev = PlanWire.decodeReplica(payload)?.revision
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        if (rev.ownerId != env.author) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        if (rev.planId != env.objectId || !PlanPublication.isValidId(rev.planId)) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val cur = store.objectVersion(env.author, PlanPublication.PLAN_OBJECT, rev.planId)
        if (cur != null && env.objectVersion <= cur) return@KindHandler HandlerResult.Stale
        val held = store.objectIds(env.author, PlanPublication.PLAN_OBJECT)
        if (rev.planId !in held && held.size >= MAX_PLANS_PER_OWNER) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        store.putObject(env.author, PlanPublication.PLAN_OBJECT, rev.planId, env.objectVersion, payload)
        HandlerResult.Applied
    }

    /**
     * Odpověď vlastníka na náš návrh: uložíme ji jako objekt, UI ji zobrazí jako „čeká“ / „přijato“ / „konflikt“.
     * Odpověď na návrh, který od nás tomuto vlastníkovi neodešel, se potvrdí, ale neuloží: jinak by nám kterýkoli
     * kontakt mohl ukládat libovolný počet objektů, které nic nezobrazuje a nic neuklízí. Potvrzuje se proto, aby
     * ji vlastník neposílal znovu (zastaralá by vyvolala nové odeslání s vyšší verzí).
     */
    val decision = KindHandler { env, payload, store, _ ->
        val d = runCatchingCancellable { Wire.json.decodeFromString<ProposalDecision>(payload) }.getOrNull()
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        if (d.proposalId != env.objectId || !PlanPublication.isValidId(d.proposalId)) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (!awaitsDecision(env.author, d.proposalId)) return@KindHandler HandlerResult.Applied
        val cur = store.objectVersion(env.author, PlanPublication.DECISION_OBJECT, d.proposalId)
        if (cur != null && env.objectVersion <= cur) return@KindHandler HandlerResult.Stale
        store.putObject(env.author, PlanPublication.DECISION_OBJECT, d.proposalId, env.objectVersion, payload)
        HandlerResult.Applied
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.PLAN_PROPOSAL to proposal, Kinds.PLAN_REVISION to revision, Kinds.PLAN_DECISION to decision,
    )

    companion object {
        /** Nejvýš tolik plánů od jednoho vlastníka; dnes má každý jeden, rezerva je pro plány obnovené ze zálohy. */
        const val MAX_PLANS_PER_OWNER = 5
    }
}
