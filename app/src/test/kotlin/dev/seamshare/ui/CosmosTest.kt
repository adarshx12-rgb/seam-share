package dev.seamshare.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CosmosTest {
    @Test
    fun theSameSeedGivesTheSameSky() {
        val a = seedParticles(72, Holo.COSMOS_SEED)
        assertEquals(72 * PARTICLE_STRIDE, a.size)
        assertArrayEquals(a, seedParticles(72, Holo.COSMOS_SEED), 0f)
        assertTrue(a.all { it >= 0f && it < 1f })
    }

    @Test
    fun theDistanceDependsOnTheTimeNotTheFrameRate() {
        val at60 = seedParticles(40, 7)
        val at120 = at60.copyOf()
        val at30 = at60.copyOf()
        repeat(60) { stepParticles(at60, 1000f / 60, moving = true) }
        repeat(120) { stepParticles(at120, 1000f / 120, moving = true) }
        repeat(30) { stepParticles(at30, 1000f / 30, moving = true) }
        assertArrayEquals(at60, at120, 1e-4f)
        assertArrayEquals(at60, at30, 1e-4f)
        assertNotEquals(seedParticles(40, 7).toList(), at60.toList())
    }

    @Test
    fun aParticleLeavingTheTopComesBackAtTheBottom() {
        val p = floatArrayOf(0.5f, 0.0001f, 1f) // nearest: fastest
        stepParticles(p, 100f, moving = true)
        assertTrue("y=${p[1]}", p[1] > 0.99f && p[1] < 1f)
        val left = floatArrayOf(0.00001f, 0.5f, 1f)
        stepParticles(left, 100f, moving = true)
        assertTrue("x=${left[0]}", left[0] > 0.99f && left[0] < 1f)
        assertEquals(0f, wrap(1f), 0f)
        assertEquals(0.25f, wrap(-0.75f), 1e-6f)
    }

    @Test
    fun withAnimationsOffNothingMoves() {
        val p = seedParticles(10, 3)
        val before = p.copyOf()
        stepParticles(p, 1_000f, moving = false)
        assertArrayEquals(before, p, 0f)
    }

    @Test
    fun aLongPauseIsOneShortStepNotAJump() {
        val paused = seedParticles(10, 3)
        val short = paused.copyOf()
        stepParticles(paused, 60_000f, moving = true) // the screen was off for a minute
        stepParticles(short, MAX_STEP_MS, moving = true)
        assertArrayEquals(short, paused, 0f)
        val still = seedParticles(10, 3)
        stepParticles(still, -5f, moving = true) // a clock going back moves nothing
        assertArrayEquals(seedParticles(10, 3), still, 0f)
    }
}
