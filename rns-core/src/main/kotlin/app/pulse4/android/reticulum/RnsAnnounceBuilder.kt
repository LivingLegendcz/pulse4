package app.pulse4.android.reticulum

/**
 * Sestaví RNS ANNOUNCE paket (HEADER_1, SINGLE) pro vlastní destinaci, volitelně s ratchetem (RNS 0.9+):
 * `flags | hops | dest16 | context | pub64 | nameHash10 | randomHash10 | [ratchet32] | sig64 | appData`,
 * kde podpis pokrývá `dest16 | pub64 | nameHash10 | randomHash10 | [ratchet32] | appData`
 * a ratchet se ohlašuje context flagem (0x20) v prvním bajtu.
 */
object RnsAnnounceBuilder {
    private const val FLAGS_ANNOUNCE_SINGLE = 0x01
    private const val CONTEXT_FLAG = 0x20

    fun build(
        dest16: ByteArray,
        pubKey64: ByteArray,
        nameHash10: ByteArray,
        randomHash10: ByteArray,
        ratchetPub32: ByteArray?,
        appData: ByteArray,
        sign: (ByteArray) -> ByteArray,
    ): ByteArray {
        require(dest16.size == 16 && pubKey64.size == 64 && nameHash10.size == 10 && randomHash10.size == 10)
        require(ratchetPub32 == null || ratchetPub32.size == 32)
        val ratchet = ratchetPub32 ?: ByteArray(0)
        val sig = sign(dest16 + pubKey64 + nameHash10 + randomHash10 + ratchet + appData)
        require(sig.size == 64) { "Ed25519 signature must be 64 bytes" }
        val flags = FLAGS_ANNOUNCE_SINGLE or (if (ratchetPub32 != null) CONTEXT_FLAG else 0)
        val header = byteArrayOf(flags.toByte(), 0x00) + dest16 + byteArrayOf(0x00)
        return header + pubKey64 + nameHash10 + randomHash10 + ratchet + sig + appData
    }
}
