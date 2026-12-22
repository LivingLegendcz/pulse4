package app.pulse4.android.notify

import androidx.annotation.StringRes
import app.pulse4.android.R
import app.pulse4.android.ui.FamilyNoticeTexts
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.IncomingRequestPlanner
import app.pulse4.ui.RequestKind

/** Slova jednoho oznámení: prostředek nadpisu, prostředek textu a argumenty textu (jméno, název kruhu). */
internal data class RequestNoticeText(@StringRes val title: Int, @StringRes val text: Int, val args: List<String>)

/**
 * Texty oznámení o žádostech a zprávách (H2-03) bez Androidu, aby šly ověřit testem: každý druh má svůj nadpis a text
 * a text dostane právě tolik argumentů, kolik jich jeho věta bere. Jména a názvy se do věty vkládají jako jeden řádek
 * ([IncomingRequestPlanner.displayLine]): název kruhu ani jméno člena, které napsal někdo jiný, oznámení nezalomí.
 */
internal object RequestNoticeTexts {
    /** [someone] stojí místo jména, které telefon nezná. */
    fun of(r: IncomingRequest, someone: String): RequestNoticeText {
        val from = IncomingRequestPlanner.displayLine(r.from) ?: someone
        val subject = IncomingRequestPlanner.displayLine(r.subject).orEmpty()
        return when (r.kind) {
            RequestKind.PAIRING -> RequestNoticeText(R.string.notify_pairing_title, R.string.notify_pairing_text, listOf(from))
            RequestKind.FAMILY_LINK -> RequestNoticeText(R.string.notify_family_link_title, R.string.notify_family_link_text, listOf(from))
            RequestKind.GUARDIAN_CONSENT ->
                RequestNoticeText(R.string.notify_guardian_consent_title, R.string.notify_guardian_consent_text, listOf(from))
            RequestKind.CIRCLE_INVITATION ->
                RequestNoticeText(R.string.notify_circle_invitation_title, R.string.notify_circle_invitation_text, listOf(subject))
            RequestKind.CIRCLE_MEMBER ->
                RequestNoticeText(R.string.notify_circle_member_title, R.string.notify_circle_member_text, listOf(from, subject))
            RequestKind.ADMIN_HANDOVER ->
                RequestNoticeText(R.string.notify_admin_handover_title, R.string.notify_admin_handover_text, listOf(from, subject))
            // Plán nemá jméno: oznámení říká, kdo změnu navrhuje.
            RequestKind.PLAN_PROPOSAL -> RequestNoticeText(R.string.notify_plan_proposal_title, R.string.notify_plan_proposal_text, listOf(from))
            RequestKind.ADMIN_CLAIM -> RequestNoticeText(R.string.notify_admin_claim_title, R.string.notify_admin_claim_text, listOf(from, subject))
            RequestKind.CHILD_CIRCLE_MEMBERS ->
                RequestNoticeText(R.string.notify_child_circle_members_title, R.string.notify_child_circle_members_text, listOf(from, subject))
            RequestKind.GUARDIAN_SUCCESSION,
            RequestKind.GUARDIAN_SUCCESSION_REFUSED,
            RequestKind.MAJORITY_CLAIM,
            RequestKind.MAJORITY_RELEASED,
            RequestKind.MAJORITY_OBJECTED,
            -> family(r.kind, from)
            RequestKind.CONTACT_KEY_CHANGED ->
                RequestNoticeText(FamilyNoticeTexts.contactRotatedTitle, FamilyNoticeTexts.contactRotatedText, listOf(from))
        }
    }

    /** Zprávy o náhradě zástupce a o konci dohledu mluví slovy [FamilyNoticeTexts] (review B-05). */
    private fun family(kind: RequestKind, from: String): RequestNoticeText {
        val notice = checkNotNull(kind.familyNotice) { "$kind is not a family notice" }
        return RequestNoticeText(FamilyNoticeTexts.title(notice), FamilyNoticeTexts.text(notice), listOf(from))
    }

    /**
     * Text veřejné verze oznámení (zamčená obrazovka, která skrývá citlivý obsah): bez jmen a bez toho, čeho se zpráva
     * týká. Zpráva na vědomí neříká, že čeká na rozhodnutí.
     */
    @StringRes
    fun publicText(kind: RequestKind): Int =
        if (kind.asksForDecision) R.string.notify_request_public_text else R.string.notify_notice_public_text
}
