package dev.seamshare.overlay

import android.os.Build
import dev.seamshare.core.PairDecision
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.ui.displayName
import java.security.MessageDigest
import java.security.SecureRandom

const val ALREADY_TRUSTED_HINT = "This phone is already trusted. Only allow if you just reinstalled SeamShare on it."
const val SAME_NAME_HINT = "Another trusted phone has this name."

/** The hints as a notification's first line, short enough for a heads-up. */
internal const val ALREADY_TRUSTED_LINE = "Already trusted — only allow after a reinstall"
internal const val SAME_NAME_LINE = "Another trusted phone has this name"

/** Below Android 12 a locked phone's notification cannot ask for an unlock before an answer. */
internal const val UNLOCK_TO_ANSWER = "Unlock to answer"

/** Said on the request card when a tap on it was dropped because another app's window covered it. */
internal const val OBSCURED_HINT = "Another app is covering this — close it or swipe this away"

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

/** How a request is put to the user. */
internal enum class PromptForm {
    /** The overlay card. */
    CARD,

    /** A notification with all three answers. */
    NOTIFICATION,

    /** A notification with `Block` only and `Unlock to answer`; unlocking brings the card. */
    NOTIFICATION_BLOCK_ONLY,
}

/**
 * The card while someone uses the phone and overlays are allowed. Otherwise a notification:
 * with all answers when Android can require an unlock for an action (12+, [sdk] ≥ 31) or the
 * phone is unlocked; a locked or dark Android 10–11 phone offers only `Block`.
 */
internal fun promptForm(away: Boolean, canOverlay: Boolean, sdk: Int): PromptForm = when {
    !away && canOverlay -> PromptForm.CARD
    !away || sdk >= Build.VERSION_CODES.S -> PromptForm.NOTIFICATION
    else -> PromptForm.NOTIFICATION_BLOCK_ONLY
}

/** A request notification's text: [title] (a heads-up shows it and [text]), and all lines but the title in [bigText]. */
internal data class PromptNotice(val title: String, val text: String?, val bigText: String?)

/**
 * The most important line first: a hint when there is one, then the question, then `Unlock to
 * answer`. A `Block`-only notice says `Unlock to answer` in its collapsed text too.
 */
internal fun promptNotice(from: PeerInfo, hints: List<String>, blockOnly: Boolean): PromptNotice {
    val lines = hints.map(::hintLine) + promptQuestion(from) + listOfNotNull(UNLOCK_TO_ANSWER.takeIf { blockOnly })
    val rest = lines.drop(1)
    val text = rest.firstOrNull()?.let { if (blockOnly && it != UNLOCK_TO_ANSWER) "$it · $UNLOCK_TO_ANSWER" else it }
    return PromptNotice(lines.first(), text, rest.takeIf { it.isNotEmpty() }?.joinToString("\n"))
}

private fun hintLine(hint: String): String = when (hint) {
    ALREADY_TRUSTED_HINT -> ALREADY_TRUSTED_LINE
    SAME_NAME_HINT -> SAME_NAME_LINE
    else -> hint
}

/**
 * Keeps prompts from being used to wear the user down, whatever id they claim: at least [GAP_MS]
 * between the end of a prompt that went unanswered and the start of the next (after an answer
 * the next may show at once), and after [STREAK] prompts in a row that ended without an answer
 * within [STREAK_WINDOW_MS], none for [QUIET_MS]. Thread-safe.
 */
class PromptThrottle(private val now: () -> Long) {
    private var lastUnansweredEnd: Long? = null
    private var quietUntil: Long? = null
    private val unanswered = ArrayDeque<Long>()

    /** True if a prompt may open now. Changes nothing. */
    @Synchronized
    fun mayStart(): Boolean {
        val t = now()
        if (quietUntil?.let { t < it } == true) return false
        return lastUnansweredEnd?.let { t - it >= GAP_MS } ?: true
    }

    /** A prompt that was allowed to open has closed, [answered] by a tap on an answer or not. */
    @Synchronized
    fun ended(answered: Boolean) {
        val t = now()
        if (answered) {
            lastUnansweredEnd = null
            unanswered.clear()
            return
        }
        lastUnansweredEnd = t
        unanswered.addLast(t)
        while (unanswered.size > STREAK) unanswered.removeFirst()
        if (unanswered.size == STREAK && t - unanswered.first() <= STREAK_WINDOW_MS) {
            quietUntil = t + QUIET_MS
            unanswered.clear()
        }
    }

    companion object {
        const val GAP_MS = 20_000L
        const val STREAK = 3
        const val STREAK_WINDOW_MS = 300_000L
        const val QUIET_MS = 300_000L
    }
}

/** How long the card's answers stay disabled after it appears, so a tap meant for the app below is not an answer. */
internal const val ANSWER_ARM_MS = 800L
