package app.pulse4.garmin

import app.pulse4.domain.MetricType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Která hodnota denního bloku Body Battery se ukládá. Garmin posílá `minValue`, `maxValue`, `chargedValue`,
 * `drainedValue` a `latestValue`; jen `latestValue` nemá pevný význam v rámci dne (ráno stav po spánku, u hotového dne
 * zbytek před usnutím). Aplikace hodnotu popisuje a porovnává jako ranní nabití, proto se ukládá denní maximum.
 */
class BodyBatteryDayValueTest {
    private val cfg = GarminEndpointsConfig.parse(java.io.File("../app/src/main/assets/garmin_endpoints.json").readText())
    private val spec = cfg.endpoints.single { it.metric == MetricType.BODY_BATTERY }
    private val sampleJson = java.io.File("../docs/samples/dailysummaries.json").readText()

    /** Dny vzorku, jejichž wellness den je úplný (končí 23:00 GMT = místní půlnoc). */
    private val finishedDays = listOf("2025-01-12", "2025-01-13", "2025-01-14")

    @Test
    fun `finished days are stored at their peak after the night, not at the bedtime remainder`() {
        val stored = ResponseMapper.map(spec, sampleJson, "acc", "Europe/Prague").items.associateBy { it.localDate }
        val garminDays = Json.parseToJsonElement(sampleJson).jsonObject.getValue("data").jsonArray.map { it.jsonObject }
        val peak = garminDays.associate {
            it.getValue("calendarDate").jsonPrimitive.content to
                it.getValue("bodyBattery").jsonObject.getValue("maxValue").jsonPrimitive.content.toDouble()
        }
        assertEquals(listOf(80.0, 80.0, 80.0), finishedDays.map { peak[it] }, "vzorek: každý den vrcholí na 80")
        assertEquals(finishedDays.map { peak[it] }, finishedDays.map { stored[it]?.value })
        // Zbytek před usnutím (15, 16, 30) a denní minimum zůstávají dostupné vedle hodnoty.
        assertEquals(listOf(15.0, 16.0, 30.0), finishedDays.map { GarminOrigin.number(stored[it]?.origin, "latest") })
        assertEquals(listOf(15.0, 20.0, 20.0), finishedDays.map { GarminOrigin.number(stored[it]?.origin, "min") })
    }

    @Test
    fun `the stored day value does not depend on the time of the last sync`() {
        fun day(latest: Int, endGmt: String) = """
            {"data": [{"calendarDate": "2025-01-15",
              "wellnessChronology": {"startTimestampGmt": "2025-01-14T23:00:00.0", "endTimestampGmt": "$endGmt"},
              "bodyBattery": {"minValue": 20, "maxValue": 80, "chargedValue": 60, "drainedValue": 50, "latestValue": $latest}}]}
        """.trimIndent()
        val morningSync = ResponseMapper.map(spec, day(latest = 78, endGmt = "2025-01-15T07:10:00.0"), "acc", "Europe/Prague").items.single()
        val eveningSync = ResponseMapper.map(spec, day(latest = 18, endGmt = "2025-01-15T22:40:00.0"), "acc", "Europe/Prague").items.single()
        assertEquals(morningSync.id, eveningSync.id, "obě synchronizace píší tentýž denní řádek")
        assertEquals(80.0, morningSync.value)
        assertEquals(morningSync.value, eveningSync.value)
        assertEquals(78.0, GarminOrigin.number(morningSync.origin, "latest"))
        assertEquals(18.0, GarminOrigin.number(eveningSync.origin, "latest"))
    }

    @Test
    fun `origin marks which provider field the value is and old rows carry no mark`() {
        val row = ResponseMapper.map(spec, sampleJson, "acc", "Europe/Prague").items.first()
        assertEquals("garmin:value=maxValue:min=15.0:latest=15.0", row.origin)
        assertEquals("maxValue", GarminOrigin.valueField(row.origin))
        assertNull(GarminOrigin.valueField(null))
        assertNull(GarminOrigin.number(null, "latest"))
        assertNull(GarminOrigin.number("withings:ecg:sig=1:afib=0", "latest"))
        assertNull(GarminOrigin.number("garmin:value=maxValue:min=abc", "min"))
        // Chybějící doplňující číslo se vynechá; hodnota dne zůstává.
        val partial = """
            {"data": [{"calendarDate": "2025-01-15",
              "wellnessChronology": {"startTimestampGmt": "2025-01-14T23:00:00.0", "endTimestampGmt": "2025-01-15T07:10:00.0"},
              "bodyBattery": {"maxValue": 64}}]}
        """.trimIndent()
        val item = ResponseMapper.map(spec, partial, "acc", "Europe/Prague").items.single()
        assertEquals(64.0, item.value)
        assertEquals("garmin:value=maxValue", item.origin)
        // Metriky bez doplňujících čísel origin nemají.
        val rhr = cfg.endpoints.first { it.metric == MetricType.RESTING_HEART_RATE && it.fallback }
        assertNull(ResponseMapper.map(rhr, sampleJson, "acc", "Europe/Prague").items.firstOrNull()?.origin)
    }
}
