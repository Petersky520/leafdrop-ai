package com.leafdrop.ai.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.tan
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactAngleEngineTest {
    @Test
    fun measuresStaticAnglesAndCorrectsSlopingBaselines() {
        listOf(35.0 to 3.0, 90.0 to 0.0, 135.0 to -3.0).forEach { (angle, tilt) ->
            val image = ContactAngleEngine.generateSyntheticDropletTarget(angle, tilt)
            val result = ContactAngleEngine.measureContactAngle(image)
            assertEquals(angle, result.thetaAvg, 0.5)
            assertEquals(tilt, result.baselineTiltDeg, 0.08)
            assertEquals(tilt, result.orientationCorrectionDeg, 0.08)
            assertEquals(BaselineConfidence.HIGH, result.baselineConfidence)
            assertEquals(CapturePerspectiveMode.SIDE_VIEW, result.perspectiveMode)
            assertEquals(0.0, result.estimatedPitchDeg, 0.0)
            assertNull(result.apparentThetaAvg)
            assertEquals(result.thetaEllipseAvg, result.thetaAvg, 1e-12)
            assertEquals(result.baselineYPx, result.leftContactPx.y, 1e-12)
            assertEquals(result.baseWidthPx, result.rightContactPx.x - result.leftContactPx.x, 1e-12)
            assertEquals(result.dropHeightPx / result.baseWidthPx, result.aspectRatio, 1e-12)
            assertEquals(1.0, hypot(result.leftTangent.x, result.leftTangent.y), 1e-12)
            assertEquals(1.0, hypot(result.rightTangent.x, result.rightTangent.y), 1e-12)
            assertTrue(result.contourPoints.size >= 10)
            assertTrue(result.spreadingFactor > 0)
        }
    }

    @Test
    fun selectsEachFitMethodAndPreservesImageDimensions() {
        val image = ContactAngleEngine.generateSyntheticDropletTarget(78.0, 2.0, width = 480, height = 360)
        for (method in FitMethod.entries) {
            val result = ContactAngleEngine.measureContactAngle(image, method = method)
            val expected = when (method) {
                FitMethod.ELLIPSE -> result.thetaEllipseAvg
                FitMethod.CIRCLE -> result.thetaCircle
                FitMethod.HEIGHT_WIDTH -> result.thetaHeightWidth
                FitMethod.POLYNOMIAL -> result.thetaPolyAvg
            }
            assertEquals(method, result.method)
            assertEquals(expected, result.thetaAvg, 1e-12)
            assertEquals(78.0, result.thetaAvg, 3.0)
            assertEquals(image.width, result.rotatedImage.width)
            assertEquals(image.height, result.rotatedImage.height)
            assertArrayEquals(image.pixels, result.originalImage.pixels)
        }
    }

    @Test
    fun handlesBrightPolarityRoiAndManualBaselineInOriginalCoordinates() {
        val tilt = -3.0
        val image = ContactAngleEngine.generateSyntheticDropletTarget(75.0, tilt)
        val inverted = image.copy(pixels = image.pixels.map { it xor 0x00FFFFFF }.toIntArray())
        val roi = RoiRect(36, 28, 568, 425)
        val slope = tan(tilt * PI / 180)
        val y = 0.71 * (image.height - 1)
        val centerX = (image.width - 1) / 2.0
        val manual = ManualBaseline(
            Point2D(65.0, y + (65 - centerX) * slope),
            Point2D(570.0, y + (570 - centerX) * slope),
        )
        val result = ContactAngleEngine.measureContactAngle(
            inverted, roi = roi, polarity = DropletPolarity.BRIGHT_DROP, manualBaseline = manual,
        )
        assertEquals(75.0, result.thetaAvg, 0.6)
        assertEquals(tilt, result.baselineTiltDeg, 1e-10)
        assertEquals((manual.p1.y + manual.p2.y) / 2 - roi.y, result.baselineYPx, 1e-10)
        assertEquals(roi.width, result.rotatedImage.width)
        assertEquals(roi.height, result.rotatedImage.height)
        assertEquals(DropletPolarity.BRIGHT_DROP, result.polarity)
        val corrected = ContactAngleEngine.measureContactAngle(
            image.toGray(), roi = roi, manualBaseline = manual,
            baselineYOffsetPx = -0.4, baselineTiltOffsetDeg = 0.1,
        )
        assertEquals(result.baselineYPx - 0.4, corrected.baselineYPx, 1e-10)
        assertEquals(-2.9, corrected.baselineTiltDeg, 1e-10)
    }

    @Test
    fun calibratesFifteenAngleAndTiltCombinations() {
        val result = ContactAngleEngine.runBenchmarkCalibration()
        println("15组靶标 maeDeg=${result.maeDeg}, rmseDeg=${result.rmseDeg}, maxErrorDeg=${result.maxErrorDeg}")
        assertEquals(15, result.records.size)
        assertEquals(5, result.records.map { it.trueAngleDeg }.toSet().size)
        assertEquals(setOf(-3.0, 0.0, 3.0), result.records.map { it.tiltDeg }.toSet())
        assertTrue(result.maeDeg < 1.0 && result.maxErrorDeg < 2.0)
        assertTrue(result.passed)
        assertTrue("15 组靶标 MAE 为 ${result.maeDeg}°", result.maeDeg < 0.15)
        assertTrue("15 组靶标最大误差为 ${result.maxErrorDeg}°", result.maxErrorDeg < 0.5)
    }

    @Test
    fun levelsDropletSilhouettesThroughAllQuadrants() {
        val angle = 76.0
        for (roll in listOf(-145.0, -90.0, -35.0, -25.0, 25.0, 35.0, 90.0, 145.0, 180.0)) {
            val target = ContactAngleEngine.generateSyntheticDropletTarget(angle, roll)
            val result = ContactAngleEngine.measureContactAngle(target)
            val orientationError = abs((result.orientationCorrectionDeg - roll + 540.0) % 360.0 - 180.0)
            val error = abs(result.thetaAvg - angle)
            println("360 rollDeg=$roll, correctionDeg=${result.orientationCorrectionDeg}, angleDeg=${result.thetaAvg}, errorDeg=$error")
            assertEquals("画面旋转 $roll°", CapturePerspectiveMode.SIDE_VIEW, result.perspectiveMode)
            assertTrue("画面旋转 $roll°，测角误差 $error°", error <= 1.5)
            assertTrue("画面旋转 $roll°，纠偏误差 $orientationError°", orientationError <= 0.75)
        }
    }

    @Test
    fun measuresUltraWideDropletWithSlopingBaseline() {
        val angle = 35.0
        val tilt = 19.0 // Selects the all-direction baseline path.
        val target = ContactAngleEngine.generateSyntheticDropletTarget(
            angle, tilt, width = 2400, height = 900, noiseStd = 0.0, blurSigma = 0.0,
        )
        val result = ContactAngleEngine.measureContactAngle(target, allowTopDownFallback = false)

        assertTrue("液滴接触线宽度为 ${result.baseWidthPx} px", result.baseWidthPx >= 1350.0)
        assertEquals(angle, result.thetaAvg, 0.5)
        assertEquals(tilt, result.orientationCorrectionDeg, 0.1)
    }

    @Test
    fun refinesBaselineWingsAroundOffCenterDrops() {
        val angle = 76.0
        for (center in listOf(0.26, 0.74)) {
            val target = ContactAngleEngine.generateSyntheticDropletTarget(angle, centerXFraction = center)
            val result = ContactAngleEngine.measureContactAngle(target)
            val error = abs(result.thetaAvg - angle)
            val measuredCenter = (result.leftContactPx.x + result.rightContactPx.x) / 2 / (result.rotatedImage.width - 1)
            println("off-center xFraction=$center, measuredXFraction=$measuredCenter, angleDeg=${result.thetaAvg}, errorDeg=$error")
            assertEquals(CapturePerspectiveMode.SIDE_VIEW, result.perspectiveMode)
            assertTrue("液滴中心位于 ${center}W 时的误差为 $error°", error <= 1.5)
            assertEquals(center, measuredCenter, 0.02)
            assertTrue(abs(result.orientationCorrectionDeg) < 0.75)
        }
    }

    @Test
    fun ignoresDetachedNeedleTopBorderAndLeafEdgeBristles() {
        val angle = 76.0
        val target = ContactAngleEngine.generateSyntheticDropletTarget(angle)
        val pixels = target.pixels.copyOf()
        val needleX = target.width / 2
        for (y in 52 until 154) for (x in (needleX - 6)..(needleX + 6)) {
            pixels[y * target.width + x] = 0xFF1A1A1A.toInt()
        }
        val baselineRow = (0.71 * (target.height - 1)).roundToInt()
        val random = Random(710)
        for (x in 0 until target.width) {
            val height = random.nextInt(4)
            for (y in (baselineRow - height) until baselineRow) {
                pixels[y * target.width + x] = 0xFF252525.toInt()
            }
        }

        val framed = pixels.copyOf().apply { fill(0xFF000000.toInt(), toIndex = target.width * 6) }
        val result = ContactAngleEngine.measureContactAngle(target.copy(pixels = framed))
        val error = abs(result.thetaAvg - angle)
        println("interference angleDeg=${result.thetaAvg}, errorDeg=$error, confidence=${result.baselineConfidence}")
        assertEquals(CapturePerspectiveMode.SIDE_VIEW, result.perspectiveMode)
        assertTrue("同时存在针头、黑边和毛刺时的误差为 $error°", error <= 2.0)
        assertTrue(abs(result.orientationCorrectionDeg) < 0.75)

        for (roll in listOf(-90.0, 90.0)) {
            val rotatedWidth = target.height
            val rotatedPixels = IntArray(pixels.size) { index ->
                val x = index % rotatedWidth
                val y = index / rotatedWidth
                val sourceX = if (roll > 0) y else target.width - 1 - y
                val sourceY = if (roll > 0) target.height - 1 - x else x
                pixels[sourceY * target.width + sourceX]
            }
            rotatedPixels.fill(0xFF000000.toInt(), toIndex = rotatedWidth * 6)
            val measured = ContactAngleEngine.measureContactAngle(RgbImage(rotatedWidth, target.width, rotatedPixels))
            val rotatedError = abs(measured.thetaAvg - angle)
            println("connected frame bar rollDeg=$roll, correctionDeg=${measured.orientationCorrectionDeg}, " +
                "angleDeg=${measured.thetaAvg}, errorDeg=$rotatedError")
            assertEquals(CapturePerspectiveMode.SIDE_VIEW, measured.perspectiveMode)
            assertEquals(roll, measured.orientationCorrectionDeg, 0.75)
            assertTrue("旋转 $roll° 后连通黑边时的误差为 $rotatedError°", rotatedError <= 2.0)
        }
    }

    @Test
    fun invertsTheProjectedSphereGeometryAcrossThePhysicalRange() {
        for (angle in listOf(2.1, 35.0, 70.0, 90.0, 105.0, 145.0, 177.9)) {
            for (pitch in listOf(4.0, 15.0, -25.0, 32.0)) {
                val apparent = Math.toDegrees(acos(cos(Math.toRadians(angle)) * cos(Math.toRadians(pitch))))
                val corrected = ContactAngleEngine.correctObliqueContactAngle(apparent, pitch)
                assertEquals("接触角 $angle°、俯角 $pitch°", angle, corrected, 1e-7)
            }
        }
    }

    @Test
    fun correctsProjectedSphericalCapsIncludingAnExposedContactFootprint() {
        val targets = listOf(Triple(70.0, 15.0, 0.0), Triple(105.0, 25.0, 25.0), Triple(40.0, 32.0, 0.0))
        for ((angle, pitch, roll) in targets) {
            val target = ContactAngleEngine.generateObliqueDropletTarget(angle, pitch, rollDeg = roll)
            val result = ContactAngleEngine.measureContactAngle(target, cameraPitchDeg = pitch)
            val apparent = checkNotNull(result.apparentThetaAvg)
            val error = abs(result.thetaAvg - angle)
            val apparentError = abs(apparent - angle)
            println("oblique trueDeg=$angle, pitchDeg=$pitch, rollDeg=$roll, apparentDeg=$apparent, " +
                "correctedDeg=${result.thetaAvg}, errorDeg=$error, apparentErrorDeg=$apparentError")
            assertEquals(CapturePerspectiveMode.OBLIQUE_CORRECTED, result.perspectiveMode)
            assertEquals(pitch, result.estimatedPitchDeg, 1e-9)
            assertEquals(angle, result.thetaLeft, 2.5)
            assertEquals(angle, result.thetaRight, 2.5)
            assertTrue("$pitch° 俯拍校正后误差为 $error°", error <= 2.5)
            assertTrue("$pitch° 俯拍校正应明显降低表观角误差", apparentError - error >= 0.25)
            assertTrue(result.warnings.any { "球冠透视校正" in it && "表观" in it && "→" in it })
        }
    }

    @Test
    fun infersPitchOnlyWhenBothContactShouldersSupportTheCorrection() {
        val reliable = ContactAngleEngine.generateObliqueDropletTarget(55.0, 25.0)
        val corrected = ContactAngleEngine.measureContactAngle(reliable)
        println("untagged trueDeg=55.0, pitchDeg=25.0, inferredPitchDeg=${corrected.estimatedPitchDeg}, " +
            "apparentDeg=${corrected.apparentThetaAvg}, correctedDeg=${corrected.thetaAvg}")
        assertEquals(CapturePerspectiveMode.OBLIQUE_CORRECTED, corrected.perspectiveMode)
        assertEquals(25.0, corrected.estimatedPitchDeg, 1.0)
        assertEquals(55.0, corrected.thetaAvg, 1.0)

        val ambiguous = ContactAngleEngine.generateObliqueDropletTarget(70.0, 15.0)
        val uncorrected = ContactAngleEngine.measureContactAngle(ambiguous)
        assertEquals(CapturePerspectiveMode.SIDE_VIEW, uncorrected.perspectiveMode)
        assertEquals(0.0, uncorrected.estimatedPitchDeg, 0.0)
        assertNull(uncorrected.apparentThetaAvg)
        assertEquals(uncorrected.thetaEllipseAvg, uncorrected.thetaAvg, 1e-12)
    }

    @Test
    fun forwardsPerspectiveOptionsThroughGrayAndSequenceMeasurement() {
        val pitch = 18.0
        val targets = listOf(85.0, 72.0).map { angle ->
            ContactAngleEngine.generateObliqueDropletTarget(angle, pitch)
        }
        val rgb = ContactAngleEngine.measureContactAngle(targets.first(), cameraPitchDeg = pitch)
        val gray = ContactAngleEngine.measureContactAngle(targets.first().toGray(), cameraPitchDeg = pitch)
        assertEquals(CapturePerspectiveMode.OBLIQUE_CORRECTED, gray.perspectiveMode)
        assertEquals(rgb.thetaAvg, gray.thetaAvg, 1e-9)
        val sequence = ContactAngleEngine.analyzeImageSequence(targets, cameraPitchDeg = pitch)
        assertEquals(rgb.thetaAvg, sequence.frames.first().thetaAvg, 1e-9)
        assertEquals(72.0, sequence.frames.last().thetaAvg, 2.5)

        val overhead = topDownSpot()
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(overhead.toGray(), allowTopDownFallback = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.analyzeImageSequence(listOf(overhead), allowTopDownFallback = false)
        }
    }

    @Test
    fun returnsOnlySpreadDimensionsForClosedOverheadSpots() {
        val radius = 48
        val target = topDownSpot(radius = radius)
        for (pitch in listOf(null, 48.0)) {
            val result = ContactAngleEngine.measureContactAngle(target, cameraPitchDeg = pitch)
            assertEquals(CapturePerspectiveMode.TOP_DOWN_FALLBACK, result.perspectiveMode)
            assertEquals(BaselineConfidence.LOW, result.baselineConfidence)
            assertEquals(0.0, result.thetaLeft, 0.0)
            assertEquals(0.0, result.thetaRight, 0.0)
            assertEquals(0.0, result.thetaAvg, 0.0)
            assertNull(result.apparentThetaAvg)
            if (pitch != null) assertEquals(pitch, result.estimatedPitchDeg, 1e-9)
            assertEquals(2.0 * radius, result.baseWidthPx, 3.0)
            assertEquals(2.0 * radius, result.dropHeightPx, 3.0)
            assertTrue(result.contourPoints.size >= 10)
            assertTrue(result.warnings.any { "仅提供液滴铺展尺寸参考" in it && "俯角 ≤ 25°" in it })
        }
        val sideTarget = ContactAngleEngine.generateSyntheticDropletTarget(76.0)
        val forcedFallback = ContactAngleEngine.measureContactAngle(sideTarget, cameraPitchDeg = 45.0)
        assertEquals(CapturePerspectiveMode.TOP_DOWN_FALLBACK, forcedFallback.perspectiveMode)
        assertEquals(0.0, forcedFallback.thetaAvg, 0.0)
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(sideTarget, cameraPitchDeg = 45.0, allowTopDownFallback = false)
        }
    }

    @Test
    fun preservesClippingRoiAndContrastGuardsWhenFallbackIsEnabled() {
        val clippedTargets = listOf(
            topDownSpot(centerX = 30), topDownSpot(centerX = 289),
            topDownSpot(centerY = 30), topDownSpot(centerY = 209),
        )
        for (target in clippedTargets) {
            for (pitch in listOf(null, 40.0)) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    ContactAngleEngine.measureContactAngle(target, cameraPitchDeg = pitch)
                }
                assertEquals("液滴轮廓触及图像或 ROI 边界，请保留完整液滴。", error.message)
            }
        }
        val target = topDownSpot()
        val clippedRoi = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(target, roi = RoiRect(0, 95, 320, 145), cameraPitchDeg = 40.0)
        }
        assertEquals("液滴轮廓触及图像或 ROI 边界，请保留完整液滴。", clippedRoi.message)
        val invalidRoi = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(target, roi = RoiRect(10, 0, 320, 240), cameraPitchDeg = 40.0)
        }
        assertTrue(invalidRoi.message.orEmpty().contains("ROI"))
        val lowContrast = topDownSpot(foreground = 124, background = 130)
        val contrast = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(lowContrast, cameraPitchDeg = 40.0)
        }
        assertTrue(contrast.message.orEmpty().startsWith("图像对比度不足"))

        val rotated = ContactAngleEngine.generateSyntheticDropletTarget(76.0, 35.0)
        for (roi in listOf(RoiRect(170, 0, 470, 480), RoiRect(0, 0, 640, 381))) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                ContactAngleEngine.measureContactAngle(rotated, roi = roi)
            }
            assertEquals("液滴轮廓触及图像或 ROI 边界，请保留完整液滴。", error.message)
        }
    }

    @Test
    fun generatesAndMeasuresTheAutoLevelDemo() {
        val demo = ContactAngleEngine.generateDemoDroplet("tilted_auto_level")
        assertEquals("斜拍自动扶正", demo.title)
        val result = ContactAngleEngine.measureContactAngle(checkNotNull(demo.image))
        assertEquals(76.0, result.thetaAvg, 1.5)
        assertEquals(35.0, result.orientationCorrectionDeg, 0.75)
    }

    @Test
    fun validatesOrientationAndPerspectiveMetadata() {
        val result = ContactAngleEngine.measureContactAngle(ContactAngleEngine.generateSyntheticDropletTarget(76.0))
        assertThrows(IllegalArgumentException::class.java) { result.copy(orientationCorrectionDeg = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { result.copy(estimatedPitchDeg = -90.01) }
        assertThrows(IllegalArgumentException::class.java) { result.copy(estimatedPitchDeg = 90.01) }
        assertThrows(IllegalArgumentException::class.java) { result.copy(baselineMethodNote = " ") }
        assertThrows(IllegalArgumentException::class.java) { result.copy(apparentThetaAvg = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { result.copy(apparentThetaAvg = -0.01) }
        assertThrows(IllegalArgumentException::class.java) { result.copy(apparentThetaAvg = 180.01) }
    }

    @Test
    fun fitsEightDynamicFramesAndReportsMeasuredOrExtrapolatedDelta() {
        val demo = ContactAngleEngine.generateDemoDroplet("dynamic_spreading")
        assertEquals(8, demo.frames.size)
        val measured = ContactAngleEngine.analyzeImageSequence(demo.frames.reversed(), demo.timestampsS.reversed())
        val expectedDelta = 65 * (1 - exp(-0.102 * 30))
        assertEquals(demo.timestampsS, measured.frames.map { it.tS })
        assertEquals(0.102, measured.kDecaySInv!!, 0.003)
        assertEquals(96.0, measured.theta0Deg, 0.35)
        assertEquals(31.0, measured.thetaInfDeg!!, 0.5)
        assertEquals(expectedDelta, measured.deltaTheta30s!!, 0.45)
        assertEquals("实测30s差值", measured.deltaTheta30sSource)
        val extrapolated = ContactAngleEngine.analyzeImageSequence(demo.frames.dropLast(1), demo.timestampsS.dropLast(1))
        assertEquals(0.102, extrapolated.kDecaySInv!!, 0.004)
        assertEquals(expectedDelta, extrapolated.deltaTheta30s!!, 0.65)
        assertEquals("指数衰减模型推算", extrapolated.deltaTheta30sSource)
    }

    @Test
    fun interpolatesObservedThirtySecondsAndHandlesShortOrFlatSequences() {
        val image = ContactAngleEngine.generateSyntheticDropletTarget(90.0, width = 320, height = 240)
        val low = ContactAngleEngine.generateSyntheticDropletTarget(50.0, width = 320, height = 240)
        val measured = ContactAngleEngine.analyzeImageSequence(listOf(image, low), listOf(-5.0, 35.0))
        val expected = (measured.frames.first().thetaAvg - measured.frames.last().thetaAvg) * 0.75
        assertEquals(expected, measured.deltaTheta30s!!, 1e-12)
        assertEquals("实测30s差值", measured.deltaTheta30sSource)
        assertNull(measured.kDecaySInv)
        val flat = ContactAngleEngine.analyzeImageSequence(List(3) { image }, intervalS = 2.0)
        assertEquals(listOf(0.0, 2.0, 4.0), flat.frames.map { it.tS })
        assertEquals(0.0, flat.kDecaySInv!!, 0.0)
        assertEquals(0.0, flat.deltaTheta30s!!, 0.0)
        val single = ContactAngleEngine.analyzeImageSequence(listOf(image))
        assertNull(single.thetaInfDeg)
        assertNull(single.deltaTheta30s)
    }

    @Test
    fun rejectsInvalidGeometryAndContrastWithSpecificMessages() {
        val image = ContactAngleEngine.generateSyntheticDropletTarget(90.0)
        val outOfBounds = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(image, roi = RoiRect(50, 40, 630, 430))
        }
        assertTrue(outOfBounds.message.orEmpty().contains("ROI"))
        val uniform = RgbImage(160, 120, IntArray(160 * 120) { 0xFF808080.toInt() })
        val contrast = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(uniform)
        }
        assertTrue(contrast.message.orEmpty().contains("对比度"))
        val touchesTop = assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.measureContactAngle(image, roi = RoiRect(0, 170, 640, 310))
        }
        assertTrue(touchesTop.message.orEmpty().contains("液滴轮廓触及"))
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.analyzeImageSequence(listOf(image, image), listOf(1.0, 1.0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.analyzeImageSequence(listOf(image, image), listOf(-0.0, 0.0))
        }
    }

    @Test
    fun classifiesEveryThresholdAndGeneratesDeterministicTargets() {
        val thresholds = mapOf(
            0.0 to "超亲水", 10.0 to "易润湿铺展", 60.0 to "中等润湿", 90.0 to "疏水易滚落",
            150.0 to "超疏水不润湿", 180.0 to "超疏水不润湿",
        )
        thresholds.forEach { (angle, expected) ->
            assertTrue(ContactAngleEngine.classifyWettingGrade(angle).startsWith(expected))
        }
        assertThrows(IllegalArgumentException::class.java) { ContactAngleEngine.classifyWettingGrade(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { ContactAngleEngine.generateSyntheticDropletTarget(10.0) }
        assertThrows(IllegalArgumentException::class.java) { ContactAngleEngine.generateSyntheticDropletTarget(170.0) }
        assertThrows(IllegalArgumentException::class.java) {
            ContactAngleEngine.generateSyntheticDropletTarget(90.0, tiltDeg = 180.1)
        }
        val first = ContactAngleEngine.generateSyntheticDropletTarget(108.0, 2.2, width = 320, height = 240)
        val second = ContactAngleEngine.generateSyntheticDropletTarget(108.0, 2.2, width = 320, height = 240)
        val third = ContactAngleEngine.generateSyntheticDropletTarget(108.0, 2.2, width = 320, height = 240, seed = 3)
        assertArrayEquals(first.pixels, second.pixels)
        assertFalse(first.pixels.contentEquals(third.pixels))
        val asymmetry = ContactAngleEngine.generateSyntheticDropletTarget(100.0, asymmetryDeg = 12.0)
        val result = ContactAngleEngine.measureContactAngle(asymmetry)
        assertTrue(result.thetaLeft > result.thetaRight)
        assertTrue(abs(result.thetaAvg - 100) < 2)
    }

    @Test
    fun calculatesPhysicalRegressionAndSampleStandardDeviationLimits() {
        val stats = ContactAngleEngine.computePairStatistics(ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS)
        assertEquals(6, stats.nPairs)
        assertEquals(0.7666666666666663, stats.maeDeg!!, 1e-12)
        assertEquals(0.8, stats.rmseDeg!!, 1e-12)
        assertEquals(0.03333333333332966, stats.biasDeg!!, 1e-12)
        assertEquals(-1.6828329367776602, stats.loaLowerDeg!!, 1e-12)
        assertEquals(1.7494996034443195, stats.loaUpperDeg!!, 1e-12)
        assertEquals(1.003274359651439, stats.regressionSlope!!, 1e-12)
        assertEquals(-0.22861543878177315, stats.regressionIntercept!!, 1e-12)
        assertEquals(0.999508074466206, stats.r2!!, 1e-12)
        assertNull(ContactAngleEngine.computePairStatistics(emptyList()).maeDeg)
        assertNull(ContactAngleEngine.computePairStatistics(listOf(PhysicalPair("标片", 20.0, 21.0))).loaLowerDeg)
        val repeated = ContactAngleEngine.computePairStatistics(
            listOf(PhysicalPair("标片 A", 20.0, 21.0), PhysicalPair("标片 B", 20.0, 22.0)),
        )
        assertNull(repeated.regressionSlope)
        assertNull(repeated.r2)
        assertThrows(IllegalArgumentException::class.java) { PhysicalPair("标片", 20.0, 181.0) }
    }

    private fun topDownSpot(
        centerX: Int = 160,
        centerY: Int = 120,
        radius: Int = 48,
        foreground: Int = 26,
        background: Int = 238,
    ): RgbImage {
        val width = 320
        val height = 240
        val pixels = IntArray(width * height) { index ->
            val dx = index % width - centerX
            val dy = index / width - centerY
            val gray = if (dx * dx + dy * dy <= radius * radius) foreground else background
            0xFF000000.toInt() or (gray * 0x010101)
        }
        return RgbImage(width, height, pixels)
    }
}
