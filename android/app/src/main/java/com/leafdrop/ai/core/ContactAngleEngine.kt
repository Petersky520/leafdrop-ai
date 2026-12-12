package com.leafdrop.ai.core

import java.util.Random
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class DemoPreset(
    val title: String,
    val description: String,
    val angleDeg: Double? = null,
    val tiltDeg: Double? = null,
    val theta0Deg: Double? = null,
    val thetaInfDeg: Double? = null,
    val kDecaySInv: Double? = null,
) {
    init {
        require(title.isNotBlank() && description.isNotBlank()) { "示例标题和说明不能为空。" }
        if (angleDeg != null) {
            require(angleDeg > 10 && angleDeg < 170 && tiltDeg != null && tiltDeg in -180.0..180.0 &&
                theta0Deg == null && thetaInfDeg == null && kDecaySInv == null
            ) { "静态示例的接触角或倾角无效。" }
        } else {
            require(tiltDeg == null && theta0Deg != null && theta0Deg > 10 && theta0Deg < 170 &&
                thetaInfDeg != null && thetaInfDeg > 10 && thetaInfDeg < 170 &&
                kDecaySInv != null && kDecaySInv.isFinite() && kDecaySInv >= 0
            ) { "动态示例的接触角或衰减参数无效。" }
        }
    }
}

data class DemoDroplet(
    val presetKey: String,
    val title: String,
    val description: String,
    val image: RgbImage? = null,
    val timestampsS: List<Double> = emptyList(),
    val frames: List<RgbImage> = emptyList(),
) {
    init {
        require(presetKey.isNotBlank() && title.isNotBlank() && description.isNotBlank()) {
            "示例编号、标题和说明不能为空。"
        }
        require(if (image != null) frames.isEmpty() && timestampsS.isEmpty()
        else frames.isNotEmpty() && frames.size == timestampsS.size && timestampsS.all { it.isFinite() } &&
            timestampsS.zipWithNext().all { (first, second) -> first < second }
        ) { "示例须包含一张静态图像，或包含时间戳严格递增的动态图像序列。" }
    }
}

/** 液滴剪影测量。ROI 和手动基线使用原图坐标，测量结果使用旋转校正图坐标。 */
object ContactAngleEngine {
    private const val ALPHA = 0.5
    private const val DEGREES = 180.0 / PI
    internal const val TOUCHES_BOUNDARY = "液滴轮廓触及图像或 ROI 边界，请保留完整液滴。"
    private const val NO_BASELINE = "无法从剪影中确定稳定的叶面基线，请调整 ROI 或指定手动基线。"

    val DEMO_PRESETS: Map<String, DemoPreset> = mapOf(
        "control_hydrophobic" to DemoPreset(
            "未加助剂对照", "蜡质叶面的高接触角静态示例。", angleDeg = 108.0, tiltDeg = 2.2,
        ),
        "optimized_wetting" to DemoPreset(
            "绿色助剂优化", "加入绿色助剂后液滴铺展的静态示例。", angleDeg = 38.0, tiltDeg = -1.5,
        ),
        "dynamic_spreading" to DemoPreset(
            "动态铺展", "30 秒内由约 96° 下降至约 34° 的八帧合成序列。",
            theta0Deg = 96.0, thetaInfDeg = 31.0, kDecaySInv = 0.102,
        ),
        "tilted_auto_level" to DemoPreset(
            "斜拍自动扶正", "35° 大倾角斜拍液滴的全自动识别与水平纠偏示例。", angleDeg = 76.0, tiltDeg = 35.0,
        ),
    )

    val EXAMPLE_PHYSICAL_PAIRS: List<PhysicalPair> = listOf(
        PhysicalPair("洁净载玻片", 28.0, 28.7, "亲水表面示例"),
        PhysicalPair("PMMA 标片", 71.0, 70.1, "聚合物表面示例"),
        PhysicalPair("水稻叶对照", 118.0, 118.6, "蜡质叶面示例"),
        PhysicalPair("Parafilm 石蜡膜", 106.0, 105.1, "疏水表面示例"),
        PhysicalPair("PTFE 标片", 115.0, 116.1, "疏水标片示例"),
        PhysicalPair("助剂处理叶", 42.0, 41.6, "润湿铺展示例"),
    )

    fun classifyWettingGrade(angleDeg: Double): String {
        require(angleDeg.isFinite() && angleDeg in 0.0..180.0) { "接触角须在 0° 至 180° 之间。" }
        return when {
            angleDeg < 10 -> "超亲水 (<10°)"
            angleDeg < 60 -> "易润湿铺展 (10°–60°)"
            angleDeg < 90 -> "中等润湿 (60°–90°)"
            angleDeg < 150 -> "疏水易滚落 (90°–150°)"
            else -> "超疏水不润湿 (>=150°)"
        }
    }

    fun measureContactAngle(
        image: GrayImage,
        roi: RoiRect? = null,
        polarity: DropletPolarity = DropletPolarity.BACKLIGHT_DARK_DROP,
        manualBaseline: ManualBaseline? = null,
        baselineYOffsetPx: Double = 0.0,
        baselineTiltOffsetDeg: Double = 0.0,
        method: FitMethod = FitMethod.ELLIPSE,
        cameraPitchDeg: Double? = null,
        allowTopDownFallback: Boolean = true,
    ): ContactAngleResult = measureContactAngle(
        imageAsRgb(image.width, image.height, IntArray(image.width * image.height) { image.data[it].toInt() and 255 }),
        roi, polarity, manualBaseline, baselineYOffsetPx, baselineTiltOffsetDeg, method, cameraPitchDeg,
        allowTopDownFallback,
    )

    fun measureContactAngle(
        image: RgbImage,
        roi: RoiRect? = null,
        polarity: DropletPolarity = DropletPolarity.BACKLIGHT_DARK_DROP,
        manualBaseline: ManualBaseline? = null,
        baselineYOffsetPx: Double = 0.0,
        baselineTiltOffsetDeg: Double = 0.0,
        method: FitMethod = FitMethod.ELLIPSE,
        cameraPitchDeg: Double? = null,
        allowTopDownFallback: Boolean = true,
    ): ContactAngleResult {
        require(baselineYOffsetPx.isFinite() && baselineTiltOffsetDeg.isFinite()) { "基线偏移必须为有限数值。" }
        require(cameraPitchDeg == null || cameraPitchDeg in -90.0..90.0) { "相机俯角须在 −90° 至 90° 之间。" }
        val crop = roi ?: RoiRect(0, 0, image.width, image.height)
        val (offsetX, offsetY, width, height) = crop
        require(offsetX.toLong() + width <= image.width && offsetY.toLong() + height <= image.height) {
            "ROI 尺寸须为正数且整个区域须位于图像边界内。"
        }
        require(min(width, height) >= 8) { "图像或 ROI 尺寸过小，无法分辨液滴与叶面。" }
        val pixels = image.pixels
        val cropped = if (roi == null) image else RgbImage(width, height, IntArray(width * height) { index ->
            pixels[(offsetY + index / width) * image.width + offsetX + index % width]
        })
        val gray = cropped.toGray().data
        val darkBackground = polarity == DropletPolarity.BRIGHT_DROP
        val intensity = IntArray(gray.size) {
            val level = gray[it].toInt() and 255
            if (darkBackground) 255 - level else level
        }
        val blurred = gaussian(intensity, width, height, 0.9, 2)
        val threshold = otsu(blurred)
        val steepPitch = cameraPitchDeg != null && abs(cameraPitchDeg) > 32
        require(!steepPitch || allowTopDownFallback) { "相机俯角超过 32°，缺少可测量接触角的侧视基线。" }

        val automaticBaseline = manualBaseline == null && baselineYOffsetPx == 0.0 && baselineTiltOffsetDeg == 0.0
        fun finish(result: ContactAngleResult): ContactAngleResult = if (steepPitch) {
            visibleFootprint(result, checkNotNull(cameraPitchDeg))
        } else {
            val pitch = cameraPitchDeg ?: if (automaticBaseline) estimateObliquePitch(result) else 0.0
            applyPerspective(result, pitch, automaticBaseline)
        }

        var fastError: IllegalArgumentException? = null
        val substrate = try {
            fitSurface(blurred, threshold, width, height)
        } catch (error: IllegalArgumentException) {
            fastError = error
            null
        }
        if (manualBaseline != null) {
            val (first, second) = manualBaseline
            val slope = (second.y - first.y) / (second.x - first.x)
            val baseline = Line(slope, (first.x + second.x) / 2 - offsetX, (first.y + second.y) / 2 - offsetY)
            return finish(measureAlongLine(cropped, blurred, threshold, baseline, substrate?.line,
                baselineYOffsetPx, baselineTiltOffsetDeg, method, polarity, image, "手动指定基线"))
        }
        if (substrate != null && substrate.precise && abs(atan(substrate.line.slope) * DEGREES) <= 18) {
            try {
                val fast = measureAlongLine(cropped, blurred, threshold, substrate.line, substrate.line,
                    baselineYOffsetPx, baselineTiltOffsetDeg, method, polarity, image, "标准水平基线")
                val reachesSurface = fast.contourPoints.any { fast.baselineYPx - it.y <= 6 }
                if (fast.warnings.isEmpty() && (reachesSurface || !automaticBaseline)) return finish(fast)
            } catch (error: IllegalArgumentException) {
                fastError = error
            }
        }

        val omni = findOmniBaseline(cropped, blurred, threshold, baselineYOffsetPx, baselineTiltOffsetDeg)
        if (omni != null) {
            return finish(measureLeveled(omni.image, omni.gray, threshold, omni.baselineY, omni.surface,
                omni.baselineTiltDeg, method, polarity, image).copy(
                orientationCorrectionDeg = omni.orientationCorrectionDeg,
                baselineConfidence = omni.confidence, baselineMethodNote = omni.note,
            ))
        }
        if (fastError?.message == TOUCHES_BOUNDARY) throw fastError
        if (allowTopDownFallback) {
            findTopDownDroplet(cropped, blurred, threshold, cameraPitchDeg ?: 0.0, method, polarity, image)?.let { return it }
        }
        throw fastError ?: IllegalArgumentException(NO_BASELINE)
    }

