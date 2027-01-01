package app.pulse4.withings

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.Activity
import app.pulse4.domain.EcgAfibClassification
import app.pulse4.domain.ImportFilter
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MeasurementConfirmations
import app.pulse4.domain.MeasurementExclusions
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Reconcile
import app.pulse4.domain.TimeRules
import app.pulse4.domain.Weighings
import app.pulse4.domain.tr
import app.pulse4.provider.AreaFetcher
import app.pulse4.provider.Batch
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.provider.PARTIAL_PREFIX
import app.pulse4.provider.ProviderError
import app.pulse4.provider.SyncArea
import app.pulse4.withings.watch.WithingsKeyLookup
import app.pulse4.withings.watch.WithingsWatchKeys
import java.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Výsledek ověření uložené webové relace ([WithingsWebClient.checkSession]). */
sealed interface WithingsSessionCheck {
    data object Alive : WithingsSessionCheck
    /** Server relaci odmítl: pomůže jen nové přihlášení. */
    data object Dead : WithingsSessionCheck
    /** Výpadek, limit nebo nečitelná odpověď: o platnosti relace to nic neříká. */
    data class Unknown(val reason: String) : WithingsSessionCheck
}

const val WITHINGS_WEB_APPLIVER = "58d4268d"

/** Pojistka stránkování seznamů: víc stránek znamená, že server offset neposouvá správně. */
private const val LIST_MAX_PAGES = 200

/** Překryv dílčích oblastí při čtení od jejich posledního úspěchu (stejný jako překryv váhy v `SyncEngine`). */
private const val WATCH_OVERLAP_MS = 14L * 86_400_000L

@Serializable
data class WithingsWebConfig(
    val baseUrl: String = "https://scalews.withings.com/cgi-bin/",
    val loginUrl: String = "https://account.withings.com/connection/login?r=https%3A%2F%2Fapp.withings.com%2F",
    // Stejná identifikace klienta jako webová aplikace app.withings.com (WS_APP_NAME / appliver = 8 znaků build hashe)
    val appName: String = "hmw",
    val appPfm: String = "web",
    val appLiver: String = WITHINGS_WEB_APPLIVER,
    val attribQuality: Map<Int, Quality> = mapOf(
        0 to Quality.OK,
        2 to Quality.OK,
        4 to Quality.OK,
        5 to Quality.OK,
        7 to Quality.OK,
        8 to Quality.OK,
        1 to Quality.SUSPECT
    )
)

@Serializable
data class WithingsUserProfile(
    val id: Long,
    val firstName: String,
    val lastName: String,
    val shortName: String = "",
    val gender: Int = 0,
    val birthdate: Long = 0,
    val isPrimary: Boolean = false,
    val timezone: String? = null,
    val parentAccountId: Long? = null,
    val email: String? = null,
) {
    val displayName: String get() {
        val full = "$firstName $lastName".trim()
        return if (full.isNotBlank()) full else "Profil $id"
    }

    /** Age in years derived from [birthdate] (epoch seconds), or `null` when the API did not provide it. */
    fun ageYears(nowSec: Long = System.currentTimeMillis() / 1000L): Double? =
        if (birthdate > 0L) (nowSec - birthdate) / (365.25 * 86400.0) else null
}

@Serializable
data class WithingsWebSession(
    val cookies: String,
    val sessionToken: String? = null,
    val primaryUserId: Long,
    val primaryUserName: String = "",
    val primaryUserTimezone: String? = null,
    val childUserId: Long? = null,
    val childUserName: String? = null,
    val lastSyncMs: Long? = null,
    /** Poslední doklad platnosti (přihlášení nebo úspěšné ověření); klíč zachovává dříve uložené relace. */
    @SerialName("lastExtendedMs") val lastCheckedMs: Long? = null,
    /** Přihlášení, kterým relace vznikla; `null` u relací uložených před 0.2.18. */
    val loginAtMs: Long? = null,
    val allProfiles: List<WithingsUserProfile> = emptyList(),
    val email: String? = null,
    /** Co stáhl poslední úspěšný import ([lastSyncMs]). */
    val seen: WithingsSeen = WithingsSeen(),
) {
    fun isConnected(): Boolean = (cookies.isNotBlank() || !sessionToken.isNullOrBlank()) && primaryUserId > 0L

    override fun toString(): String =
        "WithingsWebSession(primaryUserId=$primaryUserId, primaryUserName=$primaryUserName, childUserId=$childUserId, cookies=***)"
}

@Serializable
data class WithingsEcgSummary(
    val signalId: Long,
    val timestampSec: Long,
    val heartRate: Int?,
    val afibClassification: Int?,
    val qrsMs: Double? = null,
    val prMs: Double? = null,
    val qtMs: Double? = null,
    val qtcMs: Double? = null,
    val samplingFrequencyHz: Int = 500,
    val deviceId: String? = null,
)

object WithingsWebTypes {
    const val WEIGHT = 1
    const val FAT_FREE_MASS = 5
    const val FAT_RATIO = 6
    const val HEART_RATE = 11
    const val SPO2 = 54
    const val MUSCLE_MASS = 76
    const val HYDRATION = 77
    const val BONE_MASS = 88
    const val PWV = 91
    const val VASCULAR_AGE = 155
    const val EXTRACELLULAR_WATER = 168
    const val INTRACELLULAR_WATER = 169
    const val VISCERAL_FAT = 170
    const val SEGMENT_FAT_FREE = 173
    const val SEGMENT_FAT = 174
    const val SEGMENT_MUSCLE = 175
    const val BMR = 226
    const val METABOLIC_AGE = 227
}

