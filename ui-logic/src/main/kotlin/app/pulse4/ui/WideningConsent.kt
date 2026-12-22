package app.pulse4.ui

/**
 * Zaškrtnutí „potvrzuji rozšíření“ v potvrzení přímého sdílení patří ke změnám, které dialog právě ukazuje.
 *
 * Dialog i zaškrtnutí mají přežít otočení displeje (H1-V10). Samotné „zaškrtnuto“ by ale po obnově platilo i pro
 * jiný rozdíl, než jaký uživatel viděl: rozsah zpřístupněné historie se počítá ode dneška a oprávnění se pod
 * otevřeným dialogem mohou změnit (přijde odvolání nebo souhlas). Pamatuje se proto klíč potvrzeného rozdílu
 * a zaškrtnutí platí, jen dokud dialog ukazuje tentýž rozdíl.
 *
 * Klíč je hash, ne obsah: do uloženého stavu obrazovky jde jedno číslo. Shoda dvou různých rozdílů je
 * zanedbatelně vzácná a neshoda stejných (hash výčtu se mezi běhy procesu liší) znamená jen nové zaškrtnutí.
 */
object WideningConsent {
    fun keyOf(diff: GrantEditor.GlobalSaveDiff): Int = diff.hashCode()

    fun holds(confirmedKey: Int?, diff: GrantEditor.GlobalSaveDiff): Boolean =
        confirmedKey != null && confirmedKey == keyOf(diff)
}
