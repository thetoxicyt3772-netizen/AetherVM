package com.aethervm.app.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VmInputMapperTest {

    @Test
    fun mapsCenterOfLetterboxedViewportToGuestCenter() {
        val pt = VmInputMapper.mapViewToGuest(
            viewX = 540f,
            viewY = 1200f,
            viewW = 1080f,
            viewH = 2400f,
            guestW = 1280,
            guestH = 720
        )
        assertNotNull(pt)
        assertEquals(639, pt!!.first)
        assertEquals(359, pt.second)
    }

    @Test
    fun returnsNullOnZeroSizedSurface() {
        assertNull(VmInputMapper.mapViewToGuest(0f, 0f, 0f, 100f, 1280, 720))
        assertNull(VmInputMapper.mapViewToGuest(0f, 0f, 100f, 100f, 0, 720))
    }

    @Test
    fun mapsFunctionAndModifierKeysToX11Keysyms() {
        assertEquals(VmInputMapper.KEY_ESCAPE, VmInputMapper.mapAndroidKeyToKeysym(111, 0))
        assertEquals(VmInputMapper.KEY_CONTROL_L, VmInputMapper.mapAndroidKeyToKeysym(113, 0))
        assertEquals(VmInputMapper.KEY_SUPER_L, VmInputMapper.mapAndroidKeyToKeysym(117, 0))
        assertEquals(VmInputMapper.KEY_F1, VmInputMapper.mapAndroidKeyToKeysym(131, 0))
        assertEquals(VmInputMapper.KEY_F1 + 11, VmInputMapper.mapAndroidKeyToKeysym(142, 0))
        assertEquals('a'.code, VmInputMapper.mapAndroidKeyToKeysym(29, 'a'.code))
    }

    @Test
    fun clampsTrackpadDeltasToGuestBounds() {
        val clamped = VmInputMapper.applyTrackpadDelta(
            currentX = 1270,
            currentY = 5,
            dx = 50f,
            dy = -50f,
            sensitivity = 1.5f,
            guestW = 1280,
            guestH = 720
        )
        assertEquals(1279, clamped.first)
        assertEquals(0, clamped.second)
    }
}
