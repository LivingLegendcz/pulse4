package app.pulse4.withings

import app.pulse4.domain.MeasurementConfirmations
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.domain.Weighings
import app.pulse4.provider.AreaResult
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.AreaStatus
import app.pulse4.provider.Batch
import app.pulse4.provider.Freshness
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Účetnictví synchronizace Withings: co se smí smazat, co se musí ohlásit a co se po výpadku dočte.
 * Testy pohánějí produkční [WithingsWebFetcher] a [SyncEngine] proti skriptovanému `scalews.withings.com`.
 */
class WithingsWebFetcherSyncTest {

    private val day = 86_400_000L

    private class MemStates(initial: AreaState = AreaState()) : AreaStateStore {
        var state = initial
        override fun get(area: SyncArea): AreaState = state
        override fun put(area: SyncArea, state: AreaState) { this.state = state }
    }

    private fun session() = WithingsWebSession(
        cookies = "session_key=k",
        sessionToken = "t",
        primaryUserId = 1001L,
        primaryUserName = "P",
        primaryUserTimezone = "Europe/Prague",
        // čerstvé prodloužení, aby se v testech nespouštělo proaktivní udržování relace
        lastExtendedMs = Long.MAX_VALUE / 2,
    )

    private fun ok(body: String) = HttpResponse(200, emptyMap(), """{"status":0,"body":$body}""")

    private val oneWeighing =
        """{"more":0,"measuregrps":[{"grpid":7,"attrib":0,"date":1730000000,"category":1,
           "measures":[{"value":80100,"unit":-3,"type":1}]}]}"""

    private val emptyWatch = """{"more":0,"series":[],"activities":[]}"""

    private fun fetcher(
        http: HttpGateway,
        nowMs: () -> Long,
        existingIds: (Long, Long) -> Set<String> = { _, _ -> emptySet() },
        confirmations: MeasurementConfirmations = MeasurementConfirmations { false },
        subAreas: WithingsSubAreaStore = InMemoryWithingsSubAreaStore(),
    ) = WithingsWebFetcher(
        client = WithingsWebClient(http),
        sessionProvider = { session() },
        defaultZone = "Europe/Prague",
        existingIds = existingIds,
        confirmations = confirmations,
        nowMs = nowMs,
        subAreas = subAreas,
    )

