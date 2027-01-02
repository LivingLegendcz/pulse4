package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.Field
import app.pulse4.sharing.GrantTerms
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.PlanRight

/**
 * Čistá logika pro rodiče: lidsky čitelný popis žádosti dítěte o souhlas a rozdíl oproti dříve schváleným podmínkám.
 * Žádná ID, hashe ani podpisy; příjemci a plány se překládají přes předané funkce.
 */
@Suppress("TooManyFunctions")
object ConsentDiff {
    enum class Kind { ADDED, REMOVED, CHANGED, INFO }

    /** Jeden řádek popisu ("Nový příjemce: Kuba"). */
    data class Line(val kind: Kind, val label: String, val text: String)

    data class Description(
        /** Typ žádosti ("Sdílení metrik", "Vstup do kruhu", ...). */
        val title: String,
        /** Jedna věta shrnutí. */
        val headline: String,
        /** `true` když zatím nic schváleno nebylo (celý obsah je nový). */
        val firstApproval: Boolean,
        val lines: List<Line>,
    ) {
        /** Rozšíření je to, co vyžaduje pozornost: cokoli přidaného nebo změněného. */
        val hasWidening: Boolean get() = lines.any { it.kind == Kind.ADDED || it.kind == Kind.CHANGED }
    }

    fun describe(
        request: GuardianConsentRequest,
        nameOf: (String) -> String,
        planNameOf: (String) -> String = { it },
    ): Description = when (request.subject) {
        ConsentSubject.SHARE_GRANT -> describeGrant(request, nameOf, planNameOf)
        ConsentSubject.CIRCLE_MEMBERSHIP -> describeCircle(request, nameOf)
        ConsentSubject.GUARDIAN_ADD -> describeGuardianAdd(request, nameOf)
    }

    /**
     * Audit 2026-12 (8): the guardian's view of a request. The "already approved" state is the guardian's own
     * approval ([approvedBaseline], null when it approved nothing yet), not the baseline the child put in the
     * request; a differing claim is flagged. For a new guardian the fingerprint comes from the guardian's own
     * contact ([ownKeyDigest]) when it has one, and the child's value is shown as unverified otherwise.
     */
    fun describeForGuardian(
        request: GuardianConsentRequest,
        approvedBaseline: GrantTerms?,
        ownKeyDigest: String?,
        nameOf: (String) -> String,
        planNameOf: (String) -> String = { it },
        ownCircleAdmins: Set<String>? = null,
    ): Description = when (request.subject) {
        ConsentSubject.CIRCLE_MEMBERSHIP -> describeCircleForGuardian(request, ownCircleAdmins, nameOf)
        ConsentSubject.SHARE_GRANT -> {
            val d = describeGrant(request.copy(baseline = approvedBaseline), nameOf, planNameOf)
            if (request.baseline != null && request.baseline != approvedBaseline) {
                d.copy(
                    lines = d.lines + Line(
                        Kind.INFO, tr("Upozornění", "Warning"),
                        tr(
                            "Dítě v žádosti uvádí jiné schválené sdílení, než jaké máte schválené vy. Rozdíl je proti vašemu schválení.",
                            "The child states a different approved sharing in the request than the one you approved. The difference is shown against your approval.",
                        ),
                    ),
                )
            } else {
                d
            }
        }
        ConsentSubject.GUARDIAN_ADD -> describeGuardianAdd(request, nameOf, ownKeyDigest)
    }

