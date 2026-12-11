package app.pulse4.android.reticulum

import app.pulse4.android.net.OkHttpGateway
import app.pulse4.garmin.ApiKeyProvider
import app.pulse4.garmin.GarminEndpointsConfig
import app.pulse4.garmin.GarminPersonalFetcher
import app.pulse4.provider.ProviderError
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Živý test oficiální cesty (Garmin personal API s osobním API klíčem) se stejnou konfigurací
 * endpointů, jakou má aplikace (`assets/garmin_endpoints.json`).
 *
 * Běží jen s proměnnou prostředí GARMIN_TEST_API_KEY (GitHub secret, workflow `garmin-live.yml`).
 * Klíč ani tokeny se nevypisují; do výstupu jdou jen počty záznamů a kódy chyb po oblastech.
 */
class GarminPersonalApiLiveTest {
    private val apiKey = System.getenv("GARMIN_TEST_API_KEY").orEmpty().trim().removePrefix("ApiKey ").trim()

    @Test
    fun everyConfiguredAreaFetchesWithoutAuthErrors() {
        assumeTrue("GARMIN_TEST_API_KEY není nastavený – živý test Garmin API přeskočen", apiKey.isNotBlank())

        val config = GarminEndpointsConfig.parse(File("src/main/assets/garmin_endpoints.json").readText())
        val fetcher = GarminPersonalFetcher(
            config = config,
            http = OkHttpGateway(),
            keys = ApiKeyProvider { apiKey },
            accountId = "ci-live-test",
            zoneId = "Europe/Prague",
            initialDays = 3,
        )
        val areas = config.endpoints.map { it.area }.distinct()
        val failures = mutableListOf<String>()
        var total = 0
        for (area in areas) {
            try {
                val batch = fetcher.fetch(area, sinceMs = null)
                total += batch.items.size
                println("Garmin API live: $area = ${batch.items.size} záznamů, varování ${batch.warnings}")
            } catch (e: ProviderError) {
                println("Garmin API live: $area selhalo s ${e.errorCode}")
                if (e is ProviderError.Unauthorized || e is ProviderError.Forbidden) {
                    failures += "$area=${e.errorCode}"
                }
            }
        }
        if (failures.isNotEmpty()) fail("Garmin API odmítlo klíč nebo endpoint: $failures")
        assertTrue(areas.isNotEmpty())
        println("Garmin API live: celkem $total záznamů za 3 dny")
    }
}
