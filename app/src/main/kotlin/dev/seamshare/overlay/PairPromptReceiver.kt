package dev.seamshare.overlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.seamshare.core.PairDecision
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.ui.displayName
import java.security.MessageDigest
import java.security.SecureRandom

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

const val ALREADY_TRUSTED_HINT = "This phone is already trusted. Only allow if you just reinstalled SeamShare on it."
const val SAME_NAME_HINT = "Another trusted phone has this name."

/** The prompt's question, with the requester's name made safe to show. */
internal fun promptQuestion(from: PeerInfo): String = "Allow ${displayName(from.name)} to share with this phone?"

/**
 * Warnings under the question: the requesting id is already trusted here (an impostor can claim
 * any id), and another trusted phone shows the same name.
 */
internal fun promptHints(from: PeerInfo, known: List<Peer>): List<String> {
    val trusted = known.filter { it.status == PeerStatus.TRUSTED }
    val shown = displayName(from.name)
    return listOfNotNull(
        ALREADY_TRUSTED_HINT.takeIf { trusted.any { it.id == from.id } },
        SAME_NAME_HINT.takeIf { trusted.any { it.id != from.id && displayName(it.name) == shown } },
    )
}

/** True only for the open request's exact token; compared in constant time. */
internal fun tokenMatches(expected: String?, given: String?): Boolean =
    !expected.isNullOrEmpty() && given != null &&
        MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), given.toByteArray(Charsets.UTF_8))

private val tokenRandom = SecureRandom()

/** 128 random bits as 32 hex digits. */
internal fun newPromptToken(): String =
    ByteArray(16).also(tokenRandom::nextBytes).joinToString("") { "%02x".format(it) }

/** The answer an action carries; anything else (a dismissal) is no answer. */
internal fun decisionOf(raw: String?): PairDecision? = PairDecision.entries.firstOrNull { it.name == raw }
