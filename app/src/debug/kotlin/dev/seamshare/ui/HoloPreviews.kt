package dev.seamshare.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

// Studio previews of the hologram look only: nothing here is used by the app.

@Preview(name = "Portal rings", backgroundColor = 0xFF050B12, showBackground = true)
@Composable
private fun PortalRingsPreview() {
    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PortalRing(null)
        PortalRing(0.6f)
        PortalRing(null, failed = true)
        PortalRing(null, dim = true) { Text("+", color = Holo.Dim) }
    }
}

@Preview(name = "Card", backgroundColor = 0xFF808080, showBackground = true)
@Composable
private fun HoloCardPreview() {
    Box(Modifier.background(glassOver(androidx.compose.ui.graphics.Color.White)).padding(24.dp)) {
        HoloCard {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("images.pdf", color = Holo.Cyan)
                Text("3.2 MB → 1.1 MB", color = Holo.Caption, fontFamily = Holo.Mono)
            }
        }
    }
}

@Preview(name = "Onboarding sky", widthDp = 360, heightDp = 640)
@Composable
private fun CosmosPreview() {
    Box(Modifier.fillMaxSize().background(Holo.Space)) {
        CosmosBackground()
        Text("SeamShare", color = Holo.Cyan, modifier = Modifier.align(Alignment.Center))
    }
}
