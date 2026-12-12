package com.leafdrop.ai.camera

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class SpiritLevelMathTest {
    @Test
    fun uprightPortraitIsLevel() {
        val level = computeSpiritLevel(0f, 9.81f, 0f, Surface.ROTATION_0)
        assertEquals(0.0, level.rollDeg, 0.001)
        assertEquals(0.0, level.pitchDeg, 0.001)
        assertEquals(0.0, level.tiltFromHorizontalDeg, 0.001)
        assertTrue(level.isLevel)
        assertTrue(level.sensorAvailable)
    }

    @Test
    fun positiveAndNegativeThreeDegreesAreOutsideTolerance() {
        for (expected in listOf(3.0, -3.0)) {
            val tilt = Math.toRadians(expected)
            val level = computeSpiritLevel(
                (9.81 * sin(tilt)).toFloat(), (9.81 * cos(tilt)).toFloat(), 0f, Surface.ROTATION_0,
            )
            assertEquals(expected, level.rollDeg, 0.001)
            assertFalse(level.isLevel)
        }
    }

    @Test
    fun rollIsInvariantUnderAllDisplayRotations() {
        val tilt = Math.toRadians(3.0)
        val x = (9.81 * sin(tilt)).toFloat()
        val y = (9.81 * cos(tilt)).toFloat()
        val rotations = listOf(
            Triple(Surface.ROTATION_0, x, y),
            Triple(Surface.ROTATION_90, -y, x),
            Triple(Surface.ROTATION_180, -x, -y),
            Triple(Surface.ROTATION_270, y, -x),
        )
        rotations.forEach { (rotation, gx, gy) ->
            val level = computeSpiritLevel(gx, gy, 0f, rotation)
            assertEquals(3.0, level.rollDeg, 0.001)
            assertEquals(0.0, level.pitchDeg, 0.001)
        }
    }

    @Test
    fun leaningTheCameraReportsPitchAndUnsignedOpticalTilt() {
        for (expected in listOf(3.0, -3.0)) {
            val tilt = Math.toRadians(expected)
            val level = computeSpiritLevel(0f, cos(tilt).toFloat(), sin(tilt).toFloat(), Surface.ROTATION_0)
            assertEquals(0.0, level.rollDeg, 0.001)
            assertEquals(expected, level.pitchDeg, 0.001)
            assertEquals(3.0, level.tiltFromHorizontalDeg, 0.001)
            assertTrue(level.isLevel)
        }
    }

    @Test
    fun degenerateGravityVectorReportsSensorUnavailable() {
        assertFalse(computeSpiritLevel(0f, 0f, 0f, Surface.ROTATION_0).sensorAvailable)
        assertFalse(computeSpiritLevel(Float.NaN, 9.81f, 0f, Surface.ROTATION_0).sensorAvailable)
    }
}
