@file:Suppress("StringShouldBeRawString", "ThrowsCount") // napodobené odpovědi serveru

package app.pulse4.coros

import app.pulse4.coros.CorosWire.string
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Napodobený server Coros: přihlášení, obnova klíčů, přesměrování do oblasti účtu a nástroje. Čísla jsou vymyšlená. */
class FakeCoros : CorosHttp, CorosSessionStore {
    var nowMs = 1_798_880_400_000L // 2. 1. 2027 9:00 UTC
    var session: CorosSession? = null
    val requests = ArrayList<CorosRequest>()
    val calls = ArrayList<Pair<String, JsonObject>>()
    val answers = HashMap<String, (JsonObject) -> String>()
    var files: (String) -> ByteArray = { byteArrayOf(1) }
    var events = false
    var account = "1"
    var region = "https://mcpeu.coros.com"
    private var issued = 0
    private var challenge: String? = null
    private var validAccess = ""
    private var validRefresh = ""
    val auth = CorosAuth(this, { nowMs }, SecureRandom())
    val client = CorosClient(this, this, auth) { nowMs }

    override fun load() = session
    override fun save(session: CorosSession) { this.session = session }

    fun signIn(): FakeCoros {
        val login = auth.start("http://127.0.0.1:43127/callback")
        session = auth.finish(login, browse(login.authorizeUrl))
        requests.clear()
        return this
    }

    /** Co udělá prohlížeč, když uživatel přístup povolí. */
    fun browse(url: String): String {
        val query = CorosAuth.query(url)
        challenge = query["code_challenge"]
        return "${query["redirect_uri"]}?code=kod&state=${query["state"]}"
    }

    fun revokeAccess() { validAccess = "" }
    fun revokeAll() { validAccess = ""; validRefresh = "" }

    private fun json(code: Int = 200, type: String = "application/json", build: () -> String) = CorosResponse(code, mapOf("Content-Type" to type), build().toByteArray())

    override fun send(request: CorosRequest): CorosResponse {
        requests += request
        val path = request.url.substringAfter(".coros.com")
        return when {
            path == "/.well-known/oauth-protected-resource/mcp" ->
                json { """{"resource":"https://mcp.coros.com/mcp","authorization_servers":["$region"]}""" }
            path == "/.well-known/oauth-authorization-server" -> json {
                """{"issuer":"$region","authorization_endpoint":"$region/oauth2/authorize","token_endpoint":"$region/oauth2/token",
                "registration_endpoint":"$region/connect/register","revocation_endpoint":"$region/oauth2/revoke"}"""
            }
            path == "/connect/register" -> json(201) { """{"client_id":"klient"}""" }
            path == "/oauth2/revoke" -> json { revokeAll(); "" }
            path == "/oauth2/token" -> token(CorosAuth.query("x:/?" + request.body))
            path == "/mcp" && request.url.startsWith(CorosAuth.GATEWAY) -> CorosResponse(307, mapOf("Location" to "$region/mcp"), ByteArray(0))
            path == "/mcp" -> mcp(request)
            "/fit/" in path -> CorosResponse(200, emptyMap(), files(request.url))
            else -> json(404) { "" }
        }
    }

    private fun token(form: Map<String, String>): CorosResponse {
        val good = if (form["grant_type"] == "refresh_token") form["refresh_token"] == validRefresh && validRefresh.isNotEmpty() else
            form["code"] == "kod" && CorosAuth.challenge(form["code_verifier"].orEmpty()) == challenge
        if (!good) return json(400) { """{"error":"invalid_grant"}""" }
        issued++
        validAccess = "pristup$issued"
        validRefresh = "obnova$issued"
        return json { """{"access_token":"$validAccess","refresh_token":"$validRefresh","id_token":"a.${Base64.getUrlEncoder().encodeToString("{\"sub\":\"$account\"}".toByteArray())}.c","expires_in":2592000,"token_type":"Bearer"}""" }
    }

    private fun mcp(request: CorosRequest): CorosResponse {
        if (request.headers["Authorization"] != "Bearer $validAccess") return json(401) { "" }
        val message = CorosWire.parse(request.body!!, "request")
        val params = message["params"] as JsonObject
        val result = if (message.string("method") == "initialize") JsonObject(emptyMap()) else {
            val tool = params.string("name")!!
            val arguments = params["arguments"] as JsonObject
            calls += tool to arguments
            val (error, text) = try {
                false to (answers[tool] ?: { "No data" })(arguments)
            } catch (e: Refusal) {
                true to e.message!!
            }
            buildJsonObject {
                put("isError", error)
                // Skutečný server posílá některé texty zabalené jako řetězec JSON.
                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", JsonPrimitive(text).toString()) }) })
            }
        }
        val answer = buildJsonObject { put("jsonrpc", "2.0"); put("id", message["id"]!!); put("result", result) }.toString()
        return if (events) json(type = "text/event-stream;charset=UTF-8") { "event: message\ndata: $answer\n\n" } else json { answer }
    }

    class Refusal(message: String) : RuntimeException(message)
    class Offline : IOException("offline")
}
