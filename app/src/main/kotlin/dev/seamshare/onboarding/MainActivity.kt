package dev.seamshare.onboarding

import android.os.Bundle
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.seamshare.service.graph
import dev.seamshare.ui.CosmosBackground
import dev.seamshare.ui.Holo

class MainActivity : ComponentActivity() {
    /** Bumped on every resume so the screen re-reads permission states changed in system settings. */
    private var resumes by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        // targetSdk 37 draws edge to edge; the screen pads itself by the window insets. The sky is
        // dark whatever the system theme, so the bars' icons are light.
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = holoColors) {
                Box(Modifier.fillMaxSize().background(Holo.Space)) {
                    CosmosBackground()
                    OnboardingScreen(graph = graph, refreshKey = resumes)
                }
            }
        }
    }

    private val holoColors = darkColorScheme(
        primary = Holo.Cyan,
        onPrimary = Holo.Space,
        secondary = Holo.Caption,
        background = Holo.Space,
        onBackground = Holo.Light,
        surface = Holo.Space,
        onSurface = Holo.Light,
        onSurfaceVariant = Holo.Caption,
        outline = Holo.Caption,
        error = Holo.Alert,
    )

    override fun onResume() {
        super.onResume()
        resumes++
    }
}
