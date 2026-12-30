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
        private val IPV4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
        private val HOME_IPV4 = listOf("0.", "10.", "127.", "169.254.", "192.168.") + (16..31).map { "172.$it." } + (64..127).map { "100.$it." }

        /** Zkrácená číselná adresa (`127.1`, `0x7f.1`): systém by ji doplnil na jinou, než jakou člověk čte. */
        private val SHORT_NUMERIC = Regex("(.*\\.)?(0x[0-9a-f]*|[0-9]+)")
        private val HOME_IPV6 = listOf("fc", "fd", "fe80")

        /** Značka „v textu port není“; dvojtečka v portu být nemůže, prázdný port („server:“) je chyba. */
        private const val NO_PORT = ":"
        private val HOME_SUFFIXES = listOf(".local", ".localhost", ".lan", ".home.arpa", ".internal", "fritz.box")

        /** Adresa ze zvlášť zadaného jména a portu; `null`, když tak server jmenovat nejde (mezery, `https://`, cesta). */
        fun of(host: String, port: Int): RelayAddress? {
            val clean = host.trim().removeSurrounding("[", "]").trimEnd('.').lowercase()
            val valid = clean.length <= MAX_HOST_CHARS && (IPV4.matches(clean) || IPV6.matches(clean) || (NAME.matches(clean) && !SHORT_NUMERIC.matches(clean)))
            return if (valid && port in 1..MAX_PORT) RelayAddress(clean, port) else null
        }

        /** Adresa z jednoho textu `server:port`; bez portu platí [DEFAULT_PORT]. */
        fun parse(text: String): RelayAddress? {
            val raw = text.trim().takeIf { it.isNotEmpty() && it.length <= MAX_TEXT_CHARS }
            // Holá IPv6 bez závorek port mít nemůže: poslední dvojtečka by se nedala odlišit od adresy.
            val bareIpv6 = raw != null && !raw.startsWith("[") && raw.count { it == ':' } > 1
            val portText = raw?.substringAfterLast(']')?.substringAfter(':', NO_PORT)
            return when {
                raw == null -> null
                bareIpv6 || portText == NO_PORT -> of(raw, DEFAULT_PORT)
                portText.isNullOrEmpty() || portText.any { it !in '0'..'9' } -> null
                else -> portText.toIntOrNull()?.let { of(raw.dropLast(portText.length + 1), it) }
            }
        }

        private fun isPrivateIpv4(host: String): Boolean = HOME_IPV4.any(host::startsWith) && IPV4.matches(host)

        private fun isPrivateIpv6(host: String): Boolean = ':' in host && (host == "::1" || host == "::" || HOME_IPV6.any(host::startsWith) || isPrivateIpv4(host.substringAfterLast(':')))
    }
}
