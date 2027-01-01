package app.pulse4.android.di

import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.TimeRules
import app.pulse4.domain.Weighings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.ProviderError
import app.pulse4.training.BodyWeighIn
import app.pulse4.training.WeightFit
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Vážení uložené v účtu Garmin. [manual] = někdo ho zapsal ručně, takže čas nemusí odpovídat skutečnému vážení. */
data class GarminWeighIn(val atMs: Long?, val localDate: String?, val kg: Double, val manual: Boolean) {
    companion object {
        private const val GRAMS = 1000.0

        /** Odpověď `/weight-service/weight/range`: všechna vážení každého dne, ne jen poslední. */
        fun parse(body: String): List<GarminWeighIn> {
            if (body.isBlank()) return emptyList()
            val days = (Json.parseToJsonElement(body) as? JsonObject)?.get("dailyWeightSummaries") as? JsonArray
            return days.orEmpty().filterIsInstance<JsonObject>().flatMap { day ->
                val all = (day["allWeightMetrics"] as? JsonArray).orEmpty()
                all.ifEmpty { listOfNotNull(day["latestWeight"]) }.mapNotNull { one(it, day) }
            }
        }

        private fun one(item: JsonElement, day: JsonObject): GarminWeighIn? {
            val o = item as? JsonObject ?: return null
            val time = o["timestampGMT"] as? JsonPrimitive
            return GarminWeighIn(
                // Přihlášený účet vrací milisekundy, osobní API text.
                atMs = time?.longOrNull ?: time?.contentOrNull?.let { runCatchingCancellable { Instant.parse(it).toEpochMilli() }.getOrNull() },
                localDate = ((o["calendarDate"] ?: day["summaryDate"]) as? JsonPrimitive)?.contentOrNull,
                kg = ((o["weight"] as? JsonPrimitive)?.doubleOrNull ?: return null) / GRAMS,
                manual = (o["sourceType"] as? JsonPrimitive)?.contentOrNull == "MANUAL",
            )
        }
    }
}

/** Váha v účtu Garmin Connect (neveřejná volání, tvar podle python-garminconnect; na skutečném účtu neověřeno). */
interface GarminWeightApi {
    fun weighIns(from: String, to: String): List<GarminWeighIn>

    /** Nahraje soubor [WeightFit]; Garmin ho zpracuje až po odpovědi. */
    fun uploadWeighIns(fit: ByteArray)

    /** Zapíše samotnou váhu, jako když ji uživatel zadá v Garmin Connect ručně. */
    fun addWeight(kg: Double, atMs: Long, zoneId: String)
}

/**
 * Posílá vážení z Withings do účtu Garmin Connect. Vypnuté, dokud si to uživatel nezapne.
 *
 * Nic se nezdvojí: před každým zápisem se účet přečte a vážení, které tam už je (i zadané ručně), se vynechá; odeslané
 * vážení se podruhé neposílá, ani když ho uživatel v Garminu smaže. Kopie, která se z Garminu stáhne zpátky, splyne
 * v Pulse4 s původním vážením ([app.pulse4.domain.DuplicateLinker]).
 */
