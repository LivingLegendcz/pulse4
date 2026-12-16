package app.pulse4.withings

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.TrendSelector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

private fun grp(id: Long, date: Long, kg: Double, attrib: Int = 0, fat: Double? = null, category: Int = 1, tz: String = "Europe/Prague"): String {
    val w = Math.round(kg * 1000)
    val ms = buildString {
        append("""{"value":$w,"type":1,"unit":-3}""")
        if (fat != null) append(""",{"value":${Math.round(fat * 1000)},"type":6,"unit":-3}""")
    }
    return """{"grpid":$id,"attrib":$attrib,"date":$date,"created":$date,"modified":$date,"category":$category,"deviceid":"dev1","timezone":"$tz","measures":[$ms]}"""
}

class WithingsTest {

    // ---------------- MeasureGroup parser ----------------
    @Test fun `measure parser scales value by 10 to unit power and handles negative values and deleted flag`() {
        val groups = WithingsApi.parse(
            Wire.json.parseToJsonElement(
                """{"measuregrps":[
                    {"grpid":1,"attrib":0,"date":1700000000,"modified":1700000000,"category":1,"measures":[{"value":80123,"type":1,"unit":-3},{"value":-5,"type":6,"unit":-1}]},
                    {"grpid":2,"attrib":0,"date":1700000010,"modified":1700000010,"category":1,"deleted":1,"measures":[]}
                ]}"""
            ) as JsonObject
        )
        assertEquals(2, groups.size)
        assertEquals(80.123, groups[0].measures[0].value, 1e-9)
        assertEquals(-0.5, groups[0].measures[1].value, 1e-9)
        assertTrue(groups[1].deleted)
    }

    // ---------------- stejné vážení přes všechny cesty ----------------
    private fun garminWeight(kg: Double, t: Long) =
        MetricObservation("g$t", Provider.GARMIN_PERSONAL, "a", "g$t", MetricType.WEIGHT, t, null, kg, "Europe/Prague", "2026-10-20")

