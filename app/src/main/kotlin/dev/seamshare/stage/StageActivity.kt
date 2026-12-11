package dev.seamshare.stage

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
    private val vm: StageViewModel by viewModels { viewModelFactory { initializer { StageViewModel(GraphStageDeps(applicationContext.graph)) } } }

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
        if (savedInstanceState == null || vm.isUntouched()) accept(intent)
        savedInstanceState?.let {
            showShelf = it.getBoolean(KEY_SHELF)
            pickerOpen = it.getBoolean(KEY_PICKER)
        }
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!vm.acceptsLaunch()) return // a send under way keeps its card
        setIntent(intent)
        accept(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHELF, showShelf)
        outState.putBoolean(KEY_PICKER, pickerOpen)
    }

    override fun onStart() {
        super.onStart()
        applicationContext.graph.stageShown.value = true
        vm.setStagePresent(true)
    }

    override fun onStop() {
        super.onStop()
        // The picker covering the Stage is still the Stage at work: the orb stays hidden, so a tap
        // on it cannot pull the Stage over the picker.
        if (!isChangingConfigurations && !pickerOpen) {
            applicationContext.graph.stageShown.value = false
            // A pairing attempt runs on to its answer (so both phones agree), but sends nothing now.
            vm.setStagePresent(false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) applicationContext.graph.stageShown.value = false // never leave the orb hidden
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

    /** A share or selected text supplies the card; any other launch reads the clipboard on focus. */
    private fun accept(intent: Intent) {
        showShelf = try {
            intent.getBooleanExtra(EXTRA_OPEN_SHELF, false)
        } catch (e: RuntimeException) { // a malformed extras parcel
            Log.w(TAG, "ignoring unreadable extras: ${e.javaClass.simpleName}")
            false
        }
        if (intent.action in SHARE_ACTIONS) {
            vm.clipboardWanted = false
            val app = applicationContext
            val share = Intent(intent)
            vm.load { CardSource.fromShareIntent(app, share) }
        } else {
            vm.clipboardWanted = true
        }
    }

    companion object {
        /** Boolean: open the Shelf. */
        const val EXTRA_OPEN_SHELF = "open_shelf"

        private const val KEY_SHELF = "shelf"
        private const val KEY_PICKER = "picker"
        private const val TAG = "SeamStage"
        private val SHARE_ACTIONS = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_PROCESS_TEXT)

        /** Opens the Stage from outside an activity (the orb, a notification). */
        fun intent(context: Context, openShelf: Boolean = false): Intent =
            Intent(context, StageActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { if (openShelf) putExtra(EXTRA_OPEN_SHELF, true) }
    }
}
