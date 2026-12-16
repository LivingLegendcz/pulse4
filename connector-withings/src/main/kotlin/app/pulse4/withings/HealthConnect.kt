package app.pulse4.withings

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Reconcile
import app.pulse4.domain.TimeRules
import java.time.Instant
import java.time.ZoneOffset

/** Záznam z Health Connect bez závislosti na Androidu (adaptér v aplikaci jej naplní ze `WeightRecord`/`BodyFatRecord`). */
data class HcRecord(
    val id: String,
    val type: MetricType,
    val timeMs: Long,
    val zoneOffsetSeconds: Int?,
    /** kg pro váhu, % pro tělesný tuk */
    val value: Double,
    /** Balíček aplikace, která záznam zapsala (data origin). Neznamená automaticky člena domácnosti. */
    val originPackage: String,
    val lastModifiedMs: Long,
)

sealed interface HcChange {
    data class Upsert(val record: HcRecord) : HcChange
    data class Delete(val recordId: String) : HcChange
}

class HcApplied(val upserts: List<MetricObservation>, val deletedObservationIds: List<String>, val skipped: Int)

/**
 * Health Connect jako nezávislá cesta pro váhu a složení těla. Zachovává ID záznamu a data origin (aplikaci, která
 * záznam zapsala). Načítají se záznamy ze všech aplikací: Health Connect je úložiště uživatele tohoto telefonu
 * a typický uživatel této cesty má jinou váhu než Withings. Které aplikace se mají započítat, volí uživatel až nad
 * načtenými daty (viz `Weighings.View.hiddenOrigins`), takže žádný záznam nezmizí potichu už při importu.
 */
object HealthConnectMapper {
    const val WITHINGS_PACKAGE = "com.withings.wiscale2"
    const val ACCOUNT = "healthconnect"

    private const val DAY_MS = 86_400_000L

    /** Bez oprávnění k historii dovolí Health Connect číst nejvýš 30 dní před prvním udělením oprávnění. */
    const val DEFAULT_WINDOW_MS = 30 * DAY_MS

    /** Okno, které je čitelné vždy (den rezerva proti hraně limitu); jen v něm lze bezpečně dělat tombstony. */
    const val ALWAYS_READABLE_WINDOW_MS = 29 * DAY_MS

    /** Přesah před posledním úspěšným čtením: zachytí vážení, která zdrojová aplikace zapsala se zpožděním. */
    const val REREAD_OVERLAP_MS = 7 * DAY_MS

    /** Horní mez zpětného čtení po velmi dlouhé pauze. */
    const val MAX_REREAD_MS = 730 * DAY_MS

    fun observationId(recordId: String) = ImportKey.of(Provider.HEALTH_CONNECT, ACCOUNT, recordId, emptyList())

    /** [allowedOrigins] prázdné = všechny aplikace (výchozí). */
    fun map(r: HcRecord, defaultZone: String, allowedOrigins: Set<String> = emptySet()): MetricObservation? {
        if (r.type != MetricType.WEIGHT && r.type != MetricType.BODY_FAT) return null
        if (allowedOrigins.isNotEmpty() && r.originPackage !in allowedOrigins) return null
        val ok = if (r.type == MetricType.WEIGHT) r.value in 10.0..500.0 else r.value in 1.0..80.0
        if (!ok) return null
        // Posun zápisu určuje místní den měření (cestování, DST); jinak platí pásmo uživatele.
        val local = r.zoneOffsetSeconds
            ?.let { Instant.ofEpochMilli(r.timeMs).atOffset(ZoneOffset.ofTotalSeconds(it)).toLocalDate() }
            ?: TimeRules.localDate(r.timeMs, defaultZone)
        return MetricObservation(
            id = observationId(r.id), provider = Provider.HEALTH_CONNECT, accountId = ACCOUNT, externalId = r.id, type = r.type,
            startUtcMs = r.timeMs, value = r.value, zoneId = defaultZone, localDate = local.toString(), origin = r.originPackage,
        )
    }

