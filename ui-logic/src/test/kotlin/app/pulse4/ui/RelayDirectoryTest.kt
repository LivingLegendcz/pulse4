package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The public directory is written by strangers: only servers this app can connect to get through. The shapes follow
 * what other open clients of `directory.rns.recipes` read; the live answer was not available when this was written.
 */
class RelayDirectoryTest {
    private fun addresses(rows: String) = assertNotNull(RelayDirectory.parse("""{"data":[$rows]}""")).map { it.address.toString() }

    @Test fun `tcp and backbone servers are listed once, in the order of the directory`() {
        val rows = """
            {"id":1,"name":"Good TCP","type":"TCPClientInterface","host":"rns.example.net","port":4242,"status":"online"},
            {"name":"Again","type":"tcp","address":"RNS.example.net","port":"4242"},
            {"name":"Backbone","typeName":"BackboneInterface","address":"203.0.113.9","port":"4965","status":"ONLINE"},
            {"name":"Nested","config":{"type":"TCPClientInterface","target_host":"nested.example","target_port":7822}},
            {"name":"Text","type":"tcp","config":"[[Text]]\n type = TCPClientInterface\n target_host = text.example # note\n target_port = 4343"}
        """
        assertEquals(listOf("rns.example.net:4242", "203.0.113.9:4965", "nested.example:7822", "text.example:4343"), addresses(rows))
    }

    @Test fun `servers the phone cannot use are left out`() {
        val rows = """
            {"name":"Radio","type":"RNodeInterface","host":"radio.example","port":4242},
            {"name":"Off","type":"tcp","host":"off.example","port":4242,"status":"offline"},
            {"name":"Disabled","type":"tcp","host":"disabled.example","port":4242,"enabled":false},
            {"name":"Path","type":"tcp","host":"example.net/path","port":4242},
            {"name":"NoPort","type":"tcp","host":"noport.example"},
            {"name":"Home","type":"tcp","host":"192.168.1.2","port":4242},
            {"name":"Ygg","type":"tcp","host":"201:ac2f:89eb::1","port":4343},
            {"name":"I2P","type":"tcp","host":"abc.b32.i2p","port":4242},
            {"name":"Password","type":"tcp","host":"private.example","port":4242,"config":"network_name = club\npassphrase = secret"},
            {"name":"NoType","host":"what.example","port":4242},
            "junk", null, 5
        """
        assertEquals(emptyList(), addresses(rows))
    }

    @Test fun `names stay one short line and never replace the address`() {
        val rows = """{"name":"A\n\u202Eevil ${"x".repeat(200)}","type":"tcp","host":"a.example","port":1},{"name":"  ","type":"tcp","host":"b.example","port":1}"""
        val listed = assertNotNull(RelayDirectory.parse("[$rows]"))
        assertEquals(60, listed[0].name.length)
        assertEquals(false, listed[0].name.any { it == '\n' || it == '\u202E' })
        assertEquals("b.example", listed[1].name)
    }

    @Test fun `an answer that is not the directory is told apart from an empty one`() {
        assertEquals(emptyList(), RelayDirectory.parse("""{"data":[]}"""))
        for (broken in listOf("", "<html>", "{}", """{"data":"x"}""", "5")) assertNull(RelayDirectory.parse(broken), broken)
    }
}
