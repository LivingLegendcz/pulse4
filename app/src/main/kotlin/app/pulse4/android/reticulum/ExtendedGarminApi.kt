package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import app.pulse4.android.di.GarminWeighIn
import app.pulse4.android.di.GarminFileApi
import app.pulse4.android.di.GarminWeightApi
import app.pulse4.android.di.WatchCalendarApi
import app.pulse4.android.net.readBytesBounded
import app.pulse4.android.net.readStringBounded
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.PLog
import app.pulse4.domain.TrimWindow
import app.pulse4.domain.tr
import app.pulse4.provider.ProviderError
import app.pulse4.training.GarminWorkoutApi
import app.pulse4.training.GarminWorkoutMapper
import app.pulse4.training.RemoteScheduled
import app.pulse4.training.RemoteWorkout
import app.pulse4.training.Workout
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

sealed interface LoginResult {
    data object Ok : LoginResult
    data object NeedsMfa : LoginResult
}

sealed interface RefreshResult {
    data class Ok(val tokens: GarminExtTokens) : RefreshResult
    data class Transient(val retryAfterMs: Long = 60_000L) : RefreshResult
    data object Revoked : RefreshResult
}

@Serializable
data class GarminExtTokens(
    val oauth1Token: String = "",
    val oauth1Secret: String = "",
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val refreshExpiresAtMs: Long? = null,
    val email: String? = null,
    val clientId: String = "GARMIN_CONNECT_MOBILE_ANDROID_DI_2025Q2"
)

/**
 * Generátor OAuth 1.0 (RFC 5849) autorizační hlavičky pro Garmin Connect API.
 */
object OAuth1Signer {
    private const val CONSUMER_KEY = "fc3e99d2-118c-44b8-8ae3-03370dde24c0"
    private const val CONSUMER_SECRET = "E08WAR897WEy2knn7aFBrvegVAf0AFdWBBF"

    fun generateHeader(
        method: String,
        url: String,
        token: String? = null,
        tokenSecret: String? = null,
        extraParams: Map<String, String> = emptyMap(),
        consumerKey: String = CONSUMER_KEY,
        consumerSecret: String = CONSUMER_SECRET
    ): String {
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val timestamp = (System.currentTimeMillis() / 1000).toString()

        val oauthParams = mutableMapOf(
            "oauth_consumer_key" to consumerKey,
            "oauth_nonce" to nonce,
            "oauth_signature_method" to "HMAC-SHA1",
            "oauth_timestamp" to timestamp,
            "oauth_version" to "1.0"
        )
        if (!token.isNullOrBlank()) {
            oauthParams["oauth_token"] = token
        }

        val uri = URI(url)
        val allParams = TreeMap<String, String>()
        uri.rawQuery?.split('&')?.filter { it.isNotEmpty() }?.forEach { param ->
            val parts = param.split('=', limit = 2)
            val k = percentEncode(URLDecoder.decode(parts[0], "UTF-8"))
            val v = if (parts.size > 1) percentEncode(URLDecoder.decode(parts[1], "UTF-8")) else ""
            allParams[k] = v
        }
        for ((k, v) in extraParams) allParams[percentEncode(k)] = percentEncode(v)
        for ((k, v) in oauthParams) allParams[percentEncode(k)] = percentEncode(v)

        val paramString = allParams.entries.joinToString("&") { "${it.key}=${it.value}" }
        val baseUrl = "${uri.scheme}://${uri.authority}${uri.path}"
        val baseString = "${method.uppercase()}&${percentEncode(baseUrl)}&${percentEncode(paramString)}"
        val signingKey = "${percentEncode(consumerSecret)}&${percentEncode(tokenSecret.orEmpty())}"

        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(signingKey.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val signatureBytes = mac.doFinal(baseString.toByteArray(Charsets.UTF_8))
        val signature = java.util.Base64.getEncoder().encodeToString(signatureBytes)
        oauthParams["oauth_signature"] = signature

        return "OAuth " + oauthParams.entries.joinToString(", ") {
            """${percentEncode(it.key)}="${percentEncode(it.value)}""""
        }
    }

    fun percentEncode(s: String): String =
        URLEncoder.encode(s, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
}

/**
 * Konektor pro Garmin Connect API (zápis a plánování tréninků, stahování FIT a telemetrie).
 * Heslo se nikdy neukládá; relace žije v uložených tokenech (šifrovaně přes Android Keystore).
 * Autentizace využívá moderní DI-OAuth2 protokol (GARMIN_CONNECT_MOBILE_ANDROID_DI_2025Q2)
 * se záložním mechanizmem OAuth 1.0 pro starší relace.
 */
internal interface GarminSecretStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun delete(key: String)
}

/** Změny uložené aktivity v účtu Garmin Connect. */
interface GarminActivityEditApi {
    /**
     * Změní jen vyjmenovaná pole téže aktivity (`PUT /activity-service/activity/{id}`, stejné volání jako editor na
     * webu Garminu). Číslo aktivity zůstává, takže nemůže vzniknout druhá, a opakování téhož volání nic nepřidá.
     */
    fun updateActivity(activityId: String, fields: JsonObject)

    /** Typy aktivit, které účet zná (`typeId`, `typeKey`, `parentTypeId`). */
    fun activityTypes(): List<JsonObject>
    fun activitySummary(activityId: String): JsonObject?

    /**
     * Ořízne tutéž aktivitu na [window], `null` = vrátí původní délku. Stejné volání jako „Oříznout“ a „Obnovit
     * původní“ na webu Garminu (`PUT /activity-service/activity/{id}/reconstruct`); číslo aktivity zůstává.
     */
    fun trimActivity(activityId: String, window: TrimWindow?)