    /**
     * Ninth audit (44): which admins of a circle are new is decided against the admins this guardian itself approved
     * for the circle ([ownCircleAdmins]; null when it has no approval of the circle in force), not against the list
     * of "previous admins" the child's phone put into the request. A changed app on the child's phone could list a
     * new admin there, and the guardian saw it under "unchanged". Without an approval of its own the guardian
     * approved none of them: nobody is shown as unchanged, and the child's list is named as the child's.
     */
    private fun describeCircleForGuardian(r: GuardianConsentRequest, ownCircleAdmins: Set<String>?, nameOf: (String) -> String): Description {
        val claimed = r.circlePreviousAdminIds
        val warning = when {
            ownCircleAdmins == null && claimed.isEmpty() -> return describeCircle(r, nameOf)
            ownCircleAdmins == null ->
                tr(
                    "Tento kruh jste sami zatím neschvalovali. Podle telefonu dítěte ho dosud spravovali: ${names(claimed, nameOf)}.\n\n",
                    "You have not approved this circle yourself yet. According to the child's phone it has been managed by: ${names(claimed, nameOf)}.\n\n",
                ) +
                    tr("Ověřit to nelze, proto jsou všichni správci uvedeni jako noví.", "This cannot be verified, so all admins are listed as new.")
            claimed != ownCircleAdmins ->
                tr(
                    "Dítě v žádosti uvádí jiné dosavadní správce, než jaké máte schválené vy. Rozdíl je proti vašemu schválení.",
                    "The child states different previous admins in the request than the ones you approved. The difference is shown against your approval.",
                )
            else -> null
        }
        val d = describeCircleChange(r.copy(circlePreviousAdminIds = ownCircleAdmins.orEmpty()), nameOf)
        return if (warning == null) d else d.copy(lines = d.lines + Line(Kind.INFO, tr("Upozornění", "Warning"), warning))
    }

    private const val FINGERPRINT_CHARS = 16
    private const val FINGERPRINT_GROUP = 4

    /** Short, groupable key fingerprint ("ab12 cd34 ef56 7890") of a hex digest; empty when there is none. */
    fun keyFingerprint(digestHex: String?): String =
        digestHex.orEmpty().lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
            .take(FINGERPRINT_CHARS).chunked(FINGERPRINT_GROUP).joinToString(" ")

    /**
     * Audit 2026-12: the name the child typed is not an identity. The guardian also sees how the new parent's id
     * resolves in the guardian's OWN contacts and the key fingerprint, to compare with the person in real life.
     */
    private fun describeGuardianAdd(
        r: GuardianConsentRequest,
        nameOf: (String) -> String,
        ownKeyDigest: String? = null,
    ): Description {
        val name = r.subjectName.orEmpty().ifBlank { tr("neznámý kontakt", "unknown contact") }
        val resolved = nameOf(r.subjectId)
        val own = keyFingerprint(ownKeyDigest)
        val claimed = keyFingerprint(r.subjectKeyDigest)
        val mismatch = own.isNotEmpty() && claimed.isNotEmpty() && !ownKeyDigest.equals(r.subjectKeyDigest, ignoreCase = true)
        // Audit 2026-12-23 (10, finding 3): a code that only the child's request carries is not bound to the person the
        // guardian would compare it with, so it is not offered as a check. The guardian pairs with the parent first.
        val fingerprint = own
        val fingerprintLabel = tr("Kontrolní kód (z vašich kontaktů)", "Check code (from your contacts)")
        return Description(
            title = Labels.consentSubject(r.subject),
            headline = tr("Dítě chce přidat dalšího rodiče: $name.", "The child wants to add another parent: ${name}."),
            firstApproval = true,
            lines = buildList {
                add(Line(Kind.ADDED, tr("Nový rodič (jméno od dítěte)", "New parent (name given by the child)"), name))
                add(Line(Kind.INFO, tr("Ve vašich kontaktech", "In your contacts"), resolved))
                if (fingerprint.isNotEmpty()) add(Line(Kind.INFO, fingerprintLabel, fingerprint))
                if (mismatch) {
                    add(Line(Kind.INFO, tr("Upozornění", "Warning"), tr(
                        "Kontrolní kód od dítěte nesouhlasí s vaším kontaktem ($claimed). Neschvalujte.",
                        "The check code from the child does not match your contact ($claimed). Do not approve.",
                    )))
                }
                if (own.isNotEmpty()) {
                    add(Line(Kind.INFO, tr("Ověření", "Verification"), tr(
                        "Kontrolní kód si s druhým rodičem porovnejte osobně nebo telefonem. Neschvalujte, pokud ho neznáte.",
                        "Compare the check code with the other parent in person or by phone. Do not approve if you do not know them.",
                    )))
                } else {
                    add(
                        Line(
                            Kind.INFO, tr("Upozornění", "Warning"),
                            tr(
                                "Tohoto rodiče nemáte v kontaktech, takže ho nejde ověřit. Nejdřív se s ním spárujte osobně, potom žádost schvalte.",
                                "This parent is not in your contacts, so they cannot be verified. Pair with them in person first, then approve the request.",
                            ),
                        ),
                    )
                }
                add(Line(Kind.INFO, tr("Důsledek", "Consequence"), tr(
                    "Nový rodič bude moci stejně jako vy schvalovat žádosti dítěte. Rodiče jsou si rovni a nemohou se navzájem odebrat.",
                    "The new parent will be able to approve the child's requests just like you. Parents are equal and cannot remove each other.",
                )))
            },
        )
    }

