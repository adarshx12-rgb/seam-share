package dev.seamshare.onboarding

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.seamshare.BuildConfig
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SeamClient
import dev.seamshare.core.SendResult
import dev.seamshare.data.MAX_DEVICE_NAME
import dev.seamshare.net.NearbyDevice
import dev.seamshare.service.AppGraph
import dev.seamshare.service.SeamService
import dev.seamshare.ui.displayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** First API level that has the local network runtime permission (Android 17). */
private const val API_LOCAL_NETWORK = 37

/** What the system currently allows the app. */
private data class Grants(val overlay: Boolean, val notifications: Boolean, val battery: Boolean, val localNetwork: Boolean)

private fun readGrants(context: Context) = Grants(
    overlay = Settings.canDrawOverlays(context),
    notifications = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
    battery = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
    localNetwork = Build.VERSION.SDK_INT < API_LOCAL_NETWORK ||
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED,
)

/**
 * Names the device, asks for the permissions SeamShare needs, holds the master switch and the
 * "Visible to new devices" switch, and manages trusted and blocked devices. [refreshKey] changes
 * whenever the screen resumes, so permission ticks follow changes made in system settings.
 */
@Composable
fun OnboardingScreen(graph: AppGraph, refreshKey: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = graph.prefs

    val savedName by prefs.deviceName.collectAsState(initial = null)
    val enabled by prefs.enabled.collectAsState(initial = false)
    val visible by prefs.visibleToNew.collectAsState(initial = true)
    val peers by remember { graph.trust.observe() }.collectAsState(initial = emptyList())
    // Discovery reads the device id from disk on first use, so it is fetched off the main thread.
    val nearby by produceState(emptyList<NearbyDevice>()) {
        val discovery = withContext(Dispatchers.IO) { graph.discovery }
        discovery.devices.collect { value = it }
    }

    var asked by remember { mutableIntStateOf(0) }
    val grants = remember(refreshKey, asked) { readGrants(context) }
    var localNetworkAsked by rememberSaveable { mutableStateOf(false) }
    val askLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetworkAsked = true
        asked++
    }
    val canTurnOn = grants.overlay && grants.localNetwork

    // SeamShare left on: make sure the service runs (a second start is harmless). Started again on
    // every resume, so the orb appears once the overlay permission is granted in system settings.
    LaunchedEffect(enabled, refreshKey) {
        if (enabled) SeamService.start(context)
    }

    val layoutDirection = LocalLayoutDirection.current
    // System bars and cutouts; the keyboard is handled by imePadding below.
    Scaffold(contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            // The insets on every side: status and navigation bars, and cutouts in landscape.
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(layoutDirection) + 16.dp,
                end = padding.calculateEndPadding(layoutDirection) + 16.dp,
                top = padding.calculateTopPadding() + 16.dp, bottom = padding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item { Text("SeamShare", style = MaterialTheme.typography.headlineMedium) }
            item { Spacer(Modifier.height(16.dp)) }
            item {
                DeviceNameField(savedName) { name -> scope.launch { prefs.setDeviceName(name) } }
            }

            item { Section("Permissions") }
            item {
                PermissionRow("Draw over other apps", grants.overlay) {
                    context.open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri(context)))
                }
            }
            item {
                PermissionRow("Notifications", grants.notifications) {
                    context.open(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }
            }
            item {
                PermissionRow("Battery optimisation off", grants.battery) {
                    context.open(
                        if (grants.battery) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(context)),
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= API_LOCAL_NETWORK) {
                item {
                    PermissionRow("Local network", grants.localNetwork) {
                        // Once refused, the system may not ask again: then the app's settings page is the way.
                        if (grants.localNetwork || localNetworkAsked) {
                            context.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context)))
                        } else {
                            askLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        }
                    }
                }
            }

            item { Section("SeamShare") }
            item {
                SwitchRow("SeamShare is on", checked = enabled, enabled = canTurnOn || enabled) { on ->
                    scope.launch {
                        prefs.setEnabled(on)
                        if (on) SeamService.start(context) else SeamService.stop(context)
                    }
                }
            }
            if (!canTurnOn) {
                item {
                    Text(
                        if (Build.VERSION.SDK_INT >= API_LOCAL_NETWORK) "Allow drawing over other apps and local network access first."
                        else "Allow drawing over other apps first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            item {
                SwitchRow("Visible to new devices", checked = visible, enabled = true) { on ->
                    scope.launch { prefs.setVisibleToNew(on) }
                }
            }

            val trusted = peers.filter { it.status == PeerStatus.TRUSTED }
            val blocked = peers.filter { it.status == PeerStatus.BLOCKED }
            item { Section("Trusted devices") }
            if (trusted.isEmpty()) item { Empty("None yet") }
            items(trusted, key = { "t" + it.id }) { peer ->
                PeerRow(peer, "Remove") { scope.launch(Dispatchers.IO) { graph.trust.forget(peer.id) } }
            }
            item { Section("Blocked devices") }
            if (blocked.isEmpty()) item { Empty("None") }
            items(blocked, key = { "b" + it.id }) { peer ->
                PeerRow(peer, "Unblock") { scope.launch(Dispatchers.IO) { graph.trust.forget(peer.id) } }
            }

            // For checking discovery by hand; removed in Task 11.
            item { Section("Nearby") }
            if (nearby.isEmpty()) item { Empty("No SeamShare devices seen") }
            items(nearby, key = { "n" + it.id }) { d ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(displayName(d.name), Modifier.weight(1f))
                    Text(
                        "${d.endpoint.host}:${d.endpoint.port}" + if (d.visible) "" else " (hidden)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (BuildConfig.DEBUG) item { TestItemsButton(graph, nearby.firstOrNull()) }
        }
    }
}

/**
 * TEMPORARY (removed in Task 11), debug builds only: pairs with [target] (the first `Nearby`
 * device) and sends it a text, a link and a 2 MiB file with a hostile name, then shows the
 * results. It stores nothing in the trust store.
 */
@Composable
private fun TestItemsButton(graph: AppGraph, target: NearbyDevice?) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf(emptyList<String>()) }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        enabled = target != null && !running,
        onClick = {
            target?.let { to ->
                running = true
                results = listOf("Sending to ${displayName(to.name)}…")
                scope.launch {
                    try {
                        results = withContext(Dispatchers.IO) { graph.withClient { sendTestItems(it, to) } }
                    } finally {
                        running = false
                    }
                }
            }
        },
    ) { Text("Send test items") }
    results.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/** TEMPORARY (removed in Task 11). */
