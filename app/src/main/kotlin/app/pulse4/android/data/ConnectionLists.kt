package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Na jaké síti se smí server nebo schránka použít. */
@Serializable
enum class NetworkRestriction {
    ANY,
    WIFI_ONLY,
    CELLULAR_ONLY,
    ;

    fun allows(transport: CurrentTransport): Boolean = when (this) {
        ANY -> true
        WIFI_ONLY -> transport == CurrentTransport.WIFI_LIKE
        CELLULAR_ONLY -> transport == CurrentTransport.CELLULAR
    }
}

/** Čím je telefon právě připojený. `WIFI_LIKE` zahrnuje i Ethernet. */
enum class CurrentTransport { WIFI_LIKE, CELLULAR, NONE, UNKNOWN }

/** Položka seřazeného seznamu: pořadí v seznamu je pořadí, v jakém se zkouší. */
sealed interface PreferredEndpoint {
    /** Stálý klíč položky (bez jména a voleb). */
    val key: String
    val name: String?
    val network: NetworkRestriction
    val enabled: Boolean
}

/** Propojovací server (vstup do sítě Reticulum), který přidal uživatel. */
@Serializable
data class RelayServer(
    val host: String,
    val port: Int = DEFAULT_PORT,
    override val name: String? = null,
    override val network: NetworkRestriction = NetworkRestriction.ANY,
    override val enabled: Boolean = true,
) : PreferredEndpoint {
    override val key: String get() = "${host.lowercase()}:$port"

    companion object {
        const val DEFAULT_PORT = 4242
    }
}

/** Vlastní schránka (LXMF propagation uzel), ze které si telefon vyzvedává zprávy. */
@Serializable
data class Mailbox(
    val hash: String,
    override val name: String? = null,
    override val network: NetworkRestriction = NetworkRestriction.ANY,
    override val enabled: Boolean = true,
) : PreferredEndpoint {
    override val key: String get() = hash
}

/**
 * Výběr z uživatelem seřazeného seznamu; myšlenka podle seznamu schránek v aplikaci Columba, vlastní kód.
 * Vybírá se jen z položek, které uživatel sám přidal: když žádná nevyhovuje, výsledek je `null`, ne cizí server.
 */
object PreferredOrder {
    /** Zapnuté položky povolené na síti [transport], v pořadí uživatele. */
    fun <T : PreferredEndpoint> usable(items: List<T>, transport: CurrentTransport): List<T> =
        items.filter { it.enabled && it.network.allows(transport) }

    /**
     * První použitelná položka, která nedávno neselhala. Když nedávno selhaly všechny, ta, jejíž odklad skončí
     * nejdřív ([failedUntilMs]); opakované pokusy se tak střídají a nezůstanou u první.
     */
    fun <T : PreferredEndpoint> pick(items: List<T>, transport: CurrentTransport, failedUntilMs: (String) -> Long?): T? {
        val usable = usable(items, transport)
        return usable.firstOrNull { failedUntilMs(it.key) == null } ?: usable.minByOrNull { failedUntilMs(it.key) ?: 0L }
    }
}

/** Úpravy seznamů a jejich zápis do nastavení. */
object ConnectionLists {
    /** Víc položek už spolehlivost nezvyšuje, jen prodlužuje zkoušení. */
    const val MAX_ITEMS = 8

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val relaySerializer = ListSerializer(RelayServer.serializer())
    private val mailboxSerializer = ListSerializer(Mailbox.serializer())
    private val mailboxHash = Regex("[0-9a-f]{32}")

    fun isMailboxHash(hash: String): Boolean = mailboxHash.matches(hash)

    fun encodeRelays(items: List<RelayServer>): String = json.encodeToString(relaySerializer, items)
    fun decodeRelays(raw: String): List<RelayServer> =
        clean(runCatchingCancellable { json.decodeFromString(relaySerializer, raw) }.getOrDefault(emptyList()))

    fun encodeMailboxes(items: List<Mailbox>): String = json.encodeToString(mailboxSerializer, items)
    fun decodeMailboxes(raw: String): List<Mailbox> =
        clean(runCatchingCancellable { json.decodeFromString(mailboxSerializer, raw) }.getOrDefault(emptyList()))

    /**
     * Převod dřívějšího nastavení (jeden používaný server a seznam uložených). Používaný server zůstane první;
     * ostatní uložené se dosud samy nepoužívaly, proto se převedou vypnuté a zapne je až uživatel.
     */
    fun relaysFromLegacy(host: String, port: Int, saved: List<String>): List<RelayServer> {
        val active = host.trim().takeIf { it.isNotEmpty() }?.let { RelayServer(it, port.takeIf { p -> p in PORTS } ?: RelayServer.DEFAULT_PORT) }
        return clean(listOfNotNull(active) + saved.mapNotNull(::parseHostPort).map { it.copy(enabled = false) })
    }

    fun parseHostPort(text: String): RelayServer? {
        val clean = text.trim()
        val split = clean.lastIndexOf(':')
        val port = if (split < 0) null else clean.substring(split + 1).toIntOrNull()?.takeIf { it in PORTS }
        val host = if (port == null) clean else clean.substring(0, split)
        return host.takeIf { it.isNotBlank() }?.let { RelayServer(it, port ?: RelayServer.DEFAULT_PORT) }
    }

    /** Platné položky bez duplicit (platí první výskyt), nejvýš [MAX_ITEMS]. */
    fun <T : PreferredEndpoint> clean(items: List<T>): List<T> = items.filter(::isValid).distinctBy { it.key }.take(MAX_ITEMS)

    private fun isValid(item: PreferredEndpoint): Boolean = when (item) {
        is RelayServer -> item.host.isNotBlank() && item.host.none { it.isWhitespace() } && item.port in PORTS
        is Mailbox -> isMailboxHash(item.hash)
    }

    /** Přidá položku na začátek nebo konec. Už uložená se přesune, zapne a ponechá si jméno a volbu sítě. */
    fun <T : PreferredEndpoint> add(items: List<T>, item: T, first: Boolean, enable: (T) -> T): List<T> {
        val kept = items.firstOrNull { it.key == item.key }?.let(enable) ?: item
        val rest = items.filter { it.key != item.key }
        return clean(if (first) listOf(kept) + rest else rest.take(MAX_ITEMS - 1) + kept)
    }

    fun <T : PreferredEndpoint> move(items: List<T>, key: String, by: Int): List<T> {
        val from = items.indexOfFirst { it.key == key }
        if (from < 0) return items
        val to = (from + by).coerceIn(0, items.lastIndex)
        return items.toMutableList().apply { add(to, removeAt(from)) }
    }

    private val PORTS = 1..65535
}
