package app.pulse4.android.reticulum

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/** Skutečné mosty jednoho testu, každý s vlastní dočasnou složkou; [close] je zastaví a složky smaže. */
internal class TestBridges : AutoCloseable {
    private val bridges = ArrayList<ReticulumBridge>()
    val dirs = ArrayList<File>()

    fun create(settings: Settings, seed: ByteArray, mode: (() -> NetworkMode)? = null): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-bridge").toFile().also { dirs += it }
        return ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = seed,
            propagationNodeOverride = null,
            networkModeOverride = mode,
        ).also { bridges += it }
    }

    override fun close() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }
}

/** Same derivation as ReticulumBridge.ensureStartedLocked(): X25519 from SHA-256(seed), Ed25519 from the seed. */
internal fun testPub64B64(seed: ByteArray): String {
    val ed = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
    val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
    return Base64.getEncoder().encodeToString(x + ed)
}

internal fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (cond()) return
        Thread.sleep(20)
    }
    assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
}
