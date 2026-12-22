package app.pulse4.ui

/** Proč čtečka nemá kameru: uživatel přístup odmítl (dotaz jde zopakovat), nebo je v systému vypnutý natrvalo. */
enum class CameraDenial { DENIED, BLOCKED }

/**
 * Co znamená odmítnutá žádost o kameru. Android vrací jen „nepovoleno“; jestli se smí ptát znovu, se pozná podle toho,
 * zda systém doporučuje vysvětlení (`shouldShowRequestPermissionRationale`) před dotazem a po něm.
 */
object CameraPermissionFlow {
    /** Rychleji uživatel dialog nezavře: tak brzy odpovídá jen systém sám, když je oprávnění vypnuté natrvalo. */
    const val AUTO_ANSWER_MS = 400L

    /**
     * @param rationaleBefore systém doporučoval vysvětlení před dotazem (uživatel už jednou odmítl)
     * @param rationaleAfter systém doporučuje vysvětlení po odmítnutí
     * @param answeredInMs za jak dlouho odpověď přišla
     * @param repeated předchozí odmítnutí na téže obrazovce skončilo stejně nejasně (ani před, ani po)
     */
    fun afterRefusal(rationaleBefore: Boolean, rationaleAfter: Boolean, answeredInMs: Long, repeated: Boolean): CameraDenial = when {
        // Uživatel odmítl a systém se smí ptát znovu.
        rationaleAfter -> CameraDenial.DENIED
        // Před dotazem se ptát směl, po něm už ne: druhé odmítnutí nebo „už se neptat“.
        rationaleBefore -> CameraDenial.BLOCKED
        // Ani před, ani po: buď uživatel dialog zavřel bez volby (Android 11+ to nepočítá jako odmítnutí), nebo je
        // oprávnění vypnuté natrvalo a systém odpověděl sám. Okamžitá odpověď nebo opakování znamená to druhé.
        answeredInMs < AUTO_ANSWER_MS || repeated -> CameraDenial.BLOCKED
        else -> CameraDenial.DENIED
    }

    /** Nejasné odmítnutí (viz [afterRefusal]): podruhé za sebou už znamená trvalé vypnutí. */
    fun unclear(rationaleBefore: Boolean, rationaleAfter: Boolean): Boolean = !rationaleBefore && !rationaleAfter
}
