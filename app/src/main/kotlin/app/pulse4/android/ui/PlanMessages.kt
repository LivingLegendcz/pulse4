package app.pulse4.android.ui

import android.content.Context
import androidx.annotation.StringRes
import app.pulse4.android.R
import app.pulse4.android.di.AgeNotConfirmedException
import app.pulse4.android.di.ConsentPendingException
import app.pulse4.android.di.NoGuardianException
import app.pulse4.android.di.PlanActionException
import app.pulse4.android.di.PlanProblem
import app.pulse4.training.ExportOutcome
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanRejection
import app.pulse4.training.ProposalDecision
import app.pulse4.training.SubmitResult

/**
 * Věta pro uživatele jako prostředek s argumenty. Text vzniká až na obrazovce v jazyce aplikace; argument, který je
 * sám [PlanMessage], se nejdřív přeloží.
 */
internal data class PlanMessage(@StringRes val res: Int, val args: List<Any> = emptyList()) {
    fun text(context: Context): String =
        context.getString(res, *args.map { if (it is PlanMessage) it.text(context) else it }.toTypedArray())
}

/**
 * Výsledky akcí s tréninkovým plánem jako věty z prostředků (cs/en). Pravidla plánu vracejí kódy ([PlanRejection],
 * [PlanProblem]), ne texty; tady se z nich skládá, co uživatel uvidí. Žádný text od protistrany se nezobrazuje:
 * i důvod zamítnutí v odpovědi vlastníka je kód a neznámý kód se ukáže jen jako „zamítnuto“.
 */
internal object PlanMessages {
    /** Důvod jako část věty („…: plán se mezitím změnil“). */
    @StringRes
    @Suppress("CyclomaticComplexMethod") // jeden řádek na každý kód
    fun reason(why: PlanRejection): Int = when (why) {
        PlanRejection.UNKNOWN_PLAN -> R.string.plans_reason_unknown_plan
        PlanRejection.NO_RIGHT -> R.string.plans_reason_no_right
        PlanRejection.RIGHT_WITHDRAWN -> R.string.plans_reason_right_withdrawn
        PlanRejection.INVALID_ID -> R.string.plans_reason_invalid_id
        PlanRejection.EMPTY -> R.string.plans_reason_empty
        PlanRejection.TOO_MANY_OPS -> R.string.plans_reason_too_many_ops
        PlanRejection.INVALID_WORKOUT -> R.string.plans_reason_invalid_workout
        PlanRejection.INVALID_DATE -> R.string.plans_reason_invalid_date
        PlanRejection.NOTE_TOO_LONG -> R.string.plans_reason_note_too_long
        PlanRejection.BAD_TIME -> R.string.plans_reason_bad_time
        PlanRejection.TOO_MANY_OPEN -> R.string.plans_reason_too_many_open
        PlanRejection.PLAN_FULL -> R.string.plans_reason_plan_full
        PlanRejection.PLAN_CHANGED -> R.string.plans_reason_plan_changed
        PlanRejection.ID_TAKEN -> R.string.plans_reason_id_taken
        PlanRejection.UNKNOWN_PROPOSAL -> R.string.plans_reason_unknown_proposal
        PlanRejection.ALREADY_DECIDED -> R.string.plans_reason_already_decided
        PlanRejection.NOT_OWNER -> R.string.plans_reason_not_owner
        PlanRejection.DECLINED -> R.string.plans_reason_declined
        PlanRejection.NOT_APPLICABLE -> R.string.plans_reason_not_applicable
    }

    /** Uložení tréninku z editoru do vlastního plánu. */
    fun saved(r: SubmitResult): PlanMessage = when (r) {
        is SubmitResult.Accepted -> PlanMessage(R.string.plans_workout_saved)
        is SubmitResult.Rejected -> PlanMessage(R.string.plans_workout_not_saved, listOf(PlanMessage(reason(r.why))))
        is SubmitResult.Pending, is SubmitResult.Conflict -> PlanMessage(R.string.plans_change_waiting)
    }

    /** Přesun nebo smazání tréninku vlastního plánu. */
    fun changed(r: SubmitResult, @StringRes okRes: Int): PlanMessage =
        if (r is SubmitResult.Rejected) PlanMessage(R.string.plans_change_failed, listOf(PlanMessage(reason(r.why)))) else PlanMessage(okRes)

