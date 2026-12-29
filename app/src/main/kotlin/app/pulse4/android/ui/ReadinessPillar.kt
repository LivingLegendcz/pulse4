package app.pulse4.android.ui

import app.pulse4.analytics.Readiness
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricType
import app.pulse4.domain.tr
import app.pulse4.ui.Fmt
import app.pulse4.ui.ReadinessWindow
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Vstupy skóre „Připravenost“ z databáze za pevné okno ([ReadinessWindow]). Okno je vlastní dotaz, nezávislý na tom,
 * kolik dní si uživatel nechá kreslit v grafech.
 */
internal fun loadReadinessInputs(sl: ServiceLocator, today: LocalDate): Readiness.Inputs {
    val from = ReadinessWindow.firstDay(today).toString()
    val rows = ReadinessWindow.TYPES
        .flatMap { t -> sl.db.observations().forTypeInRange(t.name, from, today.toString()) }
        .map { it.toDomain() }
    return ReadinessWindow.inputs(rows, today)
}

/**
 * Stav pilíře „Připravenost“ z výsledku [Readiness]. Texty popisují odchylku od vlastního běžného stavu; neradí, co
 * dělat, a bez základny neukazují žádné číslo.
 */
internal object ReadinessPillar {
    private const val MINUS = "−"

    fun state(inputs: Readiness.Inputs, fmt: Fmt): OuraPillarState {
        val result = Readiness.evaluate(inputs)
        val rating = when (result.verdict) {
            Readiness.Verdict.ABOVE -> OuraRating.OPTIMAL
            Readiness.Verdict.USUAL -> OuraRating.GOOD
            Readiness.Verdict.BELOW -> OuraRating.FAIR
            Readiness.Verdict.FAR_BELOW -> OuraRating.ATTENTION
            null -> OuraRating.NO_DATA
        }
        return OuraPillarState(
            pillar = OuraPillar.READINESS,
            score = result.score,
            rating = rating,
            deltaLabel = deltaLabel(inputs, fmt),
            narrative = narrative(result, fmt),
            contributors = result.terms.map { contributor(it, fmt) },
            ratingLabel = ratingLabel(result),
            calculationHint = calculationHint(result, fmt),
        )
    }

    /** Stupeň popisuje připravenost vůči vlastnímu běžnému stavu („Odpočinek“ by byla rada, ne popis). */
    private fun ratingLabel(result: Readiness.Result): String? = when (result.verdict) {
        Readiness.Verdict.ABOVE -> tr("Zvýšená", "Raised")
        Readiness.Verdict.USUAL -> tr("Běžná", "Usual")
        Readiness.Verdict.BELOW -> tr("Snížená", "Lowered")
        Readiness.Verdict.FAR_BELOW -> tr("Nízká", "Low")
        null -> if (result.collectingBaseline) tr(
            "Základna ${result.coreBaselineDays}/${Readiness.MIN_BASELINE}",
            "Baseline ${result.coreBaselineDays}/${Readiness.MIN_BASELINE}",
        ) else null
    }

    private fun today(inputs: Readiness.Inputs, signal: Readiness.Signal): Double? =
        inputs.signals[signal]?.today?.takeIf { it.isFinite() }

    private fun deltaLabel(inputs: Readiness.Inputs, fmt: Fmt): String {
        val hrv = today(inputs, Readiness.Signal.HRV)
        val rhr = today(inputs, Readiness.Signal.RESTING_HR)
        val bb = today(inputs, Readiness.Signal.BODY_BATTERY_PEAK)
        val anyData = inputs.signals.values.any { it.today != null || it.history.isNotEmpty() }
        return when {
            hrv != null && rhr != null -> "HRV ${fmt.number(hrv, 0)} ms · ${fmt.number(rhr, 0)} bpm"
            hrv != null -> "HRV ${fmt.number(hrv, 0)} ms"
            rhr != null -> tr("Tep ${fmt.number(rhr, 0)} bpm", "HR ${fmt.number(rhr, 0)} bpm")
            bb != null -> "Body Battery ${fmt.number(bb, 0)}"
            anyData -> tr("Čeká na dnešní data", "Waiting for today's data")
            else -> tr("Připojte zdroj dat", "Connect a data source")
        }
    }

    private fun narrative(result: Readiness.Result, fmt: Fmt): String {
        val verdict = result.verdict
        if (verdict == null) {
            return if (result.collectingBaseline) {
                tr(
                    "Sbírá se osobní základna: ${result.coreBaselineDays} z ${Readiness.MIN_BASELINE} dní. ",
                    "Collecting your personal baseline: ${result.coreBaselineDays} of ${Readiness.MIN_BASELINE} days. ",
                ) +
                    tr("Skóre se ukáže, až bude dnešek s čím srovnat.", "The score appears once there is something to compare today with.")
            } else {
                tr("Zatím chybí dnešní data HRV nebo klidového tepu.", "Today's HRV or resting heart rate data is still missing.")
            }
        }
        val summary = when (verdict) {
            Readiness.Verdict.ABOVE -> tr("Připravenost je vyšší než obvykle.", "Readiness is higher than usual.")
            Readiness.Verdict.USUAL -> tr("Připravenost je jako obvykle.", "Readiness is as usual.")
            Readiness.Verdict.BELOW -> tr("Připravenost je nižší než obvykle.", "Readiness is lower than usual.")
            Readiness.Verdict.FAR_BELOW -> tr("Připravenost je výrazně nižší než obvykle.", "Readiness is well below usual.")
        }
        // U horšího dne se pojmenuje vstup, který se odchýlil nejvíc, aby bylo vidět, proč skóre kleslo.
        val worst = result.terms.minByOrNull { it.points }?.takeIf { it.verdict == Readiness.Verdict.BELOW || it.verdict == Readiness.Verdict.FAR_BELOW }
        val lowered = verdict == Readiness.Verdict.BELOW || verdict == Readiness.Verdict.FAR_BELOW
        return if (lowered && worst != null) {
            tr(
                "$summary Nejvíc se liší ${name(worst.signal).lowercaseFirst()}: ${value(worst.signal, worst.today, fmt)}, obvykle ${value(worst.signal, worst.usual, fmt)}.",
                "$summary The biggest difference is in ${name(worst.signal).lowercaseFirst()}: ${value(worst.signal, worst.today, fmt)}, usually ${value(worst.signal, worst.usual, fmt)}.",
            )
        } else {
            summary
        }
    }

