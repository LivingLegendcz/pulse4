package app.pulse4.garmin.ble

import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.garmin.ble.tools.CaptureReadout
import app.pulse4.garmin.ble.tools.DiagnosticBundle
import app.pulse4.garmin.ble.tools.GfdiLogRecorder
import app.pulse4.garmin.ble.tools.SwitchedTrafficLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.ZoneOffset
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticBundleTest {
    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                out[e.name] = String(z.readBytes(), Charsets.UTF_8)
            }
        }
        return out
    }

    @Test fun `gfdilog gets decoded companion, limit and unreadable entries are reported`() {
        val reg = MultiLink.encode(MlMgmt.RegisterResponse(1, 1, 0, 2, 0)).toHex()
        val req = MultiLink.encode(MlMgmt.RegisterRequest(1, 1)).toHex()
        val log = listOf("# pulse4 gfdilog v1", "1000 TX $req", "1001 RX $reg").joinToString(separator = "\n", postfix = "\n")
        val bos = ByteArrayOutputStream()
        val summary = DiagnosticBundle.write(
            bos, "Diagnostika pulse4",
            listOf(
                DiagnosticBundle.Entry("ble/garmin-1.gfdilog") { log.toByteArray() },
                DiagnosticBundle.Entry("fit/a.fit") { ByteArray(600) },
                DiagnosticBundle.Entry("fit/a.fit") { ByteArray(10) },
                DiagnosticBundle.Entry("fit/big.fit") { ByteArray(5000) },
                DiagnosticBundle.Entry("broken.txt") { error("io") },
                DiagnosticBundle.Entry("../escape.txt") { "x".toByteArray() },
            ),
            maxTotalBytes = 2000,
        )
        val files = unzip(bos.toByteArray())
        assertTrue("ble/garmin-1.decoded.txt" in files)
        assertTrue(files.getValue("ble/garmin-1.decoded.txt").contains("RegisterResponse"))
        assertTrue("fit/a.fit" in files && "fit/a-1.fit" in files)
        assertTrue("fit/big.fit" !in files)
        assertTrue(files.keys.none { it.contains("..") })
        val readme = files.getValue(DiagnosticBundle.README)
        assertTrue(readme.startsWith("Diagnostika pulse4"))
        assertTrue(readme.contains("big.fit") && readme.contains("broken.txt"))
        assertEquals(2, summary.skipped.size)
    }

    private fun bundled(path: String, data: ByteArray, read: String = path): ByteArray {
        val bos = ByteArrayOutputStream()
        DiagnosticBundle.write(bos, "x", listOf(DiagnosticBundle.Entry(path) { data }))
        ZipInputStream(ByteArrayInputStream(bos.toByteArray())).use { z ->
            while (true) if (checkNotNull(z.nextEntry).name == read) return z.readBytes()
        }
    }

    @Test fun `traffic in the bundle keeps live values but no message content`() {
        fun registered(service: Int, handle: Int, reliable: Int) = MultiLink.encode(MlMgmt.RegisterResponse(1, service, 0, handle, reliable)).toHex()
        val secret = "deadbeefcafe"
        val gfdi = GfdiCodec.toWire(GfdiMessage(GfdiId.PROTOBUF_REQUEST, secret.hexToBytes())).toHex()
        val log = listOf(
            GfdiLogRecorder.HEADER, "1 NOTE zdroj 2811",
            "2 RX ${registered(MlService.REALTIME_STEPS.code, 5, 0)}", "3 RX 05e8030000",
            "4 RX ${registered(MlService.GFDI.code, 1, 0)}", "5 RX 01$gfdi", "6 TX 8142$secret",
            // Stejné číslo kanálu na jiném zdroji živá hodnota není a přidělené znovu taky ne.
            "7 NOTE zdroj 2812", "8 RX 05$secret", "9 NOTE zdroj 2811", "10 RX ${registered(MlService.GFDI.code, 5, 0)}", "11 RX 05$secret",
            "12 NOTE PROTOBUF_REQUEST {1:$secret}", "13 RX nesmysl$secret",
        ).joinToString("\n")
        val out = String(bundled("ble/a.gfdilog", log.toByteArray()))
        assertTrue(secret !in out, out)
        assertTrue("3 RX 05e8030000" in out && "5 RX 01\n" in out && "6 TX 8142\n" in out && "12 NOTE PROTOBUF_REQUEST (obsah vynechán)" in out, out)
        assertTrue(secret !in String(bundled("ble/a.gfdilog", log.toByteArray(), read = "ble/a.decoded.txt")))
        assertEquals(listOf("00:00:00.003  Kroky: 1000"), CaptureReadout.ofTraffic(out.toByteArray(), ZoneOffset.UTC).read)
    }

    @Test fun `turning the record off or deleting it takes effect in the middle of a connection`() {
        var on = true
        var changes = 0
        var now = 0L
        val log = SwitchedTrafficLog({ on }, { changes }) { ++now }
        log.rx(byteArrayOf(0x11))
        assertTrue("RX 11" in log.text().orEmpty())
        val first = log.startedMs
        changes++ // smazání záznamů
        log.rx(byteArrayOf(0x22))
        assertTrue("RX 11" !in log.text().orEmpty() && "RX 22" in log.text().orEmpty())
        assertTrue(log.startedMs > first, "nový záznam má vlastní soubor")
        on = false
        changes++
        log.rx(byteArrayOf(0x33))
        assertEquals(null, log.text())
    }

    @Test fun `watch serial number is removed from the bundled fit file, which stays readable`() {
        val original = FitFixtures.monitoring()
        val before = (FitHealthImporter.parse(original) as FitHealthResult.Ok).health
        val after = (FitHealthImporter.parse(bundled("fit/a.fit", original)) as FitHealthResult.Ok).health
        assertTrue((before.info?.serialNumber ?: 0L) != 0L)
        assertEquals(0L, after.info?.serialNumber ?: 0L)
        assertEquals(before.copy(info = null), after.copy(info = null))
        // Poškozený FIT soubor, ze kterého číslo přečíst nejde, se do balíčku nedostane.
        val broken = original.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
        val summary = DiagnosticBundle.write(ByteArrayOutputStream(), "x", listOf(DiagnosticBundle.Entry("fit/b.fit") { broken }))
        assertEquals(1, summary.skipped.size)
    }

    @Test fun `readout shows every sample of a watch file and the raw messages behind it`() {
        val r = CaptureReadout.ofFit(FitFixtures.monitoring(), ZoneOffset.UTC)
        assertEquals("Celodenní měření", r.title)
        assertTrue(r.read.any { it.startsWith("Stres: měření 2, ") && it.endsWith("nejméně 30, nejvíc 40, poslední 40") }, r.read.joinToString("\n"))
        val stress = r.read.indexOfFirst { it.startsWith("Stres") }
        assertEquals(listOf("40", "30"), r.read.subList(stress + 1, stress + 3).map { it.substringAfterLast(' ') }, "nejnovější první")
        // Surová zpráva nese i hodnotu, kterou pulse4 nebere (-2 = pohyb), a čas čitelně.
        assertTrue(r.raw.any { it.startsWith("stress_level:") && "stress_level_value=-2" in it && ":" in it.substringAfter("stress_level_time=") }, r.raw.joinToString("\n"))
        assertTrue(r.bytes.first().startsWith("000000  0e "))
        assertEquals(listOf("Soubor nejde přečíst: Není to FIT soubor"), CaptureReadout.ofFit(ByteArray(40), ZoneOffset.UTC).read)
    }

    @Test fun `readout of a traffic record shows live values read on own channels`() {
        val reg = MultiLink.encode(MlMgmt.RegisterResponse(1, MlService.REALTIME_BODY_BATTERY.code, 0, 5, 0)).toHex()
        val log = listOf("# pulse4 gfdilog v1", "1000 RX $reg", "2000 NOTE zdroj 2811", "61234 RX 051a", "62000 RX 057f").joinToString("\n")
        val r = CaptureReadout.ofTraffic(log.toByteArray(), ZoneOffset.UTC)
        assertEquals(listOf("00:01:01.234  Body Battery: 26"), r.read, "127 znamená neznámo")
        assertTrue("00:00:02.000 NOTE zdroj 2811" in r.bytes)
        assertTrue(r.raw.any { "RegisterResponse" in it })
    }
}
