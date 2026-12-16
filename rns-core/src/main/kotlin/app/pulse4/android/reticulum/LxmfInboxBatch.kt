package app.pulse4.android.reticulum

/**
 * Jedna dávka druhé fáze `/get` na propagation uzlu: které zprávy stáhnout ([wants]) a které už zpracované
 * smazat ([haves]).
 *
 * Požadavek jde jako jeden link paket, takže se musí vejít do MDU linku. Na cestě přes hop bez zjišťování MTU
 * (UDP, I2P, LoRa) je MDU 431 B a vejde se jen 11 identifikátorů; větší požadavek nešel odeslat vůbec a schránka
 * se natrvalo zasekla (revize C-01). Dávka se proto vždy ořízne na velikost linku a zbytek jde v dalším kole.
 */
class LxmfInboxBatch(val wants: List<ByteArray>, val haves: List<ByteArray>) {
    val isEmpty: Boolean get() = wants.isEmpty() && haves.isEmpty()

    /** Tělo požadavku pro `LXMRouter.message_get_request`. */
    fun requestData(transferLimitKb: Int): List<Any?> =
        LxmfCodec.buildGetMessagesRequest(wants.takeIf { it.isNotEmpty() }, haves, transferLimitKb)

    companion object {
        /** Nejvíc zpráv v jedné odpovědi (odpověď je jeden Resource a drží se celá v paměti). */
        const val MAX_WANTS = 32

        /** Velikost zabaleného požadavku (`[čas, hash cesty, data]`) před zašifrováním. */
        fun packedRequestSize(wants: Int, haves: Int, transferLimitKb: Int): Int {
            val data = LxmfCodec.buildGetMessagesRequest(
                List(wants) { ID_PLACEHOLDER }.takeIf { it.isNotEmpty() },
                List(haves) { ID_PLACEHOLDER },
                transferLimitKb,
            )
            return MsgPack.encode(listOf(0.0, PATH_HASH_PLACEHOLDER, data)).size
        }

        /**
         * Největší dávka, která se vejde do [mdu]. Přednost mají [haves] (uvolní místo na uzlu a zprávy se
         * přestanou nabízet), potom [wants]; co se nevejde, zůstává na další kolo.
         */
        fun plan(wants: List<ByteArray>, haves: List<ByteArray>, transferLimitKb: Int, mdu: Int): LxmfInboxBatch {
            var haveCount = haves.size
            while (haveCount > 0 && packedRequestSize(0, haveCount, transferLimitKb) > mdu) haveCount--
            var wantCount = minOf(wants.size, MAX_WANTS)
            while (wantCount > 0 && packedRequestSize(wantCount, haveCount, transferLimitKb) > mdu) wantCount--
            // Samé mazání bez stahování by při velké frontě mazání nikdy nepustilo stahování ke slovu.
            if (wantCount == 0 && wants.isNotEmpty() && haveCount > 1) {
                haveCount--
                wantCount = 1
            }
            return LxmfInboxBatch(wants.take(wantCount), haves.take(haveCount))
        }

        private const val ID_SIZE = 32
        private const val PATH_HASH_SIZE = 16
        private val ID_PLACEHOLDER = ByteArray(ID_SIZE)
        private val PATH_HASH_PLACEHOLDER = ByteArray(PATH_HASH_SIZE)
    }
}
