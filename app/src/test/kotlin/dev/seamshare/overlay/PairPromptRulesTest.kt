package dev.seamshare.overlay

import dev.seamshare.core.PairDecision
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairPromptRulesTest {
    private fun trusted(id: String, name: String) = Peer(id, name, PeerStatus.TRUSTED, ByteArray(32))
    private fun blocked(id: String, name: String) = Peer(id, name, PeerStatus.BLOCKED, null)

    // --- the question ---

    @Test
    fun theQuestionNamesTheRequesterSafely() {
        assertEquals("Allow Pixel to share with this phone?", promptQuestion(PeerInfo("p", "Pixel")))
        assertEquals("Allow Unknown device to share with this phone?", promptQuestion(PeerInfo("p", "")))
        assertEquals("Allow a�b to share with this phone?", promptQuestion(PeerInfo("p", "a‮b")))
    }

    // --- impersonation hints ---

    @Test
    fun aNewPhoneWithANewNameGetsNoHint() {
        assertTrue(promptHints(PeerInfo("new", "Pixel"), listOf(trusted("t", "Galaxy"))).isEmpty())
    }

    @Test
    fun anAlreadyTrustedIdIsFlagged() {
        assertEquals(
            listOf(ALREADY_TRUSTED_HINT),
            promptHints(PeerInfo("t", "Galaxy"), listOf(trusted("t", "Galaxy"))),
        )
        assertEquals(
            "This phone is already trusted. Only allow if you just reinstalled SeamShare on it.",
            ALREADY_TRUSTED_HINT,
        )
    }

    @Test
    fun anotherTrustedPhoneWithTheSameShownNameIsFlagged() {
        assertEquals(
            listOf(SAME_NAME_HINT),
            promptHints(PeerInfo("new", "Galaxy"), listOf(trusted("t", "Galaxy"))),
        )
        assertEquals("Another trusted phone has this name.", SAME_NAME_HINT)
        // Names are compared as shown: an invisible override character does not make them differ.
        assertEquals(
            listOf(SAME_NAME_HINT),
            promptHints(PeerInfo("new", "Gal‮axy"), listOf(trusted("t", "Gal‭axy"))),
        )
    }

    @Test
    fun bothHintsCanApplyAtOnce() {
        val known = listOf(trusted("t", "Galaxy"), trusted("u", "Galaxy"))
        assertEquals(listOf(ALREADY_TRUSTED_HINT, SAME_NAME_HINT), promptHints(PeerInfo("t", "Galaxy"), known))
    }

    @Test
    fun theSameIdsOwnNameDoesNotCountAsAnotherPhone() {
        assertEquals(listOf(ALREADY_TRUSTED_HINT), promptHints(PeerInfo("t", "Galaxy"), listOf(trusted("t", "Galaxy"))))
    }

    @Test
    fun blockedPhonesNeverRaiseHints() {
        assertTrue(promptHints(PeerInfo("b", "Galaxy"), listOf(blocked("b", "Galaxy"), blocked("c", "Galaxy"))).isEmpty())
    }

    // --- notification action tokens ---

    @Test
    fun onlyTheExactTokenOfTheOpenRequestMatches() {
        assertTrue(tokenMatches("3f9a0c", "3f9a0c"))
        assertFalse(tokenMatches("3f9a0c", "3f9a0d"))
        assertFalse(tokenMatches("3f9a0c", "3f9a0"))
        assertFalse(tokenMatches("3f9a0c", ""))
        assertFalse(tokenMatches("3f9a0c", null))
        assertFalse(tokenMatches(null, "3f9a0c")) // no request open: a stale action
        assertFalse(tokenMatches(null, null))
    }

    @Test
    fun tokensAreLongRandomAndDistinct() {
        val tokens = List(50) { newPromptToken() }
        assertEquals(50, tokens.toSet().size)
        tokens.forEach { assertTrue(it.length >= 32) }
    }

    // --- the form a request takes ---

    @Test
    fun anUnlockedPhoneWithOverlaysGetsTheCardOnEveryVersion() {
        for (sdk in listOf(29, 30, 31, 37)) assertEquals(PromptForm.CARD, promptForm(away = false, canOverlay = true, sdk = sdk))
    }

    @Test
    fun anUnlockedPhoneWithoutOverlaysGetsTheFullNotification() {
        for (sdk in listOf(29, 30, 31, 37)) assertEquals(PromptForm.NOTIFICATION, promptForm(away = false, canOverlay = false, sdk = sdk))
    }

    @Test
    fun aLockedAndroid10Or11PhoneCanOnlyBlockFromTheNotification() {
        for (sdk in listOf(29, 30)) {
            assertEquals(PromptForm.NOTIFICATION_BLOCK_ONLY, promptForm(away = true, canOverlay = true, sdk = sdk))
            assertEquals(PromptForm.NOTIFICATION_BLOCK_ONLY, promptForm(away = true, canOverlay = false, sdk = sdk))
        }
    }

    @Test
    fun aLockedAndroid12PhoneKeepsAllAnswersBehindAnUnlock() {
        for (sdk in listOf(31, 33, 37)) assertEquals(PromptForm.NOTIFICATION, promptForm(away = true, canOverlay = true, sdk = sdk))
    }

    // --- the notification's text ---

    @Test
    fun withoutHintsTheQuestionIsTheTitle() {
        assertEquals(PromptNotice("Allow Pixel to share with this phone?", null, null), promptNotice(PeerInfo("p", "Pixel"), emptyList(), blockOnly = false))
    }

    @Test
    fun aHintComesFirstThenTheQuestion() {
        val n = promptNotice(PeerInfo("p", "Pixel"), listOf(ALREADY_TRUSTED_HINT, SAME_NAME_HINT), blockOnly = false)
        assertEquals("Already trusted — only allow after a reinstall", n.title)
        assertEquals("Another trusted phone has this name", n.text)
        assertEquals("Another trusted phone has this name\nAllow Pixel to share with this phone?", n.bigText)
    }

    @Test
    fun blockOnlySaysUnlockToAnswer() {
        val n = promptNotice(PeerInfo("p", "Pixel"), emptyList(), blockOnly = true)
        assertEquals("Allow Pixel to share with this phone?", n.title)
        assertEquals("Unlock to answer", n.text)
        assertEquals("Unlock to answer", n.bigText)
    }

    @Test
    fun blockOnlyWithAHintSaysUnlockToAnswerWhenCollapsedToo() {
        val n = promptNotice(PeerInfo("p", "Pixel"), listOf(ALREADY_TRUSTED_HINT), blockOnly = true)
        assertEquals("Already trusted — only allow after a reinstall", n.title)
        assertEquals("Allow Pixel to share with this phone? · Unlock to answer", n.text)
        assertEquals("Allow Pixel to share with this phone?\nUnlock to answer", n.bigText)
    }

    // --- the throttle ---

    private var now = 1_000_000L
    private val throttle = PromptThrottle { now }

    @Test
    fun the20sGapRunsFromTheEndOfAnUnansweredPrompt() {
        assertTrue(throttle.mayStart())
        now += 50_000 // a long prompt
        throttle.ended(answered = false)
        now += 19_999
        assertFalse(throttle.mayStart())
        now += 1
        assertTrue(throttle.mayStart())
    }

    @Test
    fun afterAnAnsweredPromptTheNextMayShowAtOnce() {
        throttle.ended(answered = false)
        now += 5_000
        throttle.ended(answered = true) // an answer also lifts the gap of an earlier unanswered one
        assertTrue(throttle.mayStart())
    }

    @Test
    fun anAnswerDoesNotLiftASilence() {
        repeat(3) {
            throttle.ended(answered = false)
            now += 20_000
        }
        assertFalse(throttle.mayStart())
        throttle.ended(answered = true) // a prompt cannot open meanwhile; even so, the silence stays
        assertFalse(throttle.mayStart())
    }

    @Test
    fun threeUnansweredPromptsWithin5MinutesSilenceThePrompterFor5Minutes() {
        repeat(3) {
            assertTrue(throttle.mayStart())
            now += 60_000
            throttle.ended(answered = false)
            now += 20_000
        }
        assertFalse(throttle.mayStart())
        now += PromptThrottle.QUIET_MS - 20_000 - 1
        assertFalse(throttle.mayStart())
        now += 1
        assertTrue(throttle.mayStart())
    }

    @Test
    fun anAnswerBreaksTheStreak() {
        throttle.ended(answered = false)
        now += 30_000
        throttle.ended(answered = false)
        now += 30_000
        throttle.ended(answered = true)
        now += 30_000
        throttle.ended(answered = false)
        now += 20_000
        assertTrue(throttle.mayStart())
    }

    @Test
    fun unansweredPromptsSpreadOverMoreThan5MinutesDoNotSilence() {
        throttle.ended(answered = false)
        now += 200_000
        throttle.ended(answered = false)
        now += 100_001
        throttle.ended(answered = false)
        now += 20_000
        assertTrue(throttle.mayStart())
    }

    @Test
    fun anActionNamesADecisionOrNoAnswer() {
        assertEquals(PairDecision.ONCE, decisionOf("ONCE"))
        assertEquals(PairDecision.ALWAYS, decisionOf("ALWAYS"))
        assertEquals(PairDecision.BLOCK, decisionOf("BLOCK"))
        assertNull(decisionOf("DISMISS"))
        assertNull(decisionOf("always"))
        assertNull(decisionOf(null))
    }
}
