package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStatus
import app.pulse4.provider.Freshness
import app.pulse4.provider.SyncArea
import app.pulse4.sync.DeliveryState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class AreaRow(val label: String, val status: AreaStatus, val lastSuccessMs: Long?, val lastAttemptMs: Long?, val error: String?)

class SyncOverview(val garmin: List<AreaRow>, val allFresh: Boolean, val lastSuccessMs: Long?, val weightSources: List<AreaRow>)

object Status {
    /**
     * Stavy jsou uložené pod klíčem `[prefix.]OBLAST`: Garmin bez prefixu, `withings.` a `hc.` jsou zdroje váhy.
     * „Vše aktuální“ platí jen tehdy, když je v pořádku každá garminovská oblast; chyba spánku nesmí vytvořit zelený stav.
     */
    fun overview(rows: Map<String, AreaState>, nowMs: Long): SyncOverview {
        val garminStates = rows.filterKeys { '.' !in it }.mapNotNull { (k, v) -> runCatchingCancellable { SyncArea.valueOf(k) }.getOrNull()?.let { it to v } }.toMap()
        val ov = Freshness.overview(garminStates, nowMs)
        val garmin = SyncArea.entries.map { a -> val s = garminStates[a] ?: AreaState(); AreaRow(a.name, ov.perArea.getValue(a), s.lastSuccessMs, s.lastAttemptMs, s.lastError) }
        val sources = listOf("withings." to "Withings API", "hc." to "Health Connect").map { (prefix, label) ->
            val s = rows[prefix + SyncArea.WEIGHT.name] ?: AreaState()
            AreaRow(label, Freshness.statusOf(SyncArea.WEIGHT, s, nowMs), s.lastSuccessMs, s.lastAttemptMs, s.lastError)
        }
        return SyncOverview(garmin, ov.allFresh, ov.lastSuccessMs, sources)
    }

    /**
     * Platnost osobního API klíče: uživatel musí vidět blížící se expiraci. Datum vypršení zadává uživatel podle
     * portálu Garminu (API ho nesděluje, výměna klíče vrací jen access token s platností do 24 h, H2-11).
     */
    class KeyExpiry(val text: String, val warn: Boolean)

    fun keyExpiry(expiresAtMs: Long?, nowMs: Long): KeyExpiry? {
        if (expiresAtMs == null) return null
        val days = Math.floorDiv(expiresAtMs - nowMs, DAY_MS)
        return when {
            expiresAtMs <= nowMs -> KeyExpiry("Klíč vypršel – vytvořte nový.", true)
            days < 1 -> KeyExpiry("Klíč vyprší do 24 hodin – vytvořte nový.", true)
            days < KEY_WARN_DAYS -> KeyExpiry("Klíč vyprší za ${CzechPlural.days(days)} – brzy vytvořte nový.", true)
            else -> KeyExpiry("Klíč vyprší za ${CzechPlural.days(days)}", false)
        }
    }

    /** Klíč s datem vypršení [date] (podle portálu Garminu) platí ještě celý ten den v pásmu [zone]. */
    fun keyExpiryEndOf(date: LocalDate, zone: ZoneId): Long = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1

    /** Den vypršení pro výběr data: opak [keyExpiryEndOf]. */
    fun keyExpiryDate(expiresAtMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(expiresAtMs).atZone(zone).toLocalDate()

    private const val DAY_MS = 86_400_000L
    private const val KEY_WARN_DAYS = 7

    class OutboxLine(val title: String, val state: String, val detail: String?)

    fun outboxLine(kind: String, objectKey: String, recipient: String, state: DeliveryState, attempts: Int, lastError: String?): OutboxLine {
        // Chyba dřívějšího pokusu už neplatí, jakmile zpráva odešla (předáno síti / ve schránce / potvrzeno).
        val error = lastError?.takeIf { state !in DELIVERED_STATES }
        val detail = if (attempts > 0 || error != null) "pokusů $attempts" + (error?.let { " · ${Labels.deliveryError(it)}" } ?: "") else null
        return OutboxLine("$kind · $objectKey → ${recipient.take(8)}", Labels.delivery(state), detail)
    }

    private val DELIVERED_STATES = setOf(DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.ACKED)

    /** Počty ve frontě pro diagnostiku (bez obsahu zpráv). */
    fun queueSummary(states: List<DeliveryState>) =
        "${states.count { it == DeliveryState.QUEUED }} čeká, ${states.count { it == DeliveryState.ACKED }} potvrzeno"
}