    private fun describeCircle(r: GuardianConsentRequest, nameOf: (String) -> String): Description {
        if (r.circlePreviousAdminIds.isNotEmpty()) return describeCircleChange(r, nameOf)
        val circle = r.subjectName.orEmpty().ifBlank { "kruh" }
        val admin = r.circleAdminId?.let(nameOf)
        val create = r.action == MembershipAction.CREATE
        val lines = buildList {
            add(Line(Kind.ADDED, if (create) tr("Nový kruh", "New circle") else tr("Vstup do kruhu", "Joining the circle"), circle))
            if (admin != null) add(Line(Kind.INFO, tr("Správce kruhu", "Circle admin"), admin))
            // Audit 2026-12: every admin the approval covers, and who actually sent the invitation.
            if (r.circleCoAdminIds.isNotEmpty()) add(Line(Kind.INFO, tr("Další správci", "Other admins"), names(r.circleCoAdminIds, nameOf)))
            r.inviterId?.let { add(Line(Kind.INFO, tr("Pozvánku poslal", "Invitation sent by"), nameOf(it))) }
            addMemberLine(r, nameOf)
            add(
                Line(
                    Kind.INFO, tr("Důsledek", "Consequence"),
                    if (create) {
                        tr(
                            "Po schválení se o kruhu dozvědí jeho členové. Metriky se do kruhu nesdílejí, dokud je zvlášť neschválíte.",
                            "After approval the circle's members learn about it. Metrics are not shared with the circle until you approve them separately.",
                        )
                    } else {
                        tr(
                            "Do vašeho rozhodnutí je dítě v kruhu vedeno jen jako pozvané a nikdo s ním přes kruh nesdílí.\n\n",
                            "Until you decide, the child is listed in the circle only as invited and nobody shares with them through the circle.\n\n",
                        ) +
                            tr(
                                "Po schválení ho členové uvidí mezi členy; správce může později přidat další členy.\n\n",
                                "After approval the members will see them among the members; the admin can add more members later.\n\n",
                            ) +
                            tr("Metriky se do kruhu nesdílejí, dokud je zvlášť neschválíte.", "Metrics are not shared with the circle until you approve them separately.")
                    },
                ),
            )
        }
        return Description(
            title = Labels.consentSubject(r.subject, r.action),
            headline = if (create) tr("Dítě chce založit kruh „$circle“.", "The child wants to create the circle “$circle”.") else tr("Dítě chce vstoupit do kruhu „$circle“.", "The child wants to join the circle “$circle”."),
            firstApproval = true,
            lines = lines,
        )
    }

