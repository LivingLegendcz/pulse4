package app.pulse4.android.data

/** Ohlašuje se a hledá aplikace další telefony na místní Wi-Fi (mDNS/NSD)? */
val NetworkMode.usesLocalNetwork: Boolean
    get() = this == NetworkMode.AUTO || this == NetworkMode.LOCAL_ONLY

/** Připojuje se aplikace k nastavenému internetovému uzlu? */
val NetworkMode.usesGateway: Boolean
    get() = this == NetworkMode.AUTO || this == NetworkMode.OWN_NODE

/**
 * Převod režimu sítě na uloženou hodnotu nastavení `networkMode` a zpět.
 *
 * Volba „Vlastní vybraný uzel“ („připojení pouze k uzlu, který si vyberete“) se dřív ukládala jako `MANUAL` a
 * aplikace při ní ve skutečnosti vypnula celou síť (revize H2-07). Kdo ji má uloženou, vybral si připojení k
 * vlastnímu uzlu, proto se stará hodnota `MANUAL` čte jako [NetworkMode.OWN_NODE]. Režim s vypnutou sítí
 * ([NetworkMode.MANUAL]) se ukládá pod vlastní hodnotou [OFF_TOKEN].
 */
internal object NetworkModeStorage {
    const val OFF_TOKEN = "OFF"
    const val LEGACY_OWN_NODE_TOKEN = "MANUAL"

    fun parse(stored: String?): NetworkMode = when (stored) {
        NetworkMode.AUTO.name -> NetworkMode.AUTO
        NetworkMode.LOCAL_ONLY.name -> NetworkMode.LOCAL_ONLY
        NetworkMode.OWN_NODE.name, LEGACY_OWN_NODE_TOKEN -> NetworkMode.OWN_NODE
        OFF_TOKEN -> NetworkMode.MANUAL
        else -> NetworkMode.AUTO
    }

    fun token(mode: NetworkMode): String = if (mode == NetworkMode.MANUAL) OFF_TOKEN else mode.name
}
