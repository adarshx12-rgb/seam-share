package dev.seamshare.onboarding

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.seamshare.service.graph

class MainActivity : ComponentActivity() {
    /** Bumped on every resume so the screen re-reads permission states changed in system settings. */
    private var resumes by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // targetSdk 37 draws edge to edge; the screen pads itself by the window insets
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                OnboardingScreen(graph = graph, refreshKey = resumes)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes++
    }
}
