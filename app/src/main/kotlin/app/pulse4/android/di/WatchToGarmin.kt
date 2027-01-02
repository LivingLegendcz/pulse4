package app.pulse4.android.di

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.garmin.ble.FitFileTypes
import app.pulse4.garmin.ble.FitHeadKey
import app.pulse4.garmin.ble.WatchFileId
import app.pulse4.provider.ProviderError
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** Nahrání souboru do účtu Garmin Connect (neveřejné volání; na skutečném účtu neověřeno). */
fun interface GarminFileApi {
    fun uploadFit(fit: ByteArray, name: String)
}

/**
 * Posílá soubory, které Pulse4 samo stáhlo z hodinek, do účtu Garmin Connect, aby v něm data byla i bez aplikace
 * Garmin Connect. Vypnuté, dokud si to uživatel nezapne.
 *
 * Soubory jdou tak, jak je hodinky vytvořily, tedy se stejnou totožností ([WatchFileId]), pod jakou je zná i Garmin:
 * co už v účtu je, Garmin odmítne jako dvojí (409). Proto se ale nesmí poslat soubor, do kterého hodinky ještě
 * zapisují: jeho úplnou verzi by pak Garmin nevzal ani od Garmin Connect. Denní soubory proto čekají, viz [isClosed].
 */
