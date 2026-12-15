package app.orcamobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import app.orcamobile.ui.AppRoot

class MainActivity : ComponentActivity() {
    private val state: AppState by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        setContent { OrcaTheme { AppRoot(state) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val uri: Uri? = when (i?.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri != null) state.importUri(uri)
    }
}

val Teal = Color(0xFF00A99D)

@Composable
fun OrcaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) darkColorScheme(
        primary = Color(0xFF2ED3C6), onPrimary = Color(0xFF00201E),
        primaryContainer = Color(0xFF0F4A46), onPrimaryContainer = Color(0xFFB8F5EF),
        secondaryContainer = Color(0xFF243033), onSecondaryContainer = Color(0xFFDCE6E8),
        background = Color(0xFF0F1214), surface = Color(0xFF14181B), surfaceContainer = Color(0xFF1A1F22),
        surfaceContainerHigh = Color(0xFF20262A), surfaceContainerHighest = Color(0xFF283035),
        surfaceContainerLow = Color(0xFF161B1E), onSurface = Color(0xFFE4E9EB), onSurfaceVariant = Color(0xFFA9B4B8),
        outline = Color(0xFF55616A), outlineVariant = Color(0xFF2E373C),
    ) else lightColorScheme(
        primary = Color(0xFF00796F), onPrimary = Color.White,
        primaryContainer = Color(0xFFB8F0EA), onPrimaryContainer = Color(0xFF00201E),
        background = Color(0xFFF3F5F6), surface = Color(0xFFFFFFFF),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}
