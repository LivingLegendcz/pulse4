package app.pulse4.android.net

import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody

/**
 * Omezené čtení HTTP těla přes Okio source – zabraňuje OOM při velké nebo gzip-amplifikované odpovědi (Audit H-11).
 */
internal fun ResponseBody?.readBytesBounded(maxBytes: Int): ByteArray {
    val body = this ?: return ByteArray(0)
    val contentLen = body.contentLength()
    if (contentLen > maxBytes.toLong()) {
        throw IOException("HTTP response exceeds $maxBytes bytes")
    }
    val source = body.source()
    val out = ByteArrayOutputStream(minOf(maxBytes, contentLen.coerceAtLeast(1024L).toInt()))
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val read = source.read(buf, 0, buf.size)
        if (read == -1) break
        total += read
        if (total > maxBytes) {
            throw IOException("HTTP response exceeds $maxBytes bytes")
        }
        out.write(buf, 0, read)
    }
    return out.toByteArray()
}

internal fun ResponseBody?.readStringBounded(maxBytes: Int): String =
    String(readBytesBounded(maxBytes), Charsets.UTF_8)

/** HTTP klient konektorů: bez automatických přesměrování kvůli Cookie/Auth hlavičkám (Audit M-1, H-11, L2). */
internal fun secureHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .callTimeout(60, TimeUnit.SECONDS)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/** Síťová vrstva konektorů. Tokeny ani klíče se nikdy nelogují. */
class OkHttpGateway(
    private val client: OkHttpClient = secureHttpClient(),
    private val maxResponseBytes: Int = 10 * 1024 * 1024,
) : HttpGateway {
    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val b = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> b.header(k, v) }
        return execute(b.build())
    }

    override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val b = Request.Builder().url(url).post(body)
        headers.forEach { (k, v) -> b.header(k, v) }
        return execute(b.build())
    }

    private fun execute(req: Request): HttpResponse =
        client.newCall(req).execute().use { r ->
            val headerMap = LinkedHashMap<String, String>()
            for (name in r.headers.names()) {
                val values = r.headers.values(name)
                headerMap[name] = values.joinToString(if (name.equals("Set-Cookie", ignoreCase = true)) "; " else ", ")
            }
            HttpResponse(r.code, headerMap, r.body.readStringBounded(maxResponseBytes))
        }
}
