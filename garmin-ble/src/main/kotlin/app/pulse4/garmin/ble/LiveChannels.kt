package app.pulse4.garmin.ble

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Vlastní kanály živých služeb: přihlášení, příjem a zavření. Kanálů jiných aplikací se nedotýká. */
internal class LiveChannels(private val link: GattLink, private val clientId: Long, private val recorder: TrafficRecorder) {
    /** Otevřené kanály: číslo → služba. */
    val open = HashMap<Int, MlService>()

    /**
     * Přihlásí se ke službě; hodnoty, které mezitím přijdou z jiných kanálů, předá [onValue].
     * @return odmítnutí, nebo `null` (služba běží, nebo hodinky neodpověděly; rozliší [open]).
     */
    suspend fun register(service: MlService, onValue: (MlService, LeReader) -> Unit): MlMgmt.RegisterResponse? {
        send(MultiLink.encode(MlMgmt.RegisterRequest(clientId, service.code)))
        val answer = withTimeoutOrNull(REGISTER_MS) {
            var found: MlMgmt.RegisterResponse? = null
            while (found == null) found = receive(onValue)?.takeIf { it.clientId == clientId && it.service == service.code }
            found
        }
        val refused = answer != null && (!answer.ok || answer.isReliable)
        when {
            answer == null -> recorder.note("Živé hodnoty: ${service.name} bez odpovědi")
            refused -> recorder.note("Živé hodnoty: ${service.name} odmítnuto (${MlRegisterStatus.describe(answer.status)})")
            else -> {
                open[answer.handle] = service
                // Tep se začne posílat až po pokynu; ostatní služby posílají samy.
                if (service == MlService.REALTIME_HR) start(service)
            }
        }
        return answer.takeIf { refused }
    }

    /** Pokyn „začni posílat“ na kanál služby. */
    suspend fun start(service: MlService) {
        for ((handle, s) in open) if (s == service) send(byteArrayOf(handle.toByte(), START))
    }

    /** Přijme jeden paket: vrátí odpověď na registraci, jinak hodnotu předá [onValue]. Nečitelný paket se přeskočí. */
    suspend fun receive(onValue: (MlService, LeReader) -> Unit): MlMgmt.RegisterResponse? {
        val packet = link.incoming.receiveCatching().getOrNull() ?: throw GarminProtocolException(tr("Spojení s hodinkami bylo ukončeno", "The connection to the watch ended"))
        val handle = packet.firstOrNull()?.toInt()
        // Na stejném páru může mluvit i jiná aplikace: z jejích kanálů patří do záznamu jen hlavička.
        val own = handle == MultiLink.MGMT_HANDLE || handle in open
        recorder.rx(if (own || packet.size <= MlrHeader.HEADER_SIZE) packet else packet.copyOf(MlrHeader.HEADER_SIZE))
        return try {
            if (handle == MultiLink.MGMT_HANDLE) return MultiLink.decodeMgmt(packet) as? MlMgmt.RegisterResponse
            open[handle]?.let { onValue(it, LeReader(packet, start = 1)) }
            null
        } catch (e: GarminProtocolException) {
            recorder.note("Živé hodnoty: nečitelný paket (${e.message})")
            null
        }
    }

    /** Spojení může dál držet Garmin Connect, takže nezavřený kanál by hodinky posílaly dál. Zavřít i při zrušení. */
    suspend fun closeAll() = withContext(NonCancellable) {
        for ((handle, service) in open) {
            runCatchingCancellable { send(MultiLink.encode(MlMgmt.CloseHandleRequest(clientId, service.code, handle))) }
        }
        open.clear()
    }

    private suspend fun send(packet: ByteArray) {
        recorder.tx(packet)
        link.write(packet)
    }

    private companion object {
        const val REGISTER_MS = 3_000L
        const val START: Byte = 1
    }
}
