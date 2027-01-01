package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary
import app.pulse4.domain.tr

/**
 * Hlášení po výběru způsobu připojení. U volby „Jen přes můj server“ bez vybraného uzlu řekne rovnou, že se
 * zatím nic nepřenáší (revize H2-07: volba dřív potichu vypnula celou síť).
 */
internal fun connectionModeFeedback(title: String, mode: NetworkMode, gatewayHost: String): String =
    if (mode == NetworkMode.OWN_NODE && gatewayHost.isBlank()) {
        tr(
            "Způsob připojení: $title. Zatím není vybraný žádný server — vyberte nebo přidejte ho níže, ",
            "Connection method: ${title}. No server is selected yet — choose or add one below, ",
        ) +
            tr("do té doby se nic neodesílá ani nepřijímá.", "until then nothing is sent or received.")
    } else {
        tr("Způsob připojení: $title", "Connection method: $title")
    }

/** Režim po výběru uloženého uzlu („Použít“): uzel se musí opravdu použít, ne zůstat v režimu bez internetu. */
internal fun modeAfterChoosingNode(current: NetworkMode): NetworkMode = when (current) {
    NetworkMode.LOCAL_ONLY, NetworkMode.MANUAL -> NetworkMode.AUTO
    NetworkMode.AUTO, NetworkMode.OWN_NODE -> current
}

/** Režim po odebrání posledního uzlu: jinak zbývá místní Wi-Fi, ale „jen vlastní uzel“ zůstává volbou uživatele. */
internal fun modeAfterRemovingLastNode(current: NetworkMode): NetworkMode =
    if (current == NetworkMode.OWN_NODE) current else NetworkMode.LOCAL_ONLY

/** Doplněk hlášení ruční synchronizace v režimu „Jen přes můj server“, když uzel není připojený. */
internal fun ownNodeOfflineHint(res: CircleSyncSummary): String =
    if (res.gatewayConfigured) {
        tr(
            " (vybraný server není připojený — zkontrolujte jeho adresu a připojení k internetu)",
            " (the selected server is not connected — check its address and your internet connection)",
        )
    } else {
        tr(" (není vybraný žádný server — vyberte nebo přidejte ho v kartě Propojovací server)", " (no server is selected — choose or add one in the Relay server card)")
    }
