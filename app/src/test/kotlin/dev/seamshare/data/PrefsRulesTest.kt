package dev.seamshare.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PrefsRulesTest {
    @Test
    fun aSettingsReadThatFailsIsTriedAgainWithBackOff() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (0L..6L).map(::prefsRetryDelayMs))
        assertEquals(30_000L, prefsRetryDelayMs(1_000))
    }
}
