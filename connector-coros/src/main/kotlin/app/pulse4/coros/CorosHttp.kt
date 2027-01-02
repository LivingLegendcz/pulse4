package app.pulse4.coros

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class CorosRequest(val method: String, val url: String, val headers: Map<String, String> = emptyMap(), val contentType: String? = null, val body: String? = null)

class CorosResponse(val code: Int, headers: Map<String, String>, val body: ByteArray) {
    private val headers = headers.mapKeys { it.key.lowercase() }
    val text: String get() = body.decodeToString()
    fun header(name: String): String? = headers[name.lowercase()]
}

/** Síť dodává aplikace. Nesmí sama následovat přesměrování: přístupový klíč smí jen na adresy Corosu. */
fun interface CorosHttp {
    @Throws(IOException::class)
    fun send(request: CorosRequest): CorosResponse
}

sealed class CorosException(message: String) : IOException(message)

/** Přihlášení už neplatí nebo ho uživatel odvolal; pomůže jen nové přihlášení. */
class CorosSignedOutException(message: String) : CorosException(message)

/** Server teď neodpovídá nebo omezuje počet dotazů. */
class CorosBusyException(message: String) : CorosException(message)

/** Coros dotaz přijal a odmítl. */
open class CorosRefusedException(message: String) : CorosException(message)

/** Uživatel na stránce Corosu přístup nepovolil. */
class CorosDeniedException : CorosRefusedException("access denied")

/** Odpověď nemá tvar, který známe. */
class CorosFormatException(message: String) : CorosException(message)

internal object CorosWire {
    private const val DOMAIN = ".coros.com"
    private const val MAX_HOPS = 3
    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    private const val FIRST_SERVER_ERROR = 500
    private const val TOO_MANY = 429
    private const val OK = 200
    private val SUCCESS = 200..299
    val json = Json { ignoreUnknownKeys = true }

    fun isOwn(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        return uri.scheme == "https" && uri.userInfo == null && uri.host?.lowercase()?.endsWith(DOMAIN) == true
    }

    fun own(url: String?): String = url?.takeIf(::isOwn) ?: throw CorosFormatException("address outside coros.com")

    /** Společná adresa posílá na server oblasti účtu. Vrací odpověď a adresu, která odpověděla. */
    fun send(http: CorosHttp, url: String, request: (String) -> CorosRequest): Pair<CorosResponse, String> {
        var at = own(url)
        repeat(MAX_HOPS) {
            val response = http.send(request(at))
            if (response.code !in REDIRECTS) return response to at
            at = own(response.header("Location")?.let { URI(at).resolve(it).toString() })
        }
        throw CorosFormatException("too many redirects")
    }

    fun form(fields: Map<String, String>): String = fields.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun checkAvailable(response: CorosResponse, what: String) {
        if (response.code == TOO_MANY || response.code >= FIRST_SERVER_ERROR) throw CorosBusyException("$what HTTP ${response.code}")
    }

    fun okObject(response: CorosResponse, what: String): JsonObject {
        checkAvailable(response, what)
        if (response.code !in SUCCESS) throw CorosRefusedException("$what HTTP ${response.code}")
        return parse(response.text, what)
    }

    fun parse(text: String, what: String): JsonObject = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw CorosFormatException("$what is not a JSON object")

    fun JsonObject.string(key: String): String? = this[key].text()

    fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull
}