    private fun measureAlongLine(
        cropped: RgbImage, blurred: IntArray, threshold: Int, baseline: Line, substrate: Line?,
        baselineYOffsetPx: Double, baselineTiltOffsetDeg: Double,
        method: FitMethod, polarity: DropletPolarity, original: RgbImage, note: String,
    ): ContactAngleResult {
        val tilt = atan(baseline.slope) * DEGREES + baselineTiltOffsetDeg
        val baselineY = baseline.y + baselineYOffsetPx
        require(baselineY >= 3 && baselineY < cropped.height && tilt > -90 && tilt < 90 && baseline.x.isFinite()) {
            "基线位置或倾角超出图像可测范围。"
        }
        val rotation = Rotation(baseline.x, baselineY, tilt / DEGREES)
        val (rotated, rotatedGray) = rotate(cropped, blurred, rotation)
        val surface = substrate?.let { rotation.projectLine(it, cropped.width) }
        return measureLeveled(rotated, rotatedGray, threshold, baselineY, surface, tilt, method, polarity, original)
            .copy(orientationCorrectionDeg = tilt, baselineMethodNote = note)
    }

    private fun measureLeveled(
        rotated: RgbImage, gray: IntArray, threshold: Int, baselineY: Double, surface: Pair<Double, Double>?,
        tilt: Double, method: FitMethod, polarity: DropletPolarity, original: RgbImage,
    ): ContactAngleResult {
        val edges = dropletContour(gray, threshold, rotated.width, rotated.height, baselineY, surface)
        val minY = edges.minOf { it.y }
        val dropHeight = baselineY - minY
        require(dropHeight >= 4) { "液滴高度不足 4 像素，无法稳定测角。" }

        val circle = taubinCircle(edges)
        val thetaCircle = acos(((circle.y - baselineY) / circle.radius).coerceIn(-1.0, 1.0)) * DEGREES
        val ellipse = ellipseGeometry(edges, circle, baselineY, thetaCircle)
        val baseWidth = ellipse.rightX - ellipse.leftX
        require(baseWidth >= 6) { "液滴接触线宽度不足 6 像素，无法稳定测角。" }
        val heightWidth = 2 * atan(2 * dropHeight / baseWidth) * DEGREES
        val apexX = edges.filter { it.y <= minY + 0.7 }.map { it.x }.average()
        val polyLeft = localTangent(edges, baselineY, apexX, dropHeight, true)
        val polyRight = localTangent(edges, baselineY, apexX, dropHeight, false)
        val (thetaLeft, thetaRight) = when (method) {
            FitMethod.ELLIPSE -> ellipse.leftAngle to ellipse.rightAngle
            FitMethod.CIRCLE -> thetaCircle to thetaCircle
            FitMethod.HEIGHT_WIDTH -> heightWidth to heightWidth
            FitMethod.POLYNOMIAL -> polyLeft to polyRight
        }
        val thetaAvg = (thetaLeft + thetaRight) / 2
        val ellipseAvg = (ellipse.leftAngle + ellipse.rightAngle) / 2
        val polyAvg = (polyLeft + polyRight) / 2
        val volume = PI * dropHeight / 6 * (3 * (baseWidth / 2).pow(2) + dropHeight.pow(2))
        val warnings = if (abs(ellipseAvg - polyAvg) > 6) {
            listOf("全局椭圆与局部切线测角相差超过 6°，请复核接触线和液滴轮廓。")
        } else {
            emptyList()
        }
        return ContactAngleResult(
            thetaLeft = thetaLeft, thetaRight = thetaRight, thetaAvg = thetaAvg,
            thetaAsymmetry = abs(thetaLeft - thetaRight), thetaCircle = thetaCircle,
            thetaEllipseLeft = ellipse.leftAngle, thetaEllipseRight = ellipse.rightAngle,
            thetaEllipseAvg = ellipseAvg, thetaHeightWidth = heightWidth,
            thetaPolyLeft = polyLeft, thetaPolyRight = polyRight, thetaPolyAvg = polyAvg,
            method = method, polarity = polarity, baselineTiltDeg = tilt, baselineYPx = baselineY,
            leftContactPx = Point2D(ellipse.leftX, baselineY), rightContactPx = Point2D(ellipse.rightX, baselineY),
            dropHeightPx = dropHeight, baseWidthPx = baseWidth, aspectRatio = dropHeight / baseWidth,
            spreadingFactor = baseWidth / (6 * volume / PI).pow(1.0 / 3),
            wettingGrade = classifyWettingGrade(thetaAvg), rotatedImage = rotated, contourPoints = edges,
            leftTangent = Point2D(cos(thetaLeft / DEGREES), -sin(thetaLeft / DEGREES)),
            rightTangent = Point2D(-cos(thetaRight / DEGREES), -sin(thetaRight / DEGREES)),
            warnings = warnings, originalImage = original,
        )
    }

    private fun otsu(gray: IntArray): Int {
        val histogram = IntArray(256)
        gray.forEach { histogram[it]++ }
        val weighted = histogram.indices.sumOf { it.toLong() * histogram[it] }
        var darkCount = 0
        var darkTotal = 0L
        var maxVariance = -1.0
        var threshold = 0
        var contrast = 0.0
        var bestDarkCount = 0
        for (level in histogram.indices) {
            darkCount += histogram[level]
            darkTotal += level.toLong() * histogram[level]
            if (darkCount == 0) continue
            val lightCount = gray.size - darkCount
            if (lightCount == 0) break
            val difference = (weighted - darkTotal).toDouble() / lightCount - darkTotal.toDouble() / darkCount
            val variance = darkCount.toDouble() * lightCount * difference * difference
            if (variance > maxVariance) {
                maxVariance = variance
                threshold = level
                contrast = difference
                bestDarkCount = darkCount
            }
        }
        require(min(bestDarkCount, gray.size - bestDarkCount) >= 20 && contrast >= 9) {
            "图像对比度不足，无法分辨液滴和叶面剪影。"
        }
        return threshold
    }