class WatchToGarmin internal constructor(
    load: () -> String?,
    store: (String) -> Unit,
    private val api: GarminFileApi,
    /** Účet Garmin, do kterého jde teď zapisovat; `null` = není přihlášený nebo se o něm rozhoduje. */
    private val account: () -> String?,
    /** Uložená kopie souboru podle otisku obsahu. */
    private val file: (String) -> ByteArray?,
    /** Otisky a časy uložení všech kopií souborů z hodinek. */
    private val stored: () -> Map<String, Long>,
    /** Chybí aktivita z tohoto souboru v účtu a uživatel ji nesmazal? */
    private val activityMissing: (ByteArray) -> Boolean,
) {
    /** Soubor, který čeká na odeslání. [sinceMs] je, kdy ho Pulse4 v této podobě dostalo. */
    @Serializable
    data class Waiting(val hash: String, val type: Int, val serial: Long, val createdS: Long, val size: Int, val sinceMs: Long)

    /** Klíče [waiting] a [sent] jsou totožnosti souborů, [sent] k nim drží velikost; [newest] je poslední čas vytvoření podle druhu a hodinek. */
    @Serializable
    data class State(
        val on: Boolean = false,
        val account: String = "",
        val waiting: Map<String, Waiting> = emptyMap(),
        val sent: Map<String, Int> = emptyMap(),
        val newest: Map<String, Long> = emptyMap(),
        val lastReadMs: Long = 0,
        val lastSentMs: Long? = null,
        val refused: Int = 0,
        val error: String? = null,
        val triedMs: Long = 0,
    )

    private val saved = SavedState(State.serializer(), State(), load, store)
    private val runLock = Any()

    fun state(): State = saved.get()

    /** Zapnuto pro účet, který je přihlášený teď: po přihlášení k jinému se musí volba potvrdit znovu. */
    fun enabled(): Boolean = state().let { it.on && it.account == account() }

    /** Po zapnutí se zařadí i uložené soubory z posledních [WINDOW_DAYS] dní. `false` = chybí přihlášení ke Garmin Connect. */
    fun setEnabled(on: Boolean, nowMs: Long): Boolean {
        val now = account()
        if (on && now == null) return false
        if (!on) {
            saved.update { it.copy(on = false, waiting = emptyMap(), error = null) }
            return true
        }
        // Jiný účet nemá nic z toho, co dostal ten předchozí.
        saved.update { if (it.account == now) it.copy(on = true, error = null) else State(on = true, account = now.orEmpty(), lastReadMs = it.lastReadMs) }
        stored().entries.sortedBy { it.value }.forEach { (hash, savedMs) -> file(hash)?.let { add(it, hash, savedMs, nowMs) } }
        return true
    }

    /** Nový soubor z hodinek. Čeká i po dobu, kdy je účet odhlášený. */
    fun offer(bytes: ByteArray, nowMs: Long) {
        if (state().on) add(bytes, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, nowMs, nowMs)
    }

    private fun add(bytes: ByteArray, hash: String, sinceMs: Long, nowMs: Long) {
        val id = FitHeadKey.fileId(bytes)?.takeIf { it.type in TYPES && it.createdMs >= nowMs - WINDOW_MS } ?: return
        saved.update { s ->
            val known = maxOf(s.sent[id.toString()] ?: 0, s.waiting[id.toString()]?.size ?: 0)
            val newest = s.newest + (id.series() to maxOf(s.newest[id.series()] ?: 0, id.createdS))
            // Tentýž soubor, do kterého hodinky mezitím připsaly, nahradí kratší verzi.
            if (bytes.size <= known) s.copy(newest = newest)
            else s.copy(newest = newest, waiting = s.waiting + (id.toString() to Waiting(hash, id.type, id.serial, id.createdS, bytes.size, sinceMs)))
        }
    }

    /** Z hodinek se právě stáhlo všechno nové. */
    fun onWatchRead(nowMs: Long) {
        if (!state().on) return
        saved.update { it.copy(lastReadMs = nowMs) }
        kick(nowMs)
    }

    /** Odešle na pozadí, co je připravené. */
    fun kick(nowMs: Long = System.currentTimeMillis()) {
        if (state().let { it.on && it.waiting.isNotEmpty() }) CoroutineScope(Dispatchers.IO).launch { run(nowMs) }
    }

    /** Kopie, které se do odeslání nesmí smazat. */
    fun unsentFiles(): Set<String> = state().waiting.values.mapTo(HashSet()) { it.hash }

    /** Odešle soubory, které v účtu chybí. Výpadek nic neztratí, příští běh pokračuje. Vrací počet předaných souborů. */
    fun run(nowMs: Long): Int = synchronized(runLock) {
        val s = state()
        // Odmítnutí od Garminu se nezkouší při každé synchronizaci; výpadek sítě ano.
        val resting = s.error != null && s.error != ProviderError.NETWORK_CODE && nowMs - s.triedMs in 0 until REST_MS
        if (!enabled() || resting) return@synchronized 0
        saved.update { it.copy(waiting = it.waiting.filterValues { w -> nowMs - w.sinceMs < WINDOW_MS }, error = null) }
        val ready = state().let { now -> now.waiting.filterValues { isClosed(it, now, nowMs) } }.entries
            // Spánek až po tepu, dechu a HRV téže noci, ze kterých Garmin noc skládá.
            .sortedWith(compareBy({ it.value.type == SLEEP }, { it.value.createdS })).take(MAX_PER_RUN)
        var sent = 0
        var failed = 0
        for ((id, item) in ready) {
            try {
                if (send(id, item, nowMs)) sent++
            } catch (e: ProviderError) {
                PLog.w(TAG) { "Watch file for Garmin stays queued: ${e.errorCode} ${e.message}" }
                failed++
                // Jeden soubor, na kterém server spadne, nesmí zastavit ostatní. Všechno ostatní platí pro celý účet.
                if (e is ProviderError.Server && e.code >= SERVER_FAULT && failed < 2) continue
                saved.update { it.copy(error = code(e), triedMs = nowMs) }
                break
            }
        }
        if (sent > 0) PLog.i(TAG) { "Watch files sent to Garmin: $sent" }
        sent
    }

    private fun send(id: String, item: Waiting, nowMs: Long): Boolean {
        val bytes = runCatchingCancellable { file(item.hash) }.getOrNull()
        if (bytes == null || item.type == ACTIVITY && !activityMissing(bytes)) {
            done(id, item) { it }
            return false
        }
        try {
            api.uploadFit(bytes, "${item.hash.take(NAME_LENGTH)}.fit")
        } catch (e: ProviderError.Server) {
            if (e.code !in FILE_REFUSED) throw e
            PLog.i(TAG) { "Garmin did not take a watch file of type ${item.type}: HTTP ${e.code}" }
            done(id, item) { if (e.code == ALREADY_THERE) it else it.copy(refused = it.refused + 1) }
            return false
        }
        done(id, item) { it.copy(lastSentMs = nowMs) }
        return true
    }

    /** Novější verze téhož souboru, která přišla během odesílání, ve frontě zůstane. */
    private fun done(id: String, item: Waiting, change: (State) -> State) = saved.update { s ->
        val oldest = item.createdS - 2 * WINDOW_MS / MS_PER_S
        val kept = s.sent.filterKeys { (it.substringAfterLast('/').toLongOrNull() ?: 0) >= oldest }
        change(s.copy(waiting = if (s.waiting[id] == item) s.waiting - id else s.waiting, sent = kept + (id to item.size)))
    }

    companion object {
        private const val TAG = "WatchToGarmin"
        const val WINDOW_DAYS = 30
        private const val WINDOW_MS = WINDOW_DAYS * 86_400_000L
        private const val MS_PER_S = 1000L
        private const val REST_MS = 60 * 60_000L
        private const val MAX_PER_RUN = 60
        private const val NAME_LENGTH = 16
        private const val ACTIVITY = 4
        private const val SLEEP = 49

        /** Jen druhy, které jsou záznamem z hodinek: aktivity, průběh dne, spánek, HRV a výkonnostní metriky. Nastavení ani tréninky ne. */
        private val TYPES = setOf(ACTIVITY, SLEEP) + listOf(15, 28, 32, 44, 68).onEach { check(FitFileTypes.kindOfType(it) != FitFileTypes.Kind.CONFIG) }

        /** Po tak dlouhé době beze změny, i když se hodinky mezitím četly znovu, už do souboru nepřipíšou. */
        private const val SETTLED_MS = 30 * 60_000L

        /** Hodinky mimo dosah: déle se nečeká. */
        private const val LONGEST_WAIT_MS = 24 * 60 * 60_000L

        private const val ALREADY_THERE = 409
        private const val SERVER_FAULT = 500

        /** Týká se jen tohoto souboru, opakování by dopadlo stejně. */
        private val FILE_REFUSED = setOf(400, 406, ALREADY_THERE, 413, 415, 422)

        /** Stav, který uživatel vyřeší v účtu Garmin: hodinky v něm nejsou, nebo chybí souhlas s nahráváním. */
        const val NO_DEVICE = "NoDevice"
        const val NO_CONSENT = "NoConsent"
        private const val HTTP_NO_DEVICE = 419
        private val HTTP_NO_CONSENT = setOf(403, 412)

        private fun code(e: ProviderError): String = when {
            e is ProviderError.Timeout -> ProviderError.NETWORK_CODE // odpověď nedošla; dvojí soubor Garmin pozná
            e is ProviderError.Server && e.code == HTTP_NO_DEVICE -> NO_DEVICE
            e is ProviderError.Server && e.code in HTTP_NO_CONSENT -> NO_CONSENT
            else -> e.errorCode
        }

        private fun WatchFileId.series() = "$type/$serial"

        /**
         * Aktivita je hotová hned, jen se počká, až ji dočtené stahování uloží i mezi aktivity. Ostatní soubory, až hodinky
         * založí další, nebo když při pozdějším čtení zůstaly stejné.
         */
        private fun isClosed(w: Waiting, s: State, nowMs: Long): Boolean =
            if (w.type == ACTIVITY) s.lastReadMs >= w.sinceMs || nowMs - w.sinceMs >= SETTLED_MS
            else w.createdS < (s.newest["${w.type}/${w.serial}"] ?: 0) || s.lastReadMs - w.sinceMs >= SETTLED_MS || nowMs - w.sinceMs >= LONGEST_WAIT_MS

        fun of(sl: ServiceLocator, api: GarminFileApi = sl.garminExt) = WatchToGarmin(
            load = { sl.settings.watchToGarmin },
            store = { sl.settings.watchToGarmin = it },
            api = api,
            account = { if (sl.importService.canWriteToGarmin && !GarminAccountGuard.of(sl).pending) GarminAccountGuard.fingerprint(sl.garminExt.accountEmail()).orEmpty() else null },
            file = { hash -> sl.garminDirect.sealedFits().firstOrNull { it.name == "$hash.fit.enc" }?.let(sl.garminDirect::openFit) },
            stored = { sl.garminDirect.sealedFits().associate { it.name.removeSuffix(".fit.enc") to it.lastModified() } },
            activityMissing = sl.importService::missingInGarmin,
        )
    }
}
