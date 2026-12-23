package app.pulse4.android.reticulum

import app.pulse4.sync.RelayAddress
import java.io.IOException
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
    ;

    val usable: Boolean get() = this == RETICULUM || this == CONNECTED
}

/**
 * Zkouška serveru, který si uživatel vybral. Samotné navázání TCP spojení by prošlo i u webového nebo SSH serveru;
 * tady se navíc pošle prázdný rámec HDLC (Reticulum ho zahodí) a chvíli se čeká, čím se server ozve. Nic o uživateli
 * se neposílá.
 */
class RelayProbe(private val connectTimeoutMs: Int = 5_000, private val listenMs: Int = 1_500) {
    /** Volat mimo hlavní vlákno. */
    fun check(relay: RelayAddress): RelayCheck = Socket().use { socket ->
        try {
            socket.connect(InetSocketAddress(relay.host, relay.port), connectTimeoutMs)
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

    private companion object {
        const val HDLC_FLAG = 0x7E
        val EMPTY_FRAME = byteArrayOf(HDLC_FLAG.toByte(), HDLC_FLAG.toByte())
    }
}
