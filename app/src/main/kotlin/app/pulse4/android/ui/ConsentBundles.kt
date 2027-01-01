package app.pulse4.android.ui

import app.pulse4.android.di.ConsentItem
import app.pulse4.android.di.ConsentRole
import app.pulse4.domain.tr
import app.pulse4.sharing.Category
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.Field
import app.pulse4.sharing.GrantTerms
import app.pulse4.sharing.MembershipAction
import app.pulse4.ui.GrantEditor
import app.pulse4.ui.Labels
import app.pulse4.ui.SharingCategoryText

/*
 * Sdílení do jednoho kruhu se skládá z jedné žádosti na každý druh dat. Dítě je ale posílá najednou a rodič na ně
 * odpovídá jako na jednu otázku: tady se skládají dohromady, podle dítěte a podle toho, kam data půjdou. Každá žádost
 * zůstává samostatná a každá odpověď se podepisuje zvlášť. Bez Compose, aby to šlo ověřit testem.
 */

private const val ANSWER_SHOWN_MS = 24L * 3600 * 1000

/** Žádosti, které patří k sobě; u vstupu do kruhu a u dalšího rodiče je v balíku vždy jen jedna. */
internal class ConsentBundle(val key: String, val items: List<ConsentItem>) {
    val childId: String get() = items.first().request.childId
    val subject: ConsentSubject get() = items.first().subject
    val isSharing: Boolean get() = items.first().request.terms != null
    val groupId: String? get() = items.first().request.groupId
    val recipients: Set<String> get() = items.flatMapTo(LinkedHashSet()) { it.request.terms?.recipients.orEmpty() }
    val categories: Set<Category> get() = items.flatMapTo(sortedSetOf()) { it.categories }
    val extras: Set<Field> get() = GrantEditor.activityExtrasOf(items.flatMapTo(HashSet()) { it.request.terms?.fields.orEmpty() })

    /** To, co mají všechny žádosti stejné, stačí říct jednou; `null`, když se liší a musí to být u každé zvlášť. */
    fun <T> common(read: (GrantTerms) -> T): T? = items.mapNotNull { it.request.terms }.map(read).distinct().singleOrNull()
}

internal val ConsentItem.categories: Set<Category> get() = request.terms?.fields.orEmpty().mapTo(sortedSetOf()) { it.category }

internal fun consentBundleKey(item: ConsentItem): String {
    val terms = item.request.terms?.takeIf { item.subject == ConsentSubject.SHARE_GRANT } ?: return item.requestId
    return item.request.childId + ":" + (item.request.groupId ?: terms.recipients.sorted().joinToString("+"))
}

/** [items] po balících: nejstarší balík první, druhy dat v něm v pořadí, ve kterém je vybíralo dítě. */
internal fun consentBundles(items: List<ConsentItem>): List<ConsentBundle> = items.sortedBy { it.createdAtMs }
    .groupBy(::consentBundleKey)
    .map { (key, rows) -> ConsentBundle(key, rows.sortedBy { it.categories.firstOrNull()?.ordinal ?: Int.MAX_VALUE }) }

/** Dítě: na co rodič odpověděl za poslední den, a souhlasy, které za tu dobu odvolal. */
internal fun recentAnswers(items: List<ConsentItem>, nowMs: Long): List<ConsentItem> = items.filter {
    it.role == ConsentRole.CHILD_OUT && it.subject != ConsentSubject.GUARDIAN_ADD && it.status in ANSWERS &&
        nowMs - (it.decidedAtMs ?: return@filter false) in 0..ANSWER_SHOWN_MS
}

private val ANSWERS = setOf(ConsentStatus.APPROVED, ConsentStatus.REJECTED, ConsentStatus.REVOKED)

/**
 * Název kruhu, jak ho zná tento telefon: z vlastních kruhů, u rodiče jinak z žádosti, kterou dítě do kruhu vstupovalo.
 */
internal fun consentCircleName(items: List<ConsentItem>, childId: String, circleId: String, ownCircles: Map<String, String>): String? =
    ownCircles[circleId] ?: items.filter { it.subject == ConsentSubject.CIRCLE_MEMBERSHIP && it.subjectId == circleId && it.request.childId == childId }
        .maxByOrNull { it.permissionVersion }?.request?.subjectName?.takeIf { it.isNotBlank() }

/** „Sdílení do kruhu Rodina“, „Sdílení: Babička“, „Vstup do kruhu Rodina“. */
internal fun ConsentBundle.title(nameOf: (String) -> String, circleName: (String) -> String?): String {
    val first = items.first().request
    val circle = groupId?.let { circleName(it).orEmpty() }
    return when {
        circle != null -> tr("Sdílení do kruhu $circle", "Sharing with the circle $circle").trim()
        isSharing -> tr("Sdílení: ${people(nameOf)}", "Sharing with ${people(nameOf)}")
        first.subject != ConsentSubject.CIRCLE_MEMBERSHIP -> Labels.consentSubject(first.subject)
        first.action == MembershipAction.CREATE -> tr("Založení kruhu ${first.subjectName.orEmpty()}", "Creating the circle ${first.subjectName.orEmpty()}").trim()
        else -> tr("Vstup do kruhu ${first.subjectName.orEmpty()}", "Joining the circle ${first.subjectName.orEmpty()}").trim()
    }
}

internal fun ConsentBundle.people(nameOf: (String) -> String): String = recipients.map(nameOf).sorted().joinToString(", ")

/** Druhy dat žádosti a pod nimi přesně, co se z nich posílá. */
internal fun ConsentItem.dataNames(): String =
    categories.joinToString(", ", transform = ::categoryLabel).ifEmpty { tr("Tréninkový plán", "Training plan") }

internal fun ConsentItem.dataDetails(): String = request.terms?.fields.orEmpty().groupBy { it.category }.toSortedMap()
    .map { (category, fields) -> (if (categories.size > 1) categoryLabel(category) + ": " else "") + SharingCategoryText.describe(fields.toSet()) }
    .joinToString("\n")