class WeightToGarmin internal constructor(
    private val load: () -> String?,
    private val store: (String) -> Unit,
    private val api: GarminWeightApi,
    /** Účet Garmin a profil Withings, které k sobě teď patří; `null` = některý není připojený nebo se o něm rozhoduje. */
    private val accounts: () -> String?,
    /** Vlastní vážení z Withings za posledních [WINDOW_DAYS] dní: bez cizích, vyřazených a nerozhodnutých. */
    private val weighings: () -> List<BodyWeighIn>,
) {
    /** [done] a [waiting] jsou klíče vážení; hodnota je čas posledního zápisu o nich. */
    @Serializable
    data class State(
        val on: Boolean = false,
        val accounts: String = "",
        val sinceMs: Long = 0,
        val done: Map<String, Long> = emptyMap(),
        val waiting: Map<String, Long> = emptyMap(),
        val lastSentMs: Long? = null,
        val error: String? = null,
        val triedMs: Long = 0,
    )

    private val stateLock = Any()
    private val runLock = Any()

    fun state(): State = load()?.takeIf { it.isNotBlank() }
        ?.let { runCatchingCancellable { JSON.decodeFromString(State.serializer(), it) }.getOrNull() } ?: State()

    /** Zapnuto pro účty, které jsou připojené teď: po přihlášení k jinému účtu se musí volba potvrdit znovu. */
    fun enabled(): Boolean = state().let { it.on && it.accounts == accounts() }

    /** `false` = není co propojit, některý účet chybí. */
    fun setEnabled(on: Boolean, nowMs: Long): Boolean {
        val now = accounts()
        if (on && now == null) return false
        update {
            when {
                !on -> it.copy(on = false, error = null)
                // Jiný účet nemá nic z toho, co dostal ten předchozí.
                it.accounts != now -> State(on = true, accounts = now.orEmpty(), sinceMs = nowMs - WINDOW_DAYS * DAY_MS)
                else -> it.copy(on = true, sinceMs = nowMs - WINDOW_DAYS * DAY_MS, error = null)
            }
        }
        return true
    }

    /** Odešle, co v Garminu chybí. Výpadek nic neztratí, příští běh pokračuje. Vrací počet nově odeslaných vážení. */
    fun run(nowMs: Long): Int = synchronized(runLock) {
        val s = state()
        // Odmítnutí od Garminu se nezkouší při každé synchronizaci; výpadek sítě ano.
        val resting = s.error != null && s.error != ProviderError.NETWORK_CODE && nowMs - s.triedMs in 0 until REST_MS
        if (!enabled() || resting) return@synchronized 0
        runCatchingCancellable { send(nowMs) }
            .onSuccess { update { it.copy(error = null) } }
            .onFailure { e ->
                PLog.w(TAG) { "Weight for Garmin stays queued: ${e.javaClass.simpleName}" }
                update { it.copy(error = (e as? ProviderError)?.errorCode ?: ProviderError.Server(0).errorCode, triedMs = nowMs) }
            }
            .getOrDefault(0)
    }

    private fun send(nowMs: Long): Int {
        val before = state()
        val own = weighings().filter { it.atMs >= before.sinceMs }
        val fresh = own.filter { it.key !in before.done && it.key !in before.waiting }
        val uploaded = before.waiting.filterValues { nowMs - it >= CHECK_AFTER_MS }.keys
        val check = own.filter { it.key in uploaded }
        // Vážení, které mezitím uživatel vyřadil nebo je staré, už není co ověřovat.
        finish(uploaded - check.mapTo(HashSet()) { it.key }, nowMs)
        if (fresh.isEmpty() && check.isEmpty()) return 0

        val there = readAccount(fresh + check)
        fun missing(list: List<BodyWeighIn>) = list.partition { w -> there.any { it.isSame(w) } }
            .let { (present, absent) -> finish(present.mapTo(HashSet()) { it.key }, nowMs); absent }
        // Soubor Garmin převzal, ale vážení z něj neudělal: aspoň samotná váha.
        missing(check).forEach { addPlain(it, nowMs) }
        val toSend = missing(fresh)
        if (toSend.isEmpty()) return 0
        try {
            api.uploadWeighIns(WeightFit.file(toSend))
            await(toSend, nowMs)
        } catch (_: ProviderError.Timeout) {
            await(toSend, nowMs) // odpověď nedošla, soubor možná ano: rozhodne příští čtení účtu
        } catch (e: ProviderError.Server) {
            if (e.code !in FILE_REFUSED) throw e
            PLog.w(TAG) { "Garmin refused the weight file: HTTP ${e.code}" }
            toSend.forEach { addPlain(it, nowMs) }
        }
        PLog.i(TAG) { "Weighings sent to Garmin: ${toSend.size}" }
        return toSend.size
    }

    private fun readAccount(of: List<BodyWeighIn>): List<GarminWeighIn> {
        val days = of.map { LocalDate.parse(it.localDate) }
        val last = days.max().plusDays(1)
        return generateSequence(days.min().minusDays(1)) { it.plusDays(RANGE_DAYS) }.takeWhile { it <= last }
            .flatMap { from -> api.weighIns(from.toString(), minOf(from.plusDays(RANGE_DAYS - 1), last).toString()) }.toList()
    }

    private fun addPlain(w: BodyWeighIn, nowMs: Long) {
        try {
            api.addWeight(w.kg, w.atMs, w.zoneId)
            finish(setOf(w.key), nowMs, sent = true)
        } catch (_: ProviderError.Timeout) {
            await(listOf(w), nowMs)
        } catch (e: ProviderError.Server) {
            if (e.code !in REFUSED) throw e
            PLog.w(TAG) { "Garmin refused a weight: HTTP ${e.code}" }
            finish(setOf(w.key), nowMs) // opakování by dopadlo stejně
        }
    }

    private fun GarminWeighIn.isSame(w: BodyWeighIn): Boolean =
        (atMs != null && abs(atMs - w.atMs) <= SAME_TIME_MS && abs(kg - w.kg) <= SAME_KG) ||
            (manual && localDate == w.localDate && abs(kg - w.kg) <= SAME_KG)

    private fun await(list: List<BodyWeighIn>, nowMs: Long) =
        update { s -> s.copy(waiting = s.waiting + list.associate { it.key to nowMs }, lastSentMs = nowMs) }

    private fun finish(keys: Set<String>, nowMs: Long, sent: Boolean = false) {
        if (keys.isEmpty()) return
        update { s ->
            val kept = s.done.filterValues { it > nowMs - 2 * WINDOW_DAYS * DAY_MS }
            s.copy(done = kept + keys.associateWith { nowMs }, waiting = s.waiting - keys, lastSentMs = if (sent) nowMs else s.lastSentMs)
        }
    }

    /** Vypnutí během odesílání platí: běh mění jen seznamy, ne volbu. */
    private fun update(change: (State) -> State) = synchronized(stateLock) {
        val old = state()
        val new = change(old)
        if (new != old) store(JSON.encodeToString(State.serializer(), new))
    }

    companion object {
        private const val TAG = "WeightToGarmin"
        const val WINDOW_DAYS = 30
        private const val DAY_MS = 86_400_000L
        private const val RANGE_DAYS = 27L

        /** Garmin nahraný soubor zpracuje během chvíle; po této době už v účtu být má. */
        private const val CHECK_AFTER_MS = 30 * 60_000L
        private const val SAME_TIME_MS = 120_000L

        /** Ručně se váha zapisuje na jedno desetinné místo. */
        private const val SAME_KG = 0.101
        private const val REST_MS = 60 * 60_000L

        /** Soubor Garmin nevzal (třeba chybí souhlas s nahráváním), samotnou váhu ještě vzít může. */
        private val FILE_REFUSED = setOf(400, 403, 404, 405, 406, 409, 410, 412, 413, 415, 422)

        /** Neplatná hodnota nebo vážení, které tam už je: opakováním se nic nezmění. */
        private val REFUSED = setOf(400, 409, 422)
        private val JSON = Json { ignoreUnknownKeys = true }
        private val TYPES = listOf(MetricType.WEIGHT, MetricType.BODY_FAT, MetricType.BODY_WATER, MetricType.MUSCLE_MASS, MetricType.BONE_MASS)

        fun of(sl: ServiceLocator) = WeightToGarmin(
            load = { sl.settings.weightToGarmin },
            store = { sl.settings.weightToGarmin = it },
            api = sl.garminExt,
            accounts = {
                val profile = withingsProfile(sl)
                val garmin = sl.importService.canWriteToGarmin && !GarminAccountGuard.of(sl).pending
                if (profile == null || !garmin) null else "${GarminAccountGuard.fingerprint(sl.garminExt.accountEmail()).orEmpty()}|$profile"
            },
            weighings = { weighings(sl.bodyComposition, withingsProfile(sl)) },
        )

        private fun withingsProfile(sl: ServiceLocator): String? =
            sl.withings.loadWebSession()?.takeIf { it.isConnected() }?.primaryUserId?.toString()

        internal fun weighings(body: BodyCompositionRepository, profile: String?): List<BodyWeighIn> {
            val rows = body.effectiveRows(TYPES, WINDOW_DAYS).mapValues { (_, list) ->
                list.filter { it.provider == Provider.WITHINGS_API && it.accountId == profile }.associateBy { Weighings.weighingKey(it) }
            }
            return rows[MetricType.WEIGHT].orEmpty().map { (key, w) ->
                fun part(type: MetricType) = rows[type]?.get(key)?.value
                BodyWeighIn(
                    key, w.startUtcMs, w.localDate ?: TimeRules.localDate(w.startUtcMs, w.zoneId).toString(), w.zoneId, w.value,
                    fatPct = part(MetricType.BODY_FAT), waterPct = part(MetricType.BODY_WATER),
                    muscleKg = part(MetricType.MUSCLE_MASS), boneKg = part(MetricType.BONE_MASS),
                )
            }.sortedBy { it.atMs }
        }
    }
}
