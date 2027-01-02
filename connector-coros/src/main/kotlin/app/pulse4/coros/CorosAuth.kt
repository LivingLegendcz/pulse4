package app.pulse4.coros

import app.pulse4.coros.CorosWire.string
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Přihlášení k účtu. Patří jen do úložiště tajemství, nikdy do logu, diagnostiky ani zálohy. */
@Serializable
data class CorosSession(
    val mcpUrl: String,
    val tokenUrl: String,
    val revokeUrl: String? = null,
    val clientId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    /** Otisk čísla účtu: pozná, že se přihlásil někdo jiný. */
    val account: String? = null,
) {
    override fun toString(): String = "CorosSession"
}

/** Rozdělané přihlášení: [authorizeUrl] se otevře v prohlížeči, zbytek čeká na návrat. */
class CorosLogin internal constructor(
    val authorizeUrl: String,
    internal val redirectUri: String,
    internal val state: String,
    internal val verifier: String,
    internal val clientId: String,
    internal val mcpUrl: String,
    internal val tokenUrl: String,
    internal val revokeUrl: String?,
)

/**
 * Přihlášení podle oficiálního návodu (OAuth 2.0 s PKCE, aplikace se registruje sama a nemá žádné tajemství). Heslo zadává
 * uživatel na stránce Corosu v prohlížeči, Pulse4 ho nevidí.
 */
