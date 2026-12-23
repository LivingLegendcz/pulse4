package app.pulse4.android.ui

import androidx.annotation.StringRes
import app.pulse4.android.R
import app.pulse4.android.di.FamilyNoticeKind

/**
 * Review B-05 / I-01 (for the notifier of review H2-03): the words of a system notification for what
 * `FamilyContinuityService(onIncoming = …)` and `IdentityService(onContactRotated = …)` report. Every text takes one
 * argument, the name under which this phone knows the other party (never an id).
 *
 * These notifications carry weight: the time in which a guardian can refuse a replacement or object to the end of the
 * supervision starts when the guardian's phone has the message, so a guardian who is not told loses it unheard. They
 * name a child, so on a locked screen they belong among the notifications whose content stays hidden.
 */
internal object FamilyNoticeTexts {
    @StringRes
    fun title(kind: FamilyNoticeKind): Int = when (kind) {
        FamilyNoticeKind.SUCCESSION_TO_REVIEW -> R.string.family_notice_succession_review_title
        FamilyNoticeKind.SUCCESSION_REFUSED -> R.string.family_notice_succession_refused_title
        FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED -> R.string.family_notice_succession_unexpected_title
        FamilyNoticeKind.MAJORITY_TO_REVIEW -> R.string.family_notice_majority_review_title
        FamilyNoticeKind.MAJORITY_RELEASED -> R.string.family_notice_majority_released_title
        FamilyNoticeKind.MAJORITY_OBJECTED -> R.string.family_notice_majority_objected_title
    }

    @StringRes
    fun text(kind: FamilyNoticeKind): Int = when (kind) {
        FamilyNoticeKind.SUCCESSION_TO_REVIEW -> R.string.family_notice_succession_review_text
        FamilyNoticeKind.SUCCESSION_REFUSED -> R.string.family_notice_succession_refused_text
        FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED -> R.string.family_notice_succession_unexpected_text
        FamilyNoticeKind.MAJORITY_TO_REVIEW -> R.string.family_notice_majority_review_text
        FamilyNoticeKind.MAJORITY_RELEASED -> R.string.family_notice_majority_released_text
        FamilyNoticeKind.MAJORITY_OBJECTED -> R.string.family_notice_majority_objected_text
    }

    /** A contact's signed change of key that this phone followed. */
    @StringRes
    val contactRotatedTitle: Int = R.string.identity_notice_contact_rotated_title

    @StringRes
    val contactRotatedText: Int = R.string.identity_notice_contact_rotated_text

    /** The same change by a member of a shared circle this phone never paired with (review H2-V01). */
    @StringRes
    val memberRotatedTitle: Int = R.string.identity_notice_member_rotated_title

    @StringRes
    val memberRotatedText: Int = R.string.identity_notice_member_rotated_text
}
