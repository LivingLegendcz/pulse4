package app.pulse4.android.data

import androidx.room.execSQL
import androidx.room.useWriterConnection
import app.pulse4.domain.MetricType
import app.pulse4.withings.HcKind

/**
 * Jakmile Garmin nebo Withings uloží svou hodnotu dne, přestane se započítávat totéž z Health Connect. Hlídá to
 * databáze v téže transakci, takže platí pro každou cestu importu (účet, hodinky, kabel, obnova zálohy) a žádná obrazovka ani
 * sdílení mezitím neuvidí den dvakrát. Opačný směr (nová data z Health Connect) řeší [app.pulse4.withings.HealthConnectOverlap].
 *
 * Triggery žijí mimo schéma Room stejně jako u [ShareChangeLog], nevyžadují tedy migraci.
 */
internal object HealthConnectPrecedence {
    private const val DIRECT =
        "(NEW.provider IN ('GARMIN_PERSONAL', 'GARMIN_EXTENDED', 'GARMIN_DIRECT', 'WITHINGS_DIRECT', 'POLAR_DIRECT', 'COROS', 'SUUNTO_DIRECT') OR (NEW.provider = 'WITHINGS_API' AND NEW.type <> 'HEART_RATE'))"

    private fun trigger(kind: HcKind): String {
        val lead = if (kind == HcKind.SLEEP) MetricType.SLEEP_DURATION else kind.types.single()
        return "CREATE TRIGGER IF NOT EXISTS hc_precedence_v3_${kind.name.lowercase()} AFTER INSERT ON observation " +
            "WHEN NEW.type = '${lead.name}' AND NEW.deleted = 0 AND NEW.localDate IS NOT NULL AND $DIRECT BEGIN " +
            "UPDATE observation SET deleted = 1 WHERE type IN (${kind.types.joinToString { "'${it.name}'" }}) " +
            "AND localDate = NEW.localDate AND provider = 'HEALTH_CONNECT' AND deleted = 0; END"
    }

    suspend fun install(db: AppDatabase) = db.useWriterConnection { conn ->
        HcKind.entries.filter { it.types.isNotEmpty() }.forEach {
            for (old in listOf("v1", "v2")) conn.execSQL("DROP TRIGGER IF EXISTS hc_precedence_${old}_${it.name.lowercase()}") // neznaly všechny hodinky
            conn.execSQL(trigger(it))
        }
    }
}
