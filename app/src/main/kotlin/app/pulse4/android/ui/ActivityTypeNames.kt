package app.pulse4.android.ui

import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.domain.ActivityKind
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport
import app.pulse4.domain.kindOf

/** Druhy, které jde aktivitě v editoru dát: klíč a název, první je ten obecný. */
internal fun activityTypesOf(sport: Sport): List<Pair<String, String>> =
    ActivityKinds.ALL.filter { it.offered && it.sport == sport }.map { it.key to it.name }

internal fun ActivitySummaryRow.kind(): ActivityKind? = (Sport.entries.firstOrNull { it.name == sport } ?: Sport.OTHER).kindOf(garminType, title)
