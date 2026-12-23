package app.pulse4.android.net

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.HttpGateway
import app.pulse4.ui.ListedRelay
import app.pulse4.ui.RelayDirectory
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Stáhne veřejný adresář propojovacích serverů. Volá se jen po klepnutí na „Najít server“; adresář při tom vidí IP
 * adresu telefonu a nic dalšího. K žádnému serveru ze seznamu se tím aplikace nepřipojuje.
 */
class RelayDirectoryClient(private val http: HttpGateway = defaultGateway(), private val shuffle: (List<ListedRelay>) -> List<ListedRelay> = { it.shuffled() }) {
    /**
     * Servery k výběru; `null`, když se adresář nepodařilo načíst nebo přečíst. Pořadí je pokaždé jiné, aby aplikace
     * žádnému provozovateli neposílala většinu lidí jen proto, že je v adresáři první. Volat mimo hlavní vlákno.
     */
    fun load(): List<ListedRelay>? = runCatchingCancellable {
        val response = http.get(URL, mapOf("Accept" to "application/json"))
        if (response.code == HTTP_OK) RelayDirectory.parse(response.body)?.let(shuffle) else null
    }.onFailure { PLog.w("RelayDirectory", it) { "Loading the relay directory failed" } }.getOrNull()

    companion object {
        const val SITE = "https://directory.rns.recipes"
        const val URL = "$SITE/api/directory/submitted?status=online"
        private const val HTTP_OK = 200
        private const val TIMEOUT_S = 15L
        private const val MAX_BYTES = 2 * 1024 * 1024

        private fun defaultGateway() = OkHttpGateway(
            OkHttpClient.Builder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build(),
            MAX_BYTES,
        )
    }
}
