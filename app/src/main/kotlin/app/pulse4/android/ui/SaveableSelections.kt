package app.pulse4.android.ui

import androidx.compose.runtime.saveable.Saver

/**
 * Výběr klíčů (aktivity ke srovnání, skryté řady v legendě grafu), který přežije otočení displeje i obnovu procesu
 * (H1-V10). Bundle neumí obecnou množinu, proto se ukládá jako seznam.
 */
internal val StringSetSaver: Saver<Set<String>, ArrayList<String>> = Saver(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)