class CorosAuth(private val http: CorosHttp, private val now: () -> Long = System::currentTimeMillis, private val random: SecureRandom = SecureRandom()) {
    fun start(redirectUri: String): CorosLogin {
        val resource = document("$GATEWAY/.well-known/oauth-protected-resource/mcp")
        val issuer = CorosWire.own(((resource["authorization_servers"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content)
        val server = document(issuer.trimEnd('/') + "/.well-known/oauth-authorization-server")
        val mcpUrl = resource.string("resource")?.takeIf(CorosWire::isOwn) ?: "$GATEWAY/mcp"
        val clientId = register(CorosWire.own(server.string("registration_endpoint")), redirectUri)
        val state = token()
        val verifier = token()
        val query = linkedMapOf(
            "response_type" to "code", "client_id" to clientId, "redirect_uri" to redirectUri, "scope" to SCOPE,
            "code_challenge" to challenge(verifier), "code_challenge_method" to "S256", "resource" to mcpUrl, "state" to state,
        )
        val authorize = CorosWire.own(server.string("authorization_endpoint"))
        return CorosLogin(
            authorize + (if ('?' in authorize) "&" else "?") + CorosWire.form(query), redirectUri, state, verifier, clientId, mcpUrl,
            CorosWire.own(server.string("token_endpoint")), server.string("revocation_endpoint")?.takeIf(CorosWire::isOwn),
        )
    }

    /** [callback] je celá adresa návratu z prohlížeče. */
    @Suppress("ThrowsCount") // každý druh odmítnutí má jinou příčinu
    fun finish(login: CorosLogin, callback: String): CorosSession {
        val query = query(callback)
        if (query["state"] != login.state) throw CorosRefusedException("the answer belongs to another sign-in")
        if (query["error"] == "access_denied") throw CorosDeniedException()
        val code = query["code"] ?: throw CorosRefusedException("sign-in not finished: ${query["error"]?.filter { it.isLetter() || it == '_' }}")
        val answer = tokens(
            login.tokenUrl,
            mapOf("grant_type" to "authorization_code", "client_id" to login.clientId, "code" to code, "redirect_uri" to login.redirectUri, "code_verifier" to login.verifier, "resource" to login.mcpUrl),
        )
        return CorosSession(
            login.mcpUrl, login.tokenUrl, login.revokeUrl, login.clientId, answer.access,
            answer.refresh ?: throw CorosFormatException("no refresh token"), answer.expiresAtMs, answer.account,
        )
    }

    /** Obnoví přístup. Coros při každé obnově vydá nový obnovovací klíč a starý přestane platit, proto se musí hned uložit. */
    fun refresh(session: CorosSession): CorosSession {
        val answer = tokens(session.tokenUrl, mapOf("grant_type" to "refresh_token", "client_id" to session.clientId, "refresh_token" to session.refreshToken))
        return session.copy(accessToken = answer.access, refreshToken = answer.refresh ?: session.refreshToken, expiresAtMs = answer.expiresAtMs)
    }

    /** Zneplatní přístup na serveru. Jiná propojení téhož účtu zůstanou. */
    fun revoke(session: CorosSession) {
        val url = session.revokeUrl ?: return
        val response = post(url, mapOf("token" to session.refreshToken, "token_type_hint" to "refresh_token", "client_id" to session.clientId))
        if (response.code >= BAD_REQUEST) throw CorosBusyException("revocation HTTP ${response.code}")
    }

    private class Tokens(val access: String, val refresh: String?, val expiresAtMs: Long, val account: String?)

    private fun tokens(url: String, form: Map<String, String>): Tokens {
        val response = post(url, form)
        CorosWire.checkAvailable(response, "token")
        if (response.code == BAD_REQUEST || response.code == UNAUTHORIZED) throw CorosSignedOutException("token HTTP ${response.code}")
        val answer = CorosWire.okObject(response, "token")
        val seconds = answer.string("expires_in")?.toLongOrNull() ?: DEFAULT_LIFE_S
        return Tokens(answer.string("access_token") ?: throw CorosFormatException("no access token"), answer.string("refresh_token"), now() + seconds * MS_PER_S, account(answer.string("id_token")))
    }

    private fun account(idToken: String?): String? = try {
        idToken?.split('.')?.getOrNull(1)?.let { CorosWire.parse(Base64.getUrlDecoder().decode(it).decodeToString(), "id") }?.string("sub")
            ?.let { sub -> MessageDigest.getInstance("SHA-256").digest(sub.toByteArray()).take(ACCOUNT_BYTES).joinToString("") { "%02x".format(it) } }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CorosFormatException) {
        null
    }

    private fun post(url: String, form: Map<String, String>) =
        CorosWire.send(http, url) { CorosRequest("POST", it, contentType = "application/x-www-form-urlencoded", body = CorosWire.form(form)) }.first

    private fun document(url: String) = CorosWire.okObject(CorosWire.send(http, url) { CorosRequest("GET", it, mapOf("Accept" to "application/json")) }.first, "discovery")

    private fun register(url: String, redirectUri: String): String {
        val body = buildJsonObject {
            put("client_name", CLIENT_NAME)
            put("redirect_uris", buildJsonArray { add(JsonPrimitive(redirectUri)) })
            put("grant_types", buildJsonArray { listOf("authorization_code", "refresh_token").forEach { add(JsonPrimitive(it)) } })
            put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
            put("scope", SCOPE)
            put("token_endpoint_auth_method", "none")
        }
        val response = CorosWire.send(http, url) { CorosRequest("POST", it, contentType = "application/json", body = body.toString()) }.first
        return CorosWire.okObject(response, "registration").string("client_id") ?: throw CorosFormatException("no client id")
    }

    private fun token() = ByteArray(TOKEN_BYTES).also(random::nextBytes).let(BASE64::encodeToString)

    companion object {
        const val GATEWAY = "https://mcp.coros.com"
        internal const val CLIENT_NAME = "Pulse4"
        private const val SCOPE = "openid offline_access mcp.tools"
        private const val BAD_REQUEST = 400
        private const val UNAUTHORIZED = 401
        private const val ACCOUNT_BYTES = 8
        private const val TOKEN_BYTES = 32
        private const val MS_PER_S = 1000L
        private const val DEFAULT_LIFE_S = 3600L
        private val BASE64 = Base64.getUrlEncoder().withoutPadding()

        internal fun challenge(verifier: String): String = BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

        internal fun query(url: String): Map<String, String> = URI(url).rawQuery.orEmpty().split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    }
}
