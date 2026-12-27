package app.pulse4.android.net

import app.pulse4.ui.MapProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class MapHttpTest {
    private val sent = ArrayList<Request>()

    /** Klient se zachycenou sítí: poslední článek odpoví místo serveru. */
    private fun client(type: String, code: Int = 200): OkHttpClient = MapHttp.client { "muj-klic" }.newBuilder().addInterceptor(
        Interceptor { chain ->
            sent += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .header("Content-Type", type).body("x".toResponseBody(type.toMediaType())).build()
        },
    ).build()

    private fun OkHttpClient.load(url: String): Response = newCall(Request.Builder().url(url).build()).execute()

    @Test
    fun `the key goes to Esri only and the map library never sees it`() {
        val http = client("image/jpeg")
        val esri = http.load(MapProvider.ESRI_OWN_KEY.tileUrls.single().replace("{z}/{y}/{x}", "3/2/4"))
        assertEquals("muj-klic", sent.last().url.queryParameter("token"))
        assertNull(esri.request.url.queryParameter("token"))
        assertEquals(listOf("User-Agent" to MapUserAgent.VALUE), sent.last().headers.toList(), "nothing else about the phone leaves it")
        val others = MapProvider.entries.filter { it != MapProvider.ESRI_OWN_KEY }.flatMap { it.tileUrls } +
            listOf("https://ibasemaps-api.arcgis.com.example.org/{z}/{x}/{y}", "http://ibasemaps-api.arcgis.com/{z}/{x}/{y}")
        for (url in others) {
            http.load(url.replace("{z}/{x}/{y}", "3/4/2"))
            assertNull(sent.last().url.queryParameter("token"), url)
        }
    }

    @Test
    fun `a refusal sent as a successful text answer is not a tile`() {
        assertEquals(EsriKeyCheck.ACCEPTED, MapHttp.check("k", client("image/jpeg")))
        assertEquals(EsriKeyCheck.REJECTED, MapHttp.check("k", client("application/json")))
        assertEquals(EsriKeyCheck.REJECTED, MapHttp.check("k", client("text/html", code = 403)))
        assertEquals(EsriKeyCheck.UNREACHABLE, MapHttp.check("k", client("text/html", code = 503)))
    }
}