    @Test fun `the same weighing via withings web, health connect, csv and garmin is one trend point with all sources kept`() {
        val t = 1_790_000_000_000L
        val web = WithingsWebMapper.map(
            WithingsApi.parse(Wire.json.parseToJsonElement("""{"measuregrps":[${grp(5, t / 1000, 80.1)}]}""") as JsonObject),
            1001L,
            "Europe/Prague",
        ).items.single()
        val hc = HealthConnectMapper.map(HcRecord("hc-1", MetricType.WEIGHT, t + 30_000, null, 80.1, HealthConnectMapper.WITHINGS_PACKAGE, t), "Europe/Prague")!!
        val csvText = "Date,Weight (kg),Fat mass (kg)\n" +
            java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.of("Europe/Prague"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + ",80.1,\n"
        val csv = WithingsCsv.parse(csvText.toByteArray(), "Europe/Prague").items.single()
        val garmin = garminWeight(80.1, t + 90_000)
        val all = listOf(garmin, csv, hc, web)
        val pref = listOf(Provider.WITHINGS_API, Provider.HEALTH_CONNECT, Provider.MANUAL, Provider.GARMIN_PERSONAL)
        val trend = TrendSelector.points(all, pref)
        assertEquals(1, trend.size)
        assertEquals(Provider.WITHINGS_API, trend.single().provider)
        assertEquals(4, app.pulse4.domain.DuplicateLinker.cluster(all).single().members.size, "všechny zdroje zůstávají dohledatelné")
        assertEquals(80.1, trend.single().value, 1e-9)
        // jiná osoba/jiné vážení se nesloučí
        assertEquals(2, TrendSelector.points(all + garminWeight(95.0, t + 60_000), pref).size)
    }

    @Test fun `suspect measurements stay out of the trend until confirmed`() {
        val t = 1_790_000_000_000L
        val web = WithingsWebMapper.map(
            WithingsApi.parse(Wire.json.parseToJsonElement("""{"measuregrps":[${grp(5, t / 1000, 80.1, attrib = 1)}]}""") as JsonObject),
            1001L,
            "Europe/Prague",
        ).items.single()
        assertEquals(0, TrendSelector.points(listOf(web), listOf(Provider.WITHINGS_API)).size)
        assertEquals(1, TrendSelector.points(listOf(web), listOf(Provider.WITHINGS_API), includeSuspect = true).size)
        assertEquals(1, TrendSelector.points(listOf(web.copy(quality = Quality.OK)), listOf(Provider.WITHINGS_API)).size)
    }

    // ---------------- CSV ----------------
    @Test fun `csv handles kg lb bom quotes semicolon and decimal comma, reports bad rows with line numbers`() {
        val kg = "\uFEFF\"Date\",\"Weight (kg)\",\"Fat mass (kg)\",\"Comments\"\n\"2026-10-20 07:30:00\",\"80.5\",\"16.1\",\"po \"\"běhu\"\"\"\nnonsense,81,,\n2026-10-21 07:30,5,,\n2026-10-22 07:31:00,79.9,,\n"
        val r = WithingsCsv.parse(kg.toByteArray(), "Europe/Prague")
        assertEquals(listOf(80.5, 79.9), r.items.filter { it.type == MetricType.WEIGHT }.map { it.value })
        assertEquals(20.0, r.items.single { it.type == MetricType.BODY_FAT }.value, 1e-9) // 16.1 / 80.5
        assertEquals(listOf(3, 4), r.errors.map { it.line })
        assertTrue(r.items.all { it.provider == Provider.MANUAL && it.origin == "withings-csv" })

        val lb = WithingsCsv.parse("Date,Weight (lb)\n2026-10-20 07:30:00,176.37\n".toByteArray(), "UTC").items.single()
        assertEquals(80.0, lb.value, 0.01)
        val semi = WithingsCsv.parse("Date;Weight (kg)\n20.10.2026 07:30:00;80,4\n".toByteArray(), "UTC").items.single()
        assertEquals(80.4, semi.value, 1e-9)
    }

    @Test fun `csv is untrusted input - missing columns, empty and huge files are rejected and ids are stable`() {
        assertTrue(WithingsCsv.parse("Foo,Bar\n1,2\n".toByteArray(), "UTC").errors.isNotEmpty())
        assertTrue(WithingsCsv.parse(ByteArray(0), "UTC").errors.isNotEmpty())
        assertTrue(WithingsCsv.parse(ByteArray(WithingsCsv.MAX_BYTES + 1), "UTC").items.isEmpty())
        assertTrue(WithingsCsv.parse("Date,Weight (stone)\n2026-10-20 07:30:00,12\n".toByteArray(), "UTC").items.isEmpty())
        val text = "Date,Weight (kg)\n2026-10-20 07:30:00,80\n".toByteArray()
        assertEquals(WithingsCsv.parse(text, "UTC").items.map { it.id }, WithingsCsv.parse(text, "UTC").items.map { it.id })
    }

    // ---------------- Health Connect ----------------
    private fun hc(id: String, kg: Double, pkg: String = HealthConnectMapper.WITHINGS_PACKAGE, t: Long = 1_790_000_000_000L, off: Int? = null) =
        HcRecord(id, MetricType.WEIGHT, t, off, kg, pkg, t)

    @Test fun `health connect keeps record id and data origin and accepts records of every app by default`() {
        val ok = HealthConnectMapper.map(hc("a", 80.0), "Europe/Prague")!!
        assertEquals("a", ok.externalId)
        assertEquals(HealthConnectMapper.WITHINGS_PACKAGE, ok.origin)
        assertEquals(Provider.HEALTH_CONNECT, ok.provider)
        val other = HealthConnectMapper.map(hc("b", 80.0, pkg = "com.someone.else"), "UTC")
        assertEquals("com.someone.else", other?.origin, "a scale that is not Withings must not be dropped silently")
        assertNull(HealthConnectMapper.map(hc("b", 80.0, pkg = "com.someone.else"), "UTC", allowedOrigins = setOf(HealthConnectMapper.WITHINGS_PACKAGE)))
        assertNull(HealthConnectMapper.map(hc("c", 3.0), "UTC"))
        assertNull(HealthConnectMapper.map(HcRecord("d", MetricType.HRV, 1, null, 50.0, "x", 1), "UTC", emptySet()))
    }

    @Test fun `first health connect read imports weights written by other apps than Withings`() {
        val t = 1_790_000_000_000L
        val fetched = listOf(
            HcRecord("r-samsung", MetricType.WEIGHT, t, 3600, 72.4, "com.sec.android.app.shealth", t),
            HcRecord("r-fit", MetricType.WEIGHT, t - 3_600_000L, 3600, 72.6, "com.google.android.apps.fitness", t),
            HcRecord("r-fat", MetricType.BODY_FAT, t, 3600, 18.5, "com.sec.android.app.shealth", t),
        )
        val applied = HealthConnectMapper.reread(fetched, emptySet(), "Europe/Prague")
        assertEquals(3, applied.upserts.size)
        assertEquals(0, applied.skipped)
        assertEquals(setOf("com.sec.android.app.shealth", "com.google.android.apps.fitness"), applied.upserts.mapNotNull { it.origin }.toSet())
    }

    @Test fun `after token expiry the reread starts at the last successful read or 30 days back, whichever is earlier`() {
        val day = 86_400_000L
        val now = 1_790_000_000_000L
        // Šest týdnů bez čtení: začátek musí ležet před posledním úspěchem, ne jen 30 dní zpět.
        val from = HealthConnectMapper.rereadFromMs(now, lastSuccessMs = now - 42 * day)
        assertTrue(from <= now - 42 * day, "from=$from")
        assertEquals(now - 42 * day - HealthConnectMapper.REREAD_OVERLAP_MS, from)
        // Nedávný nebo neznámý poslední úspěch: výchozí okno.
        assertEquals(now - HealthConnectMapper.DEFAULT_WINDOW_MS, HealthConnectMapper.rereadFromMs(now, lastSuccessMs = now - day))
        assertEquals(now - HealthConnectMapper.DEFAULT_WINDOW_MS, HealthConnectMapper.rereadFromMs(now, lastSuccessMs = null))
        // Poškozený čas (budoucnost, nula) nesmí okno zkrátit ani protáhnout do nekonečna.
        assertEquals(now - HealthConnectMapper.DEFAULT_WINDOW_MS, HealthConnectMapper.rereadFromMs(now, lastSuccessMs = now + day))
        assertEquals(now - HealthConnectMapper.MAX_REREAD_MS, HealthConnectMapper.rereadFromMs(now, lastSuccessMs = 1L))
    }

    @Test fun `tombstones after a reread are limited to the range health connect provably returned`() {
        val day = 86_400_000L
        val now = 1_790_000_000_000L
        val readFrom = now - 60 * day
        // Nic se nevrátilo nebo jen čerstvé záznamy: jistota je jen v okně čitelném vždy.
        assertEquals(now - HealthConnectMapper.ALWAYS_READABLE_WINDOW_MS, HealthConnectMapper.reconcileFromMs(now, readFrom, emptyList()))
        assertEquals(now - HealthConnectMapper.ALWAYS_READABLE_WINDOW_MS, HealthConnectMapper.reconcileFromMs(now, readFrom, listOf(hc("a", 80.0, t = now - day))))
        // Vrátil se i starý záznam: čtení prokazatelně sahalo až k němu.
        assertEquals(now - 50 * day, HealthConnectMapper.reconcileFromMs(now, readFrom, listOf(hc("a", 80.0, t = now - 50 * day), hc("b", 80.0, t = now - day))))
        // Nikdy před začátek čtení.
        assertEquals(now - 10 * day, HealthConnectMapper.reconcileFromMs(now, now - 10 * day, listOf(hc("a", 80.0, t = now - 9 * day))))
    }

    @Test fun `health connect origin label falls back to the package name`() {
        assertEquals("Withings", HealthConnectOrigins.label(HealthConnectMapper.WITHINGS_PACKAGE))
        assertEquals("Samsung Health", HealthConnectOrigins.label("com.sec.android.app.shealth"))
        assertEquals("com.example.unknown", HealthConnectOrigins.label("com.example.unknown"))
    }

    @Test fun `zone offset decides the local day`() {
        val t = java.time.Instant.parse("2026-10-20T23:30:00Z").toEpochMilli()
        assertEquals("2026-10-20", HealthConnectMapper.map(hc("a", 80.0, t = t, off = 0), "Europe/Prague")!!.localDate)
        assertEquals("2026-10-21", HealthConnectMapper.map(hc("a", 80.0, t = t, off = 2 * 3600), "UTC")!!.localDate)
    }

    @Test fun `changes api applies updates and deletions and the last change for a record wins`() {
        val a = hc("a", 80.0)
        val a2 = hc("a", 79.0)
        val r = HealthConnectMapper.apply(
            listOf(HcChange.Upsert(a), HcChange.Upsert(a2), HcChange.Upsert(hc("b", 81.0)), HcChange.Delete("b"), HcChange.Upsert(hc("x", 7_000.0))),
            "UTC",
        )
        assertEquals(listOf(79.0), r.upserts.map { it.value })
        assertEquals(listOf(HealthConnectMapper.observationId("b")), r.deletedObservationIds)
        assertEquals(1, r.skipped)
        val back = HealthConnectMapper.apply(listOf(HcChange.Delete("a"), HcChange.Upsert(hc("a", 78.0))), "UTC")
        assertEquals(1, back.upserts.size)
        assertTrue(back.deletedObservationIds.isEmpty(), "pozdější úprava přebíjí dřívější smazání")
    }

    @Test fun `token expiry triggers a full reread that deduplicates and tombstones what disappeared`() {
        assertEquals(HealthConnectMapper.Plan.FULL_READ, HealthConnectMapper.plan(false, false))
        assertEquals(HealthConnectMapper.Plan.USE_CHANGES, HealthConnectMapper.plan(true, false))
        assertEquals(HealthConnectMapper.Plan.FULL_REREAD_AFTER_TOKEN_EXPIRY, HealthConnectMapper.plan(true, true))
        val existing = setOf(HealthConnectMapper.observationId("a"), HealthConnectMapper.observationId("gone"))
        val r = HealthConnectMapper.reread(listOf(hc("a", 80.0), hc("a", 80.0), hc("n", 81.0)), existing, "UTC")
        assertEquals(setOf("a", "n"), r.upserts.map { it.externalId }.toSet())
        assertEquals(listOf(HealthConnectMapper.observationId("gone")), r.deletedObservationIds)
        assertEquals(emptyList(), HealthConnectMapper.reread(emptyList(), existing, "UTC").deletedObservationIds)
    }

    @Test
    fun `the same CSV row keeps its identity when the phone's time zone changes`() {
        val csv = csvOf("""Date,"Weight (kg)","Fat mass (kg)"""", "2024-10-27 07:12:33,80.5,16.1")
        val atHome = WithingsCsv.parse(csv, "Europe/Prague")
        val onTrip = WithingsCsv.parse(csv, "America/New_York")
        assertEquals(2, atHome.items.size)
        assertEquals(atHome.items.map { it.id }, onTrip.items.map { it.id }, "a second import would duplicate every weighing")
        assertEquals(2, atHome.items.map { it.id }.toSet().size, "weight and fat of one row stay separate rows")
    }

    @Test
    fun `a CSV import names the ids an older version used for the same rows`() {
        val csv = csvOf("""Date,"Weight (kg)"""", "2024-10-27 07:12:33,80.5")
        val r = WithingsCsv.parse(csv, "Europe/Prague")
        val ts = r.items.single().startUtcMs
        val legacy = ImportKey.of(Provider.MANUAL, "withings-csv", null, listOf("withings-csv", "WEIGHT", ts.toString()))
        assertEquals(listOf(legacy), r.supersededIds)
        assertTrue(legacy != r.items.single().id)
    }

    private fun csvOf(vararg lines: String): ByteArray = lines.joinToString(separator = System.lineSeparator(), postfix = System.lineSeparator()).toByteArray()
}
