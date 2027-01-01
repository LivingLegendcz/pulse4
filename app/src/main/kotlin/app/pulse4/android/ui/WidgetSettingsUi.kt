package app.pulse4.android.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.applyAppLanguage
import app.pulse4.android.data.Settings
import app.pulse4.android.data.WidgetDetail
import app.pulse4.android.widget.Pulse4Widget
import app.pulse4.domain.runCatchingCancellable

/** Widget na ploše: co z něj smí být vidět a tlačítko, kterým si ho uživatel přidá. */
@Suppress("FunctionNaming")
@Composable
internal fun WidgetSettingsCard(settings: Settings, canAdd: Boolean = true) {
    io(Unit) { settings.widgetDetail } // naplní tok uloženou hodnotou
    val chosen by settings.widgetDetailFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    SettingsCard(stringResource(R.string.widget_settings_title)) {
        Text(stringResource(R.string.widget_settings_how), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        WidgetDetail.entries.forEach { d ->
            val (title, body) = when (d) {
                WidgetDetail.NUMBERS -> R.string.widget_numbers to R.string.widget_numbers_body
                WidgetDetail.WORDS -> R.string.widget_words to R.string.widget_words_body
                WidgetDetail.TRAINING -> R.string.widget_training to R.string.widget_training_body
            }
            ModeRow(stringResource(title), stringResource(body), selected = chosen == d) { settings.widgetDetail = d }
        }
        if (!canAdd) return@SettingsCard
        if (remember { canPin(context) }) WithNote(stringResource(R.string.widget_add_note)) {
            OutlinedButton({ pin(context) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.widget_add)) }
        } else ButtonNote(stringResource(R.string.widget_add_by_hand))
    }
}

private fun canPin(context: Context) = AppWidgetManager.getInstance(context)?.isRequestPinAppWidgetSupported == true

private fun pin(context: Context) {
    runCatchingCancellable { AppWidgetManager.getInstance(context).requestPinAppWidget(ComponentName(context, Pulse4Widget::class.java), null, null) }
}

/** Nastavení widgetu otevřené podržením widgetu na ploše (od Androidu 12). */
class WidgetSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyAppLanguage()
        enableDarkEdgeToEdge()
        val id = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // Platí i po stisku Zpět: výchozí podoba čísla neukazuje a volba se ukládá hned.
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        val sl = (application as Pulse4App).services
        setContent {
            Pulse4Theme {
                var ready by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { ready = sl.awaitStartupReady() }
                SettingsPageColumn(Modifier.safeDrawingPadding()) {
                    if (ready) WidgetSettingsCard(sl.settings, canAdd = false)
                    Button(::finish, Modifier.fillMaxWidth()) { Text(stringResource(R.string.widget_done)) }
                }
            }
        }
    }
}
