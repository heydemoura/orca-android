package app.orcamobile

import android.content.Intent
import android.content.res.Configuration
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
        // a rebuilt screen still carries the intent it was first opened with: that file is on the plate already
        if (savedInstanceState == null) handleIntent(intent)
        setContent { OrcaTheme { AppRoot(state) } }
    }

    // The screen is kept when the phone switches between light and dark (a rebuild would drop the 3D view's
    // meshes), so the status and navigation bars are told here to switch their icons with it.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    // A slice or an upload that ends while the app is out of sight says so with a notification (Work); what it
    // said is on the screen once the app is looked at again.
    override fun onStart() {
        super.onStart()
        Work.onScreen = true
        WorkService.seen(this)
        // Android lets the progress of a print be followed again from here on, if it had stopped that
        PrintWatch.resume(this)
    }

    override fun onStop() {
        Work.onScreen = false
        // the open project is written as it stands: the app may not be looked at again before Android closes it
        state.settleProject()
        if (!isChangingConfigurations) state.leftAlone()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == WorkService.OPEN_PRINTER) { state.openDevice(PrintWatch.host(this)); return }
        val uri: Uri? = when (i?.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        // Another app hands a file over as content://. A file:// address would be opened with this app's own rights,
        // and could name the app's private files.
        if (uri?.scheme == android.content.ContentResolver.SCHEME_CONTENT) state.importUri(uri)
    }
}

val Teal = Color(0xFF00A99D)

@Composable
fun OrcaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    // Every role is set in both schemes: the Material defaults for the ones left out are tinted purple.
    val scheme = if (dark) darkColorScheme(
        primary = Color(0xFF2ED3C6), onPrimary = Color(0xFF00201E),
        primaryContainer = Color(0xFF0F4A46), onPrimaryContainer = Color(0xFFB8F5EF),
        secondary = Color(0xFFB1CCC8), onSecondary = Color(0xFF1C3532),
        secondaryContainer = Color(0xFF243033), onSecondaryContainer = Color(0xFFDCE6E8),
        // tertiary is the one warning colour: notes about a print that will go on, but not the way it looks
        tertiary = Color(0xFFF0C46C), onTertiary = Color(0xFF3F2E00),
        tertiaryContainer = Color(0xFF5A4300), onTertiaryContainer = Color(0xFFFFDF9E),
        background = Color(0xFF0F1214), onBackground = Color(0xFFE4E9EB),
        surface = Color(0xFF14181B), onSurface = Color(0xFFE4E9EB),
        surfaceVariant = Color(0xFF283035), onSurfaceVariant = Color(0xFFA9B4B8),
        surfaceContainerLowest = Color(0xFF0B0E10), surfaceContainerLow = Color(0xFF161B1E), surfaceContainer = Color(0xFF1A1F22),
        surfaceContainerHigh = Color(0xFF20262A), surfaceContainerHighest = Color(0xFF283035),
        surfaceBright = Color(0xFF343D42), surfaceDim = Color(0xFF0F1214),
        outline = Color(0xFF55616A), outlineVariant = Color(0xFF2E373C),
        inverseSurface = Color(0xFFE4E9EB), inverseOnSurface = Color(0xFF2B3133), inversePrimary = Color(0xFF00796F),
    ) else lightColorScheme(
        primary = Color(0xFF00796F), onPrimary = Color.White,
        primaryContainer = Color(0xFFB8F0EA), onPrimaryContainer = Color(0xFF00201E),
        secondary = Color(0xFF4A6360), onSecondary = Color.White,
        secondaryContainer = Color(0xFFDCE8E8), onSecondaryContainer = Color(0xFF14292A),
        tertiary = Color(0xFF8A5A00), onTertiary = Color.White,
        tertiaryContainer = Color(0xFFFFDEA6), onTertiaryContainer = Color(0xFF2B1D00),
        background = Color(0xFFF3F5F6), onBackground = Color(0xFF171C1E),
        surface = Color(0xFFFFFFFF), onSurface = Color(0xFF171C1E),
        surfaceVariant = Color(0xFFDCE5E7), onSurfaceVariant = Color(0xFF46545A),
        surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF7F9FA), surfaceContainer = Color(0xFFEEF2F3),
        surfaceContainerHigh = Color(0xFFE7ECEE), surfaceContainerHighest = Color(0xFFDFE6E8),
        surfaceTint = Color(0xFF00796F), surfaceBright = Color(0xFFFFFFFF), surfaceDim = Color(0xFFD9DFE1),
        outline = Color(0xFF6F7D84), outlineVariant = Color(0xFFC3CDD1),
        inverseSurface = Color(0xFF2B3133), inverseOnSurface = Color(0xFFEDF1F2), inversePrimary = Color(0xFF2ED3C6),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}
