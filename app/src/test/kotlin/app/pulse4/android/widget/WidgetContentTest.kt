package app.pulse4.android.widget

import android.content.res.Resources
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.Illness
import app.pulse4.android.R
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.WidgetDetail
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.provider.SyncArea
import app.pulse4.sync.Wire
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WidgetContentTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val today = LocalDate.parse("2026-12-29")
    private val hour = 3_600_000L

    private fun at(time: String) = today.atTime(java.time.LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()

    /** Měsíc obvyklých dní; dnešní noc je kratší a s horším HRV, dnes už 6 214 kroků. */
    private fun AppDatabase.fill() {
        val usual = mapOf(MetricType.SLEEP_DURATION to 7.25 * 3600, MetricType.HRV to 53.0, MetricType.RESTING_HEART_RATE to 50.0, MetricType.STEPS to 9000.0)
        val now = mapOf(MetricType.SLEEP_DURATION to 5.0 * 3600, MetricType.HRV to 38.0, MetricType.RESTING_HEART_RATE to 50.0, MetricType.STEPS to 6214.0)
        observations().upsert((0..40).flatMap { back ->
            val day = today.minusDays(back.toLong())
            usual.map { (type, v) ->
                val value = if (back == 0) now.getValue(type) else v * (1 + ((back * 7) % 13 - 6) * 0.008)
                MetricObservation("$type$back", Provider.GARMIN_PERSONAL, "me", null, type, day.toEpochDay() * 24 * hour, value = value, zoneId = zone.id, localDate = day.toString()).toRow()
            }
        })
        (2..26 step 3).forEach { d ->
            val a = Activity("run$d", Provider.GARMIN_PERSONAL, "me", "run$d", Sport.RUNNING, at("08:00") - d * 24 * hour, zone.id, distanceM = 8000.0, totalTimeS = 2700.0, aerobicTrainingEffect = 2.0)
            activities().upsert(a.toRow(Wire.json.encodeToString(Activity.serializer(), a)))
        }
    }

    private fun AppDatabase.sections(settings: Settings, time: String, detail: WidgetDetail) =
        WidgetTexts(Strings, detail).of(WidgetState.load(this, settings, zone, at(time)))

    private fun List<WidgetSection>.text() = joinToString("\n") { s -> (listOf(s.title.substringBefore(" · "), s.headline) + s.details).joinToString("\n") }

    @Test
    fun `numbers, reasons and names of values show only when asked for`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        db.fill()
        for (time in listOf("08:00", "15:00")) {
            val full = db.sections(settings, time, WidgetDetail.NUMBERS)
            val words = db.sections(settings, time, WidgetDetail.WORDS)
            assertEquals(listOf("today", "training"), words.map { it.route })
            assertEquals(full.map { it.headline }, words.map { it.headline }, "the headlines are the same as on the cards")
            assertTrue(Regex("\\d").containsMatchIn(full.take(1).text()), full.text())
            assertTrue("HRV" in full.text(), full.text())
            assertTrue(Regex("\\d|HRV|[Ss]pán|[Tt]ep").find(words.text()) == null, words.text())
            val training = db.sections(settings, time, WidgetDetail.TRAINING)
            assertEquals("training", training.single().route)
            assertTrue(Regex("\\d|[Nn]oc|obvykle|krok").find(training.text()) == null, training.text())
        }
        assertEquals(Strings.getString(R.string.day_below), db.sections(settings, "08:00", WidgetDetail.WORDS)[0].headline)
        assertTrue("6" in db.sections(settings, "15:00", WidgetDetail.NUMBERS)[0].details[0])
    }

    @Test
    fun `illness is named only with numbers, old data are admitted always`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        db.fill()
        settings.illness = Illness(today.minusDays(1))
        fun training(detail: WidgetDetail) = db.sections(settings, "08:00", detail).last()
        assertEquals(Strings.getString(R.string.daily_ill), training(WidgetDetail.NUMBERS).headline)
        for (detail in listOf(WidgetDetail.WORDS, WidgetDetail.TRAINING)) {
            assertEquals(Strings.getString(R.string.daily_rest), training(detail).headline)
            assertEquals(emptyList(), training(detail).details)
        }
        settings.illness = null
        db.observations().upsert(emptyList())
        val later = WidgetState.load(db, settings, zone, at("08:00") + 4 * 24 * hour)
        db.areaStates().put(AreaStateRow(SyncArea.SLEEP.name, null, 0, 0, null, null))
        val stale = assertIs<DailyTraining.Result.Advice>(later.training).staleSinceMs
        assertTrue(stale != null && WidgetTexts(Strings, WidgetDetail.TRAINING).of(later).single().details.first().startsWith("Poslední data"))
    }

    @Test
    fun `the chosen detail survives a restart and starts without numbers`() = withJdbcRoomDb { db ->
        assertEquals(WidgetDetail.NUMBERS, Settings(db).widgetDetail)
        Settings(db).widgetDetail = WidgetDetail.TRAINING
        assertEquals(WidgetDetail.TRAINING, Settings(db).widgetDetail)
    }

    @Test
    fun `the form fits the place and the next refresh never waits past a change of the day`() {
        assertEquals(WidgetForm.WIDE, WidgetForm.of(320, 120))
        assertEquals(WidgetForm.TALL, WidgetForm.of(320, 260))
        assertEquals(WidgetForm.NARROW, WidgetForm.of(150, 150))
        assertEquals(WidgetForm.STRIP, WidgetForm.of(320, 60))
        assertEquals(WidgetForm.TINY, WidgetForm.of(0, 0))

        fun next(time: String, regularFrom: Long? = null) = Instant.ofEpochMilli(HomeWidget.nextRefreshMs(at(time), zone, regularFrom)).atZone(zone).toLocalDateTime().toString()
        assertEquals("2026-12-29T10:00", next("07:00"))
        assertEquals("2026-12-29T12:00", next("11:00"))
        assertEquals("2026-12-29T21:00", next("20:00"))
        assertEquals("2026-12-30T00:00", next("22:30"))
        assertEquals("2026-12-29T08:30", next("07:00", at("08:30")))
        assertEquals("2026-12-29T10:00", next("07:00", at("06:30")))
    }

    /** České texty přímo ze souborů, protože JVM testy prostředky Androidu nemají. */
    private object Strings : Resources(null, null, null) {
        private val names = listOf(R.string::class.java, R.plurals::class.java).flatMap { c -> c.fields.map { it.getInt(null) to it.name } }.toMap()
        private val texts = File("src/main/res/values").listFiles { f -> f.name.startsWith("strings") }.orEmpty().flatMap { f ->
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
            listOf("string", "plurals").flatMap { tag -> doc.getElementsByTagName(tag).let { all -> (0 until all.length).map { all.item(it) } } }
                .map { it.attributes.getNamedItem("name").nodeValue to it.textContent.trim().lines().last().trim() }
        }.toMap()

        override fun getString(id: Int): String = texts.getValue(names.getValue(id))
        override fun getString(id: Int, vararg args: Any?): String = getString(id).format(*args)
        override fun getQuantityString(id: Int, quantity: Int, vararg args: Any?): String = getString(id).format(*args)
    }
}
