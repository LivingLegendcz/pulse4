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
 * Slova za odesílatele: [someone] stojí místo jména, které telefon nezná. Člen společného kruhu, se kterým telefon
 * spárovaný není ([IncomingRequest.fromCircleMember]), má jméno od správce kruhu; [circleMemberNamed] k němu přidá
 * poznámku, odkud je, a [circleMember] stojí místo jména, které správce nepředal.
 */
internal class SenderWords(val someone: String, val circleMember: String, val circleMemberNamed: (String) -> String)

/**
 * Texty oznámení o žádostech a zprávách (H2-03) bez Androidu, aby šly ověřit testem: každý druh má svůj nadpis a text
 * a text dostane právě tolik argumentů, kolik jich jeho věta bere. Jména a názvy se do věty vkládají jako jeden řádek
 * ([IncomingRequestPlanner.displayLine]): název kruhu ani jméno člena, které napsal někdo jiný, oznámení nezalomí.
 */
internal object RequestNoticeTexts {
    fun of(r: IncomingRequest, words: SenderWords): RequestNoticeText {
        val from = sender(r, words)
        val subject = IncomingRequestPlanner.displayLine(r.subject).orEmpty()
        return when (r.kind) {
            RequestKind.PAIRING -> RequestNoticeText(R.string.notify_pairing_title, R.string.notify_pairing_text, listOf(from))
            RequestKind.CONTACT_SERVER -> RequestNoticeText(R.string.notify_contact_server_title, R.string.notify_contact_server_text, listOf(from))
            RequestKind.CONTACT_INTRODUCTION ->
                RequestNoticeText(R.string.notify_introduction_title, R.string.notify_introduction_text, listOf(from, subject))
            RequestKind.CONTACT_INTRODUCED -> RequestNoticeText(R.string.notify_introduced_title, R.string.notify_introduced_text, listOf(from))
            RequestKind.FAMILY_LINK -> RequestNoticeText(R.string.notify_family_link_title, R.string.notify_family_link_text, listOf(from))
            RequestKind.GUARDIAN_CONSENT ->
                RequestNoticeText(R.string.notify_guardian_consent_title, R.string.notify_guardian_consent_text, listOf(from))
            RequestKind.GUARDIAN_ANSWER -> RequestNoticeText(R.string.notify_guardian_answer_title, R.string.notify_guardian_answer_text, listOf(subject))
            RequestKind.CIRCLE_INVITATION ->
                RequestNoticeText(R.string.notify_circle_invitation_title, R.string.notify_circle_invitation_text, listOf(subject))
            RequestKind.CIRCLE_MEMBER ->
                RequestNoticeText(R.string.notify_circle_member_title, R.string.notify_circle_member_text, listOf(from, subject))
            RequestKind.CIRCLE_SHARING ->
                RequestNoticeText(R.string.notify_circle_sharing_title, R.string.notify_circle_sharing_text, listOf(from, subject))
            RequestKind.PRAISE -> RequestNoticeText(R.string.notify_praise_title, R.string.notify_praise_text, listOf(from))
            RequestKind.ADMIN_HANDOVER ->
                RequestNoticeText(R.string.notify_admin_handover_title, R.string.notify_admin_handover_text, listOf(from, subject))
            // Plán nemá jméno: oznámení říká, kdo změnu navrhuje.
            RequestKind.PLAN_PROPOSAL -> RequestNoticeText(R.string.notify_plan_proposal_title, R.string.notify_plan_proposal_text, listOf(from))
            RequestKind.ADMIN_CLAIM -> RequestNoticeText(R.string.notify_admin_claim_title, R.string.notify_admin_claim_text, listOf(from, subject))
            RequestKind.CHILD_CIRCLE_MEMBERS ->
                RequestNoticeText(R.string.notify_child_circle_members_title, R.string.notify_child_circle_members_text, listOf(from, subject))
            RequestKind.GUARDIAN_SUCCESSION,
            RequestKind.GUARDIAN_SUCCESSION_REFUSED,
            RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED,
            RequestKind.MAJORITY_CLAIM,
            RequestKind.MAJORITY_RELEASED,
            RequestKind.MAJORITY_OBJECTED,
            -> family(r.kind, from)
            RequestKind.CONTACT_KEY_CHANGED -> keyChanged(r.fromCircleMember, from)
        }
    }

    /**
     * Kdo zprávu poslal, na jeden řádek. Jméno od správce kruhu se nejdřív zkrátí na jeden řádek a teprve pak dostane
     * poznámku: dlouhé jméno ji z oznámení nevytlačí.
     */
    private fun sender(r: IncomingRequest, words: SenderWords): String =
        if (r.senders.isEmpty()) one(r.from, r.fromCircleMember, words) else r.senders.joinToString(", ") { one(it.name, it.circleMember, words) }

    private fun one(raw: String?, circleMember: Boolean, words: SenderWords): String {
        val name = IncomingRequestPlanner.displayLine(raw)
        return if (circleMember) name?.let(words.circleMemberNamed) ?: words.circleMember else name ?: words.someone
    }

    /** Člen kruhu, se kterým telefon spárovaný není, není kontakt: zpráva o změně jeho klíče o něm tak nemluví. */
    private fun keyChanged(fromCircleMember: Boolean, from: String): RequestNoticeText =
        if (fromCircleMember) {
            RequestNoticeText(FamilyNoticeTexts.memberRotatedTitle, FamilyNoticeTexts.memberRotatedText, listOf(from))
        } else {
            RequestNoticeText(FamilyNoticeTexts.contactRotatedTitle, FamilyNoticeTexts.contactRotatedText, listOf(from))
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