    /**
     * Smaže aktivitu z účtu, nevratně (`DELETE /activity-service/activity/{id}`, adresa podle veřejných klientů Garmin
     * Connect; na skutečném účtu neověřeno). Opakování skončí odpovědí 404, tedy smazáno.
     */
    fun deleteActivity(activityId: String)
}

class ExtendedGarminApi internal constructor(
    private val secretStorage: GarminSecretStorage,
    private val ssoBaseUrl: String = SSO_BASE_URL,
    private val diTokenUrl: String = DI_TOKEN_URL,
    private val connectApiBaseUrl: String = "https://connectapi.garmin.com",
) : GarminWorkoutApi, GarminActivityEditApi, WatchCalendarApi, GarminWeightApi, GarminFileApi {
    constructor(context: Context, secrets: SecretStore) : this(
        secretStorage = object : GarminSecretStorage {
            override fun getString(key: String): String? = secrets.getString(key)
            override fun putString(key: String, value: String) = secrets.putString(key, value)
            override fun delete(key: String) = secrets.delete(key)
        }
    )

    companion object {
        private const val TAG = "ExtendedGarminApi"
        private const val MAX_SSO_BODY_BYTES = 2 * 1024 * 1024
        private const val MAX_API_BODY_BYTES = 10 * 1024 * 1024
        private const val WORKOUT_PAGE_SIZE = 100
        private const val MAX_WORKOUTS_LISTED = 1000
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_ACCEPTED = 202
        private const val HTTP_JOB_TIMEOUT = 408
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNPROCESSABLE = 422
        private val WEIGH_IN_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT)
        private const val JOB_MIN_DELAY_MS = 100L
        private const val JOB_DELAY_MS = 2_000L
        private const val JOB_LIMIT_MS = 20_000L
        private const val MAX_FIT_BODY_BYTES = 50 * 1024 * 1024
        private const val SSO_BASE_URL = "https://sso.garmin.com/sso"
        private const val DI_TOKEN_URL = "https://diauth.garmin.com/di-oauth2-service/oauth/token"
        private const val DI_GRANT_TYPE = "https://connectapi.garmin.com/di-oauth2-service/oauth/grant/service_ticket"
        private val DI_CLIENT_IDS = listOf(
            "GARMIN_CONNECT_MOBILE_ANDROID_DI_2025Q2",
            "GARMIN_CONNECT_MOBILE_ANDROID_DI_2024Q4",
            "GARMIN_CONNECT_MOBILE_ANDROID_DI"
        )
        private const val SSO_USER_AGENT = "Mozilla/5.0 (Linux; Android 14; M2007J20CG) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        private const val CONNECT_MOBILE_USER_AGENT = "com.garmin.android.apps.connectmobile"
        internal const val KEY_REFRESH_BLOCKED_UNTIL = "garmin.ext.refresh_blocked_until_ms"
        internal const val KEY_REFRESH_FAILURES = "garmin.ext.refresh_failures"
        internal const val KEY_LOGIN_FAILURES = "garmin.ext.login_failures"
        internal const val KEY_LOGIN_COOLDOWN_UNTIL = "garmin.ext.login_cooldown_until_ms"
        private const val MIN_REFRESH_BACKOFF_MS = 60_000L
        private const val MAX_REFRESH_BACKOFF_MS = 3_600_000L
        private const val MAX_LOGIN_FAILURES = 2
        private const val LOGIN_COOLDOWN_MS = 15 * 60_000L
        private val TICKET_QUERY_REGEX = Regex("""(?:\?|&|#)ticket=(ST-[A-Za-z0-9_-]+)""")
        private val TICKET_JSON_REGEX = Regex("""serviceTicketId"?\s*[:=]\s*"(ST-[A-Za-z0-9_-]+)"""")
        private val TICKET_ALT_REGEX = Regex("""\bticket=(ST-[A-Za-z0-9_-]+)""")

        internal fun extractTicket(body: String, requestUrl: String): String? =
            TICKET_QUERY_REGEX.find(requestUrl)?.groupValues?.get(1)
                ?: TICKET_QUERY_REGEX.find(body)?.groupValues?.get(1)
                ?: TICKET_JSON_REGEX.find(body)?.groupValues?.get(1)
                ?: TICKET_ALT_REGEX.find(body)?.groupValues?.get(1)

        internal enum class SsoLoginClassification { TICKET, MFA, RATE_LIMITED, UNAUTHORIZED, UNKNOWN }

        internal fun classifySsoLoginResponse(
            code: Int,
            body: String,
            finalUrl: String,
            hasTicket: Boolean,
        ): SsoLoginClassification {
            if (code == 429 || code == 403) return SsoLoginClassification.RATE_LIMITED
            if (hasTicket) return SsoLoginClassification.TICKET
            if (finalUrl.contains("verifyMFA", ignoreCase = true) ||
                body.contains("loginEnterMfaCode") || body.contains("needs_mfa") ||
                body.contains("mfaMethod") || body.contains("setupEnterMfaCode") ||
                body.contains("mfa-code")
            ) {
                return SsoLoginClassification.MFA
            }
            if (code == 401 || body.contains("Invalid credentials", ignoreCase = true) ||
                body.contains("incorrect", ignoreCase = true) || body.contains("locked", ignoreCase = true)
            ) {
                return SsoLoginClassification.UNAUTHORIZED
            }
            return SsoLoginClassification.UNKNOWN
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val cookieStore = mutableListOf<Cookie>()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(cookieStore) {
                for (c in cookies) {
                    cookieStore.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                    cookieStore.add(c)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            synchronized(cookieStore) {
                cookieStore.removeAll { it.expiresAt <= now }
                return cookieStore.filter { it.matches(url) }
            }
        }
    }

    /** Bezpečnostní audit L3: hosty, které smí klient (i po redirectu) navštívit. */
    private val allowedHosts: Set<String> = buildSet {
        addAll(listOf("sso.garmin.com", "connectapi.garmin.com", "diauth.garmin.com", "connect.garmin.com"))
        listOf(ssoBaseUrl, diTokenUrl, connectApiBaseUrl).forEach { base ->
            runCatchingCancellable { base.toHttpUrl().host }.getOrNull()?.let(::add)
        }
    }
    private val configuredHosts: Set<String> = listOf(ssoBaseUrl, diTokenUrl, connectApiBaseUrl)
        .mapNotNull { runCatchingCancellable { it.toHttpUrl().host }.getOrNull() }
        .toSet()

    private fun isAllowedGarminUrl(url: HttpUrl): Boolean =
        url.host in allowedHosts && (url.isHttps || url.host in configuredHosts)

    private val http = OkHttpClient.Builder()
        // Na každém síťovém hopu (i redirectu) jen HTTPS a hosty Garminu, stejně jako u Withings (Audit H-10).
        .addNetworkInterceptor { chain ->
            if (!isAllowedGarminUrl(chain.request().url)) {
                throw IOException("Blocked redirect to untrusted host")
            }
            chain.proceed(chain.request())
        }
        .cookieJar(cookieJar)
        .callTimeout(45, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    private val safeIdRegex = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val safeDateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    private fun requireSafeId(value: String, label: String): String {
        val trimmed = value.trim()
        require(safeIdRegex.matches(trimmed)) { "Invalid Garmin $label" }
        return trimmed
    }

    private fun requireSafeDate(value: String): String {
        val trimmed = value.trim()
        require(safeDateRegex.matches(trimmed)) { "Invalid Garmin date" }
        return trimmed
    }

    private var pendingMfaCsrf: String? = null
    private var pendingMfaEmail: String? = null

    fun hasPendingMfa(): Boolean = !pendingMfaCsrf.isNullOrBlank()

    private fun extractHiddenInputs(html: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val inputRegex = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
        val typeHidden = Regex("""\btype\s*=\s*["']hidden["']""", RegexOption.IGNORE_CASE)
        val nameAttr = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val valAttr = Regex("""\bvalue\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        for (match in inputRegex.findAll(html)) {
            val tag = match.value
            if (!typeHidden.containsMatchIn(tag)) continue
            val name = nameAttr.find(tag)?.groupValues?.getOrNull(1)?.trim() ?: continue
            if (name.isEmpty()) continue
            out[name] = valAttr.find(tag)?.groupValues?.getOrNull(1) ?: ""
        }
        return out
    }

    private fun extractCsrfToken(html: String): String? {
        extractHiddenInputs(html)["_csrf"]?.takeIf { it.isNotBlank() }?.let { return it }
        val metaRegex = Regex("""<meta\b[^>]*name\s*=\s*["']_csrf["'][^>]*content\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        metaRegex.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { return it }
        val inlineRegex = Regex("""["']_csrf["']\s*[:=]\s*["']([^"']+)["']""")
        return inlineRegex.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun ssoEmbedUrl(): String = "${ssoBaseUrl.trimEnd('/')}/embed"
    private fun ssoSigninUrl(): String = "${ssoBaseUrl.trimEnd('/')}/signin"

    private fun buildEmbedUrl(): HttpUrl =
        ssoEmbedUrl().toHttpUrl().newBuilder()
            .addQueryParameter("id", "gauth-widget")
            .addQueryParameter("embedWidget", "true")
            .addQueryParameter("gauthHost", ssoBaseUrl)
            .build()

    private fun buildSigninUrl(): HttpUrl =
        ssoSigninUrl().toHttpUrl().newBuilder()
            .addQueryParameter("id", "gauth-widget")
            .addQueryParameter("embedWidget", "true")
            .addQueryParameter("gauthHost", ssoEmbedUrl())
            .addQueryParameter("service", ssoEmbedUrl())
            .addQueryParameter("source", ssoEmbedUrl())
            .addQueryParameter("redirectAfterAccountLoginUrl", ssoEmbedUrl())
            .addQueryParameter("redirectAfterAccountCreationUrl", ssoEmbedUrl())
            .build()

    fun loginPassword(email: String, password: String): LoginResult = call(mutating = false) {
        val now = System.currentTimeMillis()
        val cooldownUntil = secretStorage.getString(KEY_LOGIN_COOLDOWN_UNTIL)?.toLongOrNull() ?: 0L
        if (now < cooldownUntil) {
            throw ProviderError.RateLimited(((cooldownUntil - now) / 1000L).coerceAtLeast(1L))
        }
        val cleanEmail = email.trim()
        PLog.d(TAG) { "Starting Garmin SSO login" }
        pendingMfaCsrf = null
        pendingMfaEmail = cleanEmail
        synchronized(cookieStore) { cookieStore.clear() }

        // 1. GET embed page to initialize cookies
        val embedUrl = buildEmbedUrl()
        val embedReq = Request.Builder()
            .url(embedUrl)
            .header("User-Agent", SSO_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "cs-CZ,cs;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()
        http.newCall(embedReq).execute().use { embedRes ->
            PLog.d(TAG) { "SSO embed response code: ${embedRes.code}" }
            if (embedRes.code == 429 || embedRes.code == 403) {
                throw ProviderError.RateLimited(null)
            }
        }

        // 2. GET signin page to obtain CSRF token and hidden form inputs
        val signinUrl = buildSigninUrl()
        val signinGetReq = Request.Builder()
            .url(signinUrl)
            .header("User-Agent", SSO_USER_AGENT)
            .header("Referer", embedUrl.toString())
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "cs-CZ,cs;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()
        val signinGetHtml = http.newCall(signinGetReq).execute().use { signinGetRes ->
            val html = signinGetRes.body.readStringBounded(MAX_SSO_BODY_BYTES)
            PLog.d(TAG) { "SSO signin GET response code: ${signinGetRes.code}, body length: ${html.length}" }
            if (signinGetRes.code == 429 || signinGetRes.code == 403) {
                throw ProviderError.RateLimited(null)
            }
            html
        }

        val hiddenInputs = extractHiddenInputs(signinGetHtml)
        val csrf = extractCsrfToken(signinGetHtml).orEmpty()
        if (csrf.isBlank()) {
            PLog.w(TAG) { "Failed to extract CSRF token from signin page" }
            throw ProviderError.Network(tr("Garmin SSO nevrátil CSRF token (zkuste znovu)", "Garmin SSO did not return a CSRF token (try again)"))
        }

        // Anti-WAF pause
        try { Thread.sleep(700) } catch (_: InterruptedException) {}

        // 3. POST credentials (včetně případných dalších skrytých polí formuláře)
        val formBuilder = FormBody.Builder()
            .add("username", cleanEmail)
            .add("password", password)
            .add("embed", "true")
            .add("_csrf", csrf)
        hiddenInputs.forEach { (k, v) ->
            if (k !in setOf("username", "password", "embed", "_csrf") && k.isNotBlank()) {
                formBuilder.add(k, v)
            }
        }

        val loginReq = Request.Builder()
            .url(signinUrl)
            .post(formBuilder.build())
            .header("User-Agent", SSO_USER_AGENT)
            .header("Referer", signinUrl.toString())
            .header("Origin", "https://sso.garmin.com")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "cs-CZ,cs;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()

        val (loginCode, loginBody, finalUrl) = http.newCall(loginReq).execute().use { loginRes ->
            Triple(loginRes.code, loginRes.body.readStringBounded(MAX_SSO_BODY_BYTES), loginRes.request.url.toString())
        }
        PLog.d(TAG) { "SSO signin POST response code: $loginCode" }

        val ticket = extractTicket(loginBody, finalUrl)
        when (classifySsoLoginResponse(loginCode, loginBody, finalUrl, ticket != null)) {
            SsoLoginClassification.RATE_LIMITED -> {
                PLog.w(TAG) { "Garmin SSO rate limited or WAF blocked (HTTP $loginCode)" }
                throw ProviderError.RateLimited(null)
            }
            SsoLoginClassification.TICKET -> {
                secretStorage.delete(KEY_LOGIN_FAILURES)
                secretStorage.delete(KEY_LOGIN_COOLDOWN_UNTIL)
                PLog.d(TAG) { "Garmin SSO login succeeded" }
                finishLoginWithTicket(ticket!!, cleanEmail)
                pendingMfaEmail = null
                return@call LoginResult.Ok
            }
            SsoLoginClassification.MFA -> {
                PLog.d(TAG) { "Garmin SSO requires MFA" }
                pendingMfaCsrf = extractCsrfToken(loginBody) ?: csrf
                triggerMfaEmailIfNeeded(loginBody)
                return@call LoginResult.NeedsMfa
            }
            SsoLoginClassification.UNAUTHORIZED -> {
                val failures = (secretStorage.getString(KEY_LOGIN_FAILURES)?.toIntOrNull() ?: 0) + 1
                secretStorage.putString(KEY_LOGIN_FAILURES, failures.toString())
                if (failures >= MAX_LOGIN_FAILURES) {
                    secretStorage.putString(KEY_LOGIN_COOLDOWN_UNTIL, (System.currentTimeMillis() + LOGIN_COOLDOWN_MS).toString())
                }
                PLog.w(TAG) { "Garmin SSO credentials rejected (HTTP $loginCode)" }
                throw ProviderError.Unauthorized()
            }
            SsoLoginClassification.UNKNOWN -> {
                PLog.w(TAG) { "Service ticket not found in login response (HTTP $loginCode, body length: ${loginBody.length})" }
                throw ProviderError.Unauthorized()
            }
        }
    }

    private fun triggerMfaEmailIfNeeded(html: String) {
        if (html.contains("codeSentTo")) return
        val methodMatch = Regex("""var\s+mfaMethod\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1) ?: return
        if (methodMatch.equals("email", ignoreCase = true) || methodMatch.equals("sms", ignoreCase = true)) {
            val guid = Regex("""var\s+customerGuid\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1).orEmpty()
            val locale = Regex("""var\s+locale\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1) ?: "en-US"
            val payload = buildJsonObject {
                put("customerGuid", guid)
                put("mfaMethod", methodMatch)
                put("locale", locale)
            }.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("${ssoBaseUrl.trimEnd('/')}/verifyMFA/mfaCode?clientId=gauth-widget")
                .header("Referer", buildSigninUrl().toString())
                .header("Origin", "https://sso.garmin.com")
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", SSO_USER_AGENT)
                .post(payload)
                .build()
            runCatchingCancellable { http.newCall(req).execute().close() }
        }
    }

    fun resumeMfa(code: String): LoginResult = call(mutating = false) {
        val csrf = pendingMfaCsrf ?: throw ProviderError.Unauthorized()
        val cleanedCode = code.trim().replace(" ", "").replace("-", "")
        if (cleanedCode.isBlank()) throw ProviderError.Unauthorized()
        val mfaUrl = ssoBaseUrl.toHttpUrl().newBuilder()
            .addPathSegment("verifyMFA")
            .addPathSegment("loginEnterMfaCode")
            .addQueryParameter("id", "gauth-widget")
            .addQueryParameter("embedWidget", "true")
            .addQueryParameter("gauthHost", ssoEmbedUrl())
            .addQueryParameter("service", ssoEmbedUrl())
            .addQueryParameter("source", ssoEmbedUrl())
            .addQueryParameter("redirectAfterAccountLoginUrl", ssoEmbedUrl())
            .addQueryParameter("redirectAfterAccountCreationUrl", ssoEmbedUrl())
            .build()

        val mfaForm = FormBody.Builder()
            .add("mfa-code", cleanedCode)
            .add("embed", "true")
            .add("_csrf", csrf)
            .add("fromPage", "setupEnterMfaCode")
            .build()

        val mfaReq = Request.Builder()
            .url(mfaUrl)
            .post(mfaForm)
            .header("User-Agent", SSO_USER_AGENT)
            .header("Referer", buildSigninUrl().toString())
            .header("Origin", "https://sso.garmin.com")
            .build()

        val (mfaCode, mfaBody, finalUrl) = http.newCall(mfaReq).execute().use { mfaRes ->
            Triple(mfaRes.code, mfaRes.body.readStringBounded(MAX_SSO_BODY_BYTES), mfaRes.request.url.toString())
        }
        PLog.d(TAG) { "SSO verifyMFA response code: $mfaCode" }
        if (mfaCode == 429 || mfaCode == 403) {
            throw ProviderError.RateLimited(null)
        }

        val ticket = extractTicket(mfaBody, finalUrl)
            ?: run {
                // Aktualizujeme CSRF z odpovědi, aby šlo případně kód opravit a odeslat znovu
                extractCsrfToken(mfaBody)?.let { pendingMfaCsrf = it }
                PLog.w(TAG) { "Service ticket not found after MFA verification" }
                throw ProviderError.Unauthorized()
            }

        PLog.d(TAG) { "Garmin MFA succeeded" }
        finishLoginWithTicket(ticket, pendingMfaEmail)
        secretStorage.delete(KEY_LOGIN_FAILURES)
        secretStorage.delete(KEY_LOGIN_COOLDOWN_UNTIL)
        pendingMfaCsrf = null
        pendingMfaEmail = null
        LoginResult.Ok
    }

    private fun finishLoginWithTicket(ticket: String, email: String?) {
        var lastException: Exception? = null

        // 1. Primární strategie: Moderní výměna DI-OAuth2 tokenu
        for (clientId in DI_CLIENT_IDS) {
            try {
                PLog.d(TAG) { "Attempting DI-OAuth2 token exchange with clientId: $clientId" }
                val tokens = exchangeTicketWithDiOAuth2(ticket, clientId, email)
                saveTokens(tokens)
                PLog.i(TAG) { "DI-OAuth2 exchange successful with clientId: $clientId" }
                return
            } catch (e: Exception) {
                lastException = e
                PLog.w(TAG, e) { "DI-OAuth2 exchange failed with clientId: $clientId" }
            }
        }

        // 2. Sekundární záloha: Legacy OAuth 1.0 preauthorized exchange
        try {
            PLog.d(TAG) { "Falling back to legacy OAuth 1.0 preauthorized exchange" }
            val encodedService = URLEncoder.encode(ssoEmbedUrl(), "UTF-8")
            val preAuthUrl = "${connectApiBaseUrl.trimEnd('/')}/oauth-service/oauth/preauthorized?ticket=$ticket&service=$encodedService&accepts-mfa-tokens=true"
            val oauth1Header = OAuth1Signer.generateHeader("GET", preAuthUrl)

            val preAuthReq = Request.Builder()
                .url(preAuthUrl)
                .header("Authorization", oauth1Header)
                .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
                .build()

            http.newCall(preAuthReq).execute().use { preAuthRes ->
                if (preAuthRes.isSuccessful) {
                    val preAuthBody = preAuthRes.body.readStringBounded(MAX_SSO_BODY_BYTES)
                    val oauth1Token = Regex("""oauth_token=([^&]+)""").find(preAuthBody)?.groupValues?.get(1)
                    val oauth1Secret = Regex("""oauth_token_secret=([^&]+)""").find(preAuthBody)?.groupValues?.get(1)
                    if (!oauth1Token.isNullOrBlank() && !oauth1Secret.isNullOrBlank()) {
                        val tokens = exchangeOAuth1ForOAuth2(oauth1Token, oauth1Secret, email)
                        saveTokens(tokens)
                        PLog.i(TAG) { "Legacy OAuth 1.0 exchange successful" }
                        return
                    }
                } else {
                    PLog.w(TAG) { "Legacy preauthorized exchange failed with HTTP ${preAuthRes.code}" }
                }
            }
        } catch (e: Exception) {
            PLog.w(TAG, e) { "Legacy OAuth 1.0 exchange failed" }
            if (lastException == null) lastException = e
        }

        throw lastException ?: ProviderError.Unauthorized()
    }

    private fun exchangeTicketWithDiOAuth2(ticket: String, clientId: String, email: String?): GarminExtTokens {
        val basicAuth = "Basic " + java.util.Base64.getEncoder().encodeToString("$clientId:".toByteArray())
        val formBody = FormBody.Builder()
            .add("client_id", clientId)
            .add("service_ticket", ticket)
            .add("grant_type", DI_GRANT_TYPE)
            .add("service_url", ssoEmbedUrl())
            .build()

        val req = Request.Builder()
            .url(diTokenUrl)
            .post(formBody)
            .header("Authorization", basicAuth)
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .header("Accept", "application/json,text/html;q=0.9,*/*;q=0.8")
            .build()

        val jsonText = http.newCall(req).execute().use { res ->
            if (res.code == 429) throw ProviderError.RateLimited(null)
            if (!res.isSuccessful) {
                PLog.w(TAG) { "DI-OAuth2 exchange HTTP ${res.code}" }
                throw ProviderError.Unauthorized()
            }
            res.body.readStringBounded(MAX_API_BODY_BYTES)
        }
        val elem = json.parseToJsonElement(jsonText).jsonObject
        val accessToken = elem["access_token"]?.jsonPrimitive?.contentOrNull ?: throw ProviderError.Unauthorized()
        val refreshToken = elem["refresh_token"]?.jsonPrimitive?.contentOrNull ?: throw ProviderError.Unauthorized()
        val expiresInS = elem["expires_in"]?.jsonPrimitive?.longOrNull ?: 86400L
        val refreshExpiresInS = elem["refresh_token_expires_in"]?.jsonPrimitive?.longOrNull ?: 7776000L

        val now = System.currentTimeMillis()
        return GarminExtTokens(
            oauth1Token = "",
            oauth1Secret = "",
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = now + expiresInS * 1000L,
            refreshExpiresAtMs = now + refreshExpiresInS * 1000L,
            email = email,
            clientId = clientId
        )
    }

    private fun refreshDiOAuth2Token(refreshToken: String, clientId: String, email: String?): RefreshResult {
        val basicAuth = "Basic " + java.util.Base64.getEncoder().encodeToString("$clientId:".toByteArray())
        val formBody = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .build()

        val req = Request.Builder()
            .url(diTokenUrl)
            .post(formBody)
            .header("Authorization", basicAuth)
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        val jsonText = try {
            http.newCall(req).execute().use { res ->
                if (res.code == 429) {
                    val retryAfterS = res.header("Retry-After")?.toLongOrNull() ?: 60L
                    return RefreshResult.Transient((retryAfterS * 1000L).coerceAtLeast(MIN_REFRESH_BACKOFF_MS))
                }
                if (res.code >= 500) {
                    return RefreshResult.Transient(MIN_REFRESH_BACKOFF_MS)
                }
                if (!res.isSuccessful) {
                    val errBody = res.body.readStringBounded(MAX_SSO_BODY_BYTES)
                    PLog.w(TAG) { "DI token refresh HTTP ${res.code}" }
                    return if (res.code == 400 || res.code == 401 || errBody.contains("invalid_grant", ignoreCase = true)) {
                        RefreshResult.Revoked
                    } else {
                        RefreshResult.Transient(MIN_REFRESH_BACKOFF_MS)
                    }
                }
                res.body.readStringBounded(MAX_API_BODY_BYTES)
            }
        } catch (e: IOException) {
            return RefreshResult.Transient(MIN_REFRESH_BACKOFF_MS)
        }
        val elem = runCatchingCancellable { json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
            ?: return RefreshResult.Transient(MIN_REFRESH_BACKOFF_MS)
        val newAccessToken = elem["access_token"]?.jsonPrimitive?.contentOrNull ?: return RefreshResult.Revoked
        val newRefreshToken = elem["refresh_token"]?.jsonPrimitive?.contentOrNull ?: refreshToken
        val expiresInS = elem["expires_in"]?.jsonPrimitive?.longOrNull ?: 86400L
        val refreshExpiresInS = elem["refresh_token_expires_in"]?.jsonPrimitive?.longOrNull ?: 7776000L

        val now = System.currentTimeMillis()
        return RefreshResult.Ok(
            GarminExtTokens(
                oauth1Token = "",
                oauth1Secret = "",
                accessToken = newAccessToken,
                refreshToken = newRefreshToken,
                expiresAtMs = now + expiresInS * 1000L,
                refreshExpiresAtMs = now + refreshExpiresInS * 1000L,
                email = email,
                clientId = clientId
            )
        )
    }

    private fun exchangeOAuth1ForOAuth2(oauth1Token: String, oauth1Secret: String, email: String?): GarminExtTokens {
        val exchangeUrl = "${connectApiBaseUrl.trimEnd('/')}/oauth-service/oauth/exchange/user/2.0"
        val oauth1Header = OAuth1Signer.generateHeader(
            method = "POST",
            url = exchangeUrl,
            token = oauth1Token,
            tokenSecret = oauth1Secret
        )

        val emptyBody = "".toRequestBody("application/x-www-form-urlencoded".toMediaType())
        val exchangeReq = Request.Builder()
            .url(exchangeUrl)
            .post(emptyBody)
            .header("Authorization", oauth1Header)
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .build()

        val jsonText = http.newCall(exchangeReq).execute().use { exchangeRes ->
            if (!exchangeRes.isSuccessful) throw ProviderError.Unauthorized()
            exchangeRes.body.readStringBounded(MAX_API_BODY_BYTES)
        }

        val elem = json.parseToJsonElement(jsonText).jsonObject
        val accessToken = elem["access_token"]?.jsonPrimitive?.contentOrNull ?: throw ProviderError.Unauthorized()
        val refreshToken = elem["refresh_token"]?.jsonPrimitive?.contentOrNull ?: throw ProviderError.Unauthorized()
        val expiresInS = elem["expires_in"]?.jsonPrimitive?.longOrNull ?: 86400L
        val refreshExpiresInS = elem["refresh_token_expires_in"]?.jsonPrimitive?.longOrNull ?: 7776000L

        val now = System.currentTimeMillis()
        return GarminExtTokens(
            oauth1Token = oauth1Token,
            oauth1Secret = oauth1Secret,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = now + expiresInS * 1000L,
            refreshExpiresAtMs = now + refreshExpiresInS * 1000L,
            email = email
        )
    }

    fun parseTokens(raw: String): GarminExtTokens? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // 1. Přímá deserializace nativního formátu GarminExtTokens
        val direct = runCatchingCancellable { json.decodeFromString<GarminExtTokens>(trimmed) }.getOrNull()
        if (direct != null && direct.accessToken.isNotBlank()) return direct

        // 2. Podpora pro formát Garth session dump (Base64 řetězec začínající W3... nebo JSON pole)
        val jsonText = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed
        } else {
            runCatchingCancellable {
                String(java.util.Base64.getMimeDecoder().decode(trimmed), Charsets.UTF_8).trim()
            }.getOrNull() ?: ""
        }

        if (jsonText.startsWith("[") && jsonText.endsWith("]")) {
            return runCatchingCancellable {
                val array = json.parseToJsonElement(jsonText).jsonArray
                if (array.size >= 2) {
                    val o1 = array[0].jsonObject
                    val o2 = array[1].jsonObject
                    val oauth1Token = o1["oauth_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val oauth1Secret = o1["oauth_token_secret"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val accessToken = o2["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val refreshToken = o2["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val expiresAtSec = o2["expires_at"]?.jsonPrimitive?.longOrNull
                        ?: (o2["expires_in"]?.jsonPrimitive?.longOrNull?.let { System.currentTimeMillis() / 1000L + it })
                        ?: (System.currentTimeMillis() / 1000L + 86400L)
                    val refreshExpiresAtSec = o2["refresh_token_expires_at"]?.jsonPrimitive?.longOrNull
                        ?: (o2["refresh_token_expires_in"]?.jsonPrimitive?.longOrNull?.let { System.currentTimeMillis() / 1000L + it })

                    val expiresAtMs = if (expiresAtSec > 20000000000L) expiresAtSec else expiresAtSec * 1000L
                    val refreshExpiresAtMs = refreshExpiresAtSec?.let { if (it > 20000000000L) it else it * 1000L }

                    val parsed = GarminExtTokens(
                        oauth1Token = oauth1Token,
                        oauth1Secret = oauth1Secret,
                        accessToken = accessToken,
                        refreshToken = refreshToken,
                        expiresAtMs = expiresAtMs,
                        refreshExpiresAtMs = refreshExpiresAtMs
                    )
                    // Znormalizované tokeny rovnou zapíšeme zpět do SecretStore
                    saveTokens(parsed)
                    parsed
                } else null
            }.getOrNull()
        }
        return null
    }

    /** Je připojený účet? Jen podle uložených údajů, bez dotazu na síť. */
    val connected: Boolean get() = secretStorage.getString(SecretStore.GARMIN_EXT_TOKENS) != null

    /**
     * Proaktivní keepalive: zkontroluje expiraci přístupového tokenu a v případě potřeby
     * provede tichou obnovu přes DI-OAuth2 refresh token nebo dlouhodobý OAuth 1.0 token.
     */
    @Synchronized
    fun ensureSession(force: Boolean = false): Boolean {
        val raw = secretStorage.getString(SecretStore.GARMIN_EXT_TOKENS) ?: return false
        val tokens = parseTokens(raw) ?: return false
        val now = System.currentTimeMillis()

        // Pokud tokenu zbývá více než 10 minut platnosti, je relace v pořádku (pokud není vynuceno obnovení po 401)
        if (!force && tokens.expiresAtMs - now > 10 * 60 * 1000L) {
            return true
        }

        val blockedUntil = secretStorage.getString(KEY_REFRESH_BLOCKED_UNTIL)?.toLongOrNull() ?: 0L
        if (now < blockedUntil) {
            return false
        }

        val refreshExpired = tokens.refreshExpiresAtMs?.let { it > 0L && now >= it } == true

        // 1. Zkusit obnovit přes DI-OAuth2 refresh token
        if (tokens.refreshToken.isNotBlank() && !refreshExpired) {
            when (val res = refreshDiOAuth2Token(tokens.refreshToken, tokens.clientId, tokens.email)) {
                is RefreshResult.Ok -> {
                    if (!saveRefreshedIfUnchanged(raw, res.tokens)) return false
                    secretStorage.delete(KEY_REFRESH_BLOCKED_UNTIL)
                    secretStorage.delete(KEY_REFRESH_FAILURES)
                    PLog.d(TAG) { "Session refreshed via DI-OAuth2 token" }
                    return true
                }
                is RefreshResult.Revoked -> {
                    PLog.w(TAG) { "DI-OAuth2 refresh token revoked; clearing stored tokens" }
                    clearTokensAndBackoff()
                    return false
                }
                is RefreshResult.Transient -> {
                    recordRefreshTransientFailure(now, res.retryAfterMs)
                    return false
                }
            }
        }

        // 2. Fallback: obnovit přes dlouhodobý OAuth 1.0 token (pokud existuje)
        if (tokens.oauth1Token.isNotBlank() && tokens.oauth1Secret.isNotBlank()) {
            return runCatchingCancellable {
                val fresh = exchangeOAuth1ForOAuth2(tokens.oauth1Token, tokens.oauth1Secret, tokens.email)
                if (!saveRefreshedIfUnchanged(raw, fresh)) return@runCatchingCancellable false
                secretStorage.delete(KEY_REFRESH_BLOCKED_UNTIL)
                secretStorage.delete(KEY_REFRESH_FAILURES)
                PLog.d(TAG) { "Session refreshed via OAuth 1.0 token" }
                true
            }.getOrElse { e ->
                if (e is ProviderError.Unauthorized) clearTokensAndBackoff()
                else recordRefreshTransientFailure(now, MIN_REFRESH_BACKOFF_MS)
                false
            }
        }

        if (refreshExpired) {
            clearTokensAndBackoff()
        }
        return false
    }

    private fun recordRefreshTransientFailure(now: Long, retryAfterMs: Long) {
        val failures = (secretStorage.getString(KEY_REFRESH_FAILURES)?.toIntOrNull() ?: 0) + 1
        val shift = (failures - 1).coerceIn(0, 6)
        val expMs = (MIN_REFRESH_BACKOFF_MS shl shift).coerceAtMost(MAX_REFRESH_BACKOFF_MS)
        val delayMs = maxOf(expMs, retryAfterMs).coerceAtMost(MAX_REFRESH_BACKOFF_MS)
        secretStorage.putString(KEY_REFRESH_FAILURES, failures.toString())
        secretStorage.putString(KEY_REFRESH_BLOCKED_UNTIL, (now + delayMs).toString())
    }

    private fun clearTokensAndBackoff() {
        secretStorage.delete(SecretStore.GARMIN_EXT_TOKENS)
        secretStorage.delete(KEY_REFRESH_BLOCKED_UNTIL)
        secretStorage.delete(KEY_REFRESH_FAILURES)
    }

    private fun getValidAccessToken(): String {
        val blockedUntil = secretStorage.getString(KEY_REFRESH_BLOCKED_UNTIL)?.toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        if (now < blockedUntil) {
            throw ProviderError.RateLimited(((blockedUntil - now) / 1000L).coerceAtLeast(1L))
        }
        ensureSession()
        val raw = secretStorage.getString(SecretStore.GARMIN_EXT_TOKENS) ?: throw ProviderError.Unauthorized()
        val tokens = parseTokens(raw) ?: throw ProviderError.Unauthorized()
        return tokens.accessToken
    }

    /** E-mail přihlášeného účtu (jen pro otisk účtu, H2-V03); null, když nikdo přihlášený není. */
    fun accountEmail(): String? =
        secretStorage.getString(SecretStore.GARMIN_EXT_TOKENS)?.let(::parseTokens)?.email

    private fun saveTokens(t: GarminExtTokens) {
        secretStorage.putString(SecretStore.GARMIN_EXT_TOKENS, json.encodeToString(t))
    }

    /** Zavolá Garmin Connect API endpoint přes přihlášenou relaci. */
    fun connectApiJson(path: String): String = call(mutating = false) {
        val token = getValidAccessToken()
        // Audit M-2: omezit URL pouze na relativní cesty bez '..' nebo na přesný host connectApiBaseUrl.
        val baseHttp = connectApiBaseUrl.toHttpUrl()
        val resolvedUrl = if (path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true)) {
            val candidate = path.toHttpUrl()
            require(candidate.scheme == baseHttp.scheme && candidate.host.equals(baseHttp.host, ignoreCase = true) && candidate.port == baseHttp.port) {
                "Untrusted Garmin API host"
            }
            candidate.toString()
        } else {
            require("://" !in path && ".." !in path) { "Invalid Garmin API path" }
            val cleanPath = if (path.startsWith("/")) path else "/$path"
            "${connectApiBaseUrl.trimEnd('/')}$cleanPath"
        }

        val req = Request.Builder()
            .url(resolvedUrl)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .build()

        http.newCall(req).execute().use { res ->
            if (res.code == 401) {
                // Token mohl vypršet na straně serveru: zkusíme obnovit a opakovat jednou
                val renewed = ensureSession(force = true)
                if (renewed) {
                    val newToken = getValidAccessToken()
                    val retryReq = req.newBuilder().header("Authorization", "Bearer $newToken").build()
                    http.newCall(retryReq).execute().use { retryRes ->
                        if (retryRes.isSuccessful) return@call retryRes.body.readStringBounded(MAX_API_BODY_BYTES)
                        if (retryRes.code == 429) throw ProviderError.RateLimited(null)
                        if (retryRes.code != 401) throw ProviderError.Server(retryRes.code)
                    }
                }
                throw ProviderError.Unauthorized()
            }
            if (res.code == 429) throw ProviderError.RateLimited(null)
            if (!res.isSuccessful) throw ProviderError.Server(res.code)
            res.body.readStringBounded(MAX_API_BODY_BYTES)
        }
    }

    /** Stáhne původní FIT soubor aktivity přes přihlášenou relaci Garmin Connect. */
    fun downloadActivityFit(activityId: String): ByteArray? = call(mutating = false) {
        val safeId = requireSafeId(activityId, "activityId")
        val token = getValidAccessToken()
        val url = "${connectApiBaseUrl.trimEnd('/')}/download-service/files/activity/$safeId"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .build()

        http.newCall(req).execute().use { res ->
            if (res.code == 401) {
                val renewed = ensureSession(force = true)
                if (renewed) {
                    val newToken = getValidAccessToken()
                    val retryReq = req.newBuilder().header("Authorization", "Bearer $newToken").build()
                    http.newCall(retryReq).execute().use { retryRes ->
                        if (retryRes.isSuccessful) return@call retryRes.body.readBytesBounded(MAX_FIT_BODY_BYTES)
                    }
                }
                return@call null
            }
            if (res.code == 429) throw ProviderError.RateLimited(res.header("Retry-After")?.toLongOrNull())
            if (!res.isSuccessful) return@call null
            res.body.readBytesBounded(MAX_FIT_BODY_BYTES)
        }
    }

    /** Získá kompletní telemetrii a GPS trasu aktivity z Garmin Connect API. */
    fun getActivityDetailsJson(activityId: String): String = call(mutating = false) {
        val safeId = requireSafeId(activityId, "activityId")
        connectApiJson("/activity-service/activity/$safeId/details")
    }

    override fun updateActivity(activityId: String, fields: JsonObject) {
        val safeId = requireSafeId(activityId, "activityId")
        val body = JsonObject(fields + ("activityId" to JsonPrimitive(safeId.toLong())))
        call(true) { sendJson("PUT", "/activity-service/activity/$safeId", body.toString()) }
    }

    override fun deleteActivity(activityId: String) = call(true) {
        send("DELETE", "/activity-service/activity/${requireSafeId(activityId, "activityId")}", null) { }
    }

    override fun trimActivity(activityId: String, window: TrimWindow?) = call(true) {
        val path = "/activity-service/activity/${requireSafeId(activityId, "activityId")}/reconstruct"
        val range = window?.let { JsonObject(mapOf("startTime" to JsonPrimitive(it.fromMs), "endTime" to JsonPrimitive(it.toMs))) }
        val body = JsonObject(if (range == null) emptyMap() else mapOf("timeRanges" to JsonArray(listOf(range))))
        val job = send("PUT", path, body.toString(), ::jobOf)
        if (job != null) awaitJob(job)
    }

    /** Přepočet, který Garmin ještě dělá: kde se na něj ptát a za jak dlouho. `null` = hotovo. */
    private fun jobOf(res: Response): Pair<String, Long>? {
        if (res.code != HTTP_ACCEPTED) return null
        // Z adresy se bere jen cesta: token nesmí odejít na jiný server, ani kdyby ho odpověď jmenovala.
        val path = res.header("location")?.let { if ("proxy/" in it) "/" + it.substringAfter("proxy/") else (it.toHttpUrlOrNull()?.encodedPath ?: it) }
        return path?.takeIf { it.startsWith("/activity-service/") }?.let { it to (res.header("location-in-milliseconds")?.toLongOrNull() ?: JOB_DELAY_MS) }
    }

    /** Počká na výsledek. Když se nedozví nic, změna je přijatá a potvrdí ji až příští stažení seznamu. */
    private fun awaitJob(first: Pair<String, Long>) {
        var job = first
        val untilMs = System.currentTimeMillis() + JOB_LIMIT_MS
        while (System.currentTimeMillis() < untilMs) {
            Thread.sleep(job.second.coerceIn(JOB_MIN_DELAY_MS, JOB_DELAY_MS))
            job = try {
                send("GET", job.first, null) { res -> if (res.code == HTTP_ACCEPTED) jobOf(res) ?: job else null } ?: return
            } catch (e: ProviderError.Server) {
                if (e.code == HTTP_JOB_TIMEOUT) return
                throw e
            } catch (e: IOException) {
                PLog.w(TAG) { "Trim result unknown: ${e.javaClass.simpleName}" }
                return
            }
        }
    }

    override fun activityTypes(): List<JsonObject> = call(false) {
        val body = connectApiJson("/activity-service/activity/activityTypes")
        (json.parseToJsonElement(body.ifBlank { "[]" }) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    }

    override fun activitySummary(activityId: String): JsonObject? = call(false) {
        val safeId = requireSafeId(activityId, "activityId")
        json.parseToJsonElement(connectApiJson("/activity-service/activity/$safeId").ifBlank { "null" }) as? JsonObject
    }

    /**
     * Audit 2026-12 (8): a refresh writes its tokens only over the tokens it started from. A logout (tokens gone) or a
     * new login (other tokens) that happened during the network call wins, and the refresh result is dropped.
     */
    private fun saveRefreshedIfUnchanged(startRaw: String, fresh: GarminExtTokens): Boolean {
        if (secretStorage.getString(SecretStore.GARMIN_EXT_TOKENS) != startRaw) {
            PLog.i(TAG) { "Dropped a token refresh that finished after logout or a new login" }
            return false
        }
        saveTokens(fresh)
        return true
    }

    /** Same monitor as [ensureSession]: a logout waits for a running refresh and then removes its result too. */
    @Synchronized
    fun logout() {
        secretStorage.delete(SecretStore.GARMIN_EXT_TOKENS)
        synchronized(cookieStore) { cookieStore.clear() }
    }

    /**
     * Seznam tréninků v knihovně Garmin Connect (stránkovaně). Položky seznamu nenesou kroky, proto je podpis prázdný;
     * seznam slouží jen k dohledání tréninku podle značky.
     */
    override fun listWorkouts(): List<RemoteWorkout> = call(false) {
        val out = ArrayList<RemoteWorkout>()
        var start = 0
        var more = true
        while (more && out.size < MAX_WORKOUTS_LISTED) {
            val body = connectApiJson("/workout-service/workouts?start=$start&limit=$WORKOUT_PAGE_SIZE")
            val page = json.parseToJsonElement(body.ifBlank { "[]" }) as? JsonArray ?: JsonArray(emptyList())
            out += page.mapNotNull { e ->
                val o = e as? JsonObject
                val id = (o?.get("workoutId") as? JsonPrimitive)?.contentOrNull
                if (o == null || id == null) null else remoteWorkout(id, o, "")
            }
            more = page.size >= WORKOUT_PAGE_SIZE
            start += WORKOUT_PAGE_SIZE
        }
        out
    }

    /** Trénink s podpisem struktury odvozeným z DTO Garminu; `null` jen tehdy, když v Garminu neexistuje (404). */
    override fun getWorkout(id: String): RemoteWorkout? = call(false) {
        val safeId = requireSafeId(id, "workoutId")
        val res = try {
            connectApiJson("/workout-service/workout/$safeId")
        } catch (e: ProviderError.Server) {
            if (e.code == HTTP_NOT_FOUND) return@call null
            throw e
        }
        val o = json.parseToJsonElement(res.ifBlank { "null" }) as? JsonObject ?: return@call null
        remoteWorkout(safeId, o, GarminWorkoutMapper.signatureOf(o))
    }

    private fun remoteWorkout(id: String, o: JsonObject, signature: String): RemoteWorkout {
        fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return RemoteWorkout(id, text("workoutName"), signature, note = text("description"))
    }

    /**
     * Vytvoření je `POST /workout-service/workout`, nahrazení `PUT /workout-service/workout/{id}` s celým objektem
     * (a `workoutId` v těle), stejně jako u klienta Garminu. Tělo je DTO Garminu se značkou v `description`.
     */
    override fun upsertWorkout(w: Workout, marker: String, existingId: String?): String {
        val safeExistingId = existingId?.takeIf { it.isNotBlank() }?.let { requireSafeId(it, "workoutId") }
        val body = GarminWorkoutMapper.toGarmin(w, marker, safeExistingId).toString()
        return call(true) {
            if (safeExistingId != null) {
                sendJson("PUT", "/workout-service/workout/$safeExistingId", body)
                safeExistingId
            } else {
                val created = json.parseToJsonElement(sendJson("POST", "/workout-service/workout", body).ifBlank { "null" }) as? JsonObject
                // Odpověď bez ID: trénink možná vznikl, jen nevíme pod jakým číslem. Výsledek je nejistý, ne chybný;
                // volající jej dohledá podle značky místo slepého opakování.
                (created?.get("workoutId") as? JsonPrimitive)?.contentOrNull ?: throw ProviderError.Timeout()
            }
        }
    }

    /**
     * Položky kalendáře pro dané dny přes `workoutScheduleByPeriod` (stejné volání jako přehled nadcházejících
     * tréninků ve webové aplikaci). Položka nese `workoutScheduleId` a vnořený `workout.workoutId`.
     */
    override fun listCalendar(date: String): List<RemoteScheduled> = listCalendar(date, date)

    override fun listCalendar(from: String, to: String): List<RemoteScheduled> = call(false) {
        val days = requireSafeDate(from)..requireSafeDate(to)
        val res = connectApiJson("/workout-service/schedule/workoutScheduleByPeriod?startDate=${days.start}&endDate=${days.endInclusive}")
        val root = json.parseToJsonElement(res.ifBlank { "[]" })
        val entries = root as? JsonArray ?: (root as? JsonObject)?.values?.filterIsInstance<JsonArray>()?.singleOrNull() ?: JsonArray(emptyList())
        entries.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
            val scheduleId = o.text("workoutScheduleId") ?: o.text("scheduleId") ?: return@mapNotNull null
            val workoutId = (o["workout"] as? JsonObject)?.text("workoutId") ?: o.text("workoutId") ?: return@mapNotNull null
            val entryDate = (o.text("calendarDate") ?: o.text("date"))?.take(from.length) ?: from.takeIf { from == to }
            if (entryDate == null || entryDate !in days) return@mapNotNull null
            RemoteScheduled(scheduleId, workoutId, entryDate)
        }
    }

    /** Trénink jako FIT soubor pro hodinky (adresa podle knihovny python-garminconnect). */
    override fun downloadWorkoutFit(id: String): ByteArray = call(false) {
        send("GET", "/workout-service/workout/FIT/${requireSafeId(id, "workoutId")}", null) { it.body.readBytesBounded(MAX_API_BODY_BYTES) }
    }

    override fun deleteWorkout(id: String) = call(true) {
        try {
            send("DELETE", "/workout-service/workout/${requireSafeId(id, "workoutId")}", null) { }
        } catch (e: ProviderError.Server) {
            if (e.code != HTTP_NOT_FOUND) throw e
        }
    }

    override fun schedule(workoutId: String, date: String): String = call(true) {
        val safeId = requireSafeId(workoutId, "workoutId")
        val safeDate = requireSafeDate(date)
        val created = json.parseToJsonElement(
            sendJson("POST", "/workout-service/schedule/$safeId", buildJsonObject { put("date", safeDate) }.toString()).ifBlank { "null" },
        ) as? JsonObject
        // Bez ID položky je výsledek nejistý: volající se podívá do kalendáře, než by plánoval podruhé.
        (created?.get("workoutScheduleId") as? JsonPrimitive)?.contentOrNull
            ?: (created?.get("calendarId") as? JsonPrimitive)?.contentOrNull
            ?: throw ProviderError.Timeout()
    }

    /**
     * Zápis JSON do Garmin Connect s jedním opakováním po 401 (odmítnutý požadavek nic nezměnil, opakování je bezpečné).
     * Vrací tělo odpovědi; může být prázdné.
     */
    private fun sendJson(method: String, path: String, body: String): String =
        send(method, path, body) { it.body.readStringBounded(MAX_API_BODY_BYTES) }

    private fun <T> send(method: String, path: String, body: String?, answer: (Response) -> T): T =
        sendBody(method, path, body?.toRequestBody("application/json".toMediaType()), answer)

    private fun <T> sendBody(method: String, path: String, body: RequestBody?, answer: (Response) -> T): T {
        val url = "${connectApiBaseUrl.trimEnd('/')}$path"
        fun request(token: String) = Request.Builder()
            .url(url)
            .method(method, body)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", CONNECT_MOBILE_USER_AGENT)
            .build()
        fun read(res: Response): T {
            if (res.code == HTTP_TOO_MANY_REQUESTS) throw ProviderError.RateLimited(null)
            if (!res.isSuccessful) throw ProviderError.Server(res.code)
            return answer(res)
        }
        http.newCall(request(getValidAccessToken())).execute().use { res ->
            if (res.code != HTTP_UNAUTHORIZED) return read(res)
        }
        if (!ensureSession(force = true)) throw ProviderError.Unauthorized()
        return http.newCall(request(getValidAccessToken())).execute().use { retry ->
            if (retry.code == HTTP_UNAUTHORIZED) throw ProviderError.Unauthorized()
            read(retry)
        }
    }

    /**
     * Pošle kalendář tréninků do hodinek: `PUT /workout-service/schedule/sendtodevices` bez těla (tvar volání podle
     * knihovny python-garminconnect). Posílá se celý kalendář, takže opakování nic nezdvojí. Do hodinek ho přenese až
     * jejich příští synchronizace.
     */
    override fun requestDeviceSync() {
        call(true) { sendJson("PUT", "/workout-service/schedule/sendtodevices", "") }
    }

    override fun weighIns(from: String, to: String): List<GarminWeighIn> =
        GarminWeighIn.parse(connectApiJson("/weight-service/weight/range/${requireSafeDate(from)}/${requireSafeDate(to)}?includeAll=true"))

    override fun uploadWeighIns(fit: ByteArray) = uploadFit(fit, "weight.fit")

    /**
     * Nahraje soubor FIT, jak ho nahrává i Garmin Connect. Co v účtu už je, skončí jako [ProviderError.Server] 409,
     * odmítnutý soubor jako 422; hodinky, které v účtu nejsou, Garmin odmítne stavem 419.
     */
    override fun uploadFit(fit: ByteArray, name: String) = call(true) {
        val file = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", name, fit.toRequestBody("application/octet-stream".toMediaType())).build()
        val reply = sendBody("POST", "/upload-service/upload", file) { it.body.readStringBounded(MAX_API_BODY_BYTES) }
        val result = (runCatchingCancellable { json.parseToJsonElement(reply) }.getOrNull() as? JsonObject)?.get("detailedImportResult") as? JsonObject
        // Garmin odpoví úspěchem i na soubor, který nepřevzal; důvod je jen v těle.
        val failures = result?.get("failures") as? JsonArray
        if (!failures.isNullOrEmpty()) throw ProviderError.Server(if ("Duplicate" in failures.toString()) HTTP_CONFLICT else HTTP_UNPROCESSABLE)
    }

    override fun addWeight(kg: Double, atMs: Long, zoneId: String) = call(true) {
        val at = Instant.ofEpochMilli(atMs)
        val local = at.atZone(ZoneId.of(zoneId))
        val body = buildJsonObject {
            put("date", local.toLocalDate().toString())
            put("dateTimestamp", WEIGH_IN_TIME.format(local))
            put("gmtTimestamp", WEIGH_IN_TIME.format(at.atZone(ZoneOffset.UTC)))
            put("unitKey", "kg")
            put("sourceType", "MANUAL")
            put("value", Math.round(kg * 1000) / 1000.0)
        }
        sendJson("POST", "/weight-service/user-weight", body.toString())
        Unit
    }

    private fun <T> call(mutating: Boolean, block: () -> T): T = try {
        block()
    } catch (e: ProviderError) {
        throw e
    } catch (e: UnsupportedOperationException) {
        throw e
    } catch (e: IOException) {
        throw if (mutating) ProviderError.Timeout() else ProviderError.Network(e.javaClass.simpleName)
    } catch (e: Exception) {
        val m = e.message.orEmpty()
        PLog.w(TAG, e) { "Exception: ${e.javaClass.simpleName}" }
        throw when {
            "TooManyRequests" in m || "429" in m -> ProviderError.RateLimited(null)
            "Authentication" in m || "401" in m || "Invalid credentials" in m || "Unexpected title" in m -> ProviderError.Unauthorized()
            "MFA" in m || "needs_mfa" in m -> ProviderError.MfaRequired()
            mutating -> ProviderError.Server(500)
            else -> ProviderError.Network(e.javaClass.simpleName)
        }
    }
}
