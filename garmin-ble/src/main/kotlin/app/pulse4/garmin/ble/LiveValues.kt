package app.pulse4.garmin.ble

import app.pulse4.domain.MetricType
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.fit.DayTotal
import app.pulse4.fit.FitHealth
import app.pulse4.fit.StepSample
import app.pulse4.fit.TimedValue
import app.pulse4.fit.WatchDayLimits
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Hodnoty, které hodinky v tu chvíli ukazují. Prázdné pole = hodinky ho neposlaly nebo ho drží jiná aplikace. */
data class LiveSnapshot(
    val tMs: Long,
    val heartRate: List<TimedValue> = emptyList(),
    val steps: Long? = null,
    val bodyBattery: Int? = null,
    val respiration: Int? = null,
    /** Kalorie, patra a minuty intenzity (viz [LiveValueReader.TOTALS]). */
    val totals: Map<MetricType, Long> = emptyMap(),
    /** Služby, které hodinky nepustily (stav registrace). */
    val refused: Map<MlService, Int> = emptyMap(),
    /** Kam se podle hodinek přihlásit místo odmítnutého páru (viz [MlMgmt.RegisterResponse.tryOn]). */
    val tryOn: UUID? = null,
) {
    val isEmpty: Boolean get() = heartRate.isEmpty() && steps == null && bodyBattery == null && respiration == null && totals.isEmpty()

    /** Stejný tvar jako obsah souborů z hodinek, takže se ukládá a slučuje podle stejných pravidel. */
    fun toHealth() = FitHealth(
        info = null,
        heartRate = heartRate,
        stepSamples = listOfNotNull(steps?.let { StepSample(tMs, activityType = 0, cumulativeSteps = it) }),
        bodyBattery = listOfNotNull(bodyBattery?.let { TimedValue(tMs, it.toDouble()) }),
        respiration = listOfNotNull(respiration?.let { TimedValue(tMs, it.toDouble()) }),
        dayTotals = totals.map { (type, value) -> DayTotal(type, tMs, value.toDouble()) },
    )
}

/**
 * Přečte živé hodnoty vlastními kanály ML. Na rozdíl od souborů (GFDI) mají služby živých hodnot vlastní registraci,
 * takže je hodinky mohou dát i vedle Garmin Connect. pulse4 se přihlásí svým ID klienta, cizích kanálů se nedotýká
 * (žádné CLOSE_ALL) a své po přečtení zase zavře.
 */
