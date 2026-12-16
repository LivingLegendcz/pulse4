package app.pulse4.android.reticulum

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LxmfInboxBatchTest {
    private fun ids(n: Int, base: Int = 0) = List(n) { i -> ByteArray(32) { (base + i).toByte() } }
    private val limitKb = 1000

    private fun packedSize(batch: LxmfInboxBatch): Int =
        MsgPack.encode(listOf(1_700_000_000.5, ByteArray(16), batch.requestData(limitKb))).size

    @Test
    fun batchOnAnMtu500LinkNeverExceedsTheLinkMdu() {
        for (wants in listOf(0, 1, 5, 12, 40)) {
            for (haves in listOf(0, 1, 11, 12, 300)) {
                val batch = LxmfInboxBatch.plan(ids(wants), ids(haves, 100), limitKb, mdu = 431)
                assertTrue(packedSize(batch) <= 431, "wants=$wants haves=$haves -> ${packedSize(batch)} B")
                assertEquals(wants == 0 && haves == 0, batch.isEmpty)
            }
        }
    }

    @Test
    fun elevenIdsFitAnMtu500LinkLikeInTheReference() {
        // RNS 1.6.2: Link.MDU 431; a packed /get with 11 ids is a packet, with 12 ids a Resource.
        val batch = LxmfInboxBatch.plan(ids(40), emptyList(), limitKb, mdu = 431)
        assertEquals(11, batch.wants.size)
        val purge = LxmfInboxBatch.plan(emptyList(), ids(40), limitKb, mdu = 431)
        assertEquals(11, purge.haves.size)
    }

    @Test
    fun purgesGoFirstButNeverStarveDownloads() {
        val mixed = LxmfInboxBatch.plan(ids(5), ids(4, 100), limitKb, mdu = 431)
        assertEquals(4, mixed.haves.size)
        assertEquals(5, mixed.wants.size)
        val backlog = LxmfInboxBatch.plan(ids(5), ids(200, 100), limitKb, mdu = 431)
        assertEquals(1, backlog.wants.size)
        assertEquals(10, backlog.haves.size)
    }

    @Test
    fun wideLinkTakesAFullRoundOfWantsAndAllPurges() {
        val batch = LxmfInboxBatch.plan(ids(100), ids(200, 100), limitKb, mdu = 16303)
        assertEquals(LxmfInboxBatch.MAX_WANTS, batch.wants.size)
        assertEquals(200, batch.haves.size)
    }

    @Test
    fun purgeOnlyRequestHasNoWantList() {
        val data = LxmfInboxBatch(emptyList(), ids(2)).requestData(limitKb)
        assertEquals(null, data[0])
        assertEquals(2, (data[1] as List<*>).size)
    }
}
