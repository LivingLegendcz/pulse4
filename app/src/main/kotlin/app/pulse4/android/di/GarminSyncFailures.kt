package app.pulse4.android.di

import app.pulse4.android.ble.BleException
import app.pulse4.domain.PLog
import app.pulse4.garmin.ble.GarminChannelBusyException
import app.pulse4.garmin.ble.GarminProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Převod selhání přímé synchronizace hodinek na text pro uživatele. Každý výsledek kromě skutečného zrušení má
 * skončit hlášením v kartě a v „posledním výsledku“; jinak karta zůstane stát na „Připojuji se…“ a uživatel se
 * nedozví, že má zapnout záznam provozu.
 */
internal object GarminSyncFailures {
    private const val TAG = "GarminSync"

    /** Hodinky drží připojený Garmin Connect; souběžné stahování přes Bluetooth nejde, nabídnout cesty, které jdou. */
    const val BUSY_WITH_CONNECT = "Hodinky teď drží Garmin Connect: přenos dat z hodinek přes Bluetooth smí mít jen jedna " +
        "aplikace naráz. Stejná data, jaká jdou do Garmin Connect, načtete přes „Načíst Garmin“ (Garmin účet) " +
        "nebo kabelem USB-C. Přímé Bluetooth funguje jen se samostatným párováním bez Garmin Connect."

    /**
     * @param what začátek věty, např. „Synchronizace“ nebo „USB synchronizace“.
     * @return hlášení pro uživatele, nebo `null`, když jde o zrušení volajícím (výjimku je pak třeba propagovat).
     */
    fun message(e: Exception, what: String): String? = when (e) {
        // Vypršení časového limitu je také CancellationException, ale nikdo ho nezrušil: hodinky neodpověděly.
        is TimeoutCancellationException -> "$what selhala: hodinky neodpověděly včas."
        is CancellationException -> null
        is GarminChannelBusyException -> BUSY_WITH_CONNECT
        is BleException -> "Spojení s hodinkami selhalo: ${e.message}"
        is GarminProtocolException -> "Chyba protokolu: ${e.message}"
        else -> {
            // Sem patří i chyby úložiště a Keystore (IOException, GeneralSecurityException), které dřív aplikaci shodily.
            PLog.w(TAG, e) { "garmin direct sync failed" }
            "$what selhala: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
