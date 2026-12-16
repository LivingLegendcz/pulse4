package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary

/**
 * Hlášení po výběru způsobu připojení. U volby „Vlastní vybraný uzel“ bez vybraného uzlu řekne rovnou, že se
 * zatím nic nepřenáší (revize H2-07: volba dřív potichu vypnula celou síť).
 */
internal fun connectionModeFeedback(title: String, mode: NetworkMode, gatewayHost: String): String =
    if (mode == NetworkMode.OWN_NODE && gatewayHost.isBlank()) {
        "Nastaven režim spojení: $title. Zatím není vybraný žádný uzel — vyberte nebo přidejte ho níže, " +
            "do té doby se nic neodesílá ani nepřijímá."
    } else {
        "Nastaven režim spojení: $title"
    }

/** Režim po výběru uloženého uzlu („Použít“): uzel se musí opravdu použít, ne zůstat v režimu bez internetu. */
internal fun modeAfterChoosingNode(current: NetworkMode): NetworkMode = when (current) {
    NetworkMode.LOCAL_ONLY, NetworkMode.MANUAL -> NetworkMode.AUTO
    NetworkMode.AUTO, NetworkMode.OWN_NODE -> current
}

/** Režim po odebrání posledního uzlu: jinak zbývá místní Wi-Fi, ale „jen vlastní uzel“ zůstává volbou uživatele. */
internal fun modeAfterRemovingLastNode(current: NetworkMode): NetworkMode =
    if (current == NetworkMode.OWN_NODE) current else NetworkMode.LOCAL_ONLY

/** Doplněk hlášení ruční synchronizace v režimu „Vlastní vybraný uzel“, když uzel není připojený. */
internal fun ownNodeOfflineHint(res: CircleSyncSummary): String =
    if (res.gatewayConfigured) {
        " (vybraný uzel není připojený — zkontrolujte jeho adresu a připojení k internetu)"
    } else {
        " (není vybraný žádný uzel — vyberte nebo přidejte ho v kartě Připojovací uzel)"
    }
