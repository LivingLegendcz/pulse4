package app.pulse4.android.di

import app.pulse4.android.data.PlanDao
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.ProposalStatus

/** Návrh změny vlastního plánu, který čeká na rozhodnutí vlastníka. */
data class WaitingProposal(val proposalId: String, val planId: String, val authorId: String, val conflict: Boolean)

/**
 * Co na vlastníka plánu čeká (H2-04): návrhy spolupracovníků ve stavu „čeká“ nebo „konflikt“. Podklad pro systémové
 * oznámení o žádostech (H2-03, zdroj druhu `PLAN_PROPOSAL`), aby vlastník o návrhu věděl, i když obrazovku Tréninky
 * neotevře. Vlastní odeslané návrhy (stav `OUTGOING`) ani nečitelné řádky sem nepatří. Volat mimo hlavní vlákno.
 */
object PlanRequests {
    fun waiting(plans: PlanDao): List<WaitingProposal> = plans.openProposalsNow().mapNotNull { row ->
        runCatchingCancellable { Wire.json.decodeFromString(ChangeProposal.serializer(), row.json) }.getOrNull()
            ?.let { WaitingProposal(row.id, row.planId, it.authorId, row.status == ProposalStatus.CONFLICT.name) }
    }
}
