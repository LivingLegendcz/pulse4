package app.pulse4.android.di

import app.pulse4.android.data.ProposalRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal

/**
 * Co po odebraném kontaktu zbylo ze sdílení (A-02, šestý audit 23). Odebraný kontakt přichází o vše, co od nás dostal,
 * a o právo k našemu plánu:
 *  - sdílené dny, aktivity a kopie našeho plánu, které u sebe podle evidence může mít, se mu odeberou
 *    ([SharePlanner.retractFrom]). Sdílení s jediným příjemcem to řeší odvolání grantu, ale jen u objektů, které v té
 *    chvíli nekryje jiné sdílení; grant s více příjemci se jen zúží a kruh, který nespravujeme, se nemění. Odebrání by
 *    pak už nikdo neposlal, protože odebranému kontaktu plánovač nic nového nevytváří;
 *  - jeho návrhy do našeho plánu se smažou (čekající by jinak zůstaly vlastníkovi k přijetí) a s nimi evidence odpovědí;
 *  - naše návrhy do jeho plánu se smažou také: nesou části jeho plánu a odpověď na ně už nepřijde. Jeho kopie plánu
 *    a odpovědi mizí s ostatními přijatými daty.
 *
 * Volá se pod zámkem plánovače poté, co se sdílení pro kontakt odvolala nebo zúžila, a dřív, než se zruší fronta pro
 * odebraný kontakt a rozhodne o jeho klíči (žádosti o odebrání ve frontě zůstávají a klíč podrží). Opakované volání
 * nic nepřidá.
 */
internal object ContactShareCleanup {
    fun forget(data: PulseDataAccess, planner: SharePlanner, self: String, identity: String, nowMs: Long) {
        planner.retractFrom(self, identity, nowMs)
        val plans = data.plans() ?: return
        data.inTransaction {
            val gone = plans.allProposalsNow().filter { involves(it, identity) }.map { it.id }
            gone.chunked(SQL_IN_CHUNK).forEach { plans.deleteProposals(it) }
            data.sharePlan()?.forgetDecisionsFor(identity)
        }
    }

    /** Návrh od [identity] do našeho plánu, nebo náš návrh do plánu [identity]. */
    private fun involves(row: ProposalRow, identity: String): Boolean =
        if (row.status == PlanCollaboration.OUTGOING) {
            PlanCollaboration.decodeOutgoing(row)?.ownerId == identity
        } else {
            runCatchingCancellable { Wire.json.decodeFromString(ChangeProposal.serializer(), row.json) }.getOrNull()?.authorId == identity
        }

    private const val SQL_IN_CHUNK = 500
}