    private fun calculationHint(result: Readiness.Result, fmt: Fmt): String {
        if (result.score == null) {
            return tr(
                "Orientační odhad: noční HRV, klidový tep, skóre spánku a denní maximum Body Battery se srovnávají s vaším ",
                "A rough estimate: nightly HRV, resting heart rate, sleep score and the daily maximum of Body Battery are compared with your ",
            ) +
                tr(
                    "průměrem za posledních ${Readiness.BASELINE_DAYS} dní. Potřebuje aspoň ${Readiness.MIN_BASELINE} dní HRV nebo klidového tepu.",
                    "average over the last ${Readiness.BASELINE_DAYS} days. It needs at least ${Readiness.MIN_BASELINE} days of HRV or resting heart rate.",
                )
        }
        val parts = result.terms.joinToString(", ") { t ->
            tr(
                "${name(t.signal).lowercaseFirst()} ${value(t.signal, t.today, fmt)} (obvykle ${value(t.signal, t.usual, fmt)}, ${points(t.points)} b.)",
                "${name(t.signal).lowercaseFirst()} ${value(t.signal, t.today, fmt)} (usually ${value(t.signal, t.usual, fmt)}, ${points(t.points)} pts)",
            )
        }
        return tr(
            "Orientační odhad, ne lékařské ani tréninkové doporučení. Dnešek proti vašemu průměru za posledních ",
            "A rough estimate, not medical or training advice. Today against your average over the last ",
        ) +
            tr(
                "${Readiness.BASELINE_DAYS} dní, základ ${Readiness.NEUTRAL_SCORE} bodů: $parts.",
                "${Readiness.BASELINE_DAYS} days, base ${Readiness.NEUTRAL_SCORE} points: ${parts}.",
            )
    }

    private fun contributor(term: Readiness.Term, fmt: Fmt): OuraContributor = OuraContributor(
        name = name(term.signal),
        value = value(term.signal, term.today, fmt),
        rating = when (term.verdict) {
            Readiness.Verdict.ABOVE -> OuraRating.OPTIMAL
            Readiness.Verdict.USUAL -> OuraRating.GOOD
            Readiness.Verdict.BELOW -> OuraRating.FAIR
            Readiness.Verdict.FAR_BELOW -> OuraRating.ATTENTION
        },
        progress = ((term.deviationSd + Readiness.Z_CAP) / (2 * Readiness.Z_CAP)).toFloat().coerceIn(0.1f, 1.0f),
        metricType = when (term.signal) {
            Readiness.Signal.HRV -> MetricType.HRV
            Readiness.Signal.RESTING_HR -> MetricType.RESTING_HEART_RATE
            Readiness.Signal.SLEEP_SCORE -> MetricType.SLEEP_SCORE
            Readiness.Signal.BODY_BATTERY_PEAK -> MetricType.BODY_BATTERY
        },
        note = tr("Obvykle ${value(term.signal, term.usual, fmt)} · ${points(term.points)} b.", "Usually ${value(term.signal, term.usual, fmt)} · ${points(term.points)} pts"),
    )

    private fun name(signal: Readiness.Signal): String = when (signal) {
        Readiness.Signal.HRV -> tr("Noční HRV", "Nightly HRV")
        Readiness.Signal.RESTING_HR -> tr("Klidový tep", "Resting heart rate")
        Readiness.Signal.SLEEP_SCORE -> tr("Skóre spánku", "Sleep score")
        Readiness.Signal.BODY_BATTERY_PEAK -> "Body Battery"
    }

    private fun value(signal: Readiness.Signal, v: Double, fmt: Fmt): String = when (signal) {
        Readiness.Signal.HRV -> "${fmt.number(v, 0)} ms"
        Readiness.Signal.RESTING_HR -> "${fmt.number(v, 0)} bpm"
        Readiness.Signal.SLEEP_SCORE -> fmt.number(v, 0)
        Readiness.Signal.BODY_BATTERY_PEAK -> "${fmt.number(v, 0)}/100"
    }

    private fun points(p: Double): String {
        val rounded = p.roundToInt()
        return if (rounded < 0) "$MINUS${-rounded}" else "+$rounded"
    }

    private fun String.lowercaseFirst(): String = if (startsWith("Body")) this else replaceFirstChar { it.lowercase() }
}
