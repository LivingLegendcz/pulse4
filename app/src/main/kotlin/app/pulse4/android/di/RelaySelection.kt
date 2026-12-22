package app.pulse4.android.di

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.data.usesGateway
import app.pulse4.android.ui.modeAfterChoosingNode
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.RelayAddress
import app.pulse4.ui.RelayReach
import app.pulse4.ui.RelayState

/**
 * Vybraný propojovací server a odpověď na otázku, kde si uživatel chce data posílat. Jediné místo, kudy párování,
 * Kruhy i Nastavení server ukládají. Volat mimo hlavní vlákno.
 *
 * @param applyConnection připojí síť podle nového nastavení (`ReticulumBridge.applyPropagationNode`)
 */
class RelaySelection(private val settings: Settings, private val applyConnection: () -> Unit) {
    fun state(waitingForParent: Boolean = false): RelayState {
        val mode = settings.networkMode
        return RelayState(
            reach = when {
                mode.usesGateway -> RelayReach.INTERNET
                mode == NetworkMode.LOCAL_ONLY -> RelayReach.WIFI_ONLY
                else -> RelayReach.OFF
            },
            current = if (mode.usesGateway) settings.gatewayHost.takeIf { it.isNotBlank() }?.let { RelayAddress.of(it, settings.gatewayPort) } else null,
            postponed = settings.getRaw(KEY_POSTPONED) == "true",
            waitingForParent = waitingForParent,
        )
    }

    /**
     * Uživatel server vybral a potvrdil: bude první v seznamu a dosavadní servery za ním zůstanou jako záložní.
     * [mailbox] je schránka z QR kódu serveru, zařadí se stejně; bez ní se seznam schránek nemění.
     */
    fun use(relay: RelayAddress, mailbox: String? = null, name: String? = null) {
        settings.addRelayServer(relay.host, relay.port, name?.takeIf { it.isNotBlank() && it != relay.host })
        mailbox?.let { settings.addMailbox(it) }
        settings.networkMode = modeAfterChoosingNode(settings.networkMode)
        decided()
    }

    /** „Jen na společné Wi-Fi“. Uložené servery zůstávají v seznamu, jen se nepoužívají. */
    fun wifiOnly() {
        settings.networkMode = NetworkMode.LOCAL_ONLY
        decided()
    }

    /** „Rozhodnu se později“: nic se nemění, jen se párování příště nezeptá znovu. */
    fun later() {
        settings.put(KEY_POSTPONED, "true")
        settings.rnsOnboardingCompleted = true
    }

    val reminded: Boolean get() = settings.getRaw(KEY_REMINDED) == "true"

    fun markReminded() = settings.put(KEY_REMINDED, "true")

    private fun decided() {
        settings.put(KEY_POSTPONED, "false")
        settings.rnsOnboardingCompleted = true
        runCatchingCancellable { applyConnection() }
    }

    companion object {
        /** Uživatel volbu serveru odložil. Platí pro tuto instalaci, do zálohy nepatří. */
        const val KEY_POSTPONED = "relay.postponed"

        /** Jednorázová karta „data čekají“ už byla vidět. Platí pro tuto instalaci, do zálohy nepatří. */
        const val KEY_REMINDED = "relay.reminded"
    }
}
