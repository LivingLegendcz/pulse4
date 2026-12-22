package app.pulse4.android.reticulum

import app.pulse4.domain.PLog
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Živý test proti skutečnému Garmin Connect (SSO přihlášení + čtení dat přes connectapi).
 *
 * Běží jen s proměnnými prostředí GARMIN_TEST_EMAIL a GARMIN_TEST_PASSWORD (GitHub secrets,
 * workflow `garmin-live.yml` jen na main / týdně / ručně). Bez nich se test přeskočí, takže
 * běžné CI, PR z forků i lokální `testDebugUnitTest` na Garmin vůbec nesáhnou.
 *
 * Účet by měl být testovací a bez dvoufázového ověření (MFA kód nemá CI odkud vzít).
 * Přihlašovací údaje ani tokeny se nikde nevypisují; do asercí jdou jen počty a typy.
 */
class GarminLiveTest {
    private val email = System.getenv("GARMIN_TEST_EMAIL").orEmpty()
    private val password = System.getenv("GARMIN_TEST_PASSWORD").orEmpty()

    private val store = ConcurrentHashMap<String, String>()
    private val api = ExtendedGarminApi(
        secretStorage = object : GarminSecretStorage {
            override fun getString(key: String): String? = store[key]
            override fun putString(key: String, value: String) { store[key] = value }
            override fun delete(key: String) { store.remove(key) }
        },
    )

    private val logBefore = PLog.isDebug to PLog.sink

    /**
     * Logger je jeden pro celé JVM testů. Bez vrácení (i u přeskočeného testu) by všechny další testy běžely
     * s ladicím výpisem na výstup, tedy pomaleji a s jiným časováním vláken.
     */
    @After
    fun restoreLog() {
        PLog.isDebug = logBefore.first
        PLog.sink = logBefore.second
    }

    /**
     * Diagnostika do výstupu testu: jen přes [PLog.redact] (e-maily, tokeny, tikety, hesla pryč)
     * a u výjimek typ + prvních pár rámců zásobníku (třída, metoda, řádek), nikdy surová data.
     */
    private fun installRedactedLogSink() {
        PLog.isDebug = true
        PLog.sink = PLog.Sink { level, tag, message, throwable ->
            println("Garmin live log: [$level/$tag] ${PLog.redact(message)}")
            var t = throwable
            var depth = 0
            while (t != null && depth < 3) {
                println("Garmin live log:   ${t.javaClass.name}: ${PLog.redact(t.message.orEmpty())}")
                t.stackTrace.take(6).forEach { f -> println("Garmin live log:     at ${f.className}.${f.methodName}:${f.lineNumber}") }
                t = t.cause
                depth++
            }
        }
    }

    @Test
    fun loginAndReadActivitiesAndWorkouts() {
        installRedactedLogSink()
        assumeTrue("GARMIN_TEST_EMAIL/PASSWORD nejsou nastavené – živý Garmin test přeskočen", email.isNotBlank() && password.isNotBlank())

        val login = try {
            api.loginPassword(email, password)
        } catch (e: app.pulse4.provider.ProviderError) {
            // Text chyby neobsahuje údaje (jen kód a popis kroku SSO); pomůže rozlišit WAF/blokaci IP od špatného hesla.
            println("Garmin live: přihlášení selhalo s ${e.errorCode}: ${e.message}")
            throw e
        }
        assumeTrue("Testovací účet vyžaduje MFA – vypněte ho, CI kód zadat neumí", login != LoginResult.NeedsMfa)
        assertEquals(LoginResult.Ok, login)
        assertTrue(api.ensureSession(), "Po přihlášení musí existovat platná relace")

        // Stejná cesta jako import aktivit v Services (stránkovaný seznam).
        val activities = Json.parseToJsonElement(
            api.connectApiJson("/activitylist-service/activities/search/activities?limit=5&start=0")
        ).jsonArray
        println("Garmin live: aktivit na první stránce = ${activities.size}")

        val workouts = api.listWorkouts()
        println("Garmin live: tréninků v knihovně = ${workouts.size}")
        workouts.forEach { assertTrue(it.id.isNotBlank()) }

        // Stažení FIT poslední aktivity, pokud nějaká je (ověří binární endpoint i limity velikosti).
        val firstId = (activities.firstOrNull() as? JsonObject)?.get("activityId")?.jsonPrimitive?.content
        if (firstId != null) {
            val fit = assertNotNull(api.downloadActivityFit(firstId), "FIT poslední aktivity se nestáhl")
            assertTrue(fit.isNotEmpty())
            println("Garmin live: FIT poslední aktivity má ${fit.size} B")
            // Garmin vrací ZIP s FIT souborem; ověřit, že stažení není oříznuté (celý ZIP i hlavička a délka FIT).
            val fitBytes = if (fit.size > 4 && fit[0] == 'P'.code.toByte() && fit[1] == 'K'.code.toByte()) {
                java.util.zip.ZipInputStream(fit.inputStream()).use { zip ->
                    var entry = zip.nextEntry
                    var found: ByteArray? = null
                    while (entry != null && found == null) {
                        if (entry.name.endsWith(".fit", ignoreCase = true)) found = zip.readBytes()
                        entry = zip.nextEntry
                    }
                    assertNotNull(found, "ZIP z Garminu neobsahuje .fit soubor")
                }
            } else {
                fit
            }
            assertTrue(fitBytes.size >= 14, "FIT je příliš krátký")
            assertEquals(".FIT", String(fitBytes, 8, 4, Charsets.US_ASCII), "Chybí FIT hlavička")
            val headerSize = fitBytes[0].toInt() and 0xFF
            val dataSize = java.nio.ByteBuffer.wrap(fitBytes, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            assertEquals(headerSize + dataSize + 2, fitBytes.size, "Délka FIT neodpovídá hlavičce (oříznuté stažení?)")
            println("Garmin live: FIT uvnitř má ${fitBytes.size} B, hlavička i délka sedí (${if (fitBytes === fit) "bez ZIP" else "ze ZIP"})")
        }
        api.logout()
    }
}
