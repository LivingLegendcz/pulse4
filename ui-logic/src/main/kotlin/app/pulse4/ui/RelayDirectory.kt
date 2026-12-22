package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Server z veřejného adresáře. Jméno si psal provozovatel sám, je to jen popisek. */
data class ListedRelay(val name: String, val address: RelayAddress)

/**
 * Čtení veřejného adresáře propojovacích serverů (`directory.rns.recipes`). Adresář je cizí a píše do něj kdokoli:
 * odpověď je nabídka k výběru, ne nastavení. Projdou jen servery, ke kterým se telefon umí připojit (TCP z internetu,
 * bez hesla sítě) a které adresář nehlásí jako nedostupné.
 */
object RelayDirectory {
    private const val MAX_NAME_CHARS = 60
    private const val ONLINE = "online"
    private val HOST_KEYS = listOf("host", "address", "target_host", "remote")
    private val PORT_KEYS = listOf("port", "target_port")
    private val PRIVATE_NETWORK_KEYS = listOf("network_name", "networkname", "passphrase", "pass_phrase", "ifac_netname", "ifac_netkey")
    private val UNREACHABLE_SUFFIXES = listOf(".i2p", ".onion")
    private val INVISIBLE = Regex("[\\p{C}\\p{Zl}\\p{Zp}]")

    /** Servery z odpovědi v pořadí adresáře, každá adresa jednou; `null`, když odpověď není seznam z adresáře. */
    fun parse(body: String): List<ListedRelay>? {
        val root = runCatchingCancellable { Wire.json.parseToJsonElement(body) }.getOrNull()
        val rows = root as? JsonArray ?: (root as? JsonObject)?.get("data") as? JsonArray
        return rows?.mapNotNull { (it as? JsonObject)?.let(::relay) }?.distinctBy { it.address }
    }

    private fun relay(row: JsonObject): ListedRelay? {
        val config = config(row["config"])
        fun field(keys: List<String>): String? = keys.firstNotNullOfOrNull { text(row[it]) ?: config[it.lowercase()] }

        val type = field(listOf("type", "typeName")).orEmpty().lowercase()
        val usable = ("tcp" in type || "backbone" in type) &&
            field(listOf("status"))?.equals(ONLINE, ignoreCase = true) != false &&
            field(listOf("enabled"))?.lowercase() !in setOf("false", "no", "0") &&
            field(PRIVATE_NETWORK_KEYS) == null
        if (!usable) return null
        val port = field(PORT_KEYS)?.toIntOrNull() ?: return null
        val address = field(HOST_KEYS)?.let { RelayAddress.of(it, port) }?.takeIf(::reachable) ?: return null
        val name = field(listOf("name")).orEmpty().replace(INVISIBLE, " ").trim().take(MAX_NAME_CHARS)
        return ListedRelay(name.ifEmpty { address.host }, address)
    }

    /** IPv6 (včetně sítě Yggdrasil) velká část mobilních sítí nemá; I2P a Tor aplikace neumí. */
    private fun reachable(address: RelayAddress): Boolean =
        !address.onlyAtHome && ':' !in address.host && UNREACHABLE_SUFFIXES.none(address.host::endsWith)

    /** Nastavení rozhraní, které adresář přikládá: objekt, nebo úryvek konfigurace Reticula (`klíč = hodnota`). */
    private fun config(element: JsonElement?): Map<String, String> = when (element) {
        is JsonObject -> element.entries.mapNotNull { (key, value) -> text(value)?.let { key.lowercase() to it } }.toMap()
        is JsonPrimitive -> element.contentOrNull.orEmpty().lines().mapNotNull { line ->
            val (key, value) = line.substringBefore('#').split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            value.trim().takeIf { it.isNotEmpty() }?.let { key.trim().lowercase() to it }
        }.toMap()
        else -> emptyMap()
    }

    private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}