    /**
     * Review B-01: the child is already in the circle and its admins (or its name) changed. The guardian sees who is
     * new; until the decision the child's device keeps the circle as it was approved.
     */
    private fun describeCircleChange(r: GuardianConsentRequest, nameOf: (String) -> String): Description {
        val circle = r.subjectName.orEmpty().ifBlank { "kruh" }
        val added = r.approvedCircleAdmins - r.circlePreviousAdminIds
        val kept = r.approvedCircleAdmins intersect r.circlePreviousAdminIds
        val gone = r.circlePreviousAdminIds - r.approvedCircleAdmins
        val lines = buildList {
            add(Line(Kind.INFO, tr("Kruh", "Circle"), circle))
            if (added.isNotEmpty()) add(Line(Kind.ADDED, if (added.size == 1) tr("Nový správce", "New admin") else tr("Noví správci", "New admins"), names(added, nameOf)))
            if (kept.isNotEmpty()) add(Line(Kind.INFO, tr("Správci beze změny", "Admins unchanged"), names(kept, nameOf)))
            if (gone.isNotEmpty()) add(Line(Kind.REMOVED, tr("Už nespravuje", "No longer an admin"), names(gone, nameOf)))
            addMemberLine(r, nameOf)
            add(
                Line(
                    Kind.INFO, tr("Důsledek", "Consequence"),
                    tr(
                        "Dítě už v kruhu je a zůstává v něm.\n\nDo vašeho rozhodnutí pro něj platí dosavadní podoba kruhu: ",
                        "The child is already in the circle and stays in it.\n\nUntil you decide, the previous form of the circle applies to them: ",
                    ) +
                        tr(
                            "odebraní členové od něj nic nedostávají a změny nových správců se u něj neprojeví.\n\n",
                            "removed members receive nothing from them and changes made by new admins do not take effect for them.\n\n",
                        ) +
                        tr("Správce kruhu může přidávat a odebírat členy.", "The circle admin can add and remove members."),
                ),
            )
        }
        return Description(
            title = tr("Změna kruhu", "Change of circle"),
            headline = if (added.isEmpty()) tr(
                "V kruhu „$circle“, kde dítě je, se změnily údaje.",
                "The details of the circle “$circle”, which the child is in, have changed.",
            ) else tr(
                "Kruh „$circle“, kde dítě je, má nové správce.",
                "The circle “$circle”, which the child is in, has new admins.",
            ),
            firstApproval = false,
            lines = lines,
        )
    }

    /** Review B-08: the guardian sees who is in the circle (as the child's device lists them). */
    private fun MutableList<Line>.addMemberLine(r: GuardianConsentRequest, nameOf: (String) -> String) {
        val others = r.circleMemberIds - r.childId
        if (others.isNotEmpty()) add(Line(Kind.INFO, tr("Členové kruhu (${others.size})", "Circle members (${others.size})"), memberNames(others, nameOf)))
    }

    private fun describeGrant(r: GuardianConsentRequest, nameOf: (String) -> String, planNameOf: (String) -> String): Description {
        val terms = r.terms
            ?: return Description(Labels.consentSubject(r.subject), tr("Žádost o sdílení metrik.", "Request to share metrics."), true, emptyList())
        val base = r.baseline
        val lines = if (base == null) fullTerms(terms, nameOf, planNameOf) else diff(base, terms, nameOf, planNameOf)
        val headline = when {
            base == null -> tr("Dítě chce začít sdílet metriky.", "The child wants to start sharing metrics.")
            lines.isEmpty() -> tr("Beze změny oproti schválenému sdílení.", "No change from the approved sharing.")
            lines.any { it.kind == Kind.ADDED || it.kind == Kind.CHANGED } -> tr(
                "Dítě chce rozšířit už schválené sdílení.",
                "The child wants to extend the sharing already approved.",
            )
            else -> tr("Dítě chce sdílení zúžit.", "The child wants to narrow the sharing.")
        }
        return Description(Labels.consentSubject(r.subject), headline, base == null, lines)
    }

    private fun names(ids: Collection<String>, nameOf: (String) -> String) = ids.map(nameOf).sorted().joinToString(", ")

    private const val MAX_MEMBERS_SHOWN = 20

