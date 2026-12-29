package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.sync.DeliveryState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

object Status {
    /**
     * Platnost osobního API klíče: uživatel musí vidět blížící se expiraci. Datum vypršení zadává uživatel podle
     * portálu Garminu (API ho nesděluje, výměna klíče vrací jen access token s platností do 24 h, H2-11).
     */
    class KeyExpiry(val text: String, val warn: Boolean)

    fun keyExpiry(expiresAtMs: Long?, nowMs: Long): KeyExpiry? {
        if (expiresAtMs == null) return null
        val days = Math.floorDiv(expiresAtMs - nowMs, DAY_MS)
        return when {
            expiresAtMs <= nowMs -> KeyExpiry(tr("Klíč vypršel – vytvořte nový.", "The key has expired – create a new one."), true)
            days < 1 -> KeyExpiry(tr("Klíč vyprší do 24 hodin – vytvořte nový.", "The key expires within 24 hours – create a new one."), true)
            days < KEY_WARN_DAYS -> KeyExpiry(tr(
                "Klíč vyprší za ${CzechPlural.days(days)} – brzy vytvořte nový.",
                "The key expires in ${CzechPlural.days(days)} – create a new one soon.",
            ), true)
            else -> KeyExpiry(tr("Klíč vyprší za ${CzechPlural.days(days)}", "The key expires in ${CzechPlural.days(days)}"), false)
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
        val detail = if (attempts > 0 || error != null) tr("pokusů $attempts", "attempts $attempts") + (error?.let { " · ${Labels.deliveryError(it)}" } ?: "") else null
        return OutboxLine("$kind · $objectKey → ${recipient.take(8)}", Labels.delivery(state), detail)
    }

    private val DELIVERED_STATES = setOf(DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.ACKED)
}
