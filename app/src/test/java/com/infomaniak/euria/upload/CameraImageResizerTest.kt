package com.infomaniak.euria.upload

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraImageResizerTest {

    @Test
    fun `caps the longest side and preserves ratio after orientation`() {
        assertEquals(2500 to 1875, cameraTargetDimensions(4000, 3000, 2500, swapDimensions = false))
        assertEquals(1875 to 2500, cameraTargetDimensions(4000, 3000, 2500, swapDimensions = true))
    }

    @Test
    fun `keeps smaller images unchanged`() {
        assertEquals(1200 to 800, cameraTargetDimensions(1200, 800, 2500, swapDimensions = false))
    }

    @Test
    fun `subsamples large images before scaling`() {
        assertEquals(1, cameraSampleSize(3000, 2000, 2500))
        assertEquals(2, cameraSampleSize(4000, 3000, 2500))
        assertEquals(4, cameraSampleSize(8000, 6000, 2500))
        assertEquals(8, cameraSampleSize(16000, 12000, 2500))
    }
}