private suspend fun sendTestItems(client: SeamClient, target: NearbyDevice): List<String> {
    val secret = when (val r = client.pair(target.endpoint)) {
        is PairResult.Allowed -> r.secret
        else -> return listOf("Pair: ${r::class.simpleName}")
    }
    suspend fun sendText(kind: Kind, name: String, text: String): SendResult = client.send(
        target.endpoint, secret, ItemMeta(kind, name, text.toByteArray(Charsets.UTF_8).size.toLong(), "text/plain"),
        ItemBody.Text(text),
    )
    val fileSize = 2 * 1024 * 1024
    return listOf(
        "Text: " + sendText(Kind.TEXT, "text", "meet at 6, gate 2"),
        "Link: " + sendText(Kind.LINK, "link", "https://example.com"),
        "File: " + client.send(
            target.endpoint, secret, ItemMeta(Kind.FILE, "../../evil name.bin", fileSize.toLong(), "application/octet-stream"),
            ItemBody.Stream { ByteArrayInputStream(ByteArray(fileSize) { (it % 251).toByte() }) },
        ),
    )
}

@Composable
private fun DeviceNameField(saved: String?, onSave: (String) -> Unit) {
    val focus = LocalFocusManager.current
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    val changed = draft != null && draft != saved
    fun save() {
        draft?.let(onSave)
        draft = null
        focus.clearFocus()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = draft ?: saved.orEmpty(),
            onValueChange = { draft = cutToDeviceNameLength(it) }, // a long paste is cut, not refused
            label = { Text("Device name") },
            singleLine = true,
            enabled = saved != null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (changed) save() else focus.clearFocus() }),
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = ::save, enabled = changed) { Text("Save") }
    }
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(20.dp))
    Text(title, style = MaterialTheme.typography.titleMedium)
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
}

@Composable
private fun Empty(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
}

@Composable
private fun PermissionRow(title: String, granted: Boolean, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (granted) "✓" else "✗",
            color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.width(28.dp),
        )
        Text(title, Modifier.weight(1f))
        OutlinedButton(onClick = onOpen) { Text(if (granted) "Settings" else "Allow") }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun PeerRow(peer: Peer, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(displayName(peer.name), Modifier.weight(1f))
        TextButton(onClick = onAction) { Text(action) }
    }
}

/** At most [MAX_DEVICE_NAME] chars, never splitting a surrogate pair. */
private fun cutToDeviceNameLength(s: String): String {
    if (s.length <= MAX_DEVICE_NAME) return s
    val end = if (Character.isHighSurrogate(s[MAX_DEVICE_NAME - 1])) MAX_DEVICE_NAME - 1 else MAX_DEVICE_NAME
    return s.substring(0, end)
}

private fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)

/** Opens a system screen; falls back to the app's settings page where the screen does not exist. */
private fun Context.open(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(this)))
    }
}
