package app.pulse4.android.reticulum

import app.pulse4.sync.RelayAddress
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Výsledek zkoušky propojovacího serveru, než se uloží. */
enum class RelayCheck {
    /** Spojení drží a server posílá rámce Reticula. */
    RETICULUM,

    /** Spojení drží, server zatím nic neposlal. Tichý uzel Reticula se tak chová běžně. */
    CONNECTED,

    /** Něco tam běží, ale není to Reticulum (jiný protokol, nebo spojení hned skončilo). */
    NOT_RETICULUM,

    /** Připojit se nejde. */
    UNREACHABLE,

    /** Jméno, které poslal někdo jiný, vede do domácí sítě: tam se telefon na jeho slovo nepřipojuje. */
    AT_HOME,
    ;

    val usable: Boolean get() = this == RETICULUM || this == CONNECTED
}

/**
 * Zkouška serveru, který si uživatel vybral. Samotné navázání TCP spojení by prošlo i u webového nebo SSH serveru;
 * tady se navíc pošle prázdný rámec HDLC (Reticulum ho zahodí) a chvíli se čeká, čím se server ozve. Nic o uživateli
 * se neposílá.
 */
class RelayProbe(private val connectTimeoutMs: Int = 5_000, private val listenMs: Int = 1_500) {
    /** Volat mimo hlavní vlákno. [fromSomeoneElse] = adresu nenapsal uživatel, přišla od kontaktu. */
    fun check(relay: RelayAddress, fromSomeoneElse: Boolean = false): RelayCheck = Socket().use { socket ->
        try {
            val target = InetSocketAddress(relay.host, relay.port)
            if (fromSomeoneElse && target.address?.let(::isAtHome) == true) return RelayCheck.AT_HOME
            socket.connect(target, connectTimeoutMs)
        } catch (_: IOException) {
            return RelayCheck.UNREACHABLE
        }
        try {
            socket.soTimeout = listenMs
            socket.getOutputStream().apply { write(EMPTY_FRAME); flush() }
            if (socket.getInputStream().read() == HDLC_FLAG) RelayCheck.RETICULUM else RelayCheck.NOT_RETICULUM
        } catch (_: SocketTimeoutException) {
            RelayCheck.CONNECTED
        } catch (_: IOException) {
            RelayCheck.NOT_RETICULUM
        }
    }

    /** Stejná pravidla jako pro napsanou adresu ([RelayAddress.onlyAtHome]), tady pro to, kam jméno opravdu vede. */
    private fun isAtHome(address: InetAddress): Boolean =
        address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
            RelayAddress.of(address.hostAddress.orEmpty().substringBefore('%'), 1)?.onlyAtHome != false

    private companion object {
        const val HDLC_FLAG = 0x7E
        val EMPTY_FRAME = byteArrayOf(HDLC_FLAG.toByte(), HDLC_FLAG.toByte())
    }
}