    /** Rozhodnutí vlastníka o návrhu spolupracovníka: co se s návrhem opravdu stalo. */
    fun decided(r: SubmitResult): PlanMessage = when (r) {
        is SubmitResult.Accepted -> PlanMessage(R.string.plans_proposal_accepted)
        is SubmitResult.Conflict -> PlanMessage(R.string.plans_proposal_now_conflict)
        is SubmitResult.Pending -> PlanMessage(R.string.plans_change_waiting)
        is SubmitResult.Rejected -> when (r.why) {
            PlanRejection.DECLINED -> PlanMessage(R.string.plans_proposal_declined)
            PlanRejection.RIGHT_WITHDRAWN, PlanRejection.NOT_APPLICABLE, PlanRejection.PLAN_FULL ->
                PlanMessage(R.string.plans_proposal_closed, listOf(PlanMessage(reason(r.why))))
            else -> PlanMessage(R.string.plans_change_failed, listOf(PlanMessage(reason(r.why))))
        }
    }

    fun exported(o: ExportOutcome): PlanMessage = when (o) {
        is ExportOutcome.Finished -> PlanMessage(R.string.plans_export_finished)
        is ExportOutcome.NeedsVerification -> PlanMessage(R.string.plans_export_needs_check)
        is ExportOutcome.ExternalChange -> PlanMessage(R.string.plans_export_external_change)
        is ExportOutcome.Failed -> o.record.message?.takeIf { it.isNotBlank() }?.let { PlanMessage(R.string.plans_export_failed, listOf(it)) }
            ?: PlanMessage(R.string.plans_export_failed_unknown)
    }

    /** Neúspěch akce spolupráce (sdílení, návrh, kopie). Neznámá výjimka dá obecnou větu, její text zůstává v logu. */
    fun failure(e: Throwable): PlanMessage = when (e) {
        is PlanActionException -> problem(e.problem)
        is ConsentPendingException -> PlanMessage(R.string.plans_share_consent_pending)
        is AgeNotConfirmedException -> PlanMessage(R.string.plans_share_age_unknown)
        is NoGuardianException -> PlanMessage(R.string.plans_share_no_guardian)
        else -> PlanMessage(R.string.plans_action_failed)
    }

    private fun problem(p: PlanProblem): PlanMessage = when (p) {
        is PlanProblem.Refused -> PlanMessage(R.string.plans_action_refused, listOf(PlanMessage(reason(p.why))))
        PlanProblem.ProposalsNotAllowed -> PlanMessage(R.string.plans_problem_propose_not_allowed)
        PlanProblem.CopyNotAllowed -> PlanMessage(R.string.plans_problem_copy_not_allowed)
        PlanProblem.QueueFull -> PlanMessage(R.string.plans_problem_queue_full)
        PlanProblem.NoRecipient -> PlanMessage(R.string.plans_problem_no_recipient)
        PlanProblem.EmptyCircle -> PlanMessage(R.string.plans_problem_empty_circle)
        PlanProblem.ShareNotFound -> PlanMessage(R.string.plans_problem_share_not_found)
        PlanProblem.OwnPlanMissing -> PlanMessage(R.string.plans_own_plan_missing)
    }

    /** Stav vlastního návrhu v seznamu „Moje návrhy“; u zamítnutí podle důvodu, který vlastník poslal jako kód. */
    @StringRes
    fun outgoing(status: OutgoingStatus, decision: ProposalDecision?): Int = when (status) {
        OutgoingStatus.SENDING -> R.string.plans_status_sending
        OutgoingStatus.DELIVERED -> R.string.plans_status_delivered
        OutgoingStatus.PENDING -> R.string.plans_status_pending
        OutgoingStatus.ACCEPTED -> R.string.plans_status_accepted
        OutgoingStatus.REJECTED -> when (PlanRejection.of(decision?.reason)) {
            PlanRejection.RIGHT_WITHDRAWN -> R.string.plans_status_rejected_right
            PlanRejection.NOT_APPLICABLE -> R.string.plans_status_rejected_unusable
            PlanRejection.PLAN_FULL -> R.string.plans_status_rejected_full
            else -> R.string.plans_status_rejected
        }
        OutgoingStatus.CONFLICT -> R.string.plans_status_conflict
        OutgoingStatus.REFUSED -> R.string.plans_status_refused
        OutgoingStatus.UNDELIVERED -> R.string.plans_status_undelivered
        OutgoingStatus.UNKNOWN -> R.string.plans_status_unknown
    }
}
