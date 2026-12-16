package app.pulse4.android.di

import app.pulse4.android.data.ProposalRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.PlanOp
import kotlin.test.Test
import kotlin.test.assertEquals

/** Návrhy, které čekají na vlastníka plánu: podklad pro oznámení o žádostech (H2-03). */
class PlanRequestsTest {
    private fun row(id: String, status: String, author: String) = ProposalRow(
        id, "p1", status,
        Wire.json.encodeToString(ChangeProposal.serializer(), ChangeProposal(id, "p1", 1, author, listOf(PlanOp.Remove("sw1")), 0)),
    )

    @Test
    fun `proposals waiting for the owner are listed with their author and conflicts, nothing else`() = withJdbcRoomDb { db ->
        val plans = db.plans()
        plans.putProposal(row("c1", "PENDING", "eva"))
        plans.putProposal(row("c2", "CONFLICT", "petr"))
        plans.putProposal(row("c3", "ACCEPTED", "eva"))
        plans.putProposal(row("c4", "REJECTED", "eva"))
        plans.putProposal(ProposalRow("out:c5", "p9", PlanCollaboration.OUTGOING, "{}"))
        plans.putProposal(ProposalRow("c6", "p1", "PENDING", "{broken"))

        assertEquals(
            listOf(WaitingProposal("c1", "p1", "eva", conflict = false), WaitingProposal("c2", "p1", "petr", conflict = true)),
            PlanRequests.waiting(plans),
        )
    }
}
