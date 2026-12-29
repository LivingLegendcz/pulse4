package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.sharing.FamilyLinkStatus

/** Co se děje s jednou vazbou dítěte na rodiče; čistá logika pro obrazovku "Moji rodiče" / čekací obrazovku. */
enum class ParentLinkPhase {
    /** Dítě poslalo žádost a rodič ji zatím nepotvrdil. */
    WAITING_FOR_PARENT,
    /** Rodič potvrdil, ale další rodič musí ještě schválit stávající rodič (GUARDIAN_ADD). */
    WAITING_FOR_EXISTING_GUARDIAN,
    /** Dítě poslalo žádost dalšímu rodiči: čeká se na rodiče i na stávajícího rodiče. */
    WAITING_FOR_PARENT_AND_GUARDIAN,
    /** Rodič dítě sám vyzval a dítě má žádost potvrdit nebo odmítnout. */
    INVITED_BY_PARENT,
    VERIFIED,
    REJECTED,
    REMOVED,
}

object ParentLinkStatus {
    fun phase(
        status: FamilyLinkStatus,
        initiatedByChild: Boolean,
        hasVerifiedGuardians: Boolean,
        awaitingGuardianAdd: Boolean,
        guardianAddPending: Boolean,
    ): ParentLinkPhase = when (status) {
        FamilyLinkStatus.VERIFIED -> ParentLinkPhase.VERIFIED
        FamilyLinkStatus.REJECTED -> ParentLinkPhase.REJECTED
        FamilyLinkStatus.REVOKED -> ParentLinkPhase.REMOVED
        FamilyLinkStatus.PENDING -> when {
            // A link the child already confirmed waits for the existing guardian, whoever sent the first request
            // (review B-06: a parent's invitation the child had confirmed was shown as still to be confirmed).
            awaitingGuardianAdd -> ParentLinkPhase.WAITING_FOR_EXISTING_GUARDIAN
            !initiatedByChild -> ParentLinkPhase.INVITED_BY_PARENT
            hasVerifiedGuardians && guardianAddPending -> ParentLinkPhase.WAITING_FOR_PARENT_AND_GUARDIAN
            else -> ParentLinkPhase.WAITING_FOR_PARENT
        }
    }

    fun label(p: ParentLinkPhase) = when (p) {
        ParentLinkPhase.WAITING_FOR_PARENT -> tr("Odesláno – čeká na potvrzení rodiče", "Sent – waiting for the parent to confirm")
        ParentLinkPhase.WAITING_FOR_EXISTING_GUARDIAN -> tr(
            "Rodič potvrdil – čeká na schválení stávajícím rodičem",
            "The parent confirmed – waiting for approval by the current parent",
        )
        ParentLinkPhase.WAITING_FOR_PARENT_AND_GUARDIAN -> tr(
            "Čeká na potvrzení rodiče a na schválení stávajícím rodičem",
            "Waiting for the parent to confirm and for approval by the current parent",
        )
        ParentLinkPhase.INVITED_BY_PARENT -> tr("Rodič vás vyzval k propojení – potvrďte nebo odmítněte", "A parent asked you to link – confirm or decline")
        ParentLinkPhase.VERIFIED -> tr("Propojeno", "Connected")
        ParentLinkPhase.REJECTED -> tr("Odmítnuto", "Declined")
        ParentLinkPhase.REMOVED -> tr("Odebráno", "Removed")
    }

    /** Potvrzenou vazbu dítě odebrat nemůže; odebrat ji může jen rodič (každý jen svou). */
    val VERIFIED_REMOVAL_HINT: String get() =
        tr(
            "Potvrzenou vazbu může odebrat jen rodič. Dítě může zrušit jen žádost, kterou rodič ještě nepřijal.",
            "Only the parent can remove a confirmed link. The child can cancel only a request the parent has not accepted yet.",
        )
}
