package dev.seamshare.overlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the answers from the request notification. Not exported: only SeamShare's own
 * immutable PendingIntents reach it, and each answer counts only with the open request's token.
 */
class PairPromptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ANSWER) return
        val (token, answer) = try {
            intent.getStringExtra(EXTRA_TOKEN) to intent.getStringExtra(EXTRA_DECISION)
        } catch (_: RuntimeException) { // a malformed extras parcel
            return
        }
        PairPromptOverlay.deliver(token, decisionOf(answer))
    }

    companion object {
        const val ACTION_ANSWER = "dev.seamshare.PAIR_ANSWER"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_DECISION = "decision"
    }
}
