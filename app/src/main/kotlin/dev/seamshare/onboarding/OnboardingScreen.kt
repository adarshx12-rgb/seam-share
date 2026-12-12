package dev.seamshare.onboarding

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.data.MAX_DEVICE_NAME
import dev.seamshare.net.NearbyDevice
import dev.seamshare.service.AppGraph
import dev.seamshare.service.SeamService
import dev.seamshare.ui.Holo
import dev.seamshare.ui.displayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "SeamShare"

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
 * "Visible to new devices" switch, manages trusted and blocked devices, and lists the phones
 * discovery sees (`Nearby`, read-only). [refreshKey] changes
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

    var asked by remember { mutableIntStateOf(0) }
    val grants = remember(refreshKey, asked) { readGrants(context) }
    var localNetworkAsked by rememberSaveable { mutableStateOf(false) }
    val askLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetworkAsked = true
        asked++
    }
    // Set once Android no longer shows its question (refused twice, or "don't ask again"): settings instead.
    var notificationsAsked by rememberSaveable { mutableStateOf(false) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val askAgain = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (context as? Activity)?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
        if (!granted && !askAgain) notificationsAsked = true
        asked++
    }

    // Phones discovery sees now (read-only). Discovery reads this phone's id on first use: off the main thread.
    val nearby by produceState(emptyList<NearbyDevice>(), graph) {
        val discovery = try {
            withContext(Dispatchers.IO) { graph.discovery }
        } catch (e: Exception) { // the id cannot be read: the list stays empty
            Log.w(TAG, "cannot follow nearby phones: ${e.javaClass.simpleName}")
            return@produceState
        }
        discovery.devices.collect { value = it }
    }
    val canTurnOn = grants.overlay && grants.localNetwork

    // SeamShare left on: make sure the service runs (a second start is harmless). Started again on
    // every resume, so the orb appears once the overlay permission is granted in system settings.
    LaunchedEffect(enabled, refreshKey) {
        if (enabled) SeamService.start(context)
    }

    val layoutDirection = LocalLayoutDirection.current
    // System bars and cutouts; the keyboard is handled by imePadding below.
    // See-through: the sky (MainActivity's CosmosBackground) shows behind the settings.
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            // The insets on every side: status and navigation bars, and cutouts in landscape.
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(layoutDirection) + 16.dp,
                end = padding.calculateEndPadding(layoutDirection) + 16.dp,
                top = padding.calculateTopPadding() + 16.dp, bottom = padding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item { Text("SeamShare", style = MaterialTheme.typography.headlineMedium, color = Holo.Cyan) }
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
                    // Android 13+: asked at runtime while the system still asks; once refused for
                    // good (or turned off in settings), the app's notification settings are the way.
                    val mayAsk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !grants.notifications && !notificationsAsked &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    if (mayAsk) {
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        context.open(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    }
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
                        style = MaterialTheme.typography.bodySmall, color = Holo.Caption, fontFamily = Holo.Mono,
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

            // What discovery sees now, read-only: helps tell "not found" from "not trusted".
            val rows = nearbyRows(nearby, peers)
            item { Section("Nearby") }
            if (rows.isEmpty()) item { Empty(NO_PHONES_YET) }
            items(rows, key = { "n" + it.id }) { row -> NearbyRowView(row) }
        }
    }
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
    Text(title, style = MaterialTheme.typography.titleMedium, color = Holo.Cyan)
    HorizontalDivider(Modifier.padding(vertical = 6.dp), color = Holo.Dim)
}

@Composable
private fun Empty(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = Holo.Caption, fontFamily = Holo.Mono, modifier = Modifier.padding(vertical = 6.dp))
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
private fun NearbyRowView(row: NearbyRow) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(row.name, Modifier.weight(1f))
        Text(row.status, style = MaterialTheme.typography.bodySmall, color = Holo.Caption, fontFamily = Holo.Mono)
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
