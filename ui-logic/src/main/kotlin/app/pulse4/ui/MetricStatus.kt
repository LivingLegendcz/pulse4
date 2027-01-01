package app.pulse4.ui

import app.pulse4.analytics.PersonalBand
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import java.time.LocalDate

/** Co pro metriku znamená odchylka od vlastního obvyklého pásma. */
enum class MetricDirection {
    /** Vyšší než obvykle je příznivé, nižší nepříznivé (HRV, Body Battery, kroky, SpO2, skóre spánku, svaly). */
    HIGHER_BETTER,
    /** Nižší než obvykle je příznivé, vyšší nepříznivé (klidový tep, stres, viscerální tuk, PWV, cévní věk). */
    LOWER_BETTER,
    /** Zvýšení je nepříznivé, snížení se nehodnotí: pokles není sám o sobě „lepší“ (podíl tuku, QTc, QRS, dech). */
    RISE_UNFAVOURABLE,
    /** Odchylka se jen popisuje (hmotnost, voda, BMR, tep). */
    NEUTRAL,
    /**
     * Hodnoty dvou dní spolu nejde srovnat: kód klasifikace (AFib 0/1/2) nebo součet od pondělí, který závisí na dni
     * v týdnu (minuty intenzity). Pásmo ani rozdíl se nepočítají vůbec.
     */
    CATEGORICAL,
}

enum class StatusTone { FAVOURABLE, UNFAVOURABLE, NEUTRAL }

/**
 * Stav hodnoty vůči osobnímu pásmu. [position] je `null`, dokud pásmo není ([band] == null), a u [MetricDirection.CATEGORICAL]
 * vždy; pak se žádný stav neukazuje.
 */
data class MetricStatus(val direction: MetricDirection, val position: PersonalBand.Position?, val tone: StatusTone, val band: PersonalBand.Band?)

/** Jediné místo, kde se rozhoduje stav metriky a tón odchylky; obrazovky podle něj jen volí text a barvu. */
object MetricStatuses {
    fun direction(type: MetricType): MetricDirection = when (type) {
        MetricType.HRV, MetricType.HRV_MORNING, MetricType.HR_RECOVERY, MetricType.BODY_BATTERY, MetricType.STEPS, MetricType.SPO2,
        MetricType.FLOORS, MetricType.ACTIVE_CALORIES, MetricType.DISTANCE, MetricType.ASCENT,
        MetricType.SLEEP_SCORE, MetricType.SLEEP_DURATION, MetricType.SLEEP_DEEP, MetricType.SLEEP_REM,
        MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS -> MetricDirection.HIGHER_BETTER
        MetricType.RESTING_HEART_RATE, MetricType.STRESS, MetricType.VISCERAL_FAT, MetricType.PULSE_WAVE_VELOCITY,
        MetricType.VASCULAR_AGE, MetricType.METABOLIC_AGE, MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT -> MetricDirection.LOWER_BETTER
        MetricType.BODY_FAT, MetricType.RESPIRATION, MetricType.ECG, MetricType.ECG_QTC, MetricType.ECG_QRS -> MetricDirection.RISE_UNFAVOURABLE
        MetricType.ECG_AFIB, MetricType.INTENSITY_MINUTES -> MetricDirection.CATEGORICAL
        else -> MetricDirection.NEUTRAL
    }

    private fun logScale(type: MetricType) = type == MetricType.HRV || type == MetricType.HRV_MORNING

    /** Tón odchylky daným směrem (nahoru = `true`). */
    fun tone(type: MetricType, upward: Boolean): StatusTone = when (direction(type)) {
        MetricDirection.HIGHER_BETTER -> if (upward) StatusTone.FAVOURABLE else StatusTone.UNFAVOURABLE
        MetricDirection.LOWER_BETTER -> if (upward) StatusTone.UNFAVOURABLE else StatusTone.FAVOURABLE
        MetricDirection.RISE_UNFAVOURABLE -> if (upward) StatusTone.UNFAVOURABLE else StatusTone.NEUTRAL
        MetricDirection.NEUTRAL, MetricDirection.CATEGORICAL -> StatusTone.NEUTRAL
    }

    /** Pásmo z denních hodnot [PersonalBand.WINDOW_DAYS] dní před dnem [day] (ten do pásma nevstupuje). */
    fun band(type: MetricType, rows: List<MetricObservation>, day: LocalDate): PersonalBand.Band? {
        if (direction(type) == MetricDirection.CATEGORICAL) return null
        val byDate = rows.filter { it.type == type && !it.deleted }.groupBy { it.localDate }
        val history = (1..PersonalBand.WINDOW_DAYS).mapNotNull { back ->
            Aggregation.value(type, byDate[day.minusDays(back.toLong()).toString()].orEmpty())
        }
        return PersonalBand.of(history, logScale(type))
    }

    fun status(type: MetricType, value: Double, band: PersonalBand.Band?): MetricStatus {
        val direction = direction(type)
        val position = band?.takeIf { direction != MetricDirection.CATEGORICAL }?.position(value)
        val tone = when (position) {
            PersonalBand.Position.ABOVE -> tone(type, upward = true)
            PersonalBand.Position.BELOW -> tone(type, upward = false)
            PersonalBand.Position.WITHIN, null -> StatusTone.NEUTRAL
        }
        return MetricStatus(direction, position, tone, band)
    }

    /** Stav dne [day]: denní hodnota (stejná agregace jako v grafech) proti pásmu z předchozích dní. `null` bez měření. */
    fun dayStatus(type: MetricType, rows: List<MetricObservation>, day: LocalDate): MetricStatus? {
        val value = Aggregation.value(type, rows.filter { it.type == type && it.localDate == day.toString() }) ?: return null
        return status(type, value, band(type, rows, day))
    }
}
