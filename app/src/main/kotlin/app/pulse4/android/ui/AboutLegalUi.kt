package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R

/**
 * Odkaz na zveřejněné zásady ochrany soukromí. Google Play je chce i přímo v aplikaci (User Data policy),
 * proto je odkaz v Nastavení → O aplikaci, na obrazovce se zdůvodněním Health Connect a u diagnostiky.
 */
@Composable
internal fun PrivacyPolicyLink(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val url = stringResource(R.string.play_privacy_policy_url)
    TextButton(onClick = { ctx.openExternalLink(url) }, contentPadding = PaddingValues(0.dp), modifier = modifier) {
        Text(stringResource(R.string.play_privacy_policy), fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Právní poznámky v kartě O aplikaci: aplikace je pro kondici a pohodu, není to zdravotnický prostředek
 * (znění, které Google Play vyžaduje u zdravotních aplikací), a odkaz na zásady ochrany soukromí.
 */
@Composable
internal fun AboutLegalNotes() {
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.play_not_medical_device_title),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = LegalStrong,
        )
        Text(
            stringResource(R.string.play_not_medical_device_body),
            style = MaterialTheme.typography.labelSmall,
            color = LegalMuted,
        )
        PrivacyPolicyLink()
    }
}

private val LegalStrong = Color(0xFFCBD5E1)
private val LegalMuted = Color(0xFF94A3B8)