    // ------------------------------------------------------------------------------------------------
    // Potvrzení „Moje“ musí přežít další čtení okna: zdroj vážení pokaždé znovu označí jako nejednoznačné.
    // ------------------------------------------------------------------------------------------------
    @Test
    fun `confirmed ambiguous weighing stays confirmed after the next incremental sync`() {
        val weighingSec = 1_730_000_000L
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (form["action"]) {
                    "getmeas" -> ok(
                        """{"more":0,"measuregrps":[{"grpid":42,"attrib":1,"date":$weighingSec,"category":1,
                           "measures":[{"value":80100,"unit":-3,"type":1},{"value":21500,"unit":-3,"type":6}]}]}"""
                    )
                    "list" -> ok("""{"more":0,"series":[]}""")
                    else -> ok(emptyWatch)
                }
        }
        // Tabulka se sémantikou REPLACE (ObservationDao.upsert) a uložená potvrzení uživatele.
        val table = LinkedHashMap<String, MetricObservation>()
        val confirmed = HashSet<String>()
        var now = weighingSec * 1000L + 3_600_000L
        val engine = SyncEngine(
            fetcher(http, { now }, existingIds = { _, _ -> table.keys.toSet() }, confirmations = { it in confirmed }),
            { _, b -> b.items.forEach { table[it.id] = it } },
            MemStates(),
        )

        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)
        val weight = table.values.single { it.type == MetricType.WEIGHT }
        assertEquals(Quality.SUSPECT, weight.quality, "attrib=1 is imported as SUSPECT")

        // Uživatel klepne na „Moje“: potvrzení se uloží pro celé vážení.
        confirmed += Weighings.weighingKey(weight)

        now += 3_600_000L
        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)

        assertEquals(
            listOf(Quality.OK, Quality.OK),
            table.values.filter { it.type == MetricType.WEIGHT || it.type == MetricType.BODY_FAT }.map { it.quality },
            "the confirmation covers the whole weighing and survives the re-import",
        )
    }

    // ------------------------------------------------------------------------------------------------
    // Seznam EKG je stránkovaný (more/offset).
    // ------------------------------------------------------------------------------------------------
    private fun pagedHeartHttp(requestedOffsets: MutableList<String?>, secondPage: () -> HttpResponse) = object : HttpGateway {
        override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
        override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
            when (form["action"]) {
                "getmeas" -> ok(oneWeighing)
                "list" -> {
                    requestedOffsets += form["offset"]
                    if (form["offset"] == null) {
                        ok("""{"more":1,"offset":1,"series":[{"ecg":{"signalid":2002,"afib":0},"timestamp":1729900000,"heart_rate":60}]}""")
                    } else {
                        secondPage()
                    }
                }
                else -> ok(emptyWatch)
            }
    }

    private val olderEcgPage =
        """{"more":0,"offset":0,"series":[{"ecg":{"signalid":1001,"afib":1},"timestamp":1700000000,"heart_rate":95}]}"""

    private fun olderAfibId() = WithingsWebMapper.mapEcgSummaries(
        listOf(WithingsEcgSummary(signalId = 1001, timestampSec = 1_700_000_000L, heartRate = 95, afibClassification = 1)),
        1001L, "Europe/Prague",
    ).single { it.type == MetricType.ECG_AFIB }.id

    @Test
    fun `ECGs beyond the first heart-list page are imported`() {
        val offsets = mutableListOf<String?>()
        val batch = fetcher(pagedHeartHttp(offsets) { ok(olderEcgPage) }, { 1_730_100_000_000L }).fetch(SyncArea.WEIGHT, null)

        val signals = batch.items.filter { it.type == MetricType.ECG_AFIB }.mapNotNull { it.externalId }
        assertEquals(listOf(null, "1"), offsets, "the second page must be requested with the offset the server returned")
        assertTrue(signals.any { it.startsWith("ecg:2002:") } && signals.any { it.startsWith("ecg:1001:") }, "imported=$signals")
        assertTrue(batch.warnings.isEmpty(), "warnings=${batch.warnings}")
    }

    @Test
    fun `full re-import does not tombstone an older ECG that sits on the second heart-list page`() {
        val offsets = mutableListOf<String?>()
        val olderAfibId = olderAfibId()
        val batch: Batch = fetcher(
            pagedHeartHttp(offsets) { ok(olderEcgPage) },
            { 1_730_100_000_000L },
            // starší EKG (epizoda AFib) se importovalo před měsíci
            existingIds = { _, _ -> setOf(olderAfibId) },
        ).fetch(SyncArea.WEIGHT, null) // reset kurzoru -> okno 730 dní

        assertFalse(olderAfibId in batch.tombstones, "tombstones=${batch.tombstones}, offsets requested=$offsets")
    }

    @Test
    fun `an ECG list that could not be read completely deletes nothing and is reported`() {
        val offsets = mutableListOf<String?>()
        val olderAfibId = olderAfibId()
        val batch = fetcher(
            pagedHeartHttp(offsets) { HttpResponse(503, emptyMap(), "<html>Service Unavailable</html>") },
            { 1_730_100_000_000L },
            existingIds = { _, _ -> setOf(olderAfibId) },
        ).fetch(SyncArea.WEIGHT, null)

        assertFalse(olderAfibId in batch.tombstones, "a missing id on an unread page is no proof of deletion")
        assertEquals(listOf("ECG=Server"), batch.warnings)
        assertTrue(batch.items.any { it.type == MetricType.WEIGHT }, "the weighing itself is still imported")
    }

    @Test
    fun `a heart list that keeps announcing more pages without moving the offset is treated as incomplete`() {
        val olderAfibId = olderAfibId()
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (form["action"]) {
                    "getmeas" -> ok(oneWeighing)
                    "list" -> ok("""{"more":1,"offset":0,"series":[{"ecg":{"signalid":2002,"afib":0},"timestamp":1729900000}]}""")
                    else -> ok(emptyWatch)
                }
        }
        val batch = fetcher(http, { 1_730_100_000_000L }, existingIds = { _, _ -> setOf(olderAfibId) }).fetch(SyncArea.WEIGHT, null)

        assertFalse(olderAfibId in batch.tombstones)
        assertEquals(listOf("ECG=Server"), batch.warnings)
    }

    // ------------------------------------------------------------------------------------------------
    // Selhání dílčích požadavků (EKG, spánek, aktivita, tréninky) se nesmí tvářit jako zelená synchronizace.
    // ------------------------------------------------------------------------------------------------
    @Test
    fun `failing sleep and activity endpoints are reported as a partial sync, not as all green`() {
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (form["action"]) {
                    "getmeas" -> ok(oneWeighing)
                    "list" -> ok("""{"more":0,"series":[]}""")
                    // v2/sleep, v2/measure getactivity/getworkouts: chybová stránka serveru
                    else -> HttpResponse(503, emptyMap(), "<html>Service Unavailable</html>")
                }
        }
        val now = 1_730_100_000_000L
        val states = MemStates(AreaState(cursorMs = now - day, lastSuccessMs = now - day))
        var saved: Batch? = null
        val engine = SyncEngine(fetcher(http, { now }), { _, b -> saved = b }, states)

        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)

        assertEquals(listOf("STEPS=Server", "SLEEP=Server", "WORKOUTS=Server"), requireNotNull(saved).warnings)
        assertEquals("Partial:STEPS=Server,SLEEP=Server,WORKOUTS=Server", states.state.lastError)
        // Váha se uložila, oblast proto není v chybě; varování zůstává vidět v textu stavu.
        assertEquals(AreaStatus.OK, Freshness.statusOf(SyncArea.WEIGHT, states.state, now))
    }

    @Test
    fun `an account without a watch whose endpoints answer with empty lists has no warnings`() {
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (form["action"]) {
                    "getmeas" -> ok(oneWeighing)
                    "list" -> ok("""{"more":0,"series":[]}""")
                    else -> ok(emptyWatch)
                }
        }
        val now = 1_730_100_000_000L
        val states = MemStates()
        val subAreas = InMemoryWithingsSubAreaStore()
        val engine = SyncEngine(fetcher(http, { now }, subAreas = subAreas), { _, _ -> }, states)

        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)

        assertEquals(null, states.state.lastError)
        assertEquals(WithingsSubArea.entries.map { now }, WithingsSubArea.entries.map { subAreas.lastGoodMs(it) })
    }

    @Test
    fun `nights missed during a long sleep-endpoint outage are requested again after recovery`() {
        var sleepUp = true
        val sleepRequestsFrom = mutableListOf<String>()
        val activityRequestsFrom = mutableListOf<String>()
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (form["action"]) {
                    "getmeas" -> ok(oneWeighing)
                    "list" -> ok("""{"more":0,"series":[]}""")
                    "getsummary" -> if (sleepUp) {
                        sleepRequestsFrom += form["startdateymd"].orEmpty()
                        ok("""{"more":0,"series":[]}""")
                    } else {
                        HttpResponse(503, emptyMap(), "<html>Service Unavailable</html>")
                    }
                    "getactivity" -> {
                        activityRequestsFrom += form["startdateymd"].orEmpty()
                        ok(emptyWatch)
                    }
                    else -> ok(emptyWatch)
                }
        }
        var now = 1_730_100_000_000L
        val outageStart = now
        val states = MemStates()
        val engine = SyncEngine(fetcher(http, { now }), { _, _ -> }, states)

        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success) // poslední zdravá synchronizace
        sleepUp = false
        repeat(21) {
            now += day
            assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)
            assertEquals("Partial:SLEEP=Server", states.state.lastError, "the outage must be visible on every run")
        }
        sleepUp = true
        sleepRequestsFrom.clear()
        activityRequestsFrom.clear()
        now += day
        assertTrue(engine.runArea(SyncArea.WEIGHT, now) is AreaResult.Success)

        val firstMissedNight = WithingsWatchMapper.formatYmd(outageStart, "Europe/Prague")
        val requestedFrom = sleepRequestsFrom.single()
        assertTrue(
            requestedFrom <= firstMissedNight,
            "nights since $firstMissedNight were never downloaded, but the recovered sync asks only from $requestedFrom",
        )
        // Oblast, která celou dobu fungovala, se nečte zbytečně daleko: jen obvyklý překryv od kurzoru.
        assertEquals(WithingsWatchMapper.formatYmd(now - day - 14 * day, "Europe/Prague"), activityRequestsFrom.single())
        assertEquals(null, states.state.lastError, "after recovery the warning disappears")
    }

    @Test
    fun `failed sub-areas can be read back from the stored sync state`() {
        assertEquals(
            listOf(WithingsSubArea.DAILY_ACTIVITY, WithingsSubArea.SLEEP),
            WithingsSubArea.failedIn("Partial:SLEEP=Server,STEPS=Network"),
        )
        assertEquals(listOf(WithingsSubArea.ECG), WithingsSubArea.failedIn("Partial:ECG=Server"))
        assertEquals(emptyList(), WithingsSubArea.failedIn(null))
        assertEquals(emptyList(), WithingsSubArea.failedIn("Unauthorized"), "a full failure is not a sub-area warning")
    }

    @Test
    fun `watch data is never requested further back than the initial watch window`() {
        val requestedFrom = LinkedHashMap<String, String>()
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = error("unused")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                when (val action = form["action"].orEmpty()) {
                    "getmeas" -> ok(oneWeighing)
                    "list" -> ok("""{"more":0,"series":[]}""")
                    else -> {
                        form["startdateymd"]?.let { requestedFrom[action] = it }
                        ok(emptyWatch)
                    }
                }
        }
        val now = 1_730_100_000_000L
        // Spánek se naposledy podařil před rokem (např. dlouho rozbitý endpoint), ostatní oblasti včera.
        val subAreas = InMemoryWithingsSubAreaStore().apply {
            markGood(WithingsSubArea.SLEEP, now - 365 * day)
            markGood(WithingsSubArea.DAILY_ACTIVITY, now - day)
            markGood(WithingsSubArea.WORKOUTS, now - day)
        }

        fetcher(http, { now }, subAreas = subAreas).fetch(SyncArea.WEIGHT, now - 15 * day)

        val floor = WithingsWatchMapper.formatYmd(now - 90 * day, "Europe/Prague")
        val usual = WithingsWatchMapper.formatYmd(now - 15 * day, "Europe/Prague")
        assertEquals(mapOf("getactivity" to usual, "getsummary" to floor, "getworkouts" to usual), requestedFrom)
    }
}
