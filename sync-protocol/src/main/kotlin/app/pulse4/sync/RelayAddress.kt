package app.pulse4.sync

/**
 * Adresa propojovacího serveru (uzel Reticulum dostupný přes TCP), jak ji uživatel vybral, zadal nebo naskenoval.
 * Vzniká jen přes [of] a [parse], takže [host] a [port] jsou vždy platné; jméno serveru se porovnává bez ohledu na
 * velikost písmen, proto je uložené malými.
 */
class RelayAddress private constructor(val host: String, val port: Int) {
    /** Tvar pro nastavení a párovací kód: `server.example:4242`, IPv6 v hranatých závorkách. */
    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    override fun equals(other: Any?): Boolean = other is RelayAddress && other.host == host && other.port == port

    override fun hashCode(): Int = 31 * host.hashCode() + port

    /**
     * Adresa vlastní domácí sítě nebo samotného telefonu (`192.168.…`, `localhost`, `….local`). Telefon mimo tu síť se
     * na ni nepřipojí, na posílání na dálku tedy nestačí.
     */
    val onlyAtHome: Boolean
        get() = host == "localhost" || HOME_SUFFIXES.any(host::endsWith) || isPrivateIpv4(host) || isPrivateIpv6(host)

    companion object {
        const val DEFAULT_PORT = 4242
        private const val MAX_PORT = 65_535
        private const val MAX_HOST_CHARS = 253
        private const val MAX_TEXT_CHARS = MAX_HOST_CHARS + "[]:65535".length
        private val NAME = Regex("[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)*")
        private val IPV6 = Regex("[0-9a-f:]*:[0-9a-f:]*(\\.[0-9.]+)?")
        private val HOME_SUFFIXES = listOf(".local", ".localhost", ".lan", ".home.arpa", ".internal")

        /** Adresa ze zvlášť zadaného jména a portu; `null`, když tak server jmenovat nejde (mezery, `https://`, cesta). */
        fun of(host: String, port: Int): RelayAddress? {
            val clean = host.trim().removeSurrounding("[", "]").trimEnd('.').lowercase()
            val valid = clean.length <= MAX_HOST_CHARS && (NAME.matches(clean) || IPV6.matches(clean))
            return if (valid && port in 1..MAX_PORT) RelayAddress(clean, port) else null
        }

        /** Adresa z jednoho textu `server:port`; bez portu platí [DEFAULT_PORT]. */
        fun parse(text: String): RelayAddress? {
            val raw = text.trim()
            if (raw.isEmpty() || raw.length > MAX_TEXT_CHARS) return null
            // Holá IPv6 bez závorek port mít nemůže: poslední dvojtečka by se nedala odlišit od adresy.
            if (raw.count { it == ':' } > 1 && !raw.startsWith("[")) return of(raw, DEFAULT_PORT)
            val portText = raw.substringAfterLast(']').substringAfter(':', missingDelimiterValue = "")
            val host = if (raw.startsWith("[")) raw.substringBeforeLast(']') + "]" else raw.substringBefore(':')
            return when {
                ':' !in raw.substringAfterLast(']') -> of(host, DEFAULT_PORT)
                portText.isNotEmpty() && portText.all { it in '0'..'9' } -> portText.toIntOrNull()?.let { of(host, it) }
                else -> null
            }
        }

        private fun isPrivateIpv4(host: String): Boolean {
            val parts = host.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4) return false
            val (a, b) = parts
            return a == 10 || a == 127 || a == 0 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
        }

        private fun isPrivateIpv6(host: String): Boolean =
            ':' in host && (host == "::1" || host == "::" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80"))
    }
}