class WithingsWebClient(
    private val http: HttpGateway,
    private val config: WithingsWebConfig = WithingsWebConfig(),
) {
    /**
     * Načte seznam profilů z `/cgi-bin/account` (`action=getuserslist`) a pokud je prázdný nebo selže,
     * zkusí záložní `/cgi-bin/v2/account` (`action=get`).
     */
    var onDebugLog: ((String) -> Unit)? = null

    fun getUsersList(cookies: String, sessionToken: String? = null): List<WithingsUserProfile> {
        val list1 = runCatchingCancellable { fetchUsersFromEndpoint("account", "getuserslist", cookies, sessionToken) }.getOrDefault(emptyList())
        val list2 = runCatchingCancellable { fetchUsersFromEndpoint("v2/account", "get", cookies, sessionToken) }.getOrDefault(emptyList())
        val combined = (list1 + list2).distinctBy { it.id }
        if (combined.isNotEmpty()) return combined

        return fetchUsersFromEndpoint("account", "getuserslist", cookies, sessionToken)
    }

    private fun fetchUsersFromEndpoint(
        endpoint: String,
        action: String,
        cookies: String,
        sessionToken: String?,
    ): List<WithingsUserProfile> {
        val form = baseForm(action, cookies, sessionToken)
        val res = post(endpoint, form, cookies, sessionToken)
        val body = Wire.check(Wire.parse(res.body))
        val users = parseUsersFromBody(body)
        onDebugLog?.invoke("fetchUsersFromEndpoint $endpoint users=${users.size}")
        return users
    }

    private fun parseUsersFromBody(body: JsonObject): List<WithingsUserProfile> {
        val accountObj = (body["account"] as? JsonArray)?.firstOrNull()?.jsonObject
            ?: (body["account"] as? JsonObject)
        val accountTz = accountObj?.get("timezone")?.jsonPrimitive?.contentOrNull
            ?: body["timezone"]?.jsonPrimitive?.contentOrNull

        val usersArray = (body["users"] as? JsonArray)
            ?: (accountObj?.get("users") as? JsonArray)
            ?: return emptyList()

        return usersArray.mapNotNull { elem ->
            val o = elem.jsonObject
            val id = o["id"]?.jsonPrimitive?.longOrNull
                ?: o["userid"]?.jsonPrimitive?.longOrNull
                ?: return@mapNotNull null
            val status = o["status"]?.jsonPrimitive?.intOrNull ?: 0
            if (status < 0) return@mapNotNull null
            val pAccountId = o["idparentaccount"]?.jsonPrimitive?.longOrNull
                ?: o["parentid"]?.jsonPrimitive?.longOrNull
            val em = o["email"]?.jsonPrimitive?.contentOrNull
            WithingsUserProfile(
                id = id,
                firstName = o["firstname"]?.jsonPrimitive?.contentOrNull ?: "",
                lastName = o["lastname"]?.jsonPrimitive?.contentOrNull ?: "",
                shortName = o["shortname"]?.jsonPrimitive?.contentOrNull ?: "",
                gender = o["gender"]?.jsonPrimitive?.intOrNull ?: 0,
                birthdate = o["birthdate"]?.jsonPrimitive?.longOrNull ?: 0L,
                isPrimary = o["is_primary"]?.jsonPrimitive?.booleanOrNull
                    ?: (o["is_primary"]?.jsonPrimitive?.intOrNull == 1),
                timezone = o["timezone"]?.jsonPrimitive?.contentOrNull ?: accountTz,
                parentAccountId = pAccountId,
                email = em
            )
        }
    }

    /**
     * Ověří relaci nejlevnějším čtením, které používá i import (`getmeas`, jen změny od posledního importu).
     * Přibylo-li od něj něco, co import ještě nestáhl, zavolá [onNews]; u účtu s hodinkami se zeptá i na jejich data.
     *
     * Záměrně neposílá `session?action=extend`: server na něj odpovídal `ttl=300` a relace krátce nato skončila,
     * takže „prodloužení“ mohlo platnost naopak zkracovat (docs/withings.md, Udržování relace).
     */
    fun checkSession(s: WithingsWebSession, nowMs: Long = System.currentTimeMillis(), onNews: () -> Unit = {}): WithingsSessionCheck = try {
        // Bez dokončeného importu není s čím srovnávat: první import si řídí plánovač.
        val sinceSec = (s.lastSyncMs?.let { minOf(it - WithingsNews.CLOCK_MARGIN_MS, nowMs) } ?: nowMs) / 1000L
        val changed = getMeasures(s.cookies, s.primaryUserId, lastUpdateSec = sinceSec, sessionToken = s.sessionToken)
        if (s.lastSyncMs != null) {
            val fresh = WithingsNews.measureMarks(changed, sinceSec).any { it !in s.seen.marks }
            if (fresh || s.seen.hasWatch && recentWatchMarks(s, nowMs).any { it !in s.seen.marks }) onNews()
        }
        WithingsSessionCheck.Alive
    } catch (_: ProviderError.Unauthorized) {
        WithingsSessionCheck.Dead
    } catch (e: ProviderError) {
        WithingsSessionCheck.Unknown((e as? ProviderError.Server)?.let { "Server${it.code}" } ?: e.errorCode)
    }

    /** Včerejší a dnešní data hodinek. Selhání není novinka ani důkaz o relaci: data stáhne import ve svém intervalu. */
    private fun recentWatchMarks(s: WithingsWebSession, nowMs: Long): Set<String> {
        val zone = s.primaryUserTimezone?.takeIf { tz -> runCatchingCancellable { java.time.ZoneId.of(tz) }.isSuccess }
            ?: java.time.ZoneId.systemDefault().id
        val fromMs = nowMs - WithingsNews.WATCH_WINDOW_MS
        val from = WithingsWatchMapper.formatYmd(fromMs, zone)
        val to = WithingsWatchMapper.formatYmd(nowMs, zone)
        val days = getDailyActivities(s.cookies, s.primaryUserId, from, to, s.sessionToken).getOrDefault(emptyList())
        val (nights, workouts) = getSleepAndWorkouts(s.cookies, s.primaryUserId, from, to, s.sessionToken)
            .getOrDefault(emptyList<WithingsSleepSummary>() to emptyList())
        return WithingsNews.watchMarks(days, nights, workouts, from, java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(fromMs))
    }

    /**
     * Načte skupiny měření z `/cgi-bin/measure` (`action=getmeas`).
     * Neposílá omezující `meastypes`, aby server vrátil kompletní skupinu (všechny složky těla a příznaky `deleted`),
     * přesně tak, jak to dělá webová aplikace Withings v HAR záznamu.
     */
    fun getMeasures(
        cookies: String,
        userId: Long,
        startDateSec: Long? = null,
        endDateSec: Long? = null,
        lastUpdateSec: Long? = null,
        sessionToken: String? = null,
    ): List<MeasureGroup> {
        val out = ArrayList<MeasureGroup>()
        var offset = 0L
        var guard = 0
        do {
            val form = baseForm("getmeas", cookies, sessionToken).apply {
                put("category", "1")
                put("userid", userId.toString())
                if (startDateSec != null && lastUpdateSec == null) put("startdate", startDateSec.toString())
                if (endDateSec != null && lastUpdateSec == null) put("enddate", endDateSec.toString())
                if (lastUpdateSec != null) put("lastupdate", lastUpdateSec.toString())
                if (offset > 0) put("offset", offset.toString())
            }

            val res = post("measure", form, cookies, sessionToken)
            val body = Wire.check(Wire.parse(res.body))
            out += WithingsApi.parse(body)
            val more = (body["more"]?.jsonPrimitive?.intOrNull ?: 0) != 0 ||
                (body["more"]?.jsonPrimitive?.booleanOrNull == true)
            val nextOffset = body["offset"]?.jsonPrimitive?.longOrNull ?: 0L
            if (!more || nextOffset <= offset) break
            offset = nextOffset
            if (++guard > 200) throw ProviderError.Server(0)
        } while (true)
        return out
    }

    /**
     * Načte seznam záznamů EKG a srdečních signálů z `/cgi-bin/v2/heart` (`action=list`).
     *
     * Seznam je stránkovaný (`more`/`offset`). Úspěch znamená, že se přečetly **všechny** stránky: jen z úplného
     * seznamu lze usoudit, že chybějící záznam byl smazán. Selže-li kterákoli stránka (nebo se stránkování
     * nezastaví), je výsledkem chyba a volající EKG nerekonciliuje.
     */
    fun getHeartList(
        cookies: String,
        userId: Long,
        startDateSec: Long? = null,
        endDateSec: Long? = null,
        sessionToken: String? = null,
    ): Result<List<WithingsEcgSummary>> = runCatchingCancellable {
        val range = buildMap {
            if (startDateSec != null) put("startdate", startDateSec.toString())
            if (endDateSec != null) put("enddate", endDateSec.toString())
        }
        pages("v2/heart", "list", cookies, userId, sessionToken, range, mustBeComplete = true).flatMap(::parseHeartSeries)
    }

    /**
     * Přečte všechny stránky (`more`/`offset`) jedné akce webového API. Hlásí-li server další stránku, ale neposune
     * offset, nebo je stránek nesmyslně mnoho, seznam není úplný: při [mustBeComplete] je to chyba.
     */
    private fun pages(
        endpoint: String,
        action: String,
        cookies: String,
        userId: Long,
        sessionToken: String?,
        params: Map<String, String>,
        mustBeComplete: Boolean = false,
    ): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var offset: Long? = 0L
        while (offset != null) {
            val form = baseForm(action, cookies, sessionToken).apply {
                put("userid", userId.toString())
                putAll(params)
                if (offset > 0L) put("offset", offset.toString())
            }
            val body = pageBody(post(endpoint, form, cookies, sessionToken))
            out += body
            val next = nextPageOffset(body)
            val stuck = next != null && (next <= offset || out.size > LIST_MAX_PAGES)
            if (stuck && mustBeComplete) throw ProviderError.Server(0)
            offset = next.takeUnless { stuck }
        }
        return out
    }

    /** Tělo jedné stránky; [ProviderError.Server.code] nese HTTP kód nebo `status` z odpovědi (jde do diagnostiky). */
    private fun pageBody(res: HttpResponse): JsonObject {
        val env = if (res.code < 500) Wire.parse(res.body) else throw ProviderError.Server(res.code)
        if (env.status == 0) return env.body ?: JsonObject(emptyMap())
        throw if (env.status == 601) ProviderError.RateLimited(null) else ProviderError.Server(env.status)
    }

    /** Offset další stránky, nebo `null`, když server další stránku nehlásí. */
    private fun nextPageOffset(body: JsonObject): Long? {
        val more = (body["more"]?.jsonPrimitive?.intOrNull ?: 0) != 0 ||
            (body["more"]?.jsonPrimitive?.booleanOrNull == true)
        return if (more) body["offset"]?.jsonPrimitive?.longOrNull ?: 0L else null
    }

    private fun parseHeartSeries(body: JsonObject): List<WithingsEcgSummary> {
        val series = (body["series"] as? JsonArray).orEmpty()
        return series.mapNotNull { elem ->
            val o = elem.jsonObject
            val ecgObj = o["ecg"] as? JsonObject ?: o
            val sigId = ecgObj["signalid"]?.jsonPrimitive?.longOrNull
                ?: o["signalid"]?.jsonPrimitive?.longOrNull
                ?: return@mapNotNull null
            val ts = o["timestamp"]?.jsonPrimitive?.longOrNull
                ?: o["date"]?.jsonPrimitive?.longOrNull
                ?: return@mapNotNull null
            val hr = o["heart_rate"]?.jsonPrimitive?.intOrNull
                ?: ecgObj["heart_rate"]?.jsonPrimitive?.intOrNull
            val afib = ecgObj["afib"]?.jsonPrimitive?.intOrNull
                ?: o["afib"]?.jsonPrimitive?.intOrNull
            val qrs = ecgObj["qrs"]?.jsonPrimitive?.doubleOrNull
            val pr = ecgObj["pr"]?.jsonPrimitive?.doubleOrNull
            val qt = ecgObj["qt"]?.jsonPrimitive?.doubleOrNull
            val qtc = ecgObj["qtc"]?.jsonPrimitive?.doubleOrNull
            val dev = o["deviceid"]?.jsonPrimitive?.contentOrNull
            WithingsEcgSummary(
                signalId = sigId,
                timestampSec = ts,
                heartRate = hr,
                afibClassification = afib,
                qrsMs = qrs,
                prMs = pr,
                qtMs = qt,
                qtcMs = qtc,
                deviceId = dev
            )
        }
    }

    /**
     * Načte denní souhrny aktivity z `/cgi-bin/v2/measure` (`action=getactivity`) dle oficiálního API Withings.
     * Vrací [Result], aby nepodporovaný/prázdný endpoint u účtů bez hodinek nikdy nerozbil synchronizaci váhy.
     */
    fun getDailyActivities(
        cookies: String,
        userId: Long,
        startDateYmd: String,
        endDateYmd: String,
        sessionToken: String? = null,
    ): Result<List<WithingsDailyActivity>> = runCatchingCancellable {
        val range = ymdRange(startDateYmd, endDateYmd) + ("data_fields" to WithingsWatchFields.ACTIVITY_DATA_FIELDS)
        pages("v2/measure", "getactivity", cookies, userId, sessionToken, range).flatMap(WithingsWatchParser::parseDailyActivities)
    }

    /**
     * Načte noci a tréninky z `/cgi-bin/v2/activity` (`action=getbyuserid`), odkud je čte i web Withings.
     *
     * Akce oficiálního OAuth API (`v2/sleep?action=getsummary`, `v2/measure?action=getworkouts`) na
     * `scalews.withings.com` s přihlášenou webovou relací nefungují. Web vrací noci i tréninky v jednom seznamu
     * `series`; rozlišuje je [WithingsWatchParser.isSleep].
     */
    fun getSleepAndWorkouts(
        cookies: String,
        userId: Long,
        startDateYmd: String,
        endDateYmd: String,
        sessionToken: String? = null,
    ): Result<Pair<List<WithingsSleepSummary>, List<WithingsWorkout>>> = runCatchingCancellable {
        val bodies = pages("v2/activity", "getbyuserid", cookies, userId, sessionToken, ymdRange(startDateYmd, endDateYmd))
        bodies.flatMap(WithingsWatchParser::parseSleepSummaries) to bodies.flatMap(WithingsWatchParser::parseWorkouts)
    }

    /**
     * Klíče zařízení, která má účet přidaná (`association?action=getbyaccountid`); s nimi jdou hodinky číst přímo přes
     * Bluetooth. Používá stávající relaci, nikdy se kvůli tomu nepřihlašuje. U vah postup popisují dva nezávislé projekty,
     * u hodinek a webové relace zatím není ověřený (docs/withings-ble.md).
     */
    fun getDeviceKeys(s: WithingsWebSession): WithingsKeyLookup {
        fun ask(endpoint: String, action: String, extra: Map<String, String>): Wire.Envelope =
            Wire.parse(post(endpoint, baseForm(action, s.cookies, s.sessionToken).apply { putAll(extra) }, s.cookies, s.sessionToken).body)

        val account = ask("account", "get", mapOf("enrich" to "t"))
        val ids = account.body?.let(WithingsWatchKeys::accountIds).orEmpty()
            .ifEmpty { s.allProfiles.firstOrNull { it.id == s.primaryUserId }?.parentAccountId?.let(::listOf) }.orEmpty()
        val answers = ids.map { ask("association", "getbyaccountid", mapOf("accountid" to "$it", "type" to "-1", "enrich" to "t")) }
        return WithingsWatchKeys.parse(answers.mapNotNull { it.body }, "account=${account.status},list=${answers.joinToString("/") { "${it.status}" }}")
    }

    private fun ymdRange(startYmd: String, endYmd: String) = mapOf("startdateymd" to startYmd, "enddateymd" to endYmd)

    private fun post(endpoint: String, form: Map<String, String>, cookies: String, sessionToken: String? = null) = try {
        val r = http.postForm("${config.baseUrl}$endpoint", form, defaultHeaders(cookies, sessionToken))
        if (r.code == 429) {
            val retryAfter = r.headers.entries.firstOrNull { it.key.equals("Retry-After", true) }?.value?.toLongOrNull()
            throw ProviderError.RateLimited(retryAfter)
        }
        if (r.code == 401 || r.code == 403) {
            throw ProviderError.Unauthorized()
        }
        r
    } catch (e: IOException) {
        throw ProviderError.Network(e.javaClass.simpleName)
    }

    private fun baseForm(action: String, cookies: String, explicitToken: String?): LinkedHashMap<String, String> {
        val map = linkedMapOf(
            "action" to action,
            "appname" to config.appName,
            "apppfm" to config.appPfm,
            "appliver" to config.appLiver,
        )
        // Server ověřuje relaci cookie `session_key` (shodně s webem, který posílá cookies přes withCredentials).
        // Parametr `sessionid` se smí poslat jen se SKUTEČNÝM sessionid – dosazení jiného tokenu
        // vede na status 250 („credentials do not match“), který se projevoval jako 401.
        val sessionKey = extractCookieValue(cookies, "session_key")
        val sessionid = extractCookieValue(cookies, "sessionid")
        val sessionToken = extractCookieValue(cookies, "session_token")
            ?: explicitToken?.takeIf { it != sessionKey && it != sessionid }

        if (sessionKey.isNullOrBlank() && !sessionid.isNullOrBlank()) {
            map["sessionid"] = sessionid
        }
        if (!sessionToken.isNullOrBlank()) {
            map["session_token"] = sessionToken
        }
        return map
    }

    fun mergeCookies(existingCookies: String, setCookieHeader: String?, newToken: String?): String {
        val map = LinkedHashMap<String, String>()
        existingCookies.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach {
                val idx = it.indexOf('=')
                if (idx > 0) {
                    val k = it.substring(0, idx).trim()
                    val v = it.substring(idx + 1).trim()
                    if (v.isNotEmpty() && v != "deleted") map[k] = v
                }
            }
        setCookieHeader?.split(';')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val k = part.substring(0, idx).trim()
                    val v = part.substring(idx + 1).trim()
                    val lower = k.lowercase()
                    if (lower !in setOf("path", "domain", "expires", "max-age", "samesite", "secure", "httponly", "priority")) {
                        // Audit M-1: explicitní smazání cookie při hodnotě "deleted" nebo prázdné hodnotě.
                        if (v.isEmpty() || v == "deleted") {
                            map.remove(k)
                        } else {
                            map[k] = v
                        }
                    }
                }
            }
        if (!newToken.isNullOrBlank() && newToken != map["session_key"] && newToken != map["sessionid"]) {
            map["session_token"] = newToken
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun extractCookieValue(cookies: String, name: String): String? {
        return cookies.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun defaultHeaders(cookies: String, sessionToken: String? = null) = buildMap {
        val effective = if (!sessionToken.isNullOrBlank()) {
            mergeCookies(cookies, null, sessionToken)
        } else cookies
        if (effective.isNotBlank()) put("Cookie", effective)
        put("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36")
        put("Origin", "https://app.withings.com")
        put("Referer", "https://app.withings.com/")
    }
}

object WithingsWebMapper {
    class MapResult(
        val items: List<MetricObservation>,
        val deletedGroupIds: Set<Long>,
        /** Klíče `skupina:typ` zahozených hodnot; tatáž hodnota ze dvou dotazů se tak počítá jednou. */
        val skipped: Set<String>,
    )

    fun map(
        groups: List<MeasureGroup>,
        userId: Long,
        defaultZone: String,
        config: WithingsWebConfig = WithingsWebConfig(),
    ): MapResult {
        val skipped = LinkedHashSet<String>()
        val out = ArrayList<MetricObservation>()
        val deletedGrpIds = LinkedHashSet<Long>()
        val uidStr = userId.toString()

        // Mapování vah podle času pro případ, že váha a bioimpedance jsou v sousedních skupinách téhož vážení
        val weightsByDateSec = groups
            .filter { it.category == 1 && !it.deleted }
            .mapNotNull { g ->
                val w = g.measures.firstOrNull { it.type == WithingsWebTypes.WEIGHT && (it.position == null || it.position == 7 || it.position == 0) }?.value
                if (w != null) g.date to w else null
            }

        for (g in groups) {
            if (g.category != 1) continue
            if (g.deleted) {
                deletedGrpIds += g.grpId
                continue
            }
            val zone = g.timezone?.takeIf { runCatchingCancellable { java.time.ZoneId.of(it) }.isSuccess } ?: defaultZone
            val quality = config.attribQuality[g.attrib] ?: Quality.OK

            // Celková váha ve skupině (nebo ze stejného vážení ±300 s) pro přepočet absolutní hydratace (kg) na procenta (%)
            val weightInGroup = g.measures.firstOrNull { it.type == WithingsWebTypes.WEIGHT && (it.position == null || it.position == 7 || it.position == 0) }?.value
                ?: weightsByDateSec.firstOrNull { kotlin.math.abs(it.first - g.date) <= 300L }?.second

            // U vah Withings Body Scan / Body Comp mají celotělové bioimpedanční metriky (tuk, svaly, voda, kosti,
            // viscerální tuk, BMR, metabolický věk) position == 7 (Whole Body), zatímco končetiny/trup mají position
            // 1..5, 8..12. Pro každý typ ve skupině vybereme celotělové měření s prioritou: null -> 7 -> 0.
            val wholeBodyMeasures = g.measures
                .filter { it.position == null || it.position == 7 || it.position == 0 }
                .groupBy { it.type }
                .mapValues { (_, list) ->
                    list.minByOrNull { m ->
                        when (m.position) {
                            null -> 0
                            7 -> 1
                            0 -> 2
                            else -> 3
                        }
                    }!!
                }
                .values

            for (m in wholeBodyMeasures) {
                val (type, normValue, ok) = when (m.type) {
                    WithingsWebTypes.WEIGHT -> Triple(MetricType.WEIGHT, m.value, m.value in 10.0..500.0)
                    WithingsWebTypes.FAT_RATIO -> Triple(MetricType.BODY_FAT, m.value, m.value in 1.0..80.0)
                    WithingsWebTypes.FAT_FREE_MASS -> Triple(MetricType.FAT_FREE_MASS, m.value, m.value in 5.0..250.0)
                    WithingsWebTypes.MUSCLE_MASS -> Triple(MetricType.MUSCLE_MASS, m.value, m.value in 5.0..200.0)
                    WithingsWebTypes.BONE_MASS -> Triple(MetricType.BONE_MASS, m.value, m.value in 0.5..15.0)
                    WithingsWebTypes.HYDRATION -> {
                        if (weightInGroup == null || weightInGroup <= 18.0) {
                            skipped += "${g.grpId}:${m.type}"
                            continue
                        }
                        val pct = (m.value / weightInGroup) * 100.0
                        Triple(MetricType.BODY_WATER, pct, pct.isFinite() && pct > 0.0)
                    }
                    WithingsWebTypes.HEART_RATE -> Triple(MetricType.HEART_RATE, m.value, m.value in 30.0..240.0)
                    WithingsWebTypes.SPO2 -> Triple(MetricType.SPO2, m.value, m.value in 50.0..100.0)
                    WithingsWebTypes.PWV -> Triple(MetricType.PULSE_WAVE_VELOCITY, m.value, m.value in 2.0..25.0)
                    WithingsWebTypes.VASCULAR_AGE -> Triple(MetricType.VASCULAR_AGE, m.value, m.value in 10.0..120.0)
                    WithingsWebTypes.VISCERAL_FAT -> Triple(MetricType.VISCERAL_FAT, m.value, m.value in 0.0..50.0)
                    WithingsWebTypes.BMR -> Triple(MetricType.BMR, m.value, m.value in 500.0..6000.0)
                    WithingsWebTypes.METABOLIC_AGE -> Triple(MetricType.METABOLIC_AGE, m.value, m.value in 10.0..120.0)
                    else -> continue
                }
                if (!ok) {
                    skipped += "${g.grpId}:${m.type}"
                    continue
                }
                val ext = "${g.grpId}:${m.type}"
                val start = g.date * 1000L
                val segSuffix = buildSegmentalOriginSuffix(g.measures)
                val baseOrigin = g.deviceId?.let { "withings:web:$it" } ?: "withings:web"
                val effectiveQuality = if (type == MetricType.BODY_WATER && normValue !in Weighings.BODY_WATER_PLAUSIBLE_PCT) {
                    Quality.SUSPECT
                } else {
                    quality
                }
                out += MetricObservation(
                    id = ImportKey.of(Provider.WITHINGS_API, uidStr, ext, listOf(type.name, start.toString())),
                    provider = Provider.WITHINGS_API,
                    accountId = uidStr,
                    externalId = ext,
                    type = type,
                    startUtcMs = start,
                    endUtcMs = null,
                    value = normValue,
                    zoneId = zone,
                    localDate = TimeRules.localDate(start, zone).toString(),
                    quality = effectiveQuality,
                    sourceVersion = 1,
                    origin = if (segSuffix.isNotEmpty() && type in setOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BODY_FAT, MetricType.FAT_FREE_MASS)) {
                        "$baseOrigin$segSuffix"
                    } else {
                        baseOrigin
                    },
                )
            }
        }
        return MapResult(out.distinctBy { it.id }, deletedGrpIds, skipped)
    }

    private fun buildSegmentalOriginSuffix(measures: List<Measure>): String {
        // Pozice podle Withings API: pravá ruka (2), levá ruka (3), trup (12), LEVÁ noha (10), PRAVÁ noha (11).
        val segPositions = listOf(2, 3, 12, 10, 11)
        fun encodeType(t: Int): String {
            val byPos = measures.filter { it.type == t && it.position in segPositions }.associate { it.position!! to it.value }
            if (byPos.isEmpty()) return ""
            return segPositions.mapNotNull { p -> byPos[p]?.let { v -> "$p=${"%.2f".format(java.util.Locale.US, v)}" } }.joinToString(",")
        }
        val mStr = encodeType(WithingsWebTypes.SEGMENT_MUSCLE)
        val fStr = encodeType(WithingsWebTypes.SEGMENT_FAT)
        val ffmStr = encodeType(WithingsWebTypes.SEGMENT_FAT_FREE)
        return buildString {
            if (mStr.isNotEmpty()) append("|segm:").append(mStr)
            if (fStr.isNotEmpty()) append("|segf:").append(fStr)
            if (ffmStr.isNotEmpty()) append("|segffm:").append(ffmStr)
        }
    }

    fun mapEcgSummaries(
        summaries: List<WithingsEcgSummary>,
        userId: Long,
        defaultZone: String,
        heartRatesBySec: Map<Long, Double> = emptyMap(),
    ): List<MetricObservation> {
        val uidStr = userId.toString()
        val out = ArrayList<MetricObservation>()
        for (s in summaries) {
            val start = s.timestampSec * 1000L
            val matchedHr = heartRatesBySec.entries
                .firstOrNull { kotlin.math.abs(it.key - s.timestampSec) <= 300L }
                ?.value
            val hrValue = s.heartRate?.toDouble() ?: matchedHr
            val hrInfo = s.heartRate ?: matchedHr?.toInt() ?: 0
            val afibClass = EcgAfibClassification.fromWithingsCode(s.afibClassification)
            val afibInfo = s.afibClassification ?: -1
            val localDate = TimeRules.localDate(start, defaultZone).toString()
            val origin = "withings:ecg:sig=${s.signalId}:afib=$afibInfo:hr=$hrInfo"

            fun addMetric(suffix: String, type: MetricType, value: Double) {
                if (!value.isFinite()) return
                val ext = "ecg:${s.signalId}:$suffix"
                out += MetricObservation(
                    id = ImportKey.of(Provider.WITHINGS_API, uidStr, ext, listOf(type.name, start.toString())),
                    provider = Provider.WITHINGS_API,
                    accountId = uidStr,
                    externalId = ext,
                    type = type,
                    startUtcMs = start,
                    endUtcMs = null,
                    value = value,
                    zoneId = defaultZone,
                    localDate = localDate,
                    quality = Quality.OK,
                    sourceVersion = 1,
                    origin = origin,
                )
            }

            addMetric("afib", MetricType.ECG_AFIB, afibClass.code)
            hrValue?.let { addMetric("hr", MetricType.ECG_HR, it) }
            s.qtcMs?.let { addMetric("qtc", MetricType.ECG_QTC, it) }
            s.qrsMs?.let { addMetric("qrs", MetricType.ECG_QRS, it) }
        }
        return out
    }
}

