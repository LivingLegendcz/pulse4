package app.pulse4.android.ui

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * Kreslení pod systémové lišty se světlými ikonami. Aplikace má jen tmavý vzhled; výchozí `enableEdgeToEdge()` volí
 * barvu ikon podle režimu telefonu, takže ve světlém režimu byly hodiny a baterie černé na černém.
 */
internal fun ComponentActivity.enableDarkEdgeToEdge() {
    enableEdgeToEdge(
        statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
    )
}
