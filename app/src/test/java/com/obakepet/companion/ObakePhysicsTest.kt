package com.obakepet.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObakePhysicsTest {

    @Test
    fun damp_isFrameRateIndependent() {
        var fast = 0f
        repeat(3) {
            fast = ObakePhysics.damp(fast, 100f, lambda = 8f, dt = 0.016f)
        }
        val slow = ObakePhysics.damp(0f, 100f, lambda = 8f, dt = 0.048f)
        assertEquals(slow, fast, 0.01f)
    }

    @Test
    fun decay_isFrameRateIndependent() {
        var fast = 100f
        repeat(3) {
            fast = ObakePhysics.decay(fast, lambda = 9.4f, dt = 0.016f)
        }
        val slow = ObakePhysics.decay(100f, lambda = 9.4f, dt = 0.048f)
        assertEquals(slow, fast, 0.01f)
    }

    @Test
    fun radialHit_acceptsBodyArmsWispTailAndRejectsCorners() {
        val size = 200
        // Center body
        assertTrue(ObakePhysics.isRadialHit(100f, 100f, size))
        // Crown wisp top & curled tail bottom
        assertTrue(ObakePhysics.isRadialHit(100f, 8f, size))
        assertTrue(ObakePhysics.isRadialHit(100f, 192f, size))
        // Outstretched stubby arms
        assertTrue(ObakePhysics.isRadialHit(14f, 100f, size))
        assertTrue(ObakePhysics.isRadialHit(186f, 100f, size))
        // Transparent outer corners pass through
        assertFalse(ObakePhysics.isRadialHit(5f, 5f, size))
        assertFalse(ObakePhysics.isRadialHit(195f, 5f, size))
        assertFalse(ObakePhysics.isRadialHit(5f, 195f, size))
        assertFalse(ObakePhysics.isRadialHit(195f, 195f, size))
    }

    @Test
    fun computeEffectiveFloorY_respectsKeyboardSafeGuard() {
        val floorNoIme = ObakePhysics.computeEffectiveFloorY(
            screenHeight = 2400,
            sizePx = 200,
            density = 3f,
            keyboardSafeGuard = true,
            imeHeightPx = 0
        )
        val floorWithIme = ObakePhysics.computeEffectiveFloorY(
            screenHeight = 2400,
            sizePx = 200,
            density = 3f,
            keyboardSafeGuard = true,
            imeHeightPx = 900
        )
        assertTrue(floorWithIme < floorNoIme)
        assertEquals(2400f - 900f - 200f - 36f, floorWithIme, 0.5f)
    }

    @Test
    fun soundEngine_synthesizesAllCuesWithExpectedLengthAndNoClipping() {
        ObakeSoundEngine.Cue.values().forEach { cue ->
            val pcm = ObakeSoundEngine.synthesizePcm(cue)
            assertTrue("Buffer for $cue should be non-empty", pcm.isNotEmpty())
            assertEquals((22050 * cue.durationSec).toInt(), pcm.size)
            assertTrue(pcm.all { it in -32767..32767 })
        }
    }
}