/**
 * Dílčí oblasti, které se čtou vedle vážení vlastním požadavkem. Selhání jedné z nich nesmí zastavit import váhy,
 * ale ani zůstat neviditelné: [warningKey] se zapíše do `Batch.warnings` (`Partial:` ve stavu synchronizace).
 */
enum class WithingsSubArea(val warningKey: String) {
    ECG("ECG"),
    DAILY_ACTIVITY("STEPS"),
    SLEEP("SLEEP"),
    WORKOUTS("WORKOUTS");

    companion object {
        /** Dílčí oblasti, které se podle uloženého stavu (`AreaState.lastError`) při poslední synchronizaci nenačetly. */
        fun failedIn(lastError: String?): List<WithingsSubArea> {
            if (lastError == null || !lastError.startsWith(PARTIAL_PREFIX)) return emptyList()
            val keys = lastError.removePrefix(PARTIAL_PREFIX).split(',').map { it.substringBefore('=').trim() }
            return entries.filter { it.warningKey in keys }
        }
    }
}

/**
 * Čas posledního úspěšného čtení každé dílčí oblasti. Společný kurzor se posouvá i tehdy, když dílčí požadavek
 * selže; bez vlastního času by se po delším výpadku (delším než překryv) zmeškané dny už nikdy nevyžádaly.
 */
