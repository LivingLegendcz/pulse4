package app.pulse4.android.di

import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.provider.ProviderError
import app.pulse4.training.BodyWeighIn
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WeightToGarminTest {
    private val now = 1_798_819_200_000L
    private val hour = 3_600_000L
    private var saved: String? = null
    private var account: String? = "garmin|1001"
    private var own = listOf(weighIn("g1", now - 2 * hour, 80.25))
    private val garmin = FakeGarmin()
    private val sender = WeightToGarmin({ saved }, { saved = it }, garmin, { account }, { own })
    private var env: WithingsTestEnv? = null

    @AfterTest
    fun close() { env?.close() }

    private fun weighIn(key: String, atMs: Long, kg: Double) = BodyWeighIn(key, atMs, day(atMs), "Europe/Prague", kg, fatPct = 18.0)
    private fun day(atMs: Long) = java.time.Instant.ofEpochMilli(atMs).atZone(ZoneId.of("Europe/Prague")).toLocalDate().toString()

    /** Účet, který soubor zpracuje hned, pokud [processes]. */
    private inner class FakeGarmin : GarminWeightApi {
        val account = ArrayList<GarminWeighIn>()
        var uploads = 0
        var plain = 0
        var processes = true
        var uploadFails: ProviderError? = null
        var readFails: ProviderError? = null
        override fun weighIns(from: String, to: String): List<GarminWeighIn> {
            readFails?.let { throw it }
            assertTrue(LocalDate.parse(from) <= LocalDate.parse(to))
            return account.filter { it.localDate!! in from..to }
        }
        override fun uploadWeighIns(fit: ByteArray) {
            uploads++
            if (processes) own.filter { o -> account.none { it.atMs == o.atMs } }.forEach { account += GarminWeighIn(it.atMs, it.localDate, it.kg, manual = false) }
            uploadFails?.let { throw it }
        }
        override fun addWeight(kg: Double, atMs: Long, zoneId: String) {
            plain++
            account += GarminWeighIn(atMs, day(atMs), kg, manual = true)
        }
    }

    @Test
    fun nothing_is_written_until_the_user_turns_it_on_and_then_each_weighing_goes_once() {
        assertEquals(0, sender.run(now))
        assertTrue(sender.setEnabled(true, now))
        assertEquals(1, sender.run(now))
        repeat(3) { assertEquals(0, sender.run(now + (it + 1) * hour)) }
        assertEquals(1 to 0, garmin.uploads to garmin.plain)
        // Smazané v Garminu se nevrací a vypnutí zastaví i nová vážení.
        garmin.account.clear()
        assertEquals(0, sender.run(now + 5 * hour))
        sender.setEnabled(false, now)
        own = own + weighIn("g2", now, 80.0)
        assertEquals(0, sender.run(now + 6 * hour))
        assertEquals(1, garmin.uploads)
    }

    @Test
    fun a_weighing_already_typed_into_garmin_that_day_is_not_added_again() {
        garmin.account += GarminWeighIn(now + hour, day(now), 80.3, manual = true)
        own = own + weighIn("g2", now - 30 * hour, 81.0)
        sender.setEnabled(true, now)
        assertEquals(1, sender.run(now))
        assertEquals(listOf(80.3, 81.0), garmin.account.map { it.kg }.filter { it != 80.25 })
    }

    @Test
    fun a_lost_answer_does_not_double_the_weighing_and_an_ignored_file_falls_back_to_plain_weight() {
        garmin.uploadFails = ProviderError.Timeout()
        sender.setEnabled(true, now)
        sender.run(now)
        sender.run(now + hour)
        assertEquals(Triple(1, 0, 1), Triple(garmin.uploads, garmin.plain, garmin.account.size))

        garmin.processes = false
        garmin.uploadFails = null
        own = own + weighIn("g2", now, 79.9)
        sender.run(now + hour)
        assertEquals(0, garmin.plain)
        repeat(2) { sender.run(now + (2 + it) * hour) }
        assertEquals(1 to 2, garmin.plain to garmin.account.size)
    }

    @Test
    fun a_refused_file_sends_the_weight_alone_and_an_outage_keeps_it_waiting() {
        garmin.readFails = ProviderError.Network("offline")
        sender.setEnabled(true, now)
        assertEquals(0, sender.run(now))
        assertEquals(ProviderError.NETWORK_CODE, sender.state().error)
        garmin.readFails = null
        garmin.processes = false
        garmin.uploadFails = ProviderError.Server(412)
        assertEquals(1, sender.run(now + 60_000))
        assertEquals(1, garmin.plain)
        assertEquals(null, sender.state().error)
        // Chyba serveru počká hodinu, aby se Garmin nezkoušel při každé synchronizaci.
        garmin.uploadFails = ProviderError.Server(500)
        own = own + weighIn("g2", now, 79.0)
        repeat(3) { sender.run(now + hour + it * 60_000) }
        assertEquals(2, garmin.uploads)
        garmin.uploadFails = null
        assertEquals(1, sender.run(now + 3 * hour))
    }

    @Test
    fun another_garmin_account_or_withings_profile_has_to_be_confirmed_again() {
        sender.setEnabled(true, now)
        account = "other|1001"
        assertFalse(sender.enabled())
        assertEquals(0, sender.run(now))
        account = null
        assertFalse(sender.setEnabled(true, now))
        assertEquals(0, garmin.uploads)
    }

    @Test
    fun answers_of_the_account_and_of_the_personal_api_are_both_understood() {
        fun body(time: String) = """{"dailyWeightSummaries":[{"summaryDate":"2027-01-01","numOfWeightEntries":2,"latestWeight":{"weight":80000},
            "allWeightMetrics":[{"weight":80250.0,"timestampGMT":$time,"sourceType":"MANUAL","calendarDate":"2027-01-01"},{"weight":80000,"sourceType":"INDEX_SCALE"}]}]}"""
        for (time in listOf("1798790400000", "\"2027-01-01T08:00:00.000Z\"")) {
            val read = GarminWeighIn.parse(body(time))
            assertEquals(GarminWeighIn(1_798_790_400_000L, "2027-01-01", 80.25, true), read[0])
            assertEquals(GarminWeighIn(null, "2027-01-01", 80.0, false), read[1])
        }
        assertEquals(emptyList(), GarminWeighIn.parse("""{"dailyWeightSummaries":[]}"""))
    }

    @Test
    fun only_own_decided_weighings_from_withings_are_sent_and_the_copy_from_garmin_is_not_a_second_one() {
        val e = WithingsTestEnv().also { env = it }
        e.saveSession()
        val at = System.currentTimeMillis() - 2 * hour
        e.http.groupsJson = listOf(
            WithingsTestEnv.group(1, 0, at / 1000, 80_250, fatMilliPct = 18_500, muscleG = 61_900),
            WithingsTestEnv.group(2, 1, (at - hour) / 1000, 62_000, fatMilliPct = 25_000), // nejednoznačná osoba
        ).joinToString(",")
        assertNotNull(e.withings.runImport(at + hour))
        val sent = WeightToGarmin.weighings(e.sl.bodyComposition, WithingsTestEnv.OWNER_UID.toString()).single()
        assertEquals(listOf(80.25, 18.5, 61.9, null), listOf(sent.kg, sent.fatPct, sent.muscleKg, sent.boneKg))

        fun back(type: MetricType, value: Double) = MetricObservation(
            id = "back-$type", provider = Provider.GARMIN_PERSONAL, accountId = e.sl.settings.accountId, externalId = null, type = type,
            startUtcMs = sent.atMs, endUtcMs = null, value = value, zoneId = sent.zoneId, localDate = sent.localDate,
        )
        e.db.observations().upsert(listOf(back(MetricType.WEIGHT, 80.25), back(MetricType.BODY_FAT, 18.5)).map { it.toRow() })
        for (type in listOf(MetricType.WEIGHT, MetricType.BODY_FAT)) assertEquals(Provider.WITHINGS_API, e.sl.bodyComposition.effectiveRows(listOf(type), 30).getValue(type).single().provider)
        // „Cizí“ vyřadí vážení i z odesílání, přestože jeho kopie z Garminu zůstala uložená.
        e.sl.bodyComposition.reject("WITHINGS_API|1001|id:1:1", at)
        assertEquals(emptyList(), WeightToGarmin.weighings(e.sl.bodyComposition, WithingsTestEnv.OWNER_UID.toString()))
    }
}
