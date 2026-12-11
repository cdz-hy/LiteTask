package com.litetask.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooeyFabMotionSupportTest {

    @Test
    fun returnsNullWhenCollapsedOrFullyNested() {
        // Sub-button completely inside main button (distance <= |r2 - r1|)
        val nested = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 200f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 24f
        )
        assertNull(nested)

        val tinyOffset = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 197f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 24f
        )
        assertNull(tinyOffset)
    }

    @Test
    fun returnsNullWhenExpandedAndSeparatedBeyondThreshold() {
        // Rest spacing: top radius 28, bottom radius 32, center distance 84 -> gap 24 >= maxSurfaceGap 22
        val separated = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 116f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 22f
        )
        assertNull(separated)
    }

    @Test
    fun producesSymmetricFiniteBridgeThatPinchesSmoothlyWithDistance() {
        val close = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 148f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 22f
        )
        val medium = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 132f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 22f
        )
        val almostDetached = GooeyFabMotionSupport.computeVerticalBridge(
            centerX = 100f,
            topCenterY = 121f,
            topRadius = 28f,
            bottomCenterY = 200f,
            bottomRadius = 32f,
            maxSurfaceGap = 22f
        )

        assertNotNull(close)
        assertNotNull(medium)
        assertNotNull(almostDetached)

        val c = close!!
        val m = medium!!
        val a = almostDetached!!

        // Symmetry around centerX
        assertEquals(200f, c.topLeft.x + c.topRight.x, 0.01f)
        assertEquals(200f, c.bottomLeft.x + c.bottomRight.x, 0.01f)
        assertEquals(c.topLeft.y, c.topRight.y, 0.01f)
        assertEquals(c.bottomLeft.y, c.bottomRight.y, 0.01f)

        // Anchors strictly bounded within circle horizontal diameter (no halo protruding past button edges!)
        assertTrue(c.topLeft.x >= 100f - 28f - 0.01f)
        assertTrue(c.topRight.x <= 100f + 28f + 0.01f)
        assertTrue(c.bottomLeft.x >= 100f - 32f - 0.01f)
        assertTrue(c.bottomRight.x <= 100f + 32f + 0.01f)

        // Strength smoothly decays monotonically to 0 as separation grows
        assertTrue(c.neckStrength > m.neckStrength)
        assertTrue(m.neckStrength > a.neckStrength)
        assertTrue(a.neckStrength > 0f && a.neckStrength < 1f)

        // All coordinates must be finite
        val allPoints = listOf(
            c.topLeft, c.topRight, c.bottomLeft, c.bottomRight,
            c.controlTopLeft, c.controlTopRight, c.controlBottomLeft, c.controlBottomRight
        )
        assertTrue(allPoints.all { it.x.isFinite() && it.y.isFinite() })
    }

    @Test
    fun safelyHandlesZeroRadiiAndLayoutHelpers() {
        assertNull(
            GooeyFabMotionSupport.computeVerticalBridge(
                centerX = 50f,
                topCenterY = 100f,
                topRadius = 0f,
                bottomCenterY = 150f,
                bottomRadius = 32f,
                maxSurfaceGap = 20f
            )
        )
        assertEquals(76f, GooeyFabMotionSupport.computeItemTargetOffsetDp(0), 0.001f)
        assertEquals(144f, GooeyFabMotionSupport.computeItemTargetOffsetDp(1), 0.001f)
        assertEquals(212f, GooeyFabMotionSupport.computeItemTargetOffsetDp(2), 0.001f)
        assertFalse(GooeyFabMotionSupport.isInteractiveVisible(scale = 0.0f, alpha = 0.0f))
        assertFalse(GooeyFabMotionSupport.isInteractiveVisible(scale = 0.5f, alpha = 0.01f))
        assertTrue(GooeyFabMotionSupport.isInteractiveVisible(scale = 0.9f, alpha = 0.8f))
    }
}