interface WithingsSubAreaStore {
    fun lastGoodMs(area: WithingsSubArea): Long?
    fun markGood(area: WithingsSubArea, atMs: Long)
}

/** Výchozí úložiště pro testy a jednorázové použití; aplikace předává trvalé. */
class InMemoryWithingsSubAreaStore : WithingsSubAreaStore {
    private val lastGood = java.util.concurrent.ConcurrentHashMap<WithingsSubArea, Long>()
    override fun lastGoodMs(area: WithingsSubArea): Long? = lastGood[area]
    override fun markGood(area: WithingsSubArea, atMs: Long) { lastGood[area] = atMs }
}

/**
 * Plnohodnotný `AreaFetcher` pro `SyncEngine` nad přihlášenou webovou relací Withings (`scalews.withings.com`).
 * - Čte časové okno `[fromMs, nowMs]` (s překryvem z `SyncEngine`),
 * - Při inkrementální synchronizaci čte také `lastupdate` pro zachycení zpětných oprav a explicitně smazaných skupin (`deleted`),
 * - Generuje tombstony pro záznamy, které v okně zmizely nebo mají příznak `deleted`,
 * - Aplikuje uživatelská vyloučení (`MeasurementExclusions`) a potvrzení „Moje“ (`MeasurementConfirmations`),
 * - Při odmítnuté relaci požádá jednou o novou ([onRefreshFallback]); sám ji neprodlužuje,
 * - Selhání EKG, denní aktivity, spánku a tréninků hlásí jako varování dávky a čte je znovu od jejich posledního
 *   úspěchu ([WithingsSubAreaStore]).
 */
