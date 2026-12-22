package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.di.AgeNotConfirmedException
import app.pulse4.android.di.NoGuardianException
import app.pulse4.android.di.PlanActionException
import app.pulse4.android.di.PlanProblem
import app.pulse4.training.ConflictDiff
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanRejection
import app.pulse4.training.PlanRevision
import app.pulse4.training.ProposalDecision
import app.pulse4.training.ProposalStatus
import app.pulse4.training.RemoteWorkout
import app.pulse4.training.SubmitResult
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Výsledky akcí s plánem jsou věty z prostředků (cs/en), ne texty složené v Kotlinu; a nic z toho, co poslala
 * protistrana, se do věty nedostane.
 */
class PlanMessagesTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    private fun strings(dir: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(root, "app/src/main/res/$dir/strings_plans.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i -> nodes.item(i).attributes.getNamedItem("name").nodeValue to nodes.item(i).textContent }
    }

    private fun revision(n: Long) = PlanRevision("plan-1", "me", n, n - 1, "me", 1_000L, emptyList())

    @Test
    fun `saving and changing a workout use resource sentences with the reason as a nested resource`() {
        assertEquals(PlanMessage(R.string.plans_workout_saved), PlanMessages.saved(SubmitResult.Accepted(revision(2))))
        assertEquals(
            PlanMessage(R.string.plans_workout_not_saved, listOf(PlanMessage(R.string.plans_reason_plan_changed))),
            PlanMessages.saved(SubmitResult.Rejected(PlanRejection.PLAN_CHANGED)),
        )
        assertEquals(PlanMessage(R.string.plans_change_waiting), PlanMessages.saved(SubmitResult.Pending("p1")))
        assertEquals(PlanMessage(R.string.plans_workout_moved), PlanMessages.changed(SubmitResult.Accepted(revision(3)), R.string.plans_workout_moved))
        assertEquals(
            PlanMessage(R.string.plans_change_failed, listOf(PlanMessage(R.string.plans_reason_invalid_date))),
            PlanMessages.changed(SubmitResult.Rejected(PlanRejection.INVALID_DATE), R.string.plans_workout_moved),
        )
    }

    @Test
    fun `every rejection code has its own sentence in both languages`() {
        val cs = strings("values")
        val en = strings("values-en")
        val names = PlanRejection.entries.map { "plans_reason_" + it.name.lowercase() }
        assertEquals(PlanRejection.entries.size, PlanRejection.entries.map(PlanMessages::reason).toSet().size, "each code maps to its own resource")
        names.forEach { name ->
            assertTrue(cs[name].orEmpty().isNotBlank(), "missing Czech text for $name")
            assertTrue(en[name].orEmpty().isNotBlank(), "missing English text for $name")
            assertNotEquals(cs[name], en[name], "English twin of $name is a copy of the Czech text")
        }
    }

    @Test
    fun `the owner decision tells what really happened to the proposal`() {
        assertEquals(PlanMessage(R.string.plans_proposal_accepted), PlanMessages.decided(SubmitResult.Accepted(revision(4))))
        assertEquals(PlanMessage(R.string.plans_proposal_declined), PlanMessages.decided(SubmitResult.Rejected(PlanRejection.DECLINED)))
        assertEquals(PlanMessage(R.string.plans_proposal_now_conflict), PlanMessages.decided(SubmitResult.Conflict("p1", ConflictDiff(2, setOf("w1"), setOf("w1")))))
        // Návrh přijmout nešlo a je uzavřený: vlastník se dozví proč, ne jen že se „nic nestalo“.
        assertEquals(
            PlanMessage(R.string.plans_proposal_closed, listOf(PlanMessage(R.string.plans_reason_right_withdrawn))),
            PlanMessages.decided(SubmitResult.Rejected(PlanRejection.RIGHT_WITHDRAWN)),
        )
        assertEquals(
            PlanMessage(R.string.plans_change_failed, listOf(PlanMessage(R.string.plans_reason_already_decided))),
            PlanMessages.decided(SubmitResult.Rejected(PlanRejection.ALREADY_DECIDED)),
        )
    }

    @Test
    fun `a rejected own proposal shows an app sentence chosen by the owner code and never the owner text`() {
        fun decision(reason: String?) = ProposalDecision("p1", "plan-1", ProposalStatus.REJECTED, 3, reason = reason)
        assertEquals(R.string.plans_status_rejected_right, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision("RIGHT_WITHDRAWN")))
        assertEquals(R.string.plans_status_rejected_unusable, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision("NOT_APPLICABLE")))
        assertEquals(R.string.plans_status_rejected_full, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision("PLAN_FULL")))
        assertEquals(R.string.plans_status_rejected, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision(null)))
        // Cizí aplikace může do důvodu napsat cokoli; neznámý text se ukáže jen jako „zamítnuto“.
        assertEquals(R.string.plans_status_rejected, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision("Zavolej mi na 123 456 789")))
        assertEquals(R.string.plans_status_rejected, PlanMessages.outgoing(OutgoingStatus.REJECTED, decision("DECLINED")))
        OutgoingStatus.entries.forEach { PlanMessages.outgoing(it, null) }
    }

    @Test
    fun `export results are resource sentences and only a failure carries the technical detail`() {
        fun record(message: String?) = ExportRecord("e1", "plan-1", 1, "w1", "2026-03-10", message = message)
        assertEquals(PlanMessage(R.string.plans_export_finished), PlanMessages.exported(ExportOutcome.Finished(record(null))))
        assertEquals(PlanMessage(R.string.plans_export_needs_check), PlanMessages.exported(ExportOutcome.NeedsVerification(record(null))))
        assertEquals(
            PlanMessage(R.string.plans_export_external_change),
            PlanMessages.exported(ExportOutcome.ExternalChange(record(null), RemoteWorkout("g1", "Tempo", "sig"))),
        )
        assertEquals(PlanMessage(R.string.plans_export_failed, listOf("HTTP 503")), PlanMessages.exported(ExportOutcome.Failed(record("HTTP 503"))))
        assertEquals(PlanMessage(R.string.plans_export_failed_unknown), PlanMessages.exported(ExportOutcome.Failed(record(" "))))
    }

    @Test
    fun `action failures map to sentences by kind and an unexpected exception gives only the general one`() {
        assertEquals(PlanMessage(R.string.plans_problem_propose_not_allowed), PlanMessages.failure(PlanActionException(PlanProblem.ProposalsNotAllowed)))
        assertEquals(
            PlanMessage(R.string.plans_action_refused, listOf(PlanMessage(R.string.plans_reason_too_many_ops))),
            PlanMessages.failure(PlanActionException(PlanProblem.Refused(PlanRejection.TOO_MANY_OPS))),
        )
        assertEquals(PlanMessage(R.string.plans_share_age_unknown), PlanMessages.failure(AgeNotConfirmedException()))
        assertEquals(PlanMessage(R.string.plans_share_no_guardian), PlanMessages.failure(NoGuardianException()))
        assertEquals(PlanMessage(R.string.plans_action_failed), PlanMessages.failure(IllegalStateException("SQLITE_BUSY: database is locked")))
    }

    @Test
    fun `plan strings have an English twin for every name and the same placeholders`() {
        val cs = strings("values")
        val en = strings("values-en")
        assertEquals(cs.keys, en.keys)
        val placeholder = Regex("%\\d+\\$[sd]")
        cs.forEach { (name, text) ->
            assertEquals(placeholder.findAll(text).map { it.value }.toSortedSet(), placeholder.findAll(en.getValue(name)).map { it.value }.toSortedSet(), name)
        }
    }
}
