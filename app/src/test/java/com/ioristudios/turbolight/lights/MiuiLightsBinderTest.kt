package com.ioristudios.turbolight.lights

import org.junit.Assert.assertEquals
import org.junit.Test

class MiuiLightsBinderTest {

    @Test
    fun `scaleColorBrightness preserves full color at 1_0`() {
        val color = 0xFF804020.toInt()
        assertEquals(color, MiuiLightsBinder.scaleColorBrightness(color, 1.0f))
    }

    @Test
    fun `scaleColorBrightness scales RGB channels at 0_5 and preserves alpha`() {
        val red = 0xFFFF0000.toInt()
        val scaled = MiuiLightsBinder.scaleColorBrightness(red, 0.5f)
        // effective = 0.35 + 0.65 * 0.5 = 0.675; 255 * 0.675 = 172.125 -> 172 (0xAC)
        assertEquals(0xFFAC0000.toInt(), scaled)
    }

    @Test
    fun `scaleColorBrightness clamps below minimum brightness`() {
        val white = 0xFFFFFFFF.toInt()
        val atZero = MiuiLightsBinder.scaleColorBrightness(white, 0.0f)
        val atMin = MiuiLightsBinder.scaleColorBrightness(white, 0.05f)
        assertEquals(atMin, atZero)
    }
}
