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

    /** Hodinky drží připojený Garmin Connect a druhé stahování odmítnou; nabídnout cesty, které vedle něj jdou. */
    const val BUSY_WITH_CONNECT = "Hodinky teď drží Garmin Connect a soubory vydají jen jedné aplikaci. Na kartě hodinek " +
        "zapněte „Spolu s Garmin Connect“: Pulse4 si pak uloží kopii dat, která si Garmin Connect bere. " +
        "Stejná data stáhnete i z účtu Garmin („Synchronizovat Garmin nyní“) nebo kabelem USB-C."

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