    private fun memberNames(ids: Collection<String>, nameOf: (String) -> String): String {
        val sorted = ids.map(nameOf).sorted()
        val shown = sorted.take(MAX_MEMBERS_SHOWN).joinToString(", ")
        return if (sorted.size > MAX_MEMBERS_SHOWN) tr("$shown a další (${sorted.size - MAX_MEMBERS_SHOWN})", "$shown and more (${sorted.size - MAX_MEMBERS_SHOWN})") else shown
    }

    private fun fieldsText(fields: Set<Field>): String =
        fields.groupBy { it.category }.entries.sortedBy { it.key.ordinal }.joinToString("; ") { (cat, fs) ->
            "${Labels.category(cat)} (${fs.sortedBy { it.ordinal }.joinToString(", ") { Labels.fieldShort(it) }})"
        }

    private fun fullTerms(t: GrantTerms, nameOf: (String) -> String, planNameOf: (String) -> String): List<Line> = buildList {
        add(Line(Kind.ADDED, tr("Příjemci", "Recipients"), names(t.recipients, nameOf).ifEmpty { tr("nikdo", "nobody") }))
        add(Line(Kind.ADDED, "Data", fieldsText(t.fields).ifEmpty { tr("žádná", "none") }))
        add(Line(Kind.ADDED, tr("Období", "Period"), Labels.scope(t.scope)))
        add(Line(Kind.ADDED, tr("Zdroje", "Sources"), Labels.sources(t.sources)))
        if (t.planRights.isNotEmpty()) {
            add(Line(Kind.ADDED, tr("Tréninkové plány", "Training plans"), planRightsText(t.planRights, planNameOf)))
        }
    }

    private fun planRightsText(m: Map<String, PlanRight>, planNameOf: (String) -> String) =
        m.entries.sortedBy { planNameOf(it.key) }.joinToString(", ") { "${planNameOf(it.key)} (${Labels.planRight(it.value)})" }

    /** Rozdíl [base] (už schváleno) -> [now] (žádáno). Prázdný seznam = beze změny. */
    fun diff(base: GrantTerms, now: GrantTerms, nameOf: (String) -> String, planNameOf: (String) -> String = { it }): List<Line> = buildList {
        val addedRecipients = now.recipients - base.recipients
        val removedRecipients = base.recipients - now.recipients
        if (addedRecipients.isNotEmpty()) add(Line(Kind.ADDED, tr("Nový příjemce", "New recipient"), names(addedRecipients, nameOf)))
        if (removedRecipients.isNotEmpty()) add(Line(Kind.REMOVED, tr("Odebraný příjemce", "Removed recipient"), names(removedRecipients, nameOf)))

        val addedFields = now.fields - base.fields
        val removedFields = base.fields - now.fields
        if (addedFields.isNotEmpty()) add(Line(Kind.ADDED, tr("Nová data", "New data"), fieldsText(addedFields)))
        if (removedFields.isNotEmpty()) add(Line(Kind.REMOVED, tr("Odebraná data", "Removed data"), fieldsText(removedFields)))

        if (now.scope != base.scope) {
            add(Line(Kind.CHANGED, tr("Období", "Period"), "${Labels.scope(base.scope)} → ${Labels.scope(now.scope)}"))
        }
        if (now.sources != base.sources) {
            add(Line(Kind.CHANGED, tr("Zdroje", "Sources"), "${Labels.sources(base.sources)} → ${Labels.sources(now.sources)}"))
        }

        val addedPlans = now.planRights.filter { (id, right) -> base.planRights[id].let { it == null || right.ordinal > it.ordinal } }
        val removedPlans = base.planRights.filter { (id, right) -> now.planRights[id].let { it == null || it.ordinal < right.ordinal } }
        if (addedPlans.isNotEmpty()) add(Line(Kind.ADDED, tr("Plány: více práv", "Plans: more permissions"), planRightsText(addedPlans, planNameOf)))
        if (removedPlans.isNotEmpty()) add(Line(Kind.REMOVED, tr("Plány: méně práv", "Plans: fewer permissions"), planRightsText(removedPlans, planNameOf)))
    }
}
