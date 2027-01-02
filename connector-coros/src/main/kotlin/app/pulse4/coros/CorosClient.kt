package app.pulse4.coros

import app.pulse4.coros.CorosWire.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Kde je přihlášení uložené. */
interface CorosSessionStore {
    fun load(): CorosSession?
    fun save(session: CorosSession)
}

/**
 * Jediné nástroje, které Pulse4 volá. Povolení od uživatele dovoluje i zápis do účtu a samostatné povolení jen ke čtení
 * Coros nemá, proto je seznam uzavřený.
 */
enum class CorosTool(val id: String) {
    DEVICES("queryDevices"),
    ACTIVITIES("querySportRecords"),
    ACTIVITY_FILES("queryActivityFitFileDownloadUrls"),
    DAYS("queryDailyHealthData"),
    SLEEP("querySleepOverview"),
    SLEEP_STAGES("querySleepStages"),
    SLEEP_HRV("querySleepHrv"),
    HEART_RATE("queryHeartRateTimeSeries"),
    STRESS("queryStressTimeSeries"),
    CHECKS("queryHealthCheckTimeSeries"),
    SCHEDULE("queryTrainingSchedule"),

    /** Jediný zápis: jeden trénink do kalendáře, a jen když ho uživatel pošle. */
    ADD_WORKOUT("createScheduledWorkout"),
}

class CorosClient(private val http: CorosHttp, private val store: CorosSessionStore, private val auth: CorosAuth, private val now: () -> Long = System::currentTimeMillis) {
    private var nextId = 0
    private var mcpSession: String? = null
    private var ready = false

    /** Text odpovědi nástroje. */
    @Synchronized
    fun call(tool: CorosTool, arguments: JsonObject = JsonObject(emptyMap())): String {
        if (!ready) {
            ask("initialize", buildJsonObject {
                put("protocolVersion", PROTOCOL)
                put("capabilities", JsonObject(emptyMap()))
                put("clientInfo", buildJsonObject { put("name", CorosAuth.CLIENT_NAME); put("version", "1") })
            })
            ready = true
        }
        val result = ask("tools/call", buildJsonObject { put("name", tool.id); put("arguments", arguments) })
        val text = (result["content"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("text") }.joinToString("\n") { unquote(it) }
        if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) throw CorosRefusedException("${tool.id}: ${text.take(MAX_REASON)}")
        return text
    }

    /** Soubor aktivity z podepsané adresy; přístupový klíč se k ní neposílá. */
    fun download(url: String): ByteArray {
        val response = CorosWire.send(http, url) { CorosRequest("GET", it) }.first
        CorosWire.checkAvailable(response, "file")
        if (response.code != OK) throw CorosRefusedException("file HTTP ${response.code}")
        return response.body
    }

    private fun session(): CorosSession {
        val saved = store.load() ?: throw CorosSignedOutException("not signed in")
        return if (now() + SKEW_MS < saved.expiresAtMs) saved else renew(saved)
    }

    private fun renew(old: CorosSession): CorosSession = auth.refresh(old).also(store::save)

    @Suppress("ThrowsCount") // každý druh odmítnutí má jinou příčinu
    private fun ask(method: String, params: JsonObject): JsonObject {
        val session = session()
        var response = post(session, method, params)
        if (response.code == UNAUTHORIZED) {
            response = post(renew(session), method, params)
            if (response.code == UNAUTHORIZED) throw CorosSignedOutException("$method HTTP 401")
        }
        response.header("Mcp-Session-Id")?.let { mcpSession = it }
        CorosWire.checkAvailable(response, method)
        if (response.code != OK) throw CorosRefusedException("$method HTTP ${response.code}")
        val answer = messages(response).firstOrNull { it.string("id") == nextId.toString() } ?: throw CorosFormatException("$method: no answer")
        (answer["error"] as? JsonObject)?.let { throw CorosRefusedException("$method: ${it.string("message").orEmpty().take(MAX_REASON)}") }
        return answer["result"] as? JsonObject ?: throw CorosFormatException("$method: no result")
    }

    private fun post(session: CorosSession, method: String, params: JsonObject): CorosResponse {
        val body = buildJsonObject { put("jsonrpc", "2.0"); put("id", ++nextId); put("method", method); put("params", params) }.toString()
        val headers = buildMap {
            put("Authorization", "Bearer ${session.accessToken}")
            put("Accept", "application/json, text/event-stream")
            put("MCP-Protocol-Version", PROTOCOL)
            mcpSession?.let { put("Mcp-Session-Id", it) }
        }
        val (response, at) = CorosWire.send(http, session.mcpUrl) { CorosRequest("POST", it, headers, "application/json", body) }
        // Server oblasti účtu se zapamatuje, ať se každý dotaz nepřesměrovává.
        if (at != session.mcpUrl && response.code == OK) store.load()?.let { store.save(it.copy(mcpUrl = at)) }
        return response
    }

    private fun messages(response: CorosResponse): List<JsonObject> =
        if (response.header("Content-Type").orEmpty().contains("text/event-stream")) {
            response.text.split(EVENT_END).map { event -> event.lines().filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:").trim() } }
                .filter { it.isNotEmpty() }.map { CorosWire.parse(it, "event") }
        } else {
            listOf(CorosWire.parse(response.text, "answer"))
        }

    internal companion object {
        private const val PROTOCOL = "2025-06-18"
        private const val OK = 200
        private const val UNAUTHORIZED = 401
        private const val SKEW_MS = 120_000L
        private const val MAX_REASON = 200
        private val EVENT_END = Regex("""\r?\n\r?\n""")

        /** Některé odpovědi přijdou jako řetězec JSON (uvozovky a `\n`). */
        fun unquote(text: String): String {
            val trimmed = text.trim()
            if (!trimmed.startsWith('"')) return text
            return try {
                (CorosWire.json.parseToJsonElement(trimmed) as? JsonPrimitive)?.content ?: text
            } catch (_: IllegalArgumentException) {
                text
            }
        }
    }
}
