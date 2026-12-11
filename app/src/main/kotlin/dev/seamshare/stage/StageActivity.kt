package dev.seamshare.stage

import android.app.ActivityManager
import android.app.ComponentCaller
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.seamshare.service.graph

/**
 * The Stage: a see-through, full-screen activity opened by the orb, by `Share → SeamShare` and by
 * `SeamShare` in the text-selection menu. It is exported for those, so every extra is untrusted.
 * Never returns a result (a `PROCESS_TEXT` caller keeps its text).
 */
class StageActivity : ComponentActivity() {
    private val vm: StageViewModel by viewModels { viewModelFactory { initializer { StageViewModel(GraphStageDeps(applicationContext)) } } }

    private var showShelf by mutableStateOf(false)

    /** The `+ Files` picker is open over the Stage: the orb stays hidden meanwhile. */
    private var pickerOpen = false

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pickerOpen = false
        if (uris.isNotEmpty()) {
            val app = applicationContext
            vm.load { CardSource.fromUris(app, uris) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The scrim reaches under transparent bars with light icons.
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // A fresh launch, or one restored after process death (a new view model that has nothing):
        // the launching intent supplies the card, so a restored share is not lost to the clipboard.
        val shelfExtra = if (savedInstanceState == null || vm.isUntouched()) accept(intent, initialCallerAccess()) else false
        // EXTRA_OPEN_SHELF opens the Shelf once: a restored Stage keeps the sheet as the user left it.
        showShelf = shelfOpenOnCreate(shelfExtra, savedInstanceState?.takeIf { it.containsKey(KEY_SHELF) }?.getBoolean(KEY_SHELF))
        savedInstanceState?.let { pickerOpen = it.getBoolean(KEY_PICKER) }
        // Not a launcher activity, so Back finishes it; said here so it never just moves the task back.
        onBackPressedDispatcher.addCallback(this) { finish() }
        setContent {
            StageScreen(
                vm = vm,
                showShelf = showShelf,
                onShowShelf = { showShelf = it },
                onAddFiles = ::pickFiles,
                onClose = ::finish,
            )
        }
    }

    private fun pickFiles() {
        pickerOpen = true
        try {
            pick.launch(arrayOf("*/*"))
        } catch (e: RuntimeException) { // ActivityNotFoundException: no document picker
            pickerOpen = false
            Log.w(TAG, "cannot open the document picker: ${e.javaClass.simpleName}")
        }
    }

    /** Who sent the new intent (Android 15+), for [onNewIntent]. */
    private var newIntentCaller: CallerAccess? = null

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onNewIntent(intent: Intent, caller: ComponentCaller) {
        newIntentCaller = componentCallerAccess(caller)
        super.onNewIntent(intent, caller) // calls onNewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val caller = newIntentCaller.also { newIntentCaller = null }
        if (!vm.acceptsLaunch()) {
            // A send under way keeps its card; a pairing wait or a tool says `Busy`, and a Shelf
            // asked for opens when the Stage is idle.
            vm.launchRefused(openShelf = openShelfExtra(intent))
            return
        }
        setIntent(intent)
        vm.launchAccepted() // a Shelf asked for by an earlier, refused launch is no longer wanted
        showShelf = accept(intent, caller)
    }

    /**
     * What Android says about the app that launched the Stage: on Android 15+ whether it could
     * read a URI itself (a full check); on Android 14 a shallow check by uid, if it chose to share
     * its identity, which can only refuse (see [CallerAccess.conclusive]); else nothing.
     */
    private fun initialCallerAccess(): CallerAccess? = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> componentCallerAccess(initialCaller)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            val uid = launchedFromUid
            if (uid == Process.INVALID_UID || uid == Process.myUid()) {
                null
            } else {
                val app = applicationContext
                // The sender's pid is not public; the check goes by uid (only the system's own pid is special).
                // Shallow: MediaProvider may answer "granted" for any uid, so the owner rule still applies.
                CallerAccess(conclusive = false) { uri ->
                    app.checkUriPermission(uri, NO_PID, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                }
            }
        }
        else -> null
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun componentCallerAccess(caller: ComponentCaller): CallerAccess =
        CallerAccess(conclusive = true) { uri ->
            try {
                caller.checkContentUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            } catch (e: RuntimeException) { // a URI the intent did not carry, or the caller is gone: cannot tell
                Log.w(TAG, "cannot check the sender's access: ${e.javaClass.simpleName}")
                null
            }
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHELF, showShelf)
        outState.putBoolean(KEY_PICKER, pickerOpen)
    }

    override fun onStart() {
        super.onStart()
        stopPickerHold()
        applicationContext.graph.stageShown.value = true
        vm.setStagePresent(true)
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // The picker covering the Stage is still the Stage at work: the orb stays hidden, so a tap
        // on it cannot pull the Stage over the picker; but only while that lasts (see pickerHoldsOrb).
        if (pickerOpen) startPickerHold() else leave()
    }

