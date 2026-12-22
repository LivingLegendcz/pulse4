package app.pulse4.ui

/**
 * Šestý bezpečnostní audit, nález 14: text zkopírovaný jako citlivý (párovací kód, diagnostika) ležel ve schránce
 * neomezeně dlouho a mohla si ho přečíst kterákoli později otevřená aplikace nebo klávesnice. Po [lifetimeMs]
 * ho aplikace ze schránky sama smaže.
 *
 * Co ve schránce leží, se pozná podle značky v popisu výstřižku, ne podle obsahu: aplikace tak nikdy nečte text,
 * který do schránky dal někdo jiný (Android 12+ by to navíc hlásil uživateli), a citlivý text si nemusí pamatovat.
 *
 * Android 10+ dovolí schránku číst jen aplikaci se zaměřeným oknem, mazat ji smí kdokoli. Když tedy lhůta vyprší
 * na pozadí, nejde poznat, jestli ve schránce pořád leží náš text:
 * - Několik vteřin se čeká, jestli se aplikace nevrací do popředí. Uživatel si mezitím typicky jinde zkopíroval
 *   kód od protějšku a jde ho vložit; ten se smazat nesmí, a s oknem v popředí se to dá rozhodnout přesně.
 * - Když se schránka číst nedá ani potom, smaže se naslepo. Vzácně tím zmizí cizí text zkopírovaný během lhůty,
 *   ale citlivý text ve schránce nezůstane. Stejně to dělají správci hesel.
 *
 * Hned při odchodu z aplikace se nemaže záměrně: kód se kopíruje právě proto, aby šel vložit jinde.
 */
class SensitiveClipExpiry(
    private val clipboard: Clipboard,
    private val timer: Timer,
    private val lifetimeMs: Long = LIFETIME_MS,
    private val onSettled: () -> Unit = {},
) {
    /** Co aplikace ve schránce právě vidí. */
    enum class Seen {
        /** Výstřižek nese naši značku. */
        OURS,

        /** Schránku lze číst a leží v ní něco jiného. */
        OTHER,

        /** Schránka je prázdná, nebo ji aplikace právě číst nesmí; Android 10+ to nerozliší. */
        UNKNOWN,
    }

    interface Clipboard {
        fun look(marker: String): Seen

        fun clear()
    }

    interface Timer {
        /** Naplánuje [action] za [delayMs]; dřívější naplánování tím ruší. */
        fun schedule(delayMs: Long, action: () -> Unit)

        fun cancel()
    }

    private class Pending(val marker: String, val markerReadable: Boolean, var checksLeft: Int)

    private var pending: Pending? = null

    val isPending: Boolean get() = pending != null

    /**
     * Citlivý text je ve schránce pod značkou [marker]. [markerReadable] říká, jestli se značka hned po zkopírování
     * dala přečíst zpět; bez toho se pozdějšímu „je tam něco jiného“ nevěří a po lhůtě se maže naslepo.
     */
    fun onCopied(marker: String, markerReadable: Boolean) {
        pending = Pending(marker, markerReadable, GRACE_CHECKS)
        timer.schedule(lifetimeMs) { expire() }
    }

    /** Schránka se změnila ve chvíli, kdy ji aplikace smí číst: cizí obsah znamená, že už není co mazat. */
    fun onClipboardChanged() {
        val current = pending ?: return
        if (look(current) == Seen.OTHER) settle()
    }

    /** Lhůta vypršela. */
    fun expire() {
        val current = pending ?: return
        when (look(current)) {
            Seen.OURS -> {
                clipboard.clear()
                settle()
            }
            Seen.OTHER -> settle()
            Seen.UNKNOWN -> if (current.checksLeft > 0) {
                current.checksLeft--
                timer.schedule(GRACE_STEP_MS) { expire() }
            } else {
                clipboard.clear()
                settle()
            }
        }
    }

    /**
     * Záložní úloha, která lhůtu hlídá i tehdy, když systém proces mezitím uspal nebo ukončil.
     * [knownToThisProcess] říká, že kopii pořídil tento běh aplikace: chybí-li pak o ní záznam, je už vyřízená.
     * Úloha starší kopie novější kopii lhůtu nezkracuje. Vrací, jestli se na výsledek této kopie ještě čeká.
     */
    fun expireFromBackup(marker: String, markerReadable: Boolean, knownToThisProcess: Boolean): Boolean {
        val current = pending
        when {
            current?.marker == marker -> expire()
            current == null && !knownToThisProcess -> {
                pending = Pending(marker, markerReadable, GRACE_CHECKS)
                expire()
            }
        }
        return pending?.marker == marker
    }

    private fun look(current: Pending): Seen {
        val seen = clipboard.look(current.marker)
        return if (seen == Seen.OTHER && !current.markerReadable) Seen.UNKNOWN else seen
    }

    private fun settle() {
        pending = null
        timer.cancel()
        onSettled()
    }

    companion object {
        const val LIFETIME_MINUTES = 2
        const val LIFETIME_MS = LIFETIME_MINUTES * 60_000L

        /** Jak dlouho se po vypršení lhůty čeká na čitelnou schránku, než se smaže naslepo. */
        const val GRACE_CHECKS = 6
        const val GRACE_STEP_MS = 500L
    }
}
