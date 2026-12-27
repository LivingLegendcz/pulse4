package app.pulse4.android.diagnostics

import android.content.Context
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors

/**
 * Volitelný log aplikace do souboru pro diagnostiku. Zapisuje jen to, co už prošlo [PLog] (v release buildu
 * redigované). Zapnutý log zachytí i informační a ladicí zprávy, tedy průběh importů a doručování s časy; adresy
 * kontaktů v něm zůstávají jen jako prvních [ADDRESS_KEEP] znaků. Vypnuto je výchozí stav; zapíná ho uživatel
 * v Nastavení → Diagnostika.
 * Soubor se točí po [MAX_BYTES], drží se aktuální a jeden předchozí. Zapisuje se mimo volající vlákno.
 */
object DiagnosticsLog {
    private const val PREFS = "diagnostics"
    private const val KEY_ENABLED = "appLog"
    private const val MAX_BYTES = 512L * 1024
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "pulse4-diag-log").apply { isDaemon = true } }

    @Volatile private var file: File? = null

    @Volatile var enabled: Boolean = false
        private set

    /** Rychlá kontrola pro UI (čte SharedPreferences, volat mimo hlavní vlákno). */
    fun isEnabled(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun dir(ctx: Context): File = File(ctx.noBackupFilesDir, "diagnostics").apply { mkdirs() }

    fun files(ctx: Context): List<File> = listOf(File(dir(ctx), "app.log.1"), File(dir(ctx), "app.log")).filter { it.exists() }

    /** Volá se při startu aplikace (SharedPreferences, ne databáze: log musí fungovat i když DB ještě není připravená). */
    fun init(ctx: Context) {
        // Čtení disku mimo hlavní vlákno (StrictMode v debug buildu).
        writer.execute {
            file = File(dir(ctx), "app.log")
            enabled = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
            PLog.captureVerbose = enabled
        }
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (file == null) file = File(dir(ctx), "app.log")
        enabled = on
        PLog.captureVerbose = on
        if (on) append(PLog.Level.INFO, "Diagnostics", "Log aplikace zapnut")
    }

    fun append(level: PLog.Level, tag: String, message: String) {
        if (!enabled) return
        val f = file ?: return
        val line = "${Instant.now()} ${level.name.first()} $tag: ${redact(message).replace('\n', ' ')}\n"
        writer.execute {
            runCatchingCancellable {
                if (f.length() > MAX_BYTES) f.renameTo(File(f.parentFile, "app.log.1"))
                f.appendText(line)
            }
        }
    }

    fun clear(ctx: Context) {
        writer.execute { files(ctx).forEach { it.delete() } }
    }

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val BEARER = Regex("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]+")
    private val SECRET_KV = Regex(
        "(?i)\\b(access_token|refresh_token|id_token|token|password|passwd|pwd|secret|client_secret|code|cookie|authorization|session|sig|signature|apikey|api_key)" +
            "(\\s*[=:]\\s*)(\"?)[^\\s&,;\"]+",
    )
    private val LONG_OPAQUE = Regex("\\b[A-Za-z0-9_\\-+/]{40,}={0,2}")

    /** Adresa kontaktu nebo uzlu v síti (16 bajtů šestnáctkově) a jiné stejně dlouhé identifikátory. */
    private val HEX_ADDRESS = Regex("(?<![0-9A-Fa-f])[0-9A-Fa-f]{32}(?![0-9A-Fa-f])")
    private const val ADDRESS_KEEP = 6

    /** Best-effort scrubbing of e-mails, bearer tokens, secret key=value pairs, long opaque strings and peer addresses. */
    internal fun redact(message: String): String = message
        .replace(EMAIL, "<email>")
        .replace(BEARER) { "${it.groupValues[1]} <redacted>" }
        .replace(SECRET_KV) { "${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}<redacted>" }
        .replace(LONG_OPAQUE, "<redacted>")
        .replace(HEX_ADDRESS) { it.value.take(ADDRESS_KEEP) + "…" }
}
