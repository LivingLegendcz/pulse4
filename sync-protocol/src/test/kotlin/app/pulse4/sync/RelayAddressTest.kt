package app.pulse4.sync

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The relay server a person picks, types, scans or gets with a contact's pairing code. */
class RelayAddressTest {
    private val pub = Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })
    private val address = "a".repeat(32)
    private val relay = assertNotNull(RelayAddress.of("relay.example.org", 4965))

    private fun parsed(code: String) = assertIs<PairingResult.Ok>(Pairing.parse(code)).payload

    @Test fun `an address is read from one text with and without a port`() {
        assertEquals("relay.example.org:4965", RelayAddress.parse(" Relay.Example.org:4965 ").toString())
        assertEquals(RelayAddress.DEFAULT_PORT, RelayAddress.parse("relay.example.org")?.port)
        assertEquals("[2001:db8::1]:4242", RelayAddress.parse("[2001:db8::1]:4242").toString())
        assertEquals("[2001:db8::1]:4242", RelayAddress.parse("2001:db8::1").toString())
        assertEquals("203.0.113.7:7822", RelayAddress.parse("203.0.113.7:7822").toString())
    }

    @Test fun `what cannot name a server is refused`() {
        val wrong = listOf(
            "", " ", "https://relay.example.org", "relay.example.org/path:1", "relay example.org", "relay.example.org:0", "relay.example.org:65536",
            "relay.example.org:", "relay.example.org:abc", "relay..example.org", "-relay.example.org", "a@relay.example.org", "relay.example.org:+42", "x".repeat(300),
        )
        assertEquals(emptyList(), wrong.filter { RelayAddress.parse(it) != null })
    }

    @Test fun `every address survives being written and read again`() {
        for (text in listOf("relay.example.org:4965", "[2001:db8::1]:7822", "203.0.113.7:4242")) assertEquals(text, RelayAddress.parse(text).toString())
    }

    @Test fun `addresses that work only at home are recognised`() {
        val home = listOf("localhost", "127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.0.1", "192.168.1.5", "169.254.1.1", "nas.local", "[::1]:1", "[fd00::5]:1", "[fe80::1]:1")
        assertEquals(emptyList(), home.filterNot { assertNotNull(RelayAddress.parse(it), it).onlyAtHome })
        val public = listOf("172.32.0.1", "11.0.0.1", "relay.example.org", "fd.example.org", "[2001:db8::1]:1", "192.169.1.1")
        assertEquals(emptyList(), public.filter { assertNotNull(RelayAddress.parse(it), it).onlyAtHome })
    }

    @Test fun `the pairing code carries the relay and an older code does without`() {
        assertEquals("relay.example.org:4965", parsed(Pairing.ownCode(pub, address, "Petr", null, relay = relay)).relay)
        val without = Pairing.ownCode(pub, address, "Petr", null)
        assertFalse("relay" in without, "a phone without a relay shows the same code as before")
        assertNull(parsed(without).relay)
    }

    @Test fun `a home server is not handed out and a wrong one does not spoil the code`() {
        assertNull(parsed(Pairing.ownCode(pub, address, "Petr", null, relay = RelayAddress.parse("192.168.1.5"))).relay)
        for (bad in listOf("https://evil.example/x", "10.0.0.1:4242", "x".repeat(400), "")) {
            assertNull(parsed(Pairing.encode(PairingPayload(1, pub, address, "Petr", relay = bad))).relay, bad)
        }
    }

    @Test fun `the longest code with a relay still fits`() {
        val long = assertNotNull(RelayAddress.of((1..4).joinToString(".") { "x".repeat(60) }, 65_535))
        val code = Pairing.ownCode(pub, address, "Ř".repeat(200), Pairing.newInvite(), "ab".repeat(16), long)
        assertTrue(code.length <= Pairing.MAX_CHARS, "${code.length}")
        assertEquals(long.toString(), parsed(code).relay)
    }

    @Test fun `a relay is read from a person's pairing code and from the shared connection`() {
        assertEquals(ScannedRelay(relay, null), RelayCode.read(Pairing.ownCode(pub, address, "Petr", null, relay = relay)))
        val config = RnsNodeQr.encode(RnsNodeConfig(name = "Doma", host = "relay.example.org", port = 4965, propagationNode = "AB".repeat(16)))
        assertEquals(ScannedRelay(relay, "ab".repeat(16)), RelayCode.read(config))
        assertNull(RelayCode.read(Pairing.ownCode(pub, address, "Petr", null)), "a code without a relay")
        assertNull(RelayCode.read("https://relay.example.org"))
        val udp = RnsNodeQr.encode(RnsNodeConfig(name = "U", host = "relay.example.org", port = 4965, transport = RnsTransportType.UDP))
        assertNull(RelayCode.read(udp), "the app connects over TCP only")
    }
}
