package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.OwnerDayAssembler
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Zásady ochrany soukromí a podklady pro formuláře Google Play se nesmí rozejít s kódem (I-06, I-V02, I-10).
 * Generované bloky v dokumentech přepíše `PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test --tests "*PrivacyDocsConsistencyTest*"`.
 */
class PrivacyDocsConsistencyTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").exists() }
    private val update = System.getenv("PULSE4_UPDATE_DOCS") == "1"

    private fun doc(name: String) = File(root, "docs/$name")

    private fun checkBlock(file: File, id: String, expected: String) {
        val begin = "<!-- BEGIN GENERATED: $id -->"
        val end = "<!-- END GENERATED: $id -->"
        val text = file.readText()
        val from = text.indexOf(begin)
        val to = text.indexOf(end)
        assertTrue(from >= 0 && to > from, "${file.name}: missing generated block '$id'")
        val current = text.substring(from + begin.length, to).trim()
        if (current == expected) return
        if (update) {
            file.writeText(text.substring(0, from + begin.length) + "\n" + expected + "\n" + text.substring(to))
            return
        }
        assertEquals(
            expected,
            current,
            "${file.name}: generated block '$id' is stale. Run PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test " +
                "--tests \"*PrivacyDocsConsistencyTest*\" and re-read the surrounding text.",
        )
    }

    /** Den, který má data všech typů metrik: co z něj sestavení dne udělá, to se opravdu sdílí. */
    private fun producedFields(): Set<Field> {
        val zone = "Europe/Prague"
        val date = LocalDate.of(2026, 12, 1)
        val dayStart = date.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
        val observations = MetricType.entries.flatMap { type ->
            (0..1).map { i ->
                val t = dayStart + (i + 1) * HOUR_MS
                MetricObservation("$type-$i", Provider.GARMIN_PERSONAL, "acc", null, type, t, t + MINUTE_MS, BASE_VALUE + i, zone, date.toString())
            }
        }
        return OwnerDayAssembler.assemble(date, observations).values.keys
    }

    @Test
    fun `share field table in both policies matches the fields the code can send`() {
        assertEquals(Field.entries.toSet(), PrivacyDocsCatalog.fieldNamesEn.keys, "every share field needs an English name for the policy")
        val produced = producedFields()
        checkBlock(doc("PRIVACY.md"), "share-fields", PrivacyDocsCatalog.shareFieldsTable(czech = false, produced = produced))
        checkBlock(doc("PRIVACY.cs.md"), "share-fields", PrivacyDocsCatalog.shareFieldsTable(czech = true, produced = produced))
    }

    @Test
    fun `policy says resting heart rate is shared because the daily heart rate field sends it`() {
        val zone = "Europe/Prague"
        val date = LocalDate.of(2026, 12, 1)
        val t = date.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli() + HOUR_MS
        val onlyRestingHr = listOf(
            MetricObservation("rhr", Provider.GARMIN_PERSONAL, "acc", null, MetricType.RESTING_HEART_RATE, t, t, RESTING_HR, zone, date.toString()),
        )
        val shared = OwnerDayAssembler.assemble(date, onlyRestingHr).values
        val row = doc("PRIVACY.md").readLines().firstOrNull { it.startsWith("| Heart rate, resting heart rate") }
        assertNotNull(row, "PRIVACY.md section 3 lost its heart-rate row")
        if (shared.isNotEmpty()) {
            assertTrue("Resting heart rate: yes" in row, "A day with only RHR shares $shared, the policy row must say so: $row")
            assertTrue("klidový tep" in Labels.field(Field.HR_DAILY), "the field label must name what it sends")
        } else {
            assertTrue("Resting heart rate: yes" !in row, "RHR is no longer shared; correct the policy row: $row")
        }
    }

    @Test
    fun `sleep stages are not promised while no producer sends them`() {
        val stagesSent = Field.SLEEP_STAGES in producedFields()
        val row = doc("PRIVACY.md").readLines().first { it.startsWith("| Sleep (") }
        assertEquals(!stagesSent, "not sent in this version" in row, "PRIVACY.md sleep row disagrees with the code (stages sent=$stagesSent)")
        val others = Field.entries.filter { it.category != Category.ACTIVITY && it !in producedFields() && it != Field.SLEEP_STAGES }
        assertTrue(others.isEmpty(), "other share fields have no producer; describe them in the policy: $others")
    }

    @Test
    fun `policy names the app version it describes`() {
        val gradle = File(root, "app/build.gradle.kts").readText()
        val versionName = Regex("""versionName\s*=\s*"([^"]+)"""").find(gradle)?.groupValues?.get(1)
        assertNotNull(versionName)
        listOf("PRIVACY.md", "PRIVACY.cs.md").forEach { name ->
            val header = doc(name).readLines().first { it.startsWith("*Status:") || it.startsWith("*Stav:") }
            assertTrue(
                Regex("""\b${Regex.escape(versionName)}\b""").containsMatchIn(header),
                "$name describes another version than $versionName. Re-read the policy against the code, then update its header: $header",
            )
        }
    }

    @Test
    fun `data safety tables in the play declarations match the catalogue`() {
        val file = doc("PLAY_DECLARATIONS.md")
        checkBlock(file, "data-flows", PrivacyDocsCatalog.flowsTable())
        checkBlock(file, "data-safety-answers", PrivacyDocsCatalog.answersTable())
    }

    @Test
    fun `every flow in the catalogue is described in both policies`() {
        val policies = listOf("PRIVACY.md", "PRIVACY.cs.md").associateWith { doc(it).readText() }
        PrivacyDocsCatalog.flows.forEach { flow ->
            flow.policyMentions.forEach { mention ->
                policies.forEach { (name, text) -> assertTrue(mention in text, "$name does not mention '$mention' (flow: ${flow.name})") }
            }
        }
        val en = policies.getValue("PRIVACY.md")
        val cs = policies.getValue("PRIVACY.cs.md")
        assertTrue("Article 9(2)(a)" in en && "30 days" in en, "PRIVACY.md lost the legal basis or retention of the diagnostics package")
        assertTrue("čl. 9 odst. 2 písm. a)" in cs && "30 dnů" in cs, "PRIVACY.cs.md lost the legal basis or retention of the diagnostics package")
    }

    @Test
    fun `no relay server is built into the app`() {
        // The owner's rule: the user picks the relay, the app names none. A host added for the gateway flow would let
        // the scan below pass, so the flow itself must stay without hosts.
        assertEquals(emptyList(), PrivacyDocsCatalog.flows.single { it.name == "Reticulum gateway and propagation node" }.hosts)
        val named = Regex("""dublin\.connect|betweentheborders|connect\.reticulum\.network|gatewayHost\s*=\s*"[^"$]""", RegexOption.IGNORE_CASE)
        val found = root.listFiles().orEmpty().map { File(it, "src/main") }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "json") }.toList() }
            .filter { named.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList(), found)
    }

    @Test
    fun `no server name is hard-coded in the app without a row in the catalogue`() {
        val allowed = PrivacyDocsCatalog.flows.flatMap { it.hosts }
        val urlHost = Regex("""https?://([A-Za-z0-9.-]+\.[a-z]{2,})""")
        val hostField = Regex("""host\s*=\s*"([A-Za-z0-9.-]+\.[a-z]{2,})"""")
        val unknown = sortedSetOf<String>()
        root.listFiles().orEmpty()
            .map { File(it, "src/main") }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "json") }.toList() }
            .forEach { file ->
                val text = file.readText()
                (urlHost.findAll(text) + hostField.findAll(text)).map { it.groupValues[1].lowercase() }.forEach { host ->
                    val known = host in PrivacyDocsCatalog.ignoredHosts || allowed.any { host == it || host.endsWith(".$it") }
                    if (!known) unknown += "$host (${file.relativeTo(root)})"
                }
            }
        assertTrue(
            unknown.isEmpty(),
            "New server names in the code. Add them to PrivacyDocsCatalog, the privacy policy and the Data safety answers: $unknown",
        )
    }

    @Test
    fun `in-app privacy link points at the published policy files`() {
        val links = mapOf("values" to "PRIVACY.cs.md", "values-en" to "PRIVACY.md")
        links.forEach { (dir, target) ->
            val strings = File(root, "app/src/main/res/$dir/strings_play.xml").readText()
            val url = Regex("""<string name="play_privacy_policy_url">([^<]+)</string>""").find(strings)?.groupValues?.get(1)
            assertNotNull(url, "$dir/strings_play.xml lost play_privacy_policy_url")
            assertTrue(url.startsWith("https://") && url.endsWith("/docs/$target"), "$dir: unexpected privacy policy URL $url")
            assertTrue(doc(target).exists())
            assertTrue(url in doc("PLAY_DECLARATIONS.md").readText(), "PLAY_DECLARATIONS.md must list the privacy policy URL $url")
        }
    }

    @Test
    fun `not a medical device statement is present in the app the policy and the listing`() {
        val play = "not a medical device and does not diagnose, treat, cure, or prevent any medical condition"
        assertTrue(play in File(root, "app/src/main/res/values-en/strings_play.xml").readText())
        assertTrue("není zdravotnický prostředek" in File(root, "app/src/main/res/values/strings_play.xml").readText())
        assertTrue(play in File(root, "README.md").readText())
        assertTrue(play in doc("PLAY_DECLARATIONS.md").readText(), "the store listing text needs the disclaimer required by Play")
        assertTrue("not a medical device" in doc("PRIVACY.md").readText())
        assertTrue("Není to zdravotnický prostředek" in doc("PRIVACY.cs.md").readText())
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val MINUTE_MS = 60_000L
        const val BASE_VALUE = 50.0
        const val RESTING_HR = 48.0
    }
}
