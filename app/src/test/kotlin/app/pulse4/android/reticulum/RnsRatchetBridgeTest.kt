package app.pulse4.android.reticulum

import app.pulse4.android.data.NetworkMode
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/** Bezpečnostní audit M5: ratchet z announce kontaktu se použije pro E2EE a statický klíč zprávu neotevře. */
class RnsRatchetBridgeTest {
    private lateinit var dirA: File
    private lateinit var dirB: File
    private lateinit var alice: ReticulumBridge
    private lateinit var bob: ReticulumBridge
    private val bobSeed = ByteArray(32) { (it + 101).toByte() }

    private fun bridge(dir: File, seed: ByteArray) = ReticulumBridge(
        context = null,
        secrets = null,
        settings = null,
        filesDirOverride = dir,
        identitySeedOverride = seed,
        propagationNodeOverride = { "" },
        networkModeOverride = { NetworkMode.MANUAL },
    )

    @BeforeTest
    fun setUp() {
        dirA = Files.createTempDirectory("pulse4-ratchet-a").toFile()
        dirB = Files.createTempDirectory("pulse4-ratchet-b").toFile()
        alice = bridge(dirA, ByteArray(32) { (it + 1).toByte() })
        bob = bridge(dirB, bobSeed)
        alice.ensureStarted()
        bob.ensureStarted()
    }

    @AfterTest
    fun tearDown() {
        alice.stop()
        bob.stop()
        dirA.deleteRecursively()
        dirB.deleteRecursively()
    }

    @Test
    fun `sender encrypts to the ratchet from the contact announce`() {
        val aliceInfo = alice.ensureStarted()
        val bobInfo = bob.ensureStarted()
        val bobHash = alice.addContact(bobInfo.publicKeyB64)
        bob.addContact(aliceInfo.publicKeyB64)
        assertEquals(bobInfo.deliveryHash, bobHash)

        // Without a known ratchet, the static identity key is used (no rid):
        val before = alice.encryptPayload(aliceInfo.deliveryHash, bobHash, "static", "evt-r-0")
        assertNull(before.rid)

        val announce = assertNotNull(bob.buildOwnAnnouncePacket())
        assertEquals(0x21, announce[0].toInt() and 0xFF, "announce must carry the ratchet context flag")
        val parsed = assertNotNull(RnsAnnounceParser.parse(announce))
        assertTrue(parsed.verified)
        alice.handleIncomingRnsPacketForTest(announce)

        val env = alice.encryptPayload(aliceInfo.deliveryHash, bobHash, "fs-hello", "evt-r-1")
        assertNotNull(env.rid)
        val expectedRid = RnsCrypto.bytesToHex(RnsRatchets.ratchetId(assertNotNull(parsed.ratchetPub32)))
        assertEquals(expectedRid, env.rid)
        assertEquals("fs-hello", bob.decryptPayload(env))

        // Bob's static identity key alone (e.g. extracted later) cannot open it:
        val bobStaticX = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(bobSeed), 0)
        val withStaticOnly = BridgeEnvelopeCrypto.decrypt(
            envelope = env,
            xPriv = bobStaticX,
            expectedRecipients = setOf(bobHash),
            lookupContactPubKeyB64 = { if (it == aliceInfo.deliveryHash) aliceInfo.publicKeyB64 else null },
        )
        assertNull(withStaticOnly)
    }

    @Test
    fun `ratchet from an announce of an unknown destination is ignored`() {
        val aliceInfo = alice.ensureStarted()
        val bobInfo = bob.ensureStarted()
        alice.handleIncomingRnsPacketForTest(assertNotNull(bob.buildOwnAnnouncePacket()))
        // Bob becomes a contact only afterwards; the earlier announce must not have been stored.
        val bobHash = alice.addContact(bobInfo.publicKeyB64)
        assertNull(alice.encryptPayload(aliceInfo.deliveryHash, bobHash, "x", "evt-r-2").rid)
    }
}