    override fun onDestroy() {
        super.onDestroy()
        val holding = holdSince != null
        stopPickerHold() // this instance's timer and receiver
        // A rotation is not leaving: the next instance takes over (and holds the orb again if the
        // picker is still open). Otherwise never leave the orb hidden: finishing, or destroyed
        // while the picker held it.
        if (isChangingConfigurations) return
        if (isFinishing || holding) leave()
    }

    /** The Stage is gone from the screen: the orb returns; a pairing attempt runs on but sends nothing. */
    private fun leave() {
        applicationContext.graph.stageShown.value = false
        vm.setStagePresent(false)
    }

    // --- the orb stays hidden for the picker, within bounds ---

    private val main = Handler(Looper.getMainLooper())
    private var holdSince: Long? = null
    private var holdScreenOff: BroadcastReceiver? = null
    private val holdCheck = Runnable { checkPickerHold() }

    private fun startPickerHold() {
        holdSince = SystemClock.elapsedRealtime()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = checkPickerHold()
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        holdScreenOff = receiver
        main.postDelayed(holdCheck, PICKER_HOLD_CHECK_MS)
    }

    private fun checkPickerHold() {
        val since = holdSince ?: return
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (pickerHoldsOrb(pickerOpen, taskInForeground(), screenOn, SystemClock.elapsedRealtime() - since)) {
            main.removeCallbacks(holdCheck)
            main.postDelayed(holdCheck, PICKER_HOLD_CHECK_MS)
        } else {
            stopPickerHold()
            // The orb returns. Tapping it brings the Stage back, but not its picker: the Stage is
            // singleTask, so the picker above it is cleared and returns cancelled.
            leave()
        }
    }

    private fun stopPickerHold() {
        holdSince = null
        main.removeCallbacks(holdCheck)
        holdScreenOff?.let(::unregisterReceiver)
        holdScreenOff = null
    }

    /**
     * Whether the Stage's task (with the picker on top) is still the one on screen: Home or
     * Recents sends it to the background. Android 12+ only; before that the hold ends on screen-off
     * or after [PICKER_HOLD_MAX_MS].
     */
    private fun taskInForeground(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return try {
            getSystemService(ActivityManager::class.java).appTasks
                .firstNotNullOfOrNull { task -> task.taskInfo?.takeIf { it.taskId == taskId } }?.isVisible ?: false
        } catch (e: RuntimeException) { // the task is gone, or the system is not answering
            Log.w(TAG, "cannot tell whether the Stage is in front: ${e.javaClass.simpleName}")
            false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 10+ lets only the focused app read the clipboard; once per launch.
        if (hasFocus && vm.clipboardWanted && vm.acceptsLaunch()) {
            vm.clipboardWanted = false
            val app = applicationContext
            vm.load { CardSource.fromClipboard(app) }
        }
    }

    /**
     * A share or selected text supplies the card; any other launch reads the clipboard on focus.
     * Returns whether the launch asks for the Shelf ([EXTRA_OPEN_SHELF]).
     */
    private fun accept(intent: Intent, caller: CallerAccess?): Boolean {
        val openShelf = openShelfExtra(intent)
        if (intent.action in SHARE_ACTIONS) {
            vm.clipboardWanted = false
            val app = applicationContext
            val share = Intent(intent)
            vm.load { CardSource.fromShareIntent(app, share, caller) }
        } else {
            vm.clipboardWanted = true
        }
        return openShelf
    }

    private fun openShelfExtra(intent: Intent): Boolean =
        try {
            intent.getBooleanExtra(EXTRA_OPEN_SHELF, false)
        } catch (e: RuntimeException) { // a malformed extras parcel
            Log.w(TAG, "ignoring unreadable extras: ${e.javaClass.simpleName}")
            false
        }

    companion object {
        /** Boolean: open the Shelf. */
        const val EXTRA_OPEN_SHELF = "open_shelf"

        private const val KEY_SHELF = "shelf"
        private const val KEY_PICKER = "picker"
        private const val TAG = "SeamStage"
        private const val NO_PID = 0
        private val SHARE_ACTIONS = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_PROCESS_TEXT)

        /** Opens the Stage from outside an activity (the orb, a notification). */
        fun intent(context: Context, openShelf: Boolean = false): Intent =
            Intent(context, StageActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { if (openShelf) putExtra(EXTRA_OPEN_SHELF, true) }
    }
}

/** Longest the orb stays hidden for an open picker. */
internal const val PICKER_HOLD_MAX_MS = 120_000L

/** How often a held orb checks whether the hold still applies. */
internal const val PICKER_HOLD_CHECK_MS = 1_000L

/**
 * Whether the `+ Files` picker keeps the orb hidden: only while it is open over the Stage, the
 * Stage's task is in front, the screen is on, and for at most [PICKER_HOLD_MAX_MS].
 */
internal fun pickerHoldsOrb(pickerOpen: Boolean, taskInForeground: Boolean, screenOn: Boolean, heldForMs: Long): Boolean =
    pickerOpen && taskInForeground && screenOn && heldForMs < PICKER_HOLD_MAX_MS
