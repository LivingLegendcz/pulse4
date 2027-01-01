package app.pulse4.garmin

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.tr
import app.pulse4.provider.AreaConfig
import app.pulse4.provider.AreaFetcher
import app.pulse4.provider.Batch
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.provider.ProviderError
import app.pulse4.provider.SyncArea
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Osobní API klíč patří uživateli a nikdy neopouští jeho telefon. */
fun interface ApiKeyProvider { fun apiKey(): String? }

class GarminPersonalFetcher(
    private val config: GarminEndpointsConfig,
    private val http: HttpGateway,
    private val keys: ApiKeyProvider,
    private val accountId: String,
    private val zoneId: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Při prvním importu: kolik dní zpět (volba aplikace, nikoli záruka historie služby). */
    private val initialDays: Int = 28,
    /** Původní odpověď poskytovatele se uchovává před mapováním; originál se nepřepisuje. */
    private val onRawResponse: (EndpointSpec, String) -> Unit = { _, _ -> },
    /** Čas posledního uloženého pozorování metriky (pro rozlišení „nikdy nebylo“ a „dříve bylo, teď přichází prázdné“). */
    private val latestObservationMs: (MetricType) -> Long? = { null },
    /**
     * Klouzavé okno: tolik posledních dní se stahuje znovu při každé synchronizaci, bez ohledu na kurzor. Hodinky
     * nahrávají do cloudu jen při synchronizaci s Garmin Connect; den stažený jako dílčí nebo prázdný by jinak takový
     * zůstal navždy, protože kurzor se posouvá i po prázdné odpovědi.
     */
    private val rollingDays: Int = DEFAULT_ROLLING_DAYS,
    /**
     * Endpointy po jednom dni (`maxRangeDays` = 1) stojí jeden dotaz na den, proto se celé klouzavé okno u nich čte
     * nejvýše jednou za tento interval; mezi tím se čte jen překryv kurzoru. Rozsahové endpointy čtou okno vždy.
     */
    private val perDayDeepEveryMs: Long = DEFAULT_PER_DAY_DEEP_EVERY_MS,
    /** Překryv, který [app.pulse4.provider.SyncEngine] odečítá od kurzoru; z něj se pozná čas posledního úspěchu. */
    private val overlapMs: (SyncArea) -> Long = { AreaConfig.defaults[it]?.overlapMs ?: 0L },
) : AreaFetcher {
    private var accessToken: String? = null
    var skippedItems = 0
        private set

    /** Odkud číst: [since] je kurzor (nebo začátek prvního importu), [rollingFrom] začátek klouzavého okna. */
    private class Window(val since: Long, private val rollingFrom: Long, private val deepPerDay: Boolean) {
        fun from(spec: EndpointSpec): Long = if (spec.maxRangeDays > 1 || deepPerDay) rollingFrom else since
    }

    private fun window(area: SyncArea, sinceMs: Long?, now: Long): Window {
        val since = sinceMs ?: (now - initialDays * DAY)
        // První import se řídí jen `initialDays`; klouzavé okno platí až pro další běhy (kurzor už existuje).
        val rollingFrom = if (sinceMs == null) since else minOf(since, now - rollingDays.coerceAtLeast(0) * DAY)
        // První synchronizace po hranici intervalu čte celé okno i u endpointů po dnech. Neuloží-li se dávka, kurzor
        // se neposune a příští běh je „hluboký“ znovu, takže se průchod neztratí.
        val lastSuccessMs = sinceMs?.plus(overlapMs(area))
        val deepPerDay = perDayDeepEveryMs <= 0L || lastSuccessMs == null ||
            Math.floorDiv(lastSuccessMs, perDayDeepEveryMs) != Math.floorDiv(now, perDayDeepEveryMs)
        return Window(since, rollingFrom, deepPerDay)
    }

    override fun fetch(area: SyncArea, sinceMs: Long?): Batch {
        val specs = config.endpoints.filter { it.area == area }
        if (specs.isEmpty()) return Batch(emptyList(), sinceMs ?: nowMs())
        val now = nowMs()
        val window = window(area, sinceMs, now)
        val since = window.since
        val all = ArrayList<MetricObservation>()
        val responseCache = HashMap<String, HttpResponse>()
        val warnings = ArrayList<String>()
        var firstError: ProviderError? = null
        var healthyMetrics = 0
        var holdCursor = false
        val zone = runCatchingCancellable { java.time.ZoneId.of(zoneId) }.getOrDefault(ZoneOffset.UTC)
        val todayDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        // Každá metrika se stahuje izolovaně: její chyba nesmí zahodit ostatní metriky téže oblasti (např. SpO2 vedle klidového tepu).
        for ((metric, group) in specs.groupBy { it.metric }) {
            val chain = group.filter { !it.fallback } + group.filter { it.fallback }
            var items: List<MetricObservation> = emptyList()
            var metricError: ProviderError? = null
            val skippedBefore = skippedItems
            for (spec in chain) {
                try {
                    val r = fetchSpec(spec, window.from(spec), now, responseCache)
                    if (r.isNotEmpty()) {
                        items = if (items.isEmpty()) {
                            r
                        } else {
                            // Primární vrátil starší dny bez dneška: ze zálohy doplníme jen chybějící dny.
                            val existingDates = items.mapNotNull { it.localDate }.toHashSet()
                            items + r.filter { it.localDate == null || it.localDate !in existingDates }
                        }
                        if (items.any { it.localDate == todayDate }) break
                    }
                } catch (e: ProviderError) {
                    if (e.isAreaWide()) throw e
                    if (metricError == null) metricError = e
                }
            }
            when {
                items.isNotEmpty() -> { all += items; healthyMetrics++ }
                metricError != null -> {
                    warnings += "${metric.name}=${metricError.errorCode}"
                    if (firstError == null) firstError = metricError
                    // 5xx je přechodné: kurzor se nechá stát, aby se okno příště stáhlo znovu; 403/NotConfigured se nezacyklí.
                    if (metricError is ProviderError.Server && metricError.code >= 500) holdCursor = true
                }
                else -> {
                    healthyMetrics++
                    emptyWarning(metric, unreadable = skippedItems > skippedBefore, now)?.let { warnings += "${metric.name}=$it" }
                }
            }
        }
        // Selhaly všechny metriky oblasti: žádný úspěch, chyba se předá enginu (stav, opakování).
        if (healthyMetrics == 0 && firstError != null) throw firstError
        // Kurzor se posouvá až po uložení dávky (SyncEngine); zde jen nabízí nový bod.
        val deduped = LinkedHashMap<String, MetricObservation>(all.size)
        for (obs in all) {
            val prev = deduped[obs.id]
            if (prev == null || (obs.endUtcMs ?: obs.startUtcMs) >= (prev.endUtcMs ?: prev.startUtcMs)) {
                deduped[obs.id] = obs
            }
        }
        val nextCursor = if (holdCursor) maxOf(since, now - initialDays * DAY) else now
        return Batch(deduped.values.toList(), nextCursor, warnings = warnings)
    }

    /**
     * Kód diagnostiky pro metriku bez jediné hodnoty; `null` = v pořádku. Prázdné okno je zdravé, pokud metrika dříve
     * data neměla nebo jsou čerstvá. Váží se, kdo chce a kdy chce (a třeba jen na váze jiné značky), takže u váhy
     * prázdné okno chybou není nikdy; chybou jsou záznamy, které přišly, ale nejdou přečíst. Tělesný tuk u ručně
     * zapsané váhy chybí běžně, o nečitelné odpovědi proto vypovídá jen váha.
     */
    private fun emptyWarning(metric: MetricType, unreadable: Boolean, now: Long): String? = when (metric) {
        MetricType.WEIGHT -> UNREADABLE.takeIf { unreadable }
        MetricType.BODY_FAT -> null
        else -> EMPTY_RESPONSE.takeIf { latestObservationMs(metric)?.let { now - it > STALE_EMPTY_MS } == true }
    }

    /** Stáhne celé okno jedné specifikace po kalendářních dnech v zóně uživatele; chyby se předávají jako [ProviderError]. */
    private fun fetchSpec(spec: EndpointSpec, from: Long, now: Long, cache: MutableMap<String, HttpResponse>): List<MetricObservation> {
        if (!spec.verified) throw ProviderError.NotConfigured(tr(
            "endpoint ${spec.area}/${spec.metric} není ověřen proti oficiální specifikaci",
            "endpoint ${spec.area}/${spec.metric} is not verified against the official specification",
        ))
        val zone = runCatchingCancellable { java.time.ZoneId.of(zoneId) }.getOrDefault(ZoneOffset.UTC)
        val fromDate = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
        val toDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val spanDays = spec.maxRangeDays.coerceAtLeast(1).toLong()
        val out = ArrayList<MetricObservation>()
        var day = fromDate
        while (!day.isAfter(toDate)) {
            val chunkEnd = minOf(day.plusDays(spanDays - 1L), toDate)
            val res = call(spec, day, chunkEnd, cache)
            onRawResponse(spec, res.body)
            val mapped = ResponseMapper.map(spec, res.body, accountId, zoneId)
            skippedItems += mapped.skipped
            out += mapped.items
            day = chunkEnd.plusDays(1L)
        }
        return out
    }

    /** Chyby, které se týkají celého přístupu (ne jedné metriky): předávají se enginu beze změny. */
    private fun ProviderError.isAreaWide(): Boolean = when (this) {
        is ProviderError.Unauthorized, is ProviderError.RateLimited, is ProviderError.MfaRequired,
        is ProviderError.Network, is ProviderError.Timeout -> true
        is ProviderError.Forbidden, is ProviderError.NotConfigured, is ProviderError.Server -> false
    }

    private fun isSafeHeaderValue(s: String): Boolean =
        s.isNotEmpty() && s.none { it == '\r' || it == '\n' || it.code < 0x20 || it.code == 0x7F }

    override fun refreshSession() {
        val key = keys.apiKey()?.takeIf(::isSafeHeaderValue) ?: throw ProviderError.Unauthorized()
        val t = config.token
        if (!t.verified) throw ProviderError.NotConfigured(tr("výměna osobního klíče za token není ověřena", "exchanging the personal key for a token is not verified"))
        val form = t.form.mapValues { it.value.replace("{apiKey}", key) }
        val headers = t.headers.mapValues { it.value.replace("{apiKey}", key) }
        val res = send { http.postForm(t.url, form, headers) }
        check(res)
        val body = res.body.trim()
        val parsedToken = if (body.startsWith("ey") || t.accessTokenPath == "$" || t.accessTokenPath.isEmpty()) {
            body
        } else {
            runCatchingCancellable {
                val root = Json.parseToJsonElement(body)
                JsonPath.string(root, t.accessTokenPath)
            }.getOrNull() ?: body
        }
        accessToken = parsedToken.takeIf(::isSafeHeaderValue)
        if (accessToken.isNullOrBlank()) throw ProviderError.Unauthorized()
        // expires_in jen informativní: access token platí nejvýše 24 h a obnova ze stejného klíče je automatická.
        runCatchingCancellable {
            val root = Json.parseToJsonElement(body)
            t.expiresInPath?.let { (JsonPath.get(root, it) as? JsonPrimitive)?.longOrNull }
        }
    }

    private fun call(spec: EndpointSpec, fromDate: java.time.LocalDate, toDate: java.time.LocalDate, cache: MutableMap<String, HttpResponse>): HttpResponse {
        val fmt = DateTimeFormatter.ofPattern(spec.dateFormat)
        val url = config.baseUrl.trimEnd('/') + spec.path
            .replace("{from}", fmt.format(fromDate))
            .replace("{to}", fmt.format(toDate))
        cache[url]?.let { return it }
        if (accessToken == null) refreshSession()
        val headers = mapOf(config.authHeader to config.authValue.replace("{accessToken}", accessToken!!))
        return send { http.get(url, headers) }.also { check(it); cache[url] = it }
    }

    private fun send(block: () -> HttpResponse): HttpResponse = try {
        block()
    } catch (e: SocketTimeoutException) {
        throw ProviderError.Network(tr("timeout čtení", "read timeout"))
    } catch (e: IOException) {
        throw ProviderError.Network(e.javaClass.simpleName)
    }

    private fun check(r: HttpResponse) {
        when {
            r.code in 200..299 -> Unit
            r.code == 401 -> { accessToken = null; throw ProviderError.Unauthorized() }
            r.code == 403 -> throw ProviderError.Forbidden()
            r.code == 429 -> throw ProviderError.RateLimited(retryAfterSeconds(r))
            r.code >= 500 -> throw ProviderError.Server(r.code)
            else -> throw ProviderError.Server(r.code)
        }
    }

    /** `Retry-After` jako počet sekund; HTTP-datum se nepodporuje (vrátí `null` → exponenciální prodleva). */
    private fun retryAfterSeconds(r: HttpResponse): Long? =
        r.headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value?.trim()?.toLongOrNull()?.takeIf { it >= 0 }

    companion object {
        /** Kód diagnostiky: celé stažené okno metriky vyšlo prázdné (404/204/prázdné tělo/nic mapovatelného). */
        const val EMPTY_RESPONSE = "EmptyResponse"
        /** Kód diagnostiky: záznamy přišly, ale žádný nejde přečíst (jiný tvar odpovědi). */
        const val UNREADABLE = "Unreadable"
        /**
         * Pravidlo pro [EMPTY_RESPONSE]: jen když okno nevrátilo nic, metrika má uložená dřívější data a poslední z nich je
         * starší než tento práh. Prázdný den ani prázdné okno u metriky, která nikdy neměla data, chybou není.
         */
        const val STALE_EMPTY_MS = 7L * 24 * 3600 * 1000
        /** Výchozí délka klouzavého okna (dny), které se při synchronizaci čte znovu. */
        const val DEFAULT_ROLLING_DAYS = 10
        /** Výchozí odstup celých průchodů klouzavým oknem u endpointů po jednom dni. */
        const val DEFAULT_PER_DAY_DEEP_EVERY_MS = 6L * 3600 * 1000
        private const val DAY = 24L * 3600 * 1000
    }
}