class WithingsWebFetcher(
    private val client: WithingsWebClient,
    private val sessionProvider: () -> WithingsWebSession?,
    private val onSessionRenewed: (WithingsWebSession) -> Unit = {},
    private val defaultZone: String,
    private val existingIds: (Long, Long) -> Set<String>,
    private val exclusions: MeasurementExclusions = MeasurementExclusions { false },
    private val confirmations: MeasurementConfirmations = MeasurementConfirmations { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val initialDays: Int = 730, // 2 roky historie při prvním importu
    private val initialWatchDays: Int = 90,
    private val config: WithingsWebConfig = WithingsWebConfig(),
    private val existingHeartRates: () -> Map<Long, Double> = { emptyMap() },
    private val onRefreshFallback: (() -> WithingsWebSession?)? = null,
    private val existingIdsByGrpIds: (Set<Long>) -> Set<String> = { emptySet() },
    private val onWorkouts: (List<Activity>) -> Unit = {},
    private val subAreas: WithingsSubAreaStore = InMemoryWithingsSubAreaStore(),
    /** Počet vážení, položek a zahozených hodnot a kódy chyb do diagnostiky (`WEIGHT=2,SLEEP=err2554,DROPPED=0`); žádné hodnoty ani ID. */
    private val onSubAreaTrace: (String) -> Unit = {},
    /** Značky právě staženého; platí, až když se dávka uloží. */
    private val onSeen: (WithingsSeen) -> Unit = {},
) : AreaFetcher {
    override fun fetch(area: SyncArea, sinceMs: Long?): Batch {
        if (area != SyncArea.WEIGHT) return Batch(emptyList(), sinceMs ?: nowMs())
        val s = sessionProvider() ?: throw ProviderError.NotConfigured(tr("Withings webová relace není připojena", "The Withings web session is not connected"))
        if (!s.isConnected()) throw ProviderError.Unauthorized()

        val now = nowMs()
        val fromMs = sinceMs ?: (now - initialDays.toLong() * 86_400_000L)
        val fromSec = (fromMs / 1000L).coerceAtLeast(0L)
        val toSec = (now / 1000L).coerceAtLeast(fromSec)
        val zone = s.primaryUserTimezone?.takeIf { runCatchingCancellable { java.time.ZoneId.of(it) }.isSuccess } ?: defaultZone

        val windowGroups = client.getMeasures(
            cookies = s.cookies,
            userId = s.primaryUserId,
            startDateSec = fromSec,
            endDateSec = toSec,
            sessionToken = s.sessionToken
        )
        val windowMapped = WithingsWebMapper.map(windowGroups, s.primaryUserId, zone, config)

        val modGroups = if (sinceMs != null) {
            client.getMeasures(
                cookies = s.cookies,
                userId = s.primaryUserId,
                lastUpdateSec = fromSec,
                sessionToken = s.sessionToken
            )
        } else null
        val modifiedMapped = modGroups?.let { WithingsWebMapper.map(it, s.primaryUserId, zone, config) }

        val hrBySec = existingHeartRates() + (windowMapped.items + modifiedMapped?.items.orEmpty())
            .filter { it.type == MetricType.HEART_RATE }
            .associate { (it.startUtcMs / 1000L) to it.value }

        // Dílčí oblasti: selhání se nezahazuje. Dávka se uloží, ale nese varování (stav „Partial:“ místo zelené)
        // a oblast si pamatuje svůj poslední úspěch, aby se po obnovení dočetlo vše zmeškané.
        val warnings = ArrayList<String>()
        val trace = ArrayList<String>()
        fun <T> subArea(area: WithingsSubArea, result: Result<List<T>>): List<T> = result.fold(
            onSuccess = {
                subAreas.markGood(area, now)
                trace += "${area.warningKey}=${it.size}"
                it
            },
            onFailure = { e ->
                warnings += "${area.warningKey}=${(e as? ProviderError)?.errorCode ?: "Server"}"
                trace += "${area.warningKey}=err${(e as? ProviderError.Server)?.code ?: (e as? ProviderError)?.errorCode ?: "Data"}"
                emptyList()
            },
        )

        // Seznam EKG se čte celý (všechny stránky); úspěch = úplný seznam, jen pak se EKG rekonciliuje.
        val heartResult = client.getHeartList(
            cookies = s.cookies,
            userId = s.primaryUserId,
            sessionToken = s.sessionToken
        ).map { ecgs ->
            WithingsWebMapper.mapEcgSummaries(ecgs, s.primaryUserId, zone, hrBySec)
        }
        val heartOk = heartResult.isSuccess
        val ecgItems = subArea(WithingsSubArea.ECG, heartResult)

        // Hodinky / spánkové senzory Withings (v2/measure getactivity, v2/activity getbyuserid).
        // Volitelné – selhání či prázdná odpověď u účtů bez hodinek nesmí ovlivnit váhu ani tvořit tombstony.
        val uidStr = s.primaryUserId.toString()
        val watchFloorMs = now - initialWatchDays.toLong() * 86_400_000L
        fun watchStartYmd(area: WithingsSubArea): String {
            val sinceLastGood = subAreas.lastGoodMs(area)?.minus(WATCH_OVERLAP_MS) ?: Long.MIN_VALUE
            return WithingsWatchMapper.formatYmd(maxOf(watchFloorMs, minOf(fromMs, sinceLastGood)), zone)
        }
        val endYmd = WithingsWatchMapper.formatYmd(now, zone)
        val days = client.getDailyActivities(s.cookies, s.primaryUserId, watchStartYmd(WithingsSubArea.DAILY_ACTIVITY), endYmd, s.sessionToken)
        val dailyObs = subArea(WithingsSubArea.DAILY_ACTIVITY, days.map { WithingsWatchMapper.mapDailyActivities(it, uidStr, zone) })
        // Noci a tréninky vrací web v jednom seznamu, proto jeden dotaz od staršího z obou začátků (datum YYYY-MM-DD).
        val seriesStartYmd = minOf(watchStartYmd(WithingsSubArea.SLEEP), watchStartYmd(WithingsSubArea.WORKOUTS))
        val series = client.getSleepAndWorkouts(s.cookies, s.primaryUserId, seriesStartYmd, endYmd, s.sessionToken)
        val sleepObs = WithingsWatchMapper.mapSleepSummaries(
            subArea(WithingsSubArea.SLEEP, series.map { it.first }), uidStr, zone,
        )
        val (workouts, workoutObs) = WithingsWatchMapper.mapWorkouts(
            subArea(WithingsSubArea.WORKOUTS, series.map { it.second }), uidStr, zone,
        )
        val dayList = days.getOrDefault(emptyList())
        val (nightList, workoutList) = series.getOrDefault(emptyList<WithingsSleepSummary>() to emptyList())
        val keepMs = now - WithingsNews.KEEP_MS
        onSeen(
            WithingsSeen(
                marks = WithingsNews.measureMarks(windowGroups + modGroups.orEmpty(), keepMs / 1000L) +
                    WithingsNews.watchMarks(dayList, nightList, workoutList, WithingsWatchMapper.formatYmd(keepMs, zone), keepMs / 1000L),
                hasWatch = dayList.any { (it.steps ?: 0) > 0 } || nightList.isNotEmpty() || workoutList.isNotEmpty() ||
                    s.seen.hasWatch && (days.isFailure || series.isFailure),
            ),
        )
        val weighings = (windowMapped.items + modifiedMapped?.items.orEmpty()).filter { it.type == MetricType.WEIGHT }.distinctBy { it.id }
        val dropped = windowMapped.skipped + modifiedMapped?.skipped.orEmpty()
        onSubAreaTrace("WEIGHT=${weighings.size},${trace.joinToString(",")},DROPPED=${dropped.size}")
        if (workouts.isNotEmpty()) onWorkouts(workouts)

        // Sloučíme položky (při kolizi vyhrává novější z modifiedMapped)
        val mergedById = LinkedHashMap<String, MetricObservation>()
        windowMapped.items.forEach { mergedById[it.id] = it }
        modifiedMapped?.items?.forEach { mergedById[it.id] = it }
        ecgItems.forEach { mergedById[it.id] = it }
        dailyObs.forEach { mergedById[it.id] = it }
        sleepObs.forEach { mergedById[it.id] = it }
        workoutObs.forEach { mergedById[it.id] = it }

        val allDeletedGrpIds = windowMapped.deletedGroupIds + (modifiedMapped?.deletedGroupIds ?: emptySet())
        val existingInWindow = existingIds(fromMs, now)

        // 1. Tombstony z porovnání okna (hodinkové záznamy a při selhání v2/heart i ecg:* nikdy nerekoncilujeme jako smazané)
        val existingForReconcile = existingInWindow.filterNot { id ->
            id.contains("|id:act:") ||
                id.contains("|id:sleep:") ||
                id.contains("|id:wkt:") ||
                (!heartOk && id.contains("|id:ecg:"))
        }.toSet()
        val fetchedIdsInWindow = (windowMapped.items.map { it.id } + modifiedMapped?.items.orEmpty().map { it.id } + ecgItems.map { it.id }).toSet()
        val windowTombstones = if (windowMapped.items.isEmpty()) {
            emptyList()
        } else {
            Reconcile.tombstones(existingForReconcile, fetchedIdsInWindow)
        }

        // 2. Explicitní tombstony ze skupin označených serverem jako `deleted` (bez časového okna)
        val explicitDeletedTombstones = if (allDeletedGrpIds.isNotEmpty()) {
            val outsideWindowPool = existingIdsByGrpIds(allDeletedGrpIds)
            val pool = (existingInWindow + outsideWindowPool).distinct()
            pool.filter { existingId ->
                allDeletedGrpIds.any { grpId -> existingId.contains("|id:$grpId:") }
            }
        } else emptyList()

        val allTombstones = (windowTombstones + explicitDeletedTombstones).distinct()
        val finalItems = ImportFilter.apply(mergedById.values.toList(), exclusions, confirmations)

        return Batch(finalItems, now, allTombstones, warnings)
    }

    override fun refreshSession() {
        val renewed = runCatchingCancellable { onRefreshFallback?.invoke() }.getOrNull()
        if (renewed?.isConnected() != true) throw ProviderError.Unauthorized()
        onSessionRenewed(renewed)
    }
}
