package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import app.pulse4.analytics.PersonalBand
import app.pulse4.android.R
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.MetricDirection
import app.pulse4.ui.MetricStatus
import app.pulse4.ui.MetricStatuses
import app.pulse4.ui.StatusTone
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val FAVOURABLE_COLOR = Color(0xFF10B981)
private val UNFAVOURABLE_COLOR = Color(0xFFF59E0B)
private val NEUTRAL_COLOR = Color(0xFF94A3B8)

/** Barva tónu: příznivá odchylka zeleně, nepříznivá jantarově, neutrální šedě. Žádná metrika nemá „zelené zhoršení“. */
internal fun toneColor(tone: StatusTone): Color = when (tone) {
    StatusTone.FAVOURABLE -> FAVOURABLE_COLOR
    StatusTone.UNFAVOURABLE -> UNFAVOURABLE_COLOR
    StatusTone.NEUTRAL -> NEUTRAL_COLOR
}

/** Barva rozdílu proti mediánu podle směru metriky (hmotnost a další neutrální metriky šedě). */
internal fun metricDeltaColor(type: MetricType, diff: Double): Color =
    if (diff == 0.0) NEUTRAL_COLOR else toneColor(MetricStatuses.tone(type, upward = diff > 0))

/** Tečka v historii: hodnota proti osobnímu pásmu; bez pásma barva metriky. */
internal fun metricDotColor(type: MetricType, value: Double, band: PersonalBand.Band?, fallback: Color): Color {
    val status = MetricStatuses.status(type, value, band)
    return when (status.position) {
        null -> fallback
        PersonalBand.Position.WITHIN -> FAVOURABLE_COLOR
        else -> toneColor(status.tone)
    }
}

/** Řádky pro pevné okno stavu: [PersonalBand.WINDOW_DAYS] dní před dnem [day] a den sám. */
internal fun loadStatusRows(sl: ServiceLocator, type: MetricType, day: LocalDate): List<MetricObservation> =
    sl.db.observations()
        .forTypeInRange(type.name, day.minusDays(PersonalBand.WINDOW_DAYS.toLong()).toString(), day.toString())
        .map { it.toDomain() }

/**
 * Stav poslední hodnoty metriky vůči osobnímu pásmu z pevného okna (nezávisí na délce zobrazeného grafu).
 * `null`, dokud se nenačte nebo když metrika nemá žádné měření.
 */
@Composable
internal fun rememberMetricStatus(sl: ServiceLocator, type: MetricType, latestObs: MetricObservation?, refreshKey: Any? = null): MetricStatus? {
    val status by produceState<MetricStatus?>(null, type, latestObs?.id, latestObs?.value, refreshKey) {
        value = if (latestObs == null) null else withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val day = LocalDate.parse(latestObs.localDate)
                val rows = loadStatusRows(sl, type, day)
                // Jediné okno z hodinek se s denními hodnotami nesrovnává.
                MetricStatuses.dayStatus(type, rows, day)
                    ?: latestObs.takeUnless(WatchWindows::isWindow)?.let { MetricStatuses.status(type, it.value, MetricStatuses.band(type, rows, day)) }
            }.getOrNull()
        }
    }
    return status
}

/** Osobní pásmo k dnešku pro tečky v historii. */
@Composable
internal fun rememberPersonalBand(sl: ServiceLocator, type: MetricType, refreshKey: Any? = null): PersonalBand.Band? {
    // „Dnes“ ze společného pomocníka: po půlnoci se pásmo přepočítá samo.
    val today by rememberToday(sl)
    val band by produceState<PersonalBand.Band?>(null, type, refreshKey, today) {
        value = withContext(Dispatchers.IO) {
            runCatchingCancellable { MetricStatuses.band(type, loadStatusRows(sl, type, today), today.plusDays(1)) }.getOrNull()
        }
    }
    return band
}

/** Text a barva stavu. Popisuje polohu vůči obvyklému pásmu; kód klasifikace (AFib) žádný stav nemá. */
@Composable
internal fun metricStatusChip(status: MetricStatus?): Pair<String, Color> = when {
    status == null || status.direction == MetricDirection.CATEGORICAL -> "" to Color.Transparent
    status.position == null -> stringResource(R.string.physio_status_collecting, PersonalBand.MIN_VALUES) to NEUTRAL_COLOR
    status.position == PersonalBand.Position.WITHIN -> stringResource(R.string.physio_status_within) to FAVOURABLE_COLOR
    status.position == PersonalBand.Position.ABOVE -> stringResource(R.string.physio_status_above) to toneColor(status.tone)
    else -> stringResource(R.string.physio_status_below) to toneColor(status.tone)
}
