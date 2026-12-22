package app.pulse4.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * QR kódy čte aplikace sama (CameraX + ZXing) jen v telefonu, stejně pro dospělé i nezletilé; Google code scanner
 * (ML Kit, posílal Googlu identifikátor instalace a metriky) se do sestavení nesmí vrátit (rozhodnutí vlastníka, dávka 2).
 */
class LocalQrScannerSetupTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").exists() }

    private fun text(path: String) = File(root, path).readText()

    @Test
    fun `no Google code scanner or ML Kit is built into the app`() {
        val build = text("app/build.gradle.kts") + text("gradle/libs.versions.toml")
        listOf("code-scanner", "mlkit", "play-services-code").forEach { banned ->
            assertTrue(banned !in build, "the build pulls '$banned' again")
        }
        assertTrue("libs.camera.camera2" in build && "libs.zxing.core" in build, "the local scanner needs CameraX and ZXing")
        val sources = File(root, "app/src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
        val offenders = sources.filter { "com.google.mlkit" in it.readText() }.map { it.name }.toList()
        assertTrue(offenders.isEmpty(), "ML Kit is used again in $offenders")
    }

    @Test
    fun `nothing of the Google scanner is left in the dependency checksums or the baseline profiles`() {
        val leftovers = listOf(
            "com.google.mlkit", "com.google.firebase", "com.google.android.datatransport", "com.google.android.odml",
            "play-services-code-scanner", "play-services-base\"",
        )
        val checksums = text("gradle/verification-metadata.xml")
        leftovers.forEach { banned -> assertTrue(banned !in checksums, "verification-metadata.xml still trusts '$banned'") }
        // Rules for classes that are no longer in the app (the profiles are generated on an emulator in CI).
        listOf("baseline-prof.txt", "startup-prof.txt").forEach { name ->
            val profile = File(root, "app/src/release/generated/baselineProfiles/$name")
            if (profile.exists()) {
                val stale = profile.useLines { lines -> lines.count { "mlkit" in it || "com/google/firebase" in it } }
                assertTrue(stale == 0, "$name has $stale rules for ML Kit or Firebase classes")
            }
        }
    }

    @Test
    fun `the scanner hands CameraX a lifecycle that runs only in the foreground`() {
        val session = text("app/src/main/kotlin/app/pulse4/android/ui/qr/QrCameraSession.kt")
        assertTrue("bindToLifecycle(owner," in session, "the camera must be bound to the foreground-only lifecycle, not to the screen")
        assertTrue("ForegroundOnlyLifecycleOwner(host)" in session)
    }

    @Test
    fun `the camera is optional hardware and its permission is explained in both policies`() {
        val manifest = text("app/src/main/AndroidManifest.xml")
        assertTrue("android.permission.CAMERA" in manifest)
        assertTrue(
            Regex("""<uses-feature android:name="android.hardware.camera" android:required="false"""").containsMatchIn(manifest),
            "phones without a camera must still be able to install the app and paste codes as text",
        )
        assertTrue("| Camera |" in text("docs/PRIVACY.md"), "PRIVACY.md section 13 lacks the camera row")
        assertTrue("| Fotoaparát |" in text("docs/PRIVACY.cs.md"), "PRIVACY.cs.md section 13 lacks the camera row")
    }
}