    private fun gaussian(
        gray: IntArray,
        width: Int,
        height: Int,
        sigma: Double,
        radius: Int,
        replicate: Boolean = true,
    ): IntArray {
        if (radius == 0) return gray
        val weights = DoubleArray(radius * 2 + 1) { i -> exp(-0.5 * ((i - radius) / sigma).pow(2)) }
        val sum = weights.sum()
        for (i in weights.indices) weights[i] /= sum
        fun border(index: Int, size: Int): Int {
            if (replicate || size == 1) return index.coerceIn(0, size - 1)
            val period = 2L * (size - 1)
            val reflected = ((index % period + period) % period).toInt()
            return min(reflected, (period - reflected).toInt())
        }
        val horizontal = Array(width) { x -> IntArray(weights.size) { border(x + it - radius, width) } }
        val vertical = Array(height) { y -> IntArray(weights.size) { border(y + it - radius, height) * width } }
        val intermediate = DoubleArray(gray.size)
        val result = IntArray(gray.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var value = 0.0
                for (i in weights.indices) value += weights[i] * gray[row + horizontal[x][i]]
                intermediate[row + x] = value
            }
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                var value = 0.0
                for (i in weights.indices) value += weights[i] * intermediate[vertical[y][i] + x]
                result[y * width + x] = value.roundToInt().coerceIn(0, 255)
            }
        }
        return result
    }

    private fun darkMask(gray: IntArray, threshold: Int, width: Int, height: Int): BooleanArray {
        // 3×3 椭圆结构元素包含中心及四个正交相邻像素。
        val dilated = BooleanArray(gray.size)
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x
            dilated[i] = gray[i] <= threshold ||
                (x > 0 && gray[i - 1] <= threshold) || (x < width - 1 && gray[i + 1] <= threshold) ||
                (y > 0 && gray[i - width] <= threshold) || (y < height - 1 && gray[i + width] <= threshold)
        }
        return BooleanArray(gray.size) { i ->
            val x = i % width
            val y = i / width
            dilated[i] && (x == 0 || dilated[i - 1]) && (x == width - 1 || dilated[i + 1]) &&
                (y == 0 || dilated[i - width]) && (y == height - 1 || dilated[i + width])
        }
    }

    private data class Line(val slope: Double, val x: Double, val y: Double)
    private data class SurfaceFit(val line: Line, val precise: Boolean)

    private fun surfaceCrossings(gray: IntArray, threshold: Int, width: Int, height: Int): List<Point2D> {
        val mask = darkMask(gray, threshold, width, height)
        return buildList {
            for (x in 0 until width) {
                var first = 0
                while (first < height - 2) {
                    val i = first * width + x
                    if (mask[i] && mask[i + width] && mask[i + 2 * width]) break
                    first++
                }
                if (first == 0 || first == height - 2) continue
                var bestScore = 0
                var crossing = 0.0
                for (delta in -2..2) {
                    val row = (first + delta).coerceIn(1, height - 1)
                    val above = gray[(row - 1) * width + x]
                    val below = gray[row * width + x]
                    if (above <= threshold || below > threshold) continue
                    val score = below - above + 256 - abs(row - first)
                    if (score > bestScore) {
                        bestScore = score
                        crossing = row - 1 + (above - threshold - ALPHA) / (above - below)
                    }
                }
                if (bestScore > 0) add(Point2D(x.toDouble(), crossing))
            }
        }
    }

    private fun fitSurface(gray: IntArray, threshold: Int, width: Int, height: Int): SurfaceFit {
        val crossings = surfaceCrossings(gray, threshold, width, height)
        val left = crossings.filter { it.x < 0.38 * width }
        val right = crossings.filter { it.x >= 0.62 * width }
        require(left.size >= 4 && right.size >= 4) {
            "叶面基线的两侧缺少可见的明暗交界，请调整 ROI 或指定手动基线。"
        }
        fun sample(points: List<Point2D>): List<Point2D> {
            val count = min(18, points.size)
            return List(count) { points[it * (points.size - 1) / (count - 1)] }
        }
        var best = Double.NEGATIVE_INFINITY
        var slope = 0.0
        var intercept = 0.0
        for (b in sample(right)) for (a in sample(left)) {
            val m = (b.y - a.y) / (b.x - a.x)
            val c = a.y - m * a.x
            var count = 0
            var distance = 0.0
            for (point in crossings) {
                val residual = abs(point.y - (m * point.x + c))
                if (residual <= 1.25) count++
                distance += min(residual, 1.25)
            }
            val score = count - distance / crossings.size
            if (score > best) {
                best = score
                slope = m
                intercept = c
            }
        }
        var inliers = crossings.filter { abs(it.y - (slope * it.x + intercept)) <= 1.25 }
        require(inliers.size >= max(8.0, 0.16 * width) && inliers.last().x - inliers.first().x >= 0.48 * width) {
            "无法从剪影中确定稳定的叶面基线，请调整 ROI 或指定手动基线。"
        }
        repeat(3) {
            val meanX = inliers.sumOf { it.x } / inliers.size
            val meanY = inliers.sumOf { it.y } / inliers.size
            val varianceX = inliers.sumOf { (it.x - meanX).pow(2) }
            require(varianceX > 0) { "无法从剪影中确定稳定的叶面基线。" }
            slope = inliers.sumOf { (it.x - meanX) * (it.y - meanY) } / varianceX
            intercept = meanY - slope * meanX
            inliers = crossings.filter { abs(it.y - (slope * it.x + intercept)) <= 1.25 }
        }
        val center = (width - 1) / 2.0
        val residuals = inliers.map { abs(it.y - (slope * it.x + intercept)) }.sorted()
        val minWing = max(4.0, 0.06 * width)
        val precise = residuals.isNotEmpty() && residuals[residuals.size / 2] <= 0.7 &&
            inliers.count { it.x < 0.38 * width } >= minWing && inliers.count { it.x >= 0.62 * width } >= minWing
        return SurfaceFit(Line(slope, center, slope * center + intercept), precise)
    }

    private class Rotation(val x: Double, val y: Double, radians: Double) {
        val c = cos(radians)
        val s = sin(radians)

        fun projectLine(line: Line, width: Int): Pair<Double, Double>? {
            val dx = c + s * line.slope
            if (abs(dx) < 1e-8) return null
            val slope = (-s + c * line.slope) / dx
            val lineX = x + c * (line.x - x) + s * (line.y - y)
            val lineY = y - s * (line.x - x) + c * (line.y - y)
            return (lineY - lineX * slope) to (lineY + (width - 1 - lineX) * slope)
        }
    }

    private fun rotate(image: RgbImage, gray: IntArray, rotation: Rotation): Pair<RgbImage, IntArray> {
        if (rotation.s == 0.0) return image to gray
        val (width, height, pixels) = image
        val rotated = IntArray(gray.size)
        val rotatedGray = IntArray(gray.size)
        for (y in 0 until height) for (x in 0 until width) {
            val dx = x - rotation.x
            val dy = y - rotation.y
            val sourceX = (rotation.x + rotation.c * dx - rotation.s * dy).coerceIn(0.0, width - 1.0)
            val sourceY = (rotation.y + rotation.s * dx + rotation.c * dy).coerceIn(0.0, height - 1.0)
            val ix = sourceX.toInt()
            val iy = sourceY.toInt()
            val rx = min(ix + 1, width - 1)
            val by = min(iy + 1, height - 1)
            val a = iy * width + ix
            val b = iy * width + rx
            val c = by * width + ix
            val d = by * width + rx
            val wx = sourceX - ix
            val wy = sourceY - iy
            val i = y * width + x
            rotatedGray[i] = interpolate(gray[a], gray[b], gray[c], gray[d], wx, wy).roundToInt()
            var pixel = 0
            for (shift in 0..24 step 8) {
                val level = interpolate(
                    (pixels[a] ushr shift) and 255, (pixels[b] ushr shift) and 255,
                    (pixels[c] ushr shift) and 255, (pixels[d] ushr shift) and 255, wx, wy,
                ).roundToInt()
                pixel = pixel or (level shl shift)
            }
            rotated[i] = pixel
        }
        return RgbImage(width, height, rotated) to rotatedGray
    }

    private fun interpolate(a: Int, b: Int, c: Int, d: Int, x: Double, y: Double): Double {
        val top = a + (b - a) * x
        val bottom = c + (d - c) * x
        return top + (bottom - top) * y
    }

    private val neighborX = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
    private val neighborY = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)

    private fun dropletContour(
        gray: IntArray,
        threshold: Int,
        width: Int,
        height: Int,
        baselineY: Double,
        surface: Pair<Double, Double>?,
    ): List<Point2D> {
        val upperLimit = DoubleArray(width) { x ->
            if (surface == null) baselineY
            else min(baselineY, surface.first + (surface.second - surface.first) * (x / (width - 1.0)))
        }
        val mask = darkMask(gray, threshold, width, height)
        for (i in mask.indices) if (i / width > upperLimit[i % width] - 0.75) mask[i] = false
        val labels = IntArray(mask.size)
        val queue = IntArray(mask.size)
        var component = 0
        var largest = 0
        var largestArea = 0
        var start = 0
        for (i in mask.indices) {
            if (!mask[i] || labels[i] != 0) continue
            component++
            labels[i] = component
            queue[0] = i
            var head = 0
            var tail = 1
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                for (neighbor in neighborX.indices) {
                    val nx = x + neighborX[neighbor]
                    val ny = y + neighborY[neighbor]
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val ni = ny * width + nx
                    if (mask[ni] && labels[ni] == 0) {
                        labels[ni] = component
                        queue[tail++] = ni
                    }
                }
            }
            if (tail > largestArea) {
                largestArea = tail
                largest = component
                start = i
            }
        }
        require(largest != 0) { "基线上方未找到液滴轮廓。" }
        require(largestArea >= 20) { "基线上方液滴面积过小，无法稳定拟合。" }
        val contour = traceExternalContour(labels, width, height, largest, largestArea, start)
        require(contour.none { it % width == 0 || it % width == width - 1 || it / width == 0 }) {
            TOUCHES_BOUNDARY
        }
        val edges = contour.mapNotNull { index ->
            val x = index % width
            val y = index / width
            if (y > upperLimit[x] - 1.7) null
            else subpixelEdge(x, y, gray, threshold, width, height)?.takeIf { it.y <= baselineY - 0.3 }
        }
        require(edges.size >= 10) { "有效液滴边缘点不足，请检查基线位置与剪影对比度。" }
        return edges
    }

    private fun traceExternalContour(
        labels: IntArray,
        width: Int,
        height: Int,
        label: Int,
        area: Int,
        start: Int,
    ): List<Int> {
        // 从组件最上方的最左像素进入，用八邻域沿外边界逐像素跟踪。
        val points = ArrayList<Int>()
        var current = start
        var firstNext = -1
        var back = 4
        while (points.size <= area * 8L) {
            val x = current % width
            val y = current / width
            var next = -1
            var direction = -1
            for (step in 1..8) {
                val d = (back + step) % 8
                val nx = x + neighborX[d]
                val ny = y + neighborY[d]
                if (nx !in 0 until width || ny !in 0 until height) continue
                val index = ny * width + nx
                if (labels[index] == label) {
                    next = index
                    direction = d
                    break
                }
            }
            check(next >= 0) { "无法跟踪液滴外轮廓。" }
            if (current == start && next == firstNext) return points
            if (firstNext < 0) firstNext = next
            points.add(current)
            val preceding = (direction + 7) % 8
            val backX = neighborX[preceding] - neighborX[direction]
            val backY = neighborY[preceding] - neighborY[direction]
            back = neighborX.indices.first { neighborX[it] == backX && neighborY[it] == backY }
            current = next
        }
        error("无法闭合液滴外轮廓。")
    }

    private fun subpixelEdge(
        x: Int,
        y: Int,
        gray: IntArray,
        threshold: Int,
        width: Int,
        height: Int,
    ): Point2D? {
        val i = y * width + x
        val top = i - width
        val bottom = i + width
        val gx = gray[top + 1] - gray[top - 1] + 2 * (gray[i + 1] - gray[i - 1]) +
            gray[bottom + 1] - gray[bottom - 1]
        val gy = gray[bottom - 1] + 2 * gray[bottom] + gray[bottom + 1] -
            gray[top - 1] - 2 * gray[top] - gray[top + 1]
        val norm = hypot(gx.toDouble(), gy.toDouble())
        if (norm <= 8) return null
        val nx = gx / norm
        val ny = gy / norm
        val level = threshold + ALPHA
        fun sample(step: Double): Double {
            val sx = (x + nx * step).coerceIn(0.0, width - 1.0)
            val sy = (y + ny * step).coerceIn(0.0, height - 1.0)
            val ix = sx.toInt()
            val iy = sy.toInt()
            val rx = min(ix + 1, width - 1)
            val by = min(iy + 1, height - 1)
            return interpolate(
                gray[iy * width + ix], gray[iy * width + rx], gray[by * width + ix], gray[by * width + rx],
                sx - ix, sy - iy,
            )
        }
        var previous = sample(-2.0)
        var distance = Double.POSITIVE_INFINITY
        var offset = 0.0
        for (index in -7..9) {
            val step = index * 0.25
            val next = sample(step)
            val midpointDistance = abs(step - 0.125)
            if (previous <= level && next > level && midpointDistance < distance) {
                distance = midpointDistance
                offset = step - 0.25 + 0.25 * (level - previous) / (next - previous)
            }
            previous = next
        }
        return if (distance.isFinite()) Point2D(x + nx * offset, y + ny * offset) else null
    }

    private data class Circle(val x: Double, val y: Double, val radius: Double)
    private data class Ellipse(val leftX: Double, val rightX: Double, val leftAngle: Double, val rightAngle: Double)

    private fun taubinCircle(points: List<Point2D>): Circle {
        val x0 = points.sumOf { it.x } / points.size
        val y0 = points.sumOf { it.y } / points.size
        val zMean = points.sumOf { (it.x - x0).pow(2) + (it.y - y0).pow(2) } / points.size
        val scale = 2 * sqrt(zMean)
        require(scale > 0) { "液滴边缘退化，无法拟合圆。" }
        // Taubin 中心化消去常数列后，最小右奇异向量等价于 3×3 Gram 矩阵的最小特征向量。
        val gram = Array(3) { DoubleArray(3) }
        for (point in points) {
            val x = point.x - x0
            val y = point.y - y0
            val row = doubleArrayOf((x * x + y * y - zMean) / scale, x, y)
            for (j in row.indices) for (k in row.indices) gram[j][k] += row[j] * row[k]
        }
        val (a, bx, by) = smallestEigenvector(gram)
        require(abs(a) >= 1e-10) { "液滴轮廓近似直线，无法确定圆的曲率。" }
        val dx = -scale * bx / (2 * a)
        val dy = -scale * by / (2 * a)
        return Circle(x0 + dx, y0 + dy, sqrt(dx * dx + dy * dy + zMean))
    }

    /** Inverts the apparent angle of the circular outline above the projected leaf datum. */
    fun correctObliqueContactAngle(apparentAngleDeg: Double, pitchDeg: Double): Double {
        require(apparentAngleDeg in 0.0..180.0 && pitchDeg in -32.0..32.0) { "表观接触角或俯角超出球冠校正范围。" }
        if (pitchDeg == 0.0) return apparentAngleDeg
        val pitchCos = cos(pitchDeg / DEGREES)
        var lower = 0.0
        var upper = 180.0
        repeat(52) {
            val theta = (lower + upper) / 2
            val projectedCenter = cos(theta / DEGREES) * pitchCos
            val height = 1 - projectedCenter
            val halfWidth = sqrt(1 - projectedCenter * projectedCenter)
            val projectedAngle = 2 * atan2(height, halfWidth) * DEGREES
            if (projectedAngle < apparentAngleDeg) lower = theta else upper = theta
        }
        return (lower + upper) / 2
    }

    private fun upperCircle(result: ContactAngleResult): Circle? {
        val upper = result.contourPoints.filter { result.baselineYPx - it.y >= 0.24 * result.dropHeightPx }
        if (upper.size < 20) return null
        return try {
            taubinCircle(upper)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun applyPerspective(result: ContactAngleResult, pitch: Double, automaticBaseline: Boolean): ContactAngleResult {
        if (!automaticBaseline || abs(pitch) < 4) return result.copy(estimatedPitchDeg = pitch)
        // The projected contact footprint can replace part of the sphere outline near the leaf.
        val circle = upperCircle(result)
        val circleApparent = circle?.let {
            acos(((it.y - result.baselineYPx) / it.radius).coerceIn(-1.0, 1.0)) * DEGREES
        } ?: result.thetaAvg
        val apparent = circle?.let { fitProjectedFootprint(result, it, pitch, circleApparent) } ?: circleApparent
        val theta = correctObliqueContactAngle(apparent, pitch)
        val warning = String.format(Locale.ROOT,
            "已按约 %.1f° 俯拍角执行球冠透视校正（表观 %.1f° → 校正 %.1f°）。", abs(pitch), apparent, theta)
        val warnings = result.warnings + warning
        val shallowWarning = "液滴可见圆弧过短，校正角仅作参考。请降低相机俯角后复测。"
        return result.copy(
            thetaLeft = theta, thetaRight = theta, thetaAvg = theta, thetaAsymmetry = 0.0,
            wettingGrade = classifyWettingGrade(theta), estimatedPitchDeg = pitch,
            perspectiveMode = CapturePerspectiveMode.OBLIQUE_CORRECTED, apparentThetaAvg = apparent,
            warnings = if (theta <= abs(pitch) + 1) warnings + shallowWarning else warnings,
        )
    }

    private fun fitProjectedFootprint(
        result: ContactAngleResult, circle: Circle, pitch: Double, circleApparent: Double,
    ): Double? {
        val alpha = abs(pitch) / DEGREES
        val c = cos(alpha)
        val sinSquared = sin(alpha).pow(2)
        val estimatedDepth = cos(circleApparent / DEGREES) / c
        val estimatedClip = circle.radius * estimatedDepth * sinSquared / c
        if (estimatedClip < 0.20 * result.dropHeightPx) return null

        val scale = circle.radius
        val xs = result.contourPoints.map { (it.x - circle.x) / scale }
        val ups = result.contourPoints.map { (result.baselineYPx - it.y) / scale }
        // The same rays that render the target produce a circular arc and an elliptical footprint arc.
        val params = boundedLeastSquares(
            initial = doubleArrayOf(0.0, 1.0, estimatedDepth.coerceIn(0.0, c)),
            lower = doubleArrayOf(-0.35, 0.4, 0.0),
            upper = doubleArrayOf(0.35, 2.5, c),
            maxIterations = 100,
        ) { p ->
            val (center, radius, depth) = p
            val clip = depth * sinSquared / c
            DoubleArray(xs.size) { i ->
                val x = (xs[i] - center) / radius
                val up = ups[i] / radius
                if (up < clip) {
                    val delta = x * x + up * up / sinSquared + depth * depth - 1
                    delta / max(2 * hypot(x, up / sinSquared), 1e-8)
                } else {
                    val v = up + depth * c
                    val delta = x * x + v * v - 1
                    delta / max(2 * hypot(x, v), 1e-8)
                } * radius
            }
        } ?: return null
        return acos((params[2] * c).coerceIn(-1.0, 1.0)) * DEGREES
    }

    private fun estimateObliquePitch(result: ContactAngleResult): Double {
        val circle = upperCircle(result) ?: return 0.0
        val center = (circle.y - result.baselineYPx) / circle.radius
        if (center !in 0.16..0.76 || result.dropHeightPx < 35) return 0.0
        val upper = result.contourPoints.filter { result.baselineYPx - it.y >= 0.30 * result.dropHeightPx }
        if (upper.map { abs(hypot(it.x - circle.x, it.y - circle.y) - circle.radius) }.average() > 0.35) return 0.0
        val lower = result.contourPoints.filter {
            result.baselineYPx - it.y in 2.0..min(0.25 * result.dropHeightPx, 0.15 * circle.radius)
        }
        val (left, right) = lower.partition { it.x < circle.x }
        if (left.size < 7 || right.size < 7) return 0.0
        fun meanError(points: List<Point2D>, pitch: Double): Double {
            val sinPitch = sin(pitch / DEGREES)
            val cosPitch = cos(pitch / DEGREES)
            val trueCos = center / cosPitch
            if (trueCos >= 1) return Double.POSITIVE_INFINITY
            return points.map { point ->
                val up = (result.baselineYPx - point.y) / circle.radius
                val halfWidth = if (pitch > 0 && up < trueCos * sinPitch * sinPitch / cosPitch) {
                    sqrt(max(0.0, 1 - trueCos * trueCos - (up / sinPitch).pow(2)))
                } else {
                    sqrt(max(0.0, 1 - (up + center).pow(2)))
                }
                abs(abs(point.x - circle.x) - halfWidth * circle.radius)
            }.average()
        }
        val sideErrors = listOf(meanError(left, 0.0), meanError(right, 0.0))
        if (sideErrors.min() < 1.25) return 0.0
        val pitch = (4..32).minBy { meanError(left, it.toDouble()) + meanError(right, it.toDouble()) }.toDouble()
        val leftError = meanError(left, pitch)
        val rightError = meanError(right, pitch)
        return if (leftError < 0.65 && rightError < 0.65 && leftError < 0.4 * sideErrors[0] &&
            rightError < 0.4 * sideErrors[1]) pitch else 0.0
    }

    private data class Footprint(val label: Int, val area: Int, val start: Int, val minorAxis: Double)

    private fun findTopDownDroplet(
        cropped: RgbImage, gray: IntArray, threshold: Int, pitch: Double,
        method: FitMethod, polarity: DropletPolarity, original: RgbImage,
    ): ContactAngleResult? {
        val (width, height) = cropped
        val mask = darkMask(gray, threshold, width, height)
        val labels = IntArray(mask.size)
        val queue = IntArray(mask.size)
        var label = 0
        var largest: Footprint? = null
        var clippedArea = 0
        for (start in mask.indices) {
            if (!mask[start] || labels[start] != 0) continue
            label++
            queue[0] = start
            labels[start] = label
            var head = 0
            var tail = 1
            var left = width
            var right = 0
            var top = height
            var bottom = 0
            var sumX = 0.0
            var sumY = 0.0
            var sumXX = 0.0
            var sumYY = 0.0
            var sumXY = 0.0
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % width
                val y = pixel / width
                left = min(left, x)
                right = max(right, x)
                top = min(top, y)
                bottom = max(bottom, y)
                sumX += x
                sumY += y
                sumXX += x.toDouble() * x
                sumYY += y.toDouble() * y
                sumXY += x.toDouble() * y
                for (neighbor in neighborX.indices) {
                    val nx = x + neighborX[neighbor]
                    val ny = y + neighborY[neighbor]
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val index = ny * width + nx
                    if (mask[index] && labels[index] == 0) {
                        labels[index] = label
                        queue[tail++] = index
                    }
                }
            }
            val boxWidth = right - left + 1
            val boxHeight = bottom - top + 1
            if (tail < 20 || min(boxWidth, boxHeight) < 5 || max(boxWidth, boxHeight) > 5L * min(boxWidth, boxHeight) ||
                tail < 0.35 * boxWidth * boxHeight) continue
            val boundaryCount = listOf(left == 0, right == width - 1, top == 0, bottom == height - 1).count { it }
            if (boundaryCount > 0) {
                // One clipped side can be a droplet. Long bars or a slab spanning the field are leaf support.
                if (boundaryCount <= 2 && boxWidth < width && boxHeight < height) clippedArea = max(clippedArea, tail)
            } else if (tail > (largest?.area ?: 0)) {
                val varianceX = sumXX / tail - (sumX / tail).pow(2)
                val varianceY = sumYY / tail - (sumY / tail).pow(2)
                val covariance = sumXY / tail - (sumX / tail) * (sumY / tail)
                val minor = 4 * sqrt(max(0.0, (varianceX + varianceY - hypot(varianceX - varianceY, 2 * covariance)) / 2))
                if (minor >= 3) largest = Footprint(label, tail, start, minor)
            }
        }
        require(clippedArea == 0 || clippedArea < 0.35 * (largest?.area ?: 0)) { TOUCHES_BOUNDARY }
        val footprint = largest ?: return null
        val contour = traceExternalContour(labels, width, height, footprint.label, footprint.area, footprint.start).map { index ->
            val x = index % width
            val y = index / width
            subpixelEdge(x, y, gray, threshold, width, height) ?: Point2D(x.toDouble(), y.toDouble())
        }
        val diameter = 2 * sqrt(footprint.area / PI)
        return topDownResult(cropped, original, contour, diameter, footprint.minorAxis, pitch, method, polarity)
    }

    private fun visibleFootprint(result: ContactAngleResult, pitch: Double): ContactAngleResult {
        val contour = result.contourPoints
        val area = abs(contour.indices.sumOf { index ->
            val a = contour[index]
            val b = contour[(index + 1) % contour.size]
            a.x * b.y - b.x * a.y
        }) / 2
        return topDownResult(result.rotatedImage, result.originalImage, contour,
            2 * sqrt(area.coerceAtLeast(1.0) / PI), result.dropHeightPx, pitch, result.method, result.polarity).copy(
            orientationCorrectionDeg = result.orientationCorrectionDeg, baselineMethodNote = "大俯角 · 可见液滴投影",
        )
    }

    private fun topDownResult(
        rotated: RgbImage, original: RgbImage, contour: List<Point2D>, diameter: Double, minorAxis: Double,
        pitch: Double, method: FitMethod, polarity: DropletPolarity,
    ): ContactAngleResult {
        val left = contour.minBy { it.x }
        val right = contour.maxBy { it.x }
        return ContactAngleResult(
            thetaLeft = 0.0, thetaRight = 0.0, thetaAvg = 0.0, thetaAsymmetry = 0.0, thetaCircle = 0.0,
            thetaEllipseLeft = 0.0, thetaEllipseRight = 0.0, thetaEllipseAvg = 0.0, thetaHeightWidth = 0.0,
            thetaPolyLeft = 0.0, thetaPolyRight = 0.0, thetaPolyAvg = 0.0, method = method, polarity = polarity,
            baselineTiltDeg = 0.0, baselineYPx = (left.y + right.y) / 2, leftContactPx = left, rightContactPx = right,
            dropHeightPx = minorAxis, baseWidthPx = diameter, aspectRatio = minorAxis / diameter, spreadingFactor = 1.0,
            wettingGrade = "顶视铺展参考", rotatedImage = rotated, contourPoints = contour,
            leftTangent = Point2D(0.0, 0.0), rightTangent = Point2D(0.0, 0.0), originalImage = original,
            warnings = listOf("检测到顶视或大角度俯拍（缺少侧视叶面基线），仅提供液滴铺展尺寸参考；若需测量精确接触角，请将手机降至接近叶面平视（俯角 ≤ 25°）。"),
            baselineConfidence = BaselineConfidence.LOW, baselineMethodNote = "闭合液滴铺展轮廓",
            estimatedPitchDeg = pitch, perspectiveMode = CapturePerspectiveMode.TOP_DOWN_FALLBACK,
        )
    }

    private fun smallestEigenvector(matrix: Array<DoubleArray>): DoubleArray {
        val n = matrix.size
        val basis = Array(n) { row -> DoubleArray(n) { col -> if (row == col) 1.0 else 0.0 } }
        for (iteration in 0 until 40) {
            var p = 0
            var q = 1
            for (j in 0 until n) for (k in j + 1 until n) {
                if (abs(matrix[j][k]) > abs(matrix[p][q])) {
                    p = j
                    q = k
                }
            }
            val offDiagonal = matrix[p][q]
            val a = matrix[p][p]
            val b = matrix[q][q]
            if (abs(offDiagonal) <= 1e-14 * max(1.0, max(abs(a), abs(b)))) break
            val phi = 0.5 * atan2(2 * offDiagonal, b - a)
            val c = cos(phi)
            val s = sin(phi)
            for (k in 0 until n) {
                if (k != p && k != q) {
                    val x = matrix[k][p]
                    val y = matrix[k][q]
                    matrix[k][p] = c * x - s * y
                    matrix[p][k] = matrix[k][p]
                    matrix[k][q] = s * x + c * y
                    matrix[q][k] = matrix[k][q]
                }
                val x = basis[k][p]
                val y = basis[k][q]
                basis[k][p] = c * x - s * y
                basis[k][q] = s * x + c * y
            }
            matrix[p][p] = c * c * a - 2 * c * s * offDiagonal + s * s * b
            matrix[q][q] = s * s * a + 2 * c * s * offDiagonal + c * c * b
            matrix[p][q] = 0.0
            matrix[q][p] = 0.0
        }
        val index = (0 until n).minBy { matrix[it][it] }
        return DoubleArray(n) { basis[it][index] }
    }

    private fun ellipseGeometry(
        points: List<Point2D>,
        circle: Circle,
        baselineY: Double,
        circleAngle: Double,
    ): Ellipse {
        val xs = DoubleArray(points.size) { (points[it].x - circle.x) / circle.radius }
        val ys = DoubleArray(points.size) { (points[it].y - circle.y) / circle.radius }
        val shallow = ((65 - circleAngle) / 35).coerceIn(0.0, 1.0)
        val shapePenalty = (0.0005 + 0.025 * shallow * shallow) * sqrt(points.size.toDouble())
        val params = boundedLeastSquares(
            initial = doubleArrayOf(0.0, 0.0, 1.0, 0.0, 0.0),
            lower = doubleArrayOf(-5.0, -5.0, 0.15, -0.69, -0.69),
            upper = doubleArrayOf(5.0, 5.0, 5.0, 0.69, 0.69),
            maxIterations = 150,
        ) { p ->
            val (cx, cy, r, eccentricity, skew) = p
            val a = 1 + eccentricity
            val c = 1 - eccentricity
            val residual = DoubleArray(points.size + 2)
            for (i in xs.indices) {
                val dx = xs[i] - cx
                val dy = ys[i] - cy
                val gx = a * dx + skew * dy
                val gy = skew * dx + c * dy
                residual[i] = (dx * gx + dy * gy - r * r) / max(2 * hypot(gx, gy), 1e-8)
            }
            residual[points.size] = shapePenalty * eccentricity
            residual[points.size + 1] = shapePenalty * skew
            residual
        } ?: throw IllegalArgumentException("椭圆切线拟合未收敛，请检查液滴轮廓与基线位置。")
        val (cx, cy, r, eccentricity, skew) = params
        val a = 1 + eccentricity
        val c = 1 - eccentricity
        val dy = (baselineY - circle.y) / circle.radius - cy
        val discriminant = (skew * dy).pow(2) - a * (c * dy * dy - r * r)
        require(discriminant > 0) { "拟合椭圆与基线没有两个交点，请检查手动基线或偏移。" }
        val root = sqrt(discriminant)
        val left = (-skew * dy - root) / a
        val right = (-skew * dy + root) / a
        val leftGy = skew * left + c * dy
        val rightGy = skew * right + c * dy
        return Ellipse(
            circle.x + circle.radius * (cx + left),
            circle.x + circle.radius * (cx + right),
            atan2(root, -leftGy) * DEGREES,
            atan2(root, -rightGy) * DEGREES,
        )
    }

    private fun localTangent(
        points: List<Point2D>,
        baselineY: Double,
        apexX: Double,
        height: Double,
        left: Boolean,
    ): Double {
        val side = points.filter { (it.x < apexX) == left }
        val limit = min(0.4 * height, 20.0)
        val near = side.filter { baselineY - it.y in 1.5..limit }
        val candidates = if (near.size >= 6) near else side.sortedByDescending { it.y }.take(6)
        require(candidates.size >= 3 && candidates.maxOf { it.y } - candidates.minOf { it.y } >= 0.8) {
            "接触线附近的局部边缘点不足，无法拟合切线。"
        }
        val scale = baselineY - candidates.minOf { it.y }
        val x0 = candidates.sumOf { it.x } / candidates.size
        val normal = Array(3) { DoubleArray(3) }
        val rhs = DoubleArray(3)
        for (point in candidates) {
            val s = (baselineY - point.y) / scale
            val row = doubleArrayOf(1.0, s, s * s)
            for (j in row.indices) {
                for (k in row.indices) normal[j][k] += row[j] * row[k]
                rhs[j] += row[j] * (point.x - x0)
            }
        }
        val coefficients = solve(normal, rhs)
            ?: throw IllegalArgumentException("接触线附近的局部边缘点不足，无法拟合切线。")
        val slope = coefficients[1] / scale
        return atan2(1.0, if (left) slope else -slope) * DEGREES
    }

    private fun solve(matrix: Array<DoubleArray>, rhs: DoubleArray): DoubleArray? {
        val n = rhs.size
        for (i in 0 until n) {
            val pivot = (i until n).maxBy { abs(matrix[it][i]) }
            if (abs(matrix[pivot][i]) < 1e-15) return null
            if (pivot != i) {
                val row = matrix[i]
                matrix[i] = matrix[pivot]
                matrix[pivot] = row
                val value = rhs[i]
                rhs[i] = rhs[pivot]
                rhs[pivot] = value
            }
            for (j in i + 1 until n) {
                val ratio = matrix[j][i] / matrix[i][i]
                for (k in i + 1 until n) matrix[j][k] -= ratio * matrix[i][k]
                rhs[j] -= ratio * rhs[i]
            }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var residual = rhs[i]
            for (j in i + 1 until n) residual -= matrix[i][j] * x[j]
            x[i] = residual / matrix[i][i]
        }
        return x
    }

    private fun boundedLeastSquares(
        initial: DoubleArray,
        lower: DoubleArray,
        upper: DoubleArray,
        maxIterations: Int,
        residual: (DoubleArray) -> DoubleArray,
    ): DoubleArray? {
        var x = initial
        var r = residual(x)
        var cost = r.sumOf { it * it }
        var damping = 1e-3
        for (iteration in 0 until maxIterations) {
            val jacobian = Array(x.size) { i ->
                val h = 1e-6 * max(1.0, abs(x[i]))
                val left = x.copyOf()
                val right = x.copyOf()
                left[i] = max(lower[i], x[i] - h)
                right[i] = min(upper[i], x[i] + h)
                val l = residual(left)
                val u = residual(right)
                val span = right[i] - left[i]
                DoubleArray(r.size) { (u[it] - l[it]) / span }
            }
            val gradient = DoubleArray(x.size) { i -> r.indices.sumOf { jacobian[i][it] * r[it] } }
            val active = BooleanArray(x.size) {
                (x[it] <= lower[it] && gradient[it] >= 0) || (x[it] >= upper[it] && gradient[it] <= 0)
            }
            if (x.indices.all { active[it] || abs(gradient[it]) <= 1e-10 }) return x
            val normal = Array(x.size) { i ->
                DoubleArray(x.size) { j ->
                    if (!active[i] && !active[j]) r.indices.sumOf { jacobian[i][it] * jacobian[j][it] }
                    else if (i == j) 1.0 else 0.0
                }
            }
            for (i in x.indices) normal[i][i] += damping * max(normal[i][i], 1e-10)
            val step = solve(normal, DoubleArray(x.size) { if (active[it]) 0.0 else -gradient[it] })
            if (step == null) {
                damping *= 10
                continue
            }
            val next = DoubleArray(x.size) { (x[it] + step[it]).coerceIn(lower[it], upper[it]) }
            if (x.indices.all { abs(next[it] - x[it]) <= 1e-9 * (1 + abs(x[it])) }) return x
            val nextResidual = residual(next)
            val nextCost = nextResidual.sumOf { it * it }
            if (nextCost < cost) {
                x = next
                r = nextResidual
                if (cost - nextCost <= 1e-11 * max(cost, 1e-12)) return x
                cost = nextCost
                damping = max(1e-12, damping * 0.3)
            } else {
                damping *= 8
            }
        }
        return null
    }

    fun generateSyntheticDropletTarget(
        angleDeg: Double,
        tiltDeg: Double = 0.0,
        width: Int = 640,
        height: Int = 480,
        noiseStd: Double = 1.5,
        blurSigma: Double = 0.8,
        seed: Long = 42L,
        asymmetryDeg: Double = 0.0,
        centerXFraction: Double = 0.5,
    ): RgbImage {
        val left = angleDeg + asymmetryDeg / 2
        val right = angleDeg - asymmetryDeg / 2
        require(angleDeg > 10 && angleDeg < 170 && tiltDeg in -180.0..180.0 &&
            left > 0 && left < 180 && right > 0 && right < 180
        ) {
            "靶标接触角须在 10° 至 170° 之间，倾角须在 −180° 至 180° 之间，左右角须在 0° 至 180° 之间。"
        }
        require(centerXFraction > 0 && centerXFraction < 1) { "液滴中心须位于靶标内部。" }
        validateTarget(width, height, noiseStd, blurSigma, seed)
        val angles = doubleArrayOf(left / DEGREES, right / DEGREES)
        val radiusPerHeight = DoubleArray(2) { 1 / (1 - cos(angles[it])) }
        val spanPerHeight = angles.indices.maxOf { i ->
            radiusPerHeight[i] * if (angles[i] < PI / 2) sin(angles[i]) else 1.0
        }
        val placement = targetPlacement(width, height, tiltDeg, spanPerHeight, centerXFraction)
        val dropHeight = placement.dropHeight
        val radii = DoubleArray(2) { dropHeight * radiusPerHeight[it] }
        require(radii.all { it.isFinite() && it > 0 }) { "靶标左右接触角无法构成有效的圆弧。" }
        val radiusSquared = DoubleArray(2) { radii[it] * radii[it] }
        val circleOffset = DoubleArray(2) { dropHeight - radii[it] }
        val (centerX, centerY, ct, st) = placement
        // 累计每个像素的 16 个样点，等价于先渲染 4× 图像再按面积降采样。
        val gray = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var dark = 0
            for (sy in 0..3) for (sx in 0..3) {
                val xx = x + (sx + 0.5) / 4 - centerX
                val yy = y + (sy + 0.5) / 4 - centerY
                val v = -st * xx + ct * yy
                if (v >= 0) {
                    dark++
                } else {
                    val u = ct * xx + st * yy
                    val side = if (u < 0) 0 else 1
                    val dy = v + circleOffset[side]
                    if (u * u + dy * dy <= radiusSquared[side]) dark++
                }
            }
            gray[y * width + x] = (238 - 212 * dark / 16.0).roundToInt()
        }
        return finishTarget(gray, width, height, blurSigma, noiseStd, seed)
    }

    /** Orthographic rays through a sphere of unit radius clipped by the plane of the leaf. */
    fun generateObliqueDropletTarget(
        angleDeg: Double,
        pitchDeg: Double,
        rollDeg: Double = 0.0,
        width: Int = 640,
        height: Int = 480,
        noiseStd: Double = 1.5,
        blurSigma: Double = 0.8,
        seed: Long = 42L,
    ): RgbImage {
        require(angleDeg > 2 && angleDeg < 178 && pitchDeg in -32.0..32.0 && rollDeg in -180.0..180.0) {
            "球冠靶标接触角、俯角或滚转角超出范围。"
        }
        validateTarget(width, height, noiseStd, blurSigma, seed)
        val theta = angleDeg / DEGREES
        val alpha = abs(pitchDeg) / DEGREES
        val sphereDepth = cos(theta)
        val pitchSin = sin(alpha)
        val pitchCos = cos(alpha)
        val centerOffset = sphereDepth * pitchCos
        val planeOffset = sphereDepth * pitchSin * pitchSin
        val heightPerRadius = if (theta >= alpha) 1 - centerOffset else sin(theta) * pitchSin
        val spanPerRadius = if (angleDeg < 90) sin(theta) else 1.0
        val (centerX, centerY, ct, st, dropHeight) = targetPlacement(width, height, rollDeg, spanPerRadius / heightPerRadius)
        val scale = heightPerRadius / dropHeight
        val gray = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var dark = 0
            for (sy in 0..3) for (sx in 0..3) {
                val xx = x + (sx + 0.5) / 4 - centerX
                val yy = y + (sy + 0.5) / 4 - centerY
                val up = (st * xx - ct * yy) * scale
                if (up <= 0) {
                    dark++ // Projected opaque substrate masks the silhouette below its top edge.
                } else {
                    val u = (ct * xx + st * yy) * scale
                    val v = up + centerOffset
                    val rayHalfLengthSquared = 1 - u * u - v * v
                    if (rayHalfLengthSquared >= 0 &&
                        up * pitchCos - planeOffset + sqrt(rayHalfLengthSquared) * pitchSin >= 0) dark++
                }
            }
            gray[y * width + x] = (238 - 212 * dark / 16.0).roundToInt()
        }
        return finishTarget(gray, width, height, blurSigma, noiseStd, seed)
    }

    private data class TargetPlacement(
        val x: Double, val y: Double, val c: Double, val s: Double, val dropHeight: Double,
    )

    private fun targetPlacement(
        width: Int, height: Int, roll: Double, spanPerHeight: Double, centerFraction: Double = 0.5,
    ): TargetPlacement {
        val c = cos(roll / DEGREES)
        val s = sin(roll / DEGREES)
        val defaultHeight = min(0.42 * height, 0.29 * width / spanPerHeight)
        if (abs(roll) <= 18 && centerFraction == 0.5) {
            return TargetPlacement(width / 2.0, 0.71 * (height - 1) + 0.5, c, s, defaultHeight)
        }
        val normalLength = min(width / abs(s), height / abs(c))
        val tangentLength = min(width / abs(c), height / abs(s))
        val along = (centerFraction - 0.5) * tangentLength
        val x = width / 2.0 - s * (0.19 * normalLength) + c * along
        val y = height / 2.0 + c * (0.19 * normalLength) + s * along
        val frameClearance = min(x, min(width - x, min(y, height - y)))
        val margin = if (centerFraction == 0.5) min(12.0, 0.04 * frameClearance)
        else min(0.06 * min(width, height), 0.40 * frameClearance)
        val sx = abs(c) * spanPerHeight
        val sy = abs(s) * spanPerHeight
        val dropHeight = minOf(defaultHeight, (x - margin) / (sx + max(0.0, -s)),
            (width - x - margin) / (sx + max(0.0, s)), (y - margin) / (sy + max(0.0, c)),
            (height - y - margin) / (sy + max(0.0, -c)))
        require(dropHeight > 0) { "靶标角度与中心位置使液滴无法完整入镜。" }
        return TargetPlacement(x, y, c, s, dropHeight)
    }

    private fun validateTarget(width: Int, height: Int, noiseStd: Double, blurSigma: Double, seed: Long) {
        require(noiseStd.isFinite() && noiseStd >= 0 && blurSigma.isFinite() && blurSigma >= 0) {
            "图像噪声和模糊标准差必须为有限非负数。"
        }
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE) {
            "靶标尺寸须由有效的正整数宽度和高度组成。"
        }
        require(seed >= 0) { "随机种子须为非负整数。" }
    }

    private fun finishTarget(
        gray: IntArray, width: Int, height: Int, blurSigma: Double, noiseStd: Double, seed: Long,
    ): RgbImage {
        val blurred = if (blurSigma > 0) {
            require(blurSigma <= (Int.MAX_VALUE - 2) / 6.0) { "高斯模糊标准差超出可计算范围。" }
            val kernelSize = (blurSigma * 6 + 1).roundToInt() or 1
            gaussian(gray, width, height, blurSigma, kernelSize / 2, replicate = false)
        } else {
            gray
        }
        if (noiseStd > 0) {
            val random = Random(seed)
            for (i in blurred.indices step 2) {
                val magnitude = sqrt(-2 * ln(1 - random.nextDouble()))
                val angle = 2 * PI * random.nextDouble()
                blurred[i] = (blurred[i] + noiseStd * magnitude * cos(angle)).coerceIn(0.0, 255.0).roundToInt()
                if (i + 1 < blurred.size) {
                    blurred[i + 1] = (blurred[i + 1] + noiseStd * magnitude * sin(angle)).coerceIn(0.0, 255.0).roundToInt()
                }
            }
        }
        return imageAsRgb(width, height, blurred)
    }

    private fun imageAsRgb(width: Int, height: Int, gray: IntArray): RgbImage =
        RgbImage(width, height, IntArray(gray.size) { 0xFF000000.toInt() or (gray[it] * 0x010101) })

    fun generateDemoDroplet(presetKey: String = "control_hydrophobic"): DemoDroplet {
        val preset = DEMO_PRESETS[presetKey] ?: throw IllegalArgumentException("未知液滴示例：$presetKey")
        if (preset.angleDeg != null) {
            return DemoDroplet(
                presetKey, preset.title, preset.description,
                image = generateSyntheticDropletTarget(preset.angleDeg, checkNotNull(preset.tiltDeg)),
            )
        }
        val timestamps = List(8) { 30.0 * it / 7 }
        val frames = timestamps.mapIndexed { index, time ->
            val angle = exponential(time, checkNotNull(preset.theta0Deg), checkNotNull(preset.thetaInfDeg), checkNotNull(preset.kDecaySInv))
            generateSyntheticDropletTarget(angle, 1.2, seed = 42L + index)
        }
        return DemoDroplet(presetKey, preset.title, preset.description, timestampsS = timestamps, frames = frames)
    }

    fun runBenchmarkCalibration(
        angles: List<Double> = listOf(30.0, 60.0, 90.0, 120.0, 150.0),
        tilts: List<Double> = listOf(0.0, 3.0, -3.0),
        method: FitMethod = FitMethod.ELLIPSE,
    ): CalibrationResult {
        require(angles.isNotEmpty() && tilts.isNotEmpty()) { "几何靶标标定至少需要一个接触角和一个倾角。" }
        val records = angles.flatMap { angle ->
            tilts.map { tilt ->
                val measured = measureContactAngle(generateSyntheticDropletTarget(angle, tilt), method = method)
                val error = measured.thetaAvg - angle
                CalibrationRecord(
                    angle, tilt, measured.thetaAvg, error, abs(error), measured.baselineTiltDeg,
                    measured.thetaCircle, measured.thetaHeightWidth, measured.thetaPolyAvg,
                )
            }
        }
        val mae = records.sumOf { it.absErrorDeg } / records.size
        val rmse = sqrt(records.sumOf { it.errorDeg * it.errorDeg } / records.size)
        val maxError = records.maxOf { it.absErrorDeg }
        return CalibrationResult(records, mae, rmse, maxError, mae < 1 && maxError < 2)
    }

    fun analyzeImageSequence(
        frames: List<RgbImage>,
        timestampsS: List<Double>? = null,
        intervalS: Double = 1.0,
        roi: RoiRect? = null,
        polarity: DropletPolarity = DropletPolarity.BACKLIGHT_DARK_DROP,
        manualBaseline: ManualBaseline? = null,
        baselineYOffsetPx: Double = 0.0,
        baselineTiltOffsetDeg: Double = 0.0,
        method: FitMethod = FitMethod.ELLIPSE,
        cameraPitchDeg: Double? = null,
        allowTopDownFallback: Boolean = true,
    ): SequenceResult {
        require(frames.isNotEmpty()) { "润湿分析至少需要一帧液滴图像。" }
        val times = if (timestampsS == null) {
            require(intervalS.isFinite() && intervalS > 0) { "帧时间间隔必须为有限正数。" }
            List(frames.size) { it * intervalS }
        } else {
            timestampsS
        }
        require(times.size == frames.size && times.all { it.isFinite() }) {
            "时间戳须与图像帧一一对应，且为互不重复的有限数值。"
        }
        val ordered = frames.indices.sortedBy { times[it] }
        require(ordered.zipWithNext().all { (first, second) -> times[first] < times[second] } &&
            (times[ordered.last()] - times[ordered.first()]).isFinite()
        ) { "时间戳须与图像帧一一对应，且为互不重复的有限数值。" }
        val measured = ordered.mapIndexed { index, order ->
            val result = measureContactAngle(
                frames[order], roi, polarity, manualBaseline, baselineYOffsetPx, baselineTiltOffsetDeg, method,
                cameraPitchDeg, allowTopDownFallback,
            )
            SequenceFrame(
                index, times[order], result.thetaAvg, result.thetaLeft, result.thetaRight, result.thetaAsymmetry,
                result.baseWidthPx, result.dropHeightPx, result.baselineTiltDeg, result.spreadingFactor,
                result.wettingGrade, result.perspectiveMode,
            )
        }
        if (measured.any { it.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK }) {
            return SequenceResult(measured, null, measured.first().thetaAvg, null, null, null)
        }
        val elapsed = DoubleArray(frames.size) { measured[it].tS - measured.first().tS }
        val theta = DoubleArray(frames.size) { measured[it].thetaAvg }
        val duration = elapsed.last()
        var theta0 = theta.first()
        var thetaInf: Double? = null
        var k: Double? = null
        if (theta.size >= 3) {
            if (theta.max() - theta.min() < 1e-7) {
                thetaInf = theta0
                k = 0.0
            } else {
                val scale = DoubleArray(elapsed.size) { elapsed[it] / duration }
                val fit = boundedLeastSquares(
                    initial = doubleArrayOf(theta.first(), theta.last(), 2.0),
                    lower = doubleArrayOf(0.0, 0.0, 0.0),
                    upper = doubleArrayOf(180.0, 180.0, Double.POSITIVE_INFINITY),
                    maxIterations = 5000,
                ) { params ->
                    DoubleArray(theta.size) {
                        exponential(scale[it], params[0], params[1], params[2]) - theta[it]
                    }
                } ?: throw IllegalStateException("润湿序列的指数衰减模型未能收敛。")
                theta0 = fit[0]
                thetaInf = fit[1]
                k = fit[2] / duration
                check(k.isFinite()) { "润湿序列的时间跨度过小，无法计算衰减速率。" }
            }
        }
        val (delta, source) = when {
            duration >= 30 -> {
                val after = elapsed.indexOfFirst { it >= 30 }
                val before = after - 1
                val weight = (30 - elapsed[before]) / (elapsed[after] - elapsed[before])
                val atThirty = theta[before] + weight * (theta[after] - theta[before])
                (theta.first() - atThirty) to "实测30s差值"
            }
            k != null && thetaInf != null -> (theta0 - exponential(30.0, theta0, thetaInf, k)) to "指数衰减模型推算"
            else -> null to null
        }
        return SequenceResult(measured, k, theta0, thetaInf, delta, source)
    }

    private fun exponential(t: Double, theta0: Double, thetaInf: Double, k: Double): Double =
        thetaInf + (theta0 - thetaInf) * exp(-k * t)

    fun computePairStatistics(pairs: List<PhysicalPair>): PairStatistics {
        val count = pairs.size
        if (count == 0) return PairStatistics(0, null, null, null, null, null, null, null, null)
        val differences = DoubleArray(count) { pairs[it].leafdropAngleDeg - pairs[it].referenceAngleDeg }
        val mae = differences.sumOf { abs(it) } / count
        val rmse = sqrt(differences.sumOf { it * it } / count)
        val bias = differences.average()
        if (count == 1) return PairStatistics(count, mae, rmse, null, bias, null, null, null, null)
        val halfWidth = 1.96 * sqrt(differences.sumOf { (it - bias).pow(2) } / (count - 1))
        val referenceMean = pairs.sumOf { it.referenceAngleDeg } / count
        val measuredMean = pairs.sumOf { it.leafdropAngleDeg } / count
        val referenceVariance = pairs.sumOf { (it.referenceAngleDeg - referenceMean).pow(2) }
        val measuredVariance = pairs.sumOf { (it.leafdropAngleDeg - measuredMean).pow(2) }
        val slope = if (pairs.any { it.referenceAngleDeg != pairs.first().referenceAngleDeg } && referenceVariance > 0) {
            pairs.sumOf { (it.referenceAngleDeg - referenceMean) * (it.leafdropAngleDeg - measuredMean) } /
                referenceVariance
        } else {
            null
        }
        val intercept = slope?.let { measuredMean - it * referenceMean }
        val r2 = if (slope != null && intercept != null && measuredVariance > 0) {
            1 - pairs.sumOf { (it.leafdropAngleDeg - (slope * it.referenceAngleDeg + intercept)).pow(2) } /
                measuredVariance
        } else {
            null
        }
        return PairStatistics(count, mae, rmse, r2, bias, bias - halfWidth, bias + halfWidth, slope, intercept)
    }
}
