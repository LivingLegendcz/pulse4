package app.pulse4.android.di

import app.pulse4.android.data.ProposalRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal

/**
 * Plány a návrhy po odebrání kontaktu (A-02, šestý audit 23). Odebraný kontakt přichází o právo k našemu plánu, takže:
 *  - kopie našeho plánu, kterou u sebe podle evidence může mít, se mu odebere. Sdílení s jediným příjemcem to řeší
 *    odvolání grantu; grant s více příjemci se jen zúží a odebrání by už nikdo neposlal, protože odebranému kontaktu
 *    plánovač nic nového nevytváří;
 *  - jeho návrhy do našeho plánu se smažou (čekající by jinak zůstaly vlastníkovi k přijetí) a s nimi evidence odpovědí;
 *  - naše návrhy do jeho plánu se smažou také: nesou části jeho plánu a odpověď na ně už nepřijde. Jeho kopie plánu
 *    a odpovědi mizí s ostatními přijatými daty.
 *
 * Volá se pod zámkem plánovače dřív, než se zruší fronta pro odebraný kontakt (žádosti o odebrání ve frontě zůstávají).
 */
internal object PlanContactCleanup {
    fun forget(data: PulseDataAccess, planner: SharePlanner, self: String, identity: String, nowMs: Long) {
        planner.retractPlansFrom(self, identity, nowMs)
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
