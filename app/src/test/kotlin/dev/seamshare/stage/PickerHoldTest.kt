package dev.seamshare.stage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the `+ Files` picker may keep the orb hidden. */
class PickerHoldTest {
    @Test
    fun aPickerInFrontWithTheScreenOnHoldsTheOrbForUpTo2Minutes() {
        assertTrue(pickerHoldsOrb(pickerOpen = true, taskInForeground = true, screenOn = true, heldForMs = 0))
        assertTrue(pickerHoldsOrb(pickerOpen = true, taskInForeground = true, screenOn = true, heldForMs = PICKER_HOLD_MAX_MS - 1))
        assertFalse(pickerHoldsOrb(pickerOpen = true, taskInForeground = true, screenOn = true, heldForMs = PICKER_HOLD_MAX_MS))
    }

    @Test
    fun homeOrRecentsReleasesTheOrb() {
        assertFalse(pickerHoldsOrb(pickerOpen = true, taskInForeground = false, screenOn = true, heldForMs = 1_000))
    }

    @Test
    fun theScreenTurningOffReleasesTheOrb() {
        assertFalse(pickerHoldsOrb(pickerOpen = true, taskInForeground = true, screenOn = false, heldForMs = 1_000))
    }

    @Test
    fun aClosedPickerHoldsNothing() {
        assertFalse(pickerHoldsOrb(pickerOpen = false, taskInForeground = true, screenOn = true, heldForMs = 0))
    }
}