    /** Changes API: aktualizace i smazání. Smazání se vztahuje na obě podoby (váha, tuk) – ID záznamů jsou jedinečná. */
    fun apply(changes: List<HcChange>, defaultZone: String, allowedOrigins: Set<String> = emptySet()): HcApplied {
        val ups = LinkedHashMap<String, MetricObservation>()
        val del = LinkedHashSet<String>()
        var skipped = 0
        for (c in changes) when (c) {
            is HcChange.Upsert -> map(c.record, defaultZone, allowedOrigins)?.let { ups[it.id] = it; del.remove(it.id) } ?: run { skipped++ }
            is HcChange.Delete -> { val id = observationId(c.recordId); del += id; ups.remove(id) }
        }
        return HcApplied(ups.values.toList(), del.toList(), skipped)
    }

    /** Stav synchronizace podle tokenu změn. */
    enum class Plan { FULL_READ, USE_CHANGES, FULL_REREAD_AFTER_TOKEN_EXPIRY }

    fun plan(hasToken: Boolean, tokenExpired: Boolean) = when {
        !hasToken -> Plan.FULL_READ
        tokenExpired -> Plan.FULL_REREAD_AFTER_TOKEN_EXPIRY
        else -> Plan.USE_CHANGES
    }

    /** Po vypršení tokenu se okno načte znovu a deduplikuje; co v okně chybí, dostane tombstone. */
    fun reread(fetched: List<HcRecord>, existingIds: Set<String>, defaultZone: String, allowedOrigins: Set<String> = emptySet()): HcApplied {
        val mapped = fetched.mapNotNull { map(it, defaultZone, allowedOrigins) }.distinctBy { it.id }
        return HcApplied(mapped, Reconcile.tombstones(existingIds, mapped.map { it.id }.toSet()), fetched.size - mapped.size)
    }

    /**
     * Začátek nového čtení po vypršení tokenu změn: od posledního úspěšného čtení (s přesahem), nejméně však
     * posledních 30 dní. Pevné okno „posledních 30 dní“ by po delší pauze nenávratně vynechalo vše, co uživatel
     * navážil mezi posledním čtením a začátkem okna – token se vymění a o ty záznamy už nikdo nepožádá.
     */
    fun rereadFromMs(nowMs: Long, lastSuccessMs: Long?): Long {
        val defaultFrom = nowMs - DEFAULT_WINDOW_MS
        val sinceLastSuccess = lastSuccessMs?.takeIf { it in 1..nowMs }?.minus(REREAD_OVERLAP_MS) ?: defaultFrom
        return minOf(defaultFrom, sinceLastSuccess).coerceAtLeast(nowMs - MAX_REREAD_MS)
    }

    /**
     * Od kdy lze po novém čtení bezpečně označit chybějící záznamy jako smazané. Health Connect starší data, než
     * dovoluje oprávnění, nevrátí a nijak to neohlásí; tombstony se proto dělají jen tam, kde čtení prokazatelně
     * sahalo: v okně čitelném vždy a dál do minulosti nejvýš po nejstarší vrácený záznam.
     */
    fun reconcileFromMs(nowMs: Long, readFromMs: Long, fetched: List<HcRecord>): Long {
        val oldestReturned = fetched.minOfOrNull { it.timeMs } ?: Long.MAX_VALUE
        return maxOf(readFromMs, minOf(nowMs - ALWAYS_READABLE_WINDOW_MS, oldestReturned))
    }
}

/** Aplikace, které do Health Connect zapsaly načtená data (data origin), pro výběr zdrojů na kartě Health Connect. */
object HealthConnectOrigins {
    private val KNOWN = mapOf(
        HealthConnectMapper.WITHINGS_PACKAGE to "Withings",
        "com.sec.android.app.shealth" to "Samsung Health",
        "com.google.android.apps.fitness" to "Google Fit",
        "com.fitbit.FitbitMobile" to "Fitbit",
        "com.garmin.android.apps.connectmobile" to "Garmin Connect",
        "com.xiaomi.wearable" to "Mi Fitness",
        "com.mi.health" to "Mi Health",
        "com.huami.watch.hmwatchmanager" to "Zepp",
        "com.xiaomi.hm.health" to "Zepp Life",
        "com.qingniu.renpho" to "Renpho",
        "com.renpho.health" to "Renpho Health",
    )

    /** Čitelný název aplikace; neznámý balíček se ukáže svým jménem, aby šel dohledat. */
    fun label(originPackage: String): String = KNOWN[originPackage] ?: originPackage
}