class LiveValueReader(
    private val link: GattLink,
    private val clientId: Long,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val channels = HashMap<Int, MlService>()
    private var snapshot = LiveSnapshot(0L)

    suspend fun read(collectMs: Long = COLLECT_MS): LiveSnapshot {
        try {
            for (service in SERVICES) register(service)
            if (channels.isNotEmpty()) withTimeoutOrNull(collectMs) { while (!complete()) onPacket(next()) }
        } finally {
            // Spojení drží dál Garmin Connect, takže nezavřený kanál by hodinky posílaly dál. Zavřít i při zrušení.
            withContext(NonCancellable) {
                for ((handle, service) in channels) {
                    runCatchingCancellable { send(MultiLink.encode(MlMgmt.CloseHandleRequest(clientId, service.code, handle))) }
                }
            }
        }
        return snapshot.copy(tMs = clock())
    }

    private suspend fun register(service: MlService) {
        send(MultiLink.encode(MlMgmt.RegisterRequest(clientId, service.code)))
        val answer = withTimeoutOrNull(REGISTER_MS) {
            var found: MlMgmt.RegisterResponse? = null
            while (found == null) found = onPacket(next())?.takeIf { it.clientId == clientId && it.service == service.code }
            found
        }
        when {
            answer == null -> recorder.note("Živé hodnoty: ${service.name} bez odpovědi")
            !answer.ok || answer.isReliable -> {
                recorder.note("Živé hodnoty: ${service.name} odmítnuto (${MlRegisterStatus.describe(answer.status)})")
                snapshot = snapshot.copy(refused = snapshot.refused + (service to answer.status), tryOn = answer.tryOn ?: snapshot.tryOn)
            }
            else -> {
                channels[answer.handle] = service
                // Tep se začne posílat až po pokynu; ostatní služby posílají samy.
                if (service == MlService.REALTIME_HR) send(byteArrayOf(answer.handle.toByte(), START))
            }
        }
    }

    private suspend fun next(): ByteArray {
        val packet = link.incoming.receiveCatching().getOrNull() ?: throw GarminProtocolException(tr("Spojení s hodinkami bylo ukončeno", "The connection to the watch ended"))
        // Na stejném páru může mluvit i jiná aplikace: z jejích kanálů patří do záznamu jen hlavička.
        val own = packet.firstOrNull()?.toInt()?.let { it == MultiLink.MGMT_HANDLE || it in channels } == true
        recorder.rx(if (own || packet.size <= MlrHeader.HEADER_SIZE) packet else packet.copyOf(MlrHeader.HEADER_SIZE))
        return packet
    }

    private suspend fun send(packet: ByteArray) {
        recorder.tx(packet)
        link.write(packet)
    }

    private fun complete(): Boolean = channels.values.all { s ->
        when (s) {
            MlService.REALTIME_HR -> snapshot.heartRate.size >= HEART_RATE_SAMPLES
            MlService.REALTIME_STEPS -> snapshot.steps != null
            MlService.REALTIME_BODY_BATTERY -> snapshot.bodyBattery != null
            MlService.REALTIME_RESPIRATION -> snapshot.respiration != null
            else -> TOTALS[s] in snapshot.totals
        }
    }

    /** Vrátí odpověď na registraci, jinak si z paketu vezme hodnotu. Nečitelný paket se přeskočí. */
    private fun onPacket(packet: ByteArray): MlMgmt.RegisterResponse? = try {
        val handle = packet.firstOrNull()?.toInt()
        if (handle == MultiLink.MGMT_HANDLE) {
            MultiLink.decodeMgmt(packet) as? MlMgmt.RegisterResponse
        } else {
            channels[handle]?.let { onValue(it, LeReader(packet, start = 1)) }
            null
        }
    } catch (e: GarminProtocolException) {
        recorder.note("Živé hodnoty: nečitelný paket (${e.message})")
        null
    }

    private fun onValue(service: MlService, r: LeReader) {
        val value = parse(service, r) ?: return
        snapshot = when (service) {
            MlService.REALTIME_HR -> snapshot.copy(heartRate = snapshot.heartRate + TimedValue(clock(), value.toDouble()))
            MlService.REALTIME_STEPS -> snapshot.copy(steps = value)
            MlService.REALTIME_BODY_BATTERY -> snapshot.copy(bodyBattery = value.toInt())
            MlService.REALTIME_RESPIRATION -> snapshot.copy(respiration = value.toInt())
            MlService.REALTIME_CALORIES -> snapshot.copy(
                totals = snapshot.totals + listOfNotNull(MetricType.CALORIES to value, r.u32().takeIf { it <= value }?.let { MetricType.ACTIVE_CALORIES to it }),
            )
            else -> snapshot.copy(totals = snapshot.totals + (TOTALS.getValue(service) to value))
        }
    }

    companion object {
        /** Služby průběžných součtů a metrika, kterou nesou. */
        val TOTALS = mapOf(
            MlService.REALTIME_CALORIES to MetricType.CALORIES,
            MlService.REALTIME_FLOORS to MetricType.FLOORS,
            MlService.REALTIME_INTENSITY to MetricType.INTENSITY_MINUTES,
        )
        val SERVICES = listOf(MlService.REALTIME_HR, MlService.REALTIME_STEPS, MlService.REALTIME_BODY_BATTERY, MlService.REALTIME_RESPIRATION) + TOTALS.keys
        const val COLLECT_MS = 20_000L

        /** Hodnota z paketu živé služby (čtečka stojí za bajtem kanálu); `null` = hodinky hlásí „neznámo“. */
        internal fun parse(service: MlService, r: LeReader): Long? = when (service) {
            MlService.REALTIME_HR -> {
                r.u8() // druh záznamu
                r.u8().toLong().takeIf { it in HEART_RATE_RANGE }
            }
            MlService.REALTIME_STEPS -> r.u32().takeIf { it <= WatchDayLimits.STEPS }
            MlService.REALTIME_BODY_BATTERY -> r.u8().toLong().takeIf { it in BODY_BATTERY_RANGE }
            MlService.REALTIME_RESPIRATION -> r.u8().toLong().takeIf { it in RESPIRATION_RANGE }
            MlService.REALTIME_CALORIES -> r.u32().takeIf { it in 1..WatchDayLimits.CALORIES } // za ním aktivní kalorie
            MlService.REALTIME_FLOORS -> r.u16().toLong().takeIf { it <= WatchDayLimits.FLOORS } // za ním sešlá patra a cíl
            MlService.REALTIME_INTENSITY -> {
                r.bytes(INTENSITY_WEEK_AT) // nejspíš dnešní minuty, neověřeno
                r.u32().takeIf { it <= WatchDayLimits.WEEK_MINUTES }
            }
            else -> null
        }

        private const val REGISTER_MS = 3_000L
        private const val HEART_RATE_SAMPLES = 5
        private const val START: Byte = 1
        private const val INTENSITY_WEEK_AT = 6

        // Mimo tyto meze posílají hodinky „neznámo“ (např. 127 u Body Battery, záporný dech, tep 0).
        private val HEART_RATE_RANGE = 25L..250L
        private val BODY_BATTERY_RANGE = 0L..100L
        private val RESPIRATION_RANGE = 3L..60L
    }
}
