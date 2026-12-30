package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Hodinky údery srdce nedávají. [tryOn] = pár, na kterém to podle nich zkusit znovu (viz [MlMgmt.RegisterResponse.tryOn]). */
class WatchBeatsUnavailableException(message: String, val tryOn: UUID? = null) : RuntimeException(message)

/**
 * Čte časy mezi údery srdce z vlastní živé služby hodinek ([MlService.REALTIME_HRV]): jeden paket, jeden interval v ms.
 * Vysílání tepu na hodinkách k tomu zapnuté být nemusí. Tep se čte zároveň, protože jeho kanál drží zapnutý snímač.
 */
class WatchBeatReader(link: GattLink, clientId: Long, private val recorder: TrafficRecorder = TrafficRecorder.None) {
    private val channels = LiveChannels(link, clientId, recorder)
    private var bpm: Int? = null
    private var beats = 0

    /**
     * Předává údery, dokud ho volající nezruší nebo se spojení nepřeruší. [onReady] = hodinky službu povolily.
     * Bez jediného úderu do [firstBeatMs] skončí [WatchBeatsUnavailableException].
     */
    suspend fun read(firstBeatMs: Long = FIRST_BEAT_MS, onReady: () -> Unit = {}, onBeat: (rrMs: Double, bpm: Int?) -> Unit): Nothing {
        fun onValue(service: MlService, r: LeReader) {
            val value = LiveValueReader.parse(service, r) ?: return
            if (service == MlService.REALTIME_HR) {
                bpm = value.toInt()
            } else {
                beats++
                onBeat(value.toDouble(), bpm)
            }
        }
        try {
            val refusal = channels.register(MlService.REALTIME_HRV, ::onValue)
            if (channels.open.isEmpty()) {
                val why = refusal?.let { MlRegisterStatus.describe(it.status) } ?: tr("bez odpovědi", "no answer")
                throw WatchBeatsUnavailableException(tr("Hodinky přímé čtení úderů nepovolily ($why).", "The watch did not allow reading beats directly ($why)."), refusal?.tryOn)
            }
            channels.register(MlService.REALTIME_HR, ::onValue)
            onReady()
            suspend fun firstBeat(waitMs: Long) = withTimeoutOrNull(waitMs) { while (beats == 0) channels.receive(::onValue) } != null
            if (!firstBeat(START_AFTER_MS)) {
                // Tep také čeká na pokyn; že ho potřebuje i tahle služba, ověřené není, proto až na druhý pokus.
                recorder.note("Údery srdce: zatím nic, zkouším pokyn k zahájení")
                channels.start(MlService.REALTIME_HRV)
                if (!firstBeat(firstBeatMs - START_AFTER_MS)) {
                    throw WatchBeatsUnavailableException(tr("Hodinky přímé čtení povolily, ale žádný úder neposlaly.", "The watch allowed direct reading but sent no beats."))
                }
            }
            while (true) channels.receive(::onValue)
        } finally {
            recorder.note("Údery srdce: přijato $beats")
            channels.closeAll()
        }
    }

    private companion object {
        const val FIRST_BEAT_MS = 30_000L
        const val START_AFTER_MS = 5_000L
    }
}
