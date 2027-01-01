package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.Wire
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * Redacted trace of Withings login / silent-refresh attempts for the "Diagnostika Withings" card.
 *
 * Only structured, non-secret fields are accepted: flow name, step label, URL host + path (query and
 * fragment are always dropped, path segments that look like e-mails or tokens are masked), HTTP status,
 * whether the request ended on app.withings.com, and the result kind. Never pass cookies, passwords,
 * tokens, e-mails or free-form server text in here.
 */
class WithingsAuthDiagnostics(
    private val load: () -> String? = { null },
    private val persist: (String) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val maxEntries: Int = MAX_ENTRIES,
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
) {
    @Serializable
    data class Entry(
        val atMs: Long,
        val flow: String,
        val step: String,
        val path: String? = null,
        val status: Int? = null,
        val toApp: Boolean? = null,
        val result: String? = null,
    )

    private val entries = ArrayDeque<Entry>()
    private var loaded = false

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val raw = runCatchingCancellable { load() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val parsed = runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(Entry.serializer()), raw) }.getOrNull() ?: return
        parsed.takeLast(maxEntries).forEach { entries.addLast(it) }
    }

    /** Records one HTTP step of [flow]. [url] is reduced to host + path. */
    @Synchronized
    fun step(flow: Flow, step: String, url: String? = null, status: Int? = null, toApp: Boolean? = null) {
        add(Entry(nowMs(), flow.name, safeLabel(step), url?.let(::sanitizeUrl), status, toApp, null))
    }

    /** Records the final classification of [flow]. */
    @Synchronized
    fun result(flow: Flow, res: WithingsLoginResult) {
        add(Entry(nowMs(), flow.name, "result", result = resultKind(res)))
    }

    /** Records an informational marker without any payload (e.g. "start", "aborted", "exception:IOException"). */
    @Synchronized
    fun mark(flow: Flow, step: String) {
        add(Entry(nowMs(), flow.name, safeLabel(step)))
    }

    @Synchronized
    fun entries(): List<Entry> {
        ensureLoaded()
        return entries.toList()
    }

    @Synchronized
    fun clear() {
        loaded = true
        entries.clear()
        runCatchingCancellable { persist("[]") }
    }

    /** Human-readable export for the clipboard and settings card (local time, newest first). */
    fun export(statusLine: String? = null): String {
        val list = entries()
        val zone = runCatchingCancellable { zoneId() }.getOrElse { ZoneId.of("UTC") }
        val offset = zone.rules.getOffset(Instant.ofEpochMilli(nowMs()))
        val safeStatus = statusLine?.takeIf { it.isNotBlank() && !it.contains('@') }
        if (list.isEmpty()) {
            return buildString {
                appendLine(tr("Diagnostika Withings: zatím žádný záznam.", "Withings diagnostics: no record yet."))
                safeStatus?.let { appendLine(it) }
            }.trimEnd()
        }
        return buildString {
            appendLine(tr(
                "Diagnostika Withings (${app.pulse4.ui.CzechPlural.records(list.size)}, ${zone.id} $offset, nejnovější nahoře)",
                "Withings diagnostics (${app.pulse4.ui.CzechPlural.records(list.size)}, ${zone.id} $offset, newest first)",
            ))
            safeStatus?.let { appendLine(it) }
            for (e in list.asReversed()) {
                val ts = Instant.ofEpochMilli(e.atMs).atZone(zone).format(LOCAL_TS_FMT)
                append(ts)
                append(' ').append(e.flow).append(' ').append(e.step)
                e.path?.let { append(' ').append(it) }
                e.status?.let { append(" HTTP ").append(it) }
                e.toApp?.let { append(" app=").append(if (it) "ano" else "ne") }
                e.result?.let { append(" → ").append(it) }
                appendLine()
            }
        }.trimEnd()
    }

    private fun add(e: Entry) {
        ensureLoaded()
        entries.addLast(e)
        while (entries.size > maxEntries) entries.removeFirst()
        val encoded = runCatchingCancellable {
            Wire.json.encodeToString(ListSerializer(Entry.serializer()), entries.toList())
        }.getOrNull() ?: return
        runCatchingCancellable { persist(encoded) }
    }

    enum class Flow { MANUAL_PASSWORD, MFA_CODE, EMAIL_CODE, SILENT_SSO, BACKGROUND_PASSWORD, SESSION, REAUTH, SYNC, WATCH }

    companion object {
        const val MAX_ENTRIES = 60
        const val STORE_KEY = "withings.auth.diag"
        private val LOCAL_TS_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

        private val TOKENISH = Regex("^[A-Za-z0-9_\\-.%=]{24,}$")

        fun resultKind(res: WithingsLoginResult): String = when (res) {
            is WithingsLoginResult.Ok -> "Ok(profiles=${res.profiles.size})"
            is WithingsLoginResult.NeedsMfa -> "NeedsMfa"
            is WithingsLoginResult.Error -> "Error(${res.kind.name})"
        }

        /** Step labels come from code, but keep them short and free of anything e-mail-like anyway. */
        internal fun safeLabel(s: String): String =
            if (s.contains('@')) "<redacted>" else s.take(96).replace(Regex("[^A-Za-z0-9_:./=(),\\- ]"), "_")

        /** Host + path only; query and fragment dropped; e-mail-like or token-like segments masked. */
        internal fun sanitizeUrl(url: String): String {
            val uri = runCatchingCancellable { URI(url.trim()) }.getOrNull()
            val host = uri?.host.orEmpty()
            val rawPath = uri?.rawPath ?: url.substringBefore('?').substringBefore('#')
            val path = rawPath.split('/').joinToString("/") { seg ->
                when {
                    seg.contains('@') || seg.contains("%40", ignoreCase = true) -> "<redacted>"
                    TOKENISH.matches(seg) -> "<id>"
                    else -> seg
                }
            }
            return (host + path).ifBlank { "<url>" }
        }
    }
}
