package app.pulse4.android.net

import app.pulse4.android.BuildConfig
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.ESRI_TILE_HOST
import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Přidá klíč uživatele k dlaždicím Esri až při odeslání. Mapová knihovna tak zná jen adresu bez klíče, a klíč se
 * nedostane do její nešifrované mezipaměti ani do záznamů. Jinému serveru se klíč nikdy nepošle.
 */
internal class EsriKeyInterceptor(private val key: () -> String?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != ESRI_TILE_HOST || !request.url.isHttps) return chain.proceed(request)
        val signed = request.url.newBuilder().setQueryParameter("token", key().orEmpty()).build()
        val response = chain.proceed(request.newBuilder().url(signed).build()).newBuilder().request(request).build()
        // Odmítnutý klíč hlásí ArcGIS i se stavem 200 a textem; ten se nesmí uložit do mezipaměti jako dlaždice.
        val image = response.header("Content-Type").orEmpty().startsWith("image/")
        return if (response.code == HTTP_OK && !image) response.newBuilder().code(HTTP_FORBIDDEN).build() else response
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_FORBIDDEN = 403
    }
}

/** V požadavku je z telefonu jen jméno a verze aplikace; verzi Androidu ani typ procesoru mapový server nepotřebuje. */
internal object MapUserAgent : Interceptor {
    const val VALUE = "Pulse4/${BuildConfig.VERSION_NAME}"

    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(chain.request().newBuilder().header("User-Agent", VALUE).build())
}

enum class EsriKeyCheck { ACCEPTED, REJECTED, UNREACHABLE }

internal object MapHttp {
    const val ESRI_KEY = "map.esri.key"
    private const val TILES_AT_ONCE = 20
    private const val CHECK_TIMEOUT_S = 20L

    fun client(secrets: SecretStore): OkHttpClient = client { secrets.getString(ESRI_KEY) }

    fun client(key: () -> String?): OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = TILES_AT_ONCE })
        .addInterceptor(MapUserAgent)
        .addInterceptor(EsriKeyInterceptor(key))
        .build()

    /** Stáhne jednu dlaždici celého světa, aby se překlep v klíči poznal hned, ne až prázdnou mapou. */
    fun check(key: String, base: OkHttpClient = client { key }): EsriKeyCheck = runCatchingCancellable {
        val url = "https://$ESRI_TILE_HOST/arcgis/rest/services/World_Imagery/MapServer/tile/0/0/0".toHttpUrl()
        base.newBuilder().callTimeout(CHECK_TIMEOUT_S, TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build()).execute()
            .use { if (it.isSuccessful) EsriKeyCheck.ACCEPTED else if (it.code < SERVER_ERROR) EsriKeyCheck.REJECTED else EsriKeyCheck.UNREACHABLE }
    }.getOrDefault(EsriKeyCheck.UNREACHABLE)

    private const val SERVER_ERROR = 500
}
