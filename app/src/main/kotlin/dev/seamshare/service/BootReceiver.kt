package dev.seamshare.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Starts [SeamService] after the phone boots, if SeamShare was left on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (app.graph.prefs.enabled.first()) SeamService.start(app)
            } catch (e: Exception) { // e.g. ForegroundServiceStartNotAllowedException
                Log.w("SeamBoot", "could not start SeamShare after boot", e)
            } finally {
                pending.finish()
            }
        }
    }
}
