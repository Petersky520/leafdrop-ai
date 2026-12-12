package com.leafdrop.ai.core

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

internal data class OmniBaseline(
    val image: RgbImage,
    val gray: IntArray,
    val baselineY: Double,
    val surface: Pair<Double, Double>,
    val baselineTiltDeg: Double,
    val orientationCorrectionDeg: Double,
    val confidence: BaselineConfidence,
    val note: String,
)

private const val RAD = PI / 180.0

/** The tangent points right after leveling. Its normal points into the dark substrate. */
private data class SurfaceLine(val tx: Double, val ty: Double, val d: Double) {
    fun across(x: Double, y: Double) = -ty * x + tx * y - d
    fun along(x: Double, y: Double) = tx * x + ty * y
    fun point(along: Double, across: Double) = Point2D(
        tx * along - ty * (d + across), ty * along + tx * (d + across),
    )
    fun reversed() = SurfaceLine(-tx, -ty, -d)
}

private class SupportMask(
    val width: Int,
    val height: Int,
    val labels: IntArray,
    val id: Int,
    val border: List<Point2D>,
) {
    operator fun contains(point: Point2D): Boolean {
        val x = point.x.roundToInt()
        val y = point.y.roundToInt()
        return x in 0 until width && y in 0 until height && labels[y * width + x] == id
    }
}

internal fun findOmniBaseline(
    image: RgbImage,
    gray: IntArray,
    threshold: Int,
    baselineYOffsetPx: Double,
    baselineTiltOffsetDeg: Double,
): OmniBaseline? {
    val mask = mainSupport(gray, threshold, image.width, image.height) ?: return null
    val edges = surfaceEdges(gray, threshold, mask)
    if (edges.size < 16) return null
    val candidate = lineCandidates(edges, image.width, image.height).mapNotNull { seed ->
        val inliers = edges.filter { abs(seed.across(it.x, it.y)) <= 2.8 }
        val line = robustLine(seed, inliers) ?: return@mapNotNull null
        sequenceOf(line, line.reversed()).mapNotNull { assessSurface(it, edges, mask) }.maxByOrNull { it.score }
    }.maxByOrNull { it.score } ?: return null
    require(!candidate.touchesBorder) { "液滴轮廓触及图像或 ROI 边界，请保留完整液滴。" }

    // Work in a horizontal local frame and refit the outer wings around the detected droplet.
    val line = candidate.line
    val leftEdge = candidate.dropLeft
    val rightEdge = candidate.dropRight
    val guard = max(3.0, 0.04 * (rightEdge - leftEdge))
    val wingPoints = edges.filter {
        val x = line.along(it.x, it.y)
        abs(line.across(it.x, it.y)) <= 3.2 && (x < leftEdge - guard || x > rightEdge + guard)
    }
    val wingLine = robustLine(line, wingPoints) ?: line
    val kneeLine = refineContactKnees(wingLine, edges, line, leftEdge, rightEdge, guard)
    require(!touchesFrame(kneeLine, mask)) { "液滴轮廓触及图像或 ROI 边界，请保留完整液滴。" }
    val residuals = wingPoints.map { abs(kneeLine.across(it.x, it.y)) }.sorted()
    val typicalResidual = residuals.getOrElse(residuals.size / 2) { 3.2 }
    val confidence = when {
        min(candidate.leftSupport, candidate.rightSupport) >= 12 && typicalResidual <= 0.7 -> BaselineConfidence.HIGH
        min(candidate.leftSupport, candidate.rightSupport) >= 5 && typicalResidual <= 1.8 -> BaselineConfidence.MEDIUM
        else -> BaselineConfidence.LOW
    }
    val note = when {
        kneeLine != wingLine -> "全向基线 · 双翼与接触拐点精修"
        confidence == BaselineConfidence.HIGH -> "全向基线 · 双翼亚像素精修"
        else -> "全向基线 · 叶缘略有起伏"
    }
    val outline = edges.filter { line.across(it.x, it.y) < -max(4.0, typicalResidual * 3) }
    val outlineLeft = min(leftEdge, outline.minOfOrNull { line.along(it.x, it.y) } ?: leftEdge)
    val outlineRight = max(rightEdge, outline.maxOfOrNull { line.along(it.x, it.y) } ?: rightEdge)
    return levelImage(
        image, gray, threshold, mask, kneeLine, line.point((leftEdge + rightEdge) / 2, 0.0),
        line.point(outlineLeft, 0.0), line.point(outlineRight, 0.0),
        baselineYOffsetPx, baselineTiltOffsetDeg, confidence, note,
    )
}

private fun mainSupport(gray: IntArray, threshold: Int, width: Int, height: Int): SupportMask? {
    val frameBand = frameBandExclusions(gray, threshold, width, height)
    val labels = IntArray(gray.size)
    val queue = IntArray(gray.size)
    var id = 0
    var mainId = 0
    var mainArea = max(30, gray.size / 125)
    var border = emptyList<Point2D>()
    for (index in gray.indices) {
        if (labels[index] != 0 || gray[index] > threshold || frameBand?.get(index) == true) continue
        id++
        labels[index] = id
        queue[0] = index
        var head = 0
        var tail = 1
        val touches = ArrayList<Point2D>()
        while (head < tail) {
            val pixel = queue[head++]
            val x = pixel % width
            val y = pixel / width
            if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                touches.add(Point2D(x.toDouble(), y.toDouble()))
            }
            for (ny in max(0, y - 1)..min(height - 1, y + 1)) {
                for (nx in max(0, x - 1)..min(width - 1, x + 1)) {
                    val neighbor = ny * width + nx
                    if (labels[neighbor] != 0 || gray[neighbor] > threshold || frameBand?.get(neighbor) == true) continue
                    labels[neighbor] = id
                    queue[tail++] = neighbor
                }
            }
        }
        if (touches.size >= 4 && tail > mainArea) {
            mainId = id
            mainArea = tail
            border = touches
        }
    }
    return if (mainId == 0) null else SupportMask(width, height, labels, mainId, border)
}

private fun frameBandExclusions(gray: IntArray, threshold: Int, width: Int, height: Int): BooleanArray? {
    var excluded: BooleanArray? = null
    for (side in 0..3) {
        val horizontal = side < 2
        val length = if (horizontal) width else height
        val depth = if (horizontal) height else width
        val limit = min(depth / 5, (depth / 40).coerceIn(9, 18))
        if (limit < 5) continue
        fun index(line: Int, position: Int) = when (side) {
            0 -> line * width + position
            1 -> (height - 1 - line) * width + position
            2 -> position * width + line
            else -> position * width + width - 1 - line
        }
        fun darkFraction(line: Int): Double =
            (0 until length).count { gray[index(line, it)] <= threshold }.toDouble() / length

        // A thin, nearly uniform border band can join a rotated leaf along one edge.
        // Keep positions with dark pixels past the band so a genuine clipped drop remains visible.
        if (darkFraction(0) < 0.92) continue
        val inside = (2 until limit).firstOrNull { darkFraction(it) <= 0.70 && darkFraction(it + 2) <= 0.70 }
            ?: continue
        val mask = excluded ?: BooleanArray(gray.size).also { excluded = it }
        for (position in 0 until length) {
            if (gray[index(inside + 2, position)] <= threshold) continue
            for (line in 0 until inside) mask[index(line, position)] = true
        }
    }
    return excluded
}

private fun surfaceEdges(gray: IntArray, threshold: Int, mask: SupportMask): List<Point2D> = buildList {
    fun crossing(first: Int, second: Int): Double? {
        val firstDark = mask.labels[first] == mask.id
        val secondDark = mask.labels[second] == mask.id
        if (firstDark == secondDark) return null
        val a = gray[first]
        val b = gray[second]
        if (a <= threshold && b <= threshold) return null
        return (threshold + 0.5 - a) / (b - a)
    }
    for (y in 0 until mask.height) for (x in 0 until mask.width) {
        val i = y * mask.width + x
        if (x + 1 < mask.width) crossing(i, i + 1)?.let { add(Point2D(x + it, y.toDouble())) }
        if (y + 1 < mask.height) crossing(i, i + mask.width)?.let { add(Point2D(x.toDouble(), y + it)) }
    }
}

private data class LineVote(val line: SurfaceLine, val score: Double)

private fun lineCandidates(edges: List<Point2D>, width: Int, height: Int): List<SurfaceLine> {
    val step = max(1, edges.size / 900)
    val sample = edges.filterIndexed { index, _ -> index % step == 0 }
    val diagonal = ceil(hypot(width.toDouble(), height.toDouble())).toInt()
    val minSeparation = max(12.0, 0.14 * min(width, height))
    val votes = mutableMapOf<Pair<Int, Int>, LineVote>()
    fun vote(tx: Double, ty: Double, d: Double) {
        var first = Double.POSITIVE_INFINITY
        var last = Double.NEGATIVE_INFINITY
        var count = 0
        var totalResidual = 0.0
        for (point in sample) {
            val residual = abs(-ty * point.x + tx * point.y - d)
            if (residual > 2.8) continue
            val along = tx * point.x + ty * point.y
            first = min(first, along)
            last = max(last, along)
            count++
            totalResidual += residual
        }
        if (count < 9 || last - first < minSeparation) return
        val score = count - 0.18 * totalResidual + 0.06 * (last - first)
        val centered = d + ty * (width - 1) / 2 - tx * (height - 1) / 2
        val key = (atan2(ty, tx) / (2 * RAD)).roundToInt() to (centered / 4).roundToInt()
        if (score > (votes[key]?.score ?: 0.0)) votes[key] = LineVote(SurfaceLine(tx, ty, d), score)
    }

    // Normal-distance votes seed each angle, including exact vertical and horizontal axes.
    val histogram = IntArray(2 * diagonal + 5)
    for (degree in -90 until 90) {
        val tx = cos(degree * RAD)
        val ty = sin(degree * RAD)
        histogram.fill(0)
        for (point in sample) histogram[(-ty * point.x + tx * point.y).roundToInt() + diagonal]++
        var peak = 0
        var peakVotes = 0
        for (index in 2 until histogram.lastIndex - 1) {
            val count = histogram[index - 1] + histogram[index] + histogram[index + 1]
            if (count > peakVotes) {
                peak = index
                peakVotes = count
            }
        }
        if (peakVotes >= 6) vote(tx, ty, (peak - diagonal).toDouble())
    }

    // Deterministic RANSAC pairs recover fractional angles even when the image is large.
    val random = Random(43L)
    repeat(1500) {
        val a = sample[random.nextInt(sample.size)]
        val b = sample[random.nextInt(sample.size)]
        val dx = b.x - a.x
        val dy = b.y - a.y
        val distance = hypot(dx, dy)
        if (distance > minSeparation) {
            val tx = abs(dx) / distance
            val ty = (if (dx < 0) -dy else dy) / distance
            vote(tx, ty, -ty * a.x + tx * a.y)
        }
    }
    return votes.values.sortedByDescending { it.score }.take(36).map { it.line }
}

private fun robustLine(seed: SurfaceLine, points: List<Point2D>): SurfaceLine? {
    if (points.size < 8) return null
    var line = seed
    repeat(4) {
        val residuals = points.map { abs(line.across(it.x, it.y)) }.sorted()
        val tolerance = (3.4 * residuals[residuals.size / 2]).coerceIn(1.25, 2.8)
        var weightSum = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        for (point in points) {
            val y = seed.across(point.x, point.y)
            val x = seed.along(point.x, point.y)
            val residual = abs(line.across(point.x, point.y))
            if (residual > tolerance) continue
            val weight = 1 / (1 + (residual / tolerance) * (residual / tolerance))
            weightSum += weight
            sumX += weight * x
            sumY += weight * y
            sumXX += weight * x * x
            sumXY += weight * x * y
        }
        if (weightSum < 5 || sumXX * weightSum <= sumX * sumX) return null
        val slope = (sumXY * weightSum - sumX * sumY) / (sumXX * weightSum - sumX * sumX)
        val pivot = seed.point(sumX / weightSum, sumY / weightSum)
        val angle = atan(slope)
        val tx = seed.tx * cos(angle) - seed.ty * sin(angle)
        val ty = seed.ty * cos(angle) + seed.tx * sin(angle)
        line = SurfaceLine(tx, ty, -ty * pivot.x + tx * pivot.y)
    }
    return line
}

private data class SurfaceCandidate(
    val line: SurfaceLine,
    val dropLeft: Double,
    val dropRight: Double,
    val leftSupport: Int,
    val rightSupport: Int,
    val touchesBorder: Boolean,
    val score: Double,
)

private fun touchesFrame(line: SurfaceLine, mask: SupportMask): Boolean {
    val tolerance = (0.0065 * min(mask.width, mask.height)).coerceIn(3.2, 5.2)
    return mask.border.any { line.across(it.x, it.y) < -tolerance }
}

private fun assessSurface(line: SurfaceLine, edges: List<Point2D>, mask: SupportMask): SurfaceCandidate? {
    val inliers = edges.filter { abs(line.across(it.x, it.y)) <= 2.8 }
    if (inliers.size < 12) return null
    val width = mask.width
    val height = mask.height
    val rise = (0.01 * min(width, height)).coerceIn(4.0, 8.0)
    val corners = listOf(line.along(0.0, 0.0), line.along(width - 1.0, 0.0),
        line.along(0.0, height - 1.0), line.along(width - 1.0, height - 1.0))
    val start = floor(corners.min()).toInt()
    val end = ceil(corners.max()).toInt()
    val raised = BooleanArray(end - start + 1)
    var valid = 0
    var darkBelow = 0
    var darkAbove = 0
    for (i in raised.indices) {
        val x = (start + i).toDouble()
        val below = line.point(x, rise * 2)
        val onLine = line.point(x, 0.0)
        if (onLine.x !in 0.0..(width - 1.0) || onLine.y !in 0.0..(height - 1.0)) continue
        valid++
        if (below in mask) darkBelow++
        raised[i] = line.point(x, -rise) in mask || line.point(x, -rise * 1.6) in mask
        if (raised[i]) darkAbove++
    }
    // On a slanted ROI the droplet can reach a frame edge outside the portion of the
    // baseline that intersects the frame. Test original pixels before applying any padding.
    val touchesBorder = touchesFrame(line, mask)
    if (darkBelow < 0.67 * valid || (!touchesBorder && darkAbove > 0.94 * valid)) return null

    var bestFirst = 0
    var bestLast = -1
    var first = -1
    var last = -4
    for (i in raised.indices) {
        if (!raised[i]) continue
        if (i - last > 3) first = i
        last = i
        if (last - first > bestLast - bestFirst) {
            bestFirst = first
            bestLast = last
        }
    }
    val dropSpan = bestLast - bestFirst + 1
    if (dropSpan < 6 || darkAbove - dropSpan > max(8.0, dropSpan * 0.4)) return null
    val dropLeft = (start + bestFirst).toDouble()
    val dropRight = (start + bestLast).toDouble()
    var apex = 0.0
    for (edge in edges) {
        val along = line.along(edge.x, edge.y)
        val heightAbove = -line.across(edge.x, edge.y)
        if (along in dropLeft..dropRight) apex = max(apex, heightAbove)
    }
    if (apex <= rise * 1.15 || apex > 2.9 * dropSpan) return null

    val left = inliers.filter { line.along(it.x, it.y) < dropLeft - 1 }
    val right = inliers.filter { line.along(it.x, it.y) > dropRight + 1 }
    // A decidedly off-center drop can leave a short wing while the opposite wing still
    // provides excellent total span. The short wing still needs independent support.
    val minWing = if (touchesBorder) 0 else 5
    if (left.size < minWing || right.size < minWing || left.size + right.size < max(12.0, 0.12 * valid)) return null
    val span = (left + right).let { wings -> wings.maxOf { line.along(it.x, it.y) } - wings.minOf { line.along(it.x, it.y) } }
    if (span < (if (touchesBorder) 0.16 else 0.43) * valid) return null
    val meanResidual = (left + right).sumOf { abs(line.across(it.x, it.y)) } / (left.size + right.size)
    val purity = darkBelow.toDouble() / valid - max(0, darkAbove - dropSpan).toDouble() / valid
    val score = (span + 0.45 * (left.size + right.size) + 0.25 * min(left.size, right.size)) *
        purity / (1 + 0.35 * meanResidual)
    return SurfaceCandidate(line, dropLeft, dropRight, left.size, right.size, touchesBorder, score)
}

private fun refineContactKnees(
    line: SurfaceLine,
    edges: List<Point2D>,
    coarse: SurfaceLine,
    dropLeft: Double,
    dropRight: Double,
    guard: Double,
): SurfaceLine {
    // The shoulders delimit where the upper edge leaves the surface. Compare these slopes
    // with a robust local wing height before using either shoulder to adjust the baseline.
    val window = (0.22 * (dropRight - dropLeft)).coerceIn(13.0, 52.0)
    fun shoulder(roughX: Double, direction: Double): Point2D? {
        val center = ceil(window).toInt()
        val outsideCount = (center - max(2, guard.toInt())).coerceAtLeast(0)
        if (outsideCount == 0) return null
        val bins = DoubleArray(2 * center + 1) { Double.POSITIVE_INFINITY }
        for (edge in edges) {
            val distance = (coarse.along(edge.x, edge.y) - roughX) * direction
            val index = center + distance.roundToInt()
            if (index in bins.indices) bins[index] = min(bins[index], line.across(edge.x, edge.y))
        }
        val outside = bins.take(outsideCount).filter { abs(it) <= 2.8 }.sorted()
        if (outside.size < 6) return null
        val wingHeight = outside[outside.size / 2]
        val knee = (2 until bins.size - 4).firstOrNull { i ->
            val before = bins[i - 2]
            val after = bins[i + 2]
            abs(before - wingHeight) <= 2.0 && after < wingHeight - 2.8 &&
                bins[i + 4] <= after + 0.5 && bins[i + 4].isFinite()
        } ?: return null
        val x = roughX + (knee - center) * direction
        val projected = coarse.point(x, 0.0)
        return line.point(line.along(projected.x, projected.y), wingHeight)
    }
    val left = shoulder(dropLeft, 1.0) ?: return line
    val right = shoulder(dropRight, -1.0) ?: return line
    val leftShift = line.across(left.x, left.y)
    val rightShift = line.across(right.x, right.y)
    if (max(abs(leftShift), abs(rightShift)) < 0.35) return line
    val dx = line.along(right.x, right.y) - line.along(left.x, left.y)
    if (dx < 8) return line
    val angle = (0.65 * atan((rightShift - leftShift) / dx)).coerceIn(-1.2 * RAD, 1.2 * RAD)
    val tx = line.tx * cos(angle) - line.ty * sin(angle)
    val ty = line.ty * cos(angle) + line.tx * sin(angle)
    val pivot = line.point(
        (line.along(right.x, right.y) + line.along(left.x, left.y)) / 2,
        (0.325 * (leftShift + rightShift)).coerceIn(-2.5, 2.5),
    )
    return SurfaceLine(tx, ty, -ty * pivot.x + tx * pivot.y)
}

private class QuarterTurn(val turns: Int, sourceWidth: Int, sourceHeight: Int) {
    val width = if (turns % 2 == 0) sourceWidth else sourceHeight
    val height = if (turns % 2 == 0) sourceHeight else sourceWidth

    fun x(x: Int, y: Int): Int = when (turns) {
        1 -> y
        2 -> width - 1 - x
        3 -> width - 1 - y
        else -> x
    }

    fun y(x: Int, y: Int): Int = when (turns) {
        1 -> height - 1 - x
        2 -> height - 1 - y
        3 -> x
        else -> y
    }

    fun point(p: Point2D): Point2D = when (turns) {
        1 -> Point2D(p.y, height - 1 - p.x)
        2 -> Point2D(width - 1 - p.x, height - 1 - p.y)
        3 -> Point2D(width - 1 - p.y, p.x)
        else -> p
    }
}

private fun levelImage(
    image: RgbImage,
    gray: IntArray,
    threshold: Int,
    mask: SupportMask,
    line: SurfaceLine,
    anchor: Point2D,
    outlineLeft: Point2D,
    outlineRight: Point2D,
    baselineYOffsetPx: Double,
    baselineTiltOffsetDeg: Double,
    confidence: BaselineConfidence,
    note: String,
): OmniBaseline {
    val orientation = atan2(line.ty, line.tx) / RAD
    val quadrant = (orientation / 90).roundToInt()
    val turn = QuarterTurn((quadrant + 4) % 4, image.width, image.height)
    val tilt = orientation - quadrant * 90 + baselineTiltOffsetDeg
    val substrateAnchor = turn.point(line.point(line.along(anchor.x, anchor.y), 0.0))
    val pivot = Point2D(substrateAnchor.x, substrateAnchor.y + baselineYOffsetPx)
    require(pivot.y >= 3 && pivot.y < turn.height && tilt > -90 && tilt < 90) {
        "基线位置或倾角超出图像可测范围。"
    }

    // Reuse a real bright-background sample in both RGB and polarity-normalized gray.
    val histogram = IntArray(256)
    for (level in gray) histogram[level]++
    var above = 0
    val background = (255 downTo threshold + 1).first { level ->
        above += histogram[level]
        above >= max(1, gray.size / 20) || level == threshold + 1
    }
    val backgroundIndex = gray.indexOf(background).let { if (it < 0) gray.indices.maxBy { gray[it] } else it }
    val backgroundPixel = image.pixels[backgroundIndex]
    val backgroundGray = gray[backgroundIndex]
    val pixels = IntArray(gray.size)
    val cleanGray = IntArray(gray.size)
    for (y in 0 until image.height) for (x in 0 until image.width) {
        val source = y * image.width + x
        val dest = turn.y(x, y) * turn.width + turn.x(x, y)
        pixels[dest] = image.pixels[source]
        cleanGray[dest] = if (gray[source] <= threshold && mask.labels[source] != mask.id) backgroundGray else gray[source]
    }

    val c = cos(tilt * RAD)
    val s = sin(tilt * RAD)
    fun forward(p: Point2D): Point2D {
        val x = p.x - pivot.x
        val y = p.y - pivot.y
        return Point2D(pivot.x + c * x + s * y, pivot.y - s * x + c * y)
    }
    val corners = listOf(
        Point2D(0.0, 0.0), Point2D(turn.width - 1.0, 0.0),
        Point2D(0.0, turn.height - 1.0), Point2D(turn.width - 1.0, turn.height - 1.0),
    ).map(::forward)
    val pad = if (abs(tilt) > 15) 2 else 0
    val x0 = floor(min(0.0, corners.minOf { it.x }) + 1e-8).toInt() - pad
    val y0 = floor(min(0.0, corners.minOf { it.y }) + 1e-8).toInt() - pad
    val width = ceil(max(turn.width - 1.0, corners.maxOf { it.x }) - 1e-8).toInt() - x0 + 1 + pad
    val height = ceil(max(turn.height - 1.0, corners.maxOf { it.y }) - 1e-8).toInt() - y0 + 1 + pad
    require(width.toLong() * height <= Int.MAX_VALUE) { "旋转后的图像尺寸超出可测范围。" }
    val rotatedGray = IntArray(width * height) { backgroundGray }
    val rotatedPixels = IntArray(width * height) { backgroundPixel }
    val leveledAnchor = forward(substrateAnchor)
    val substrateSlope = tan(-baselineTiltOffsetDeg * RAD)
    val leveledLeft = forward(turn.point(outlineLeft)).x
    val leveledRight = forward(turn.point(outlineRight)).x
    val dropMargin = max(10.0, abs(leveledRight - leveledLeft) * 0.10)
    val clipLeft = min(leveledLeft, leveledRight) - dropMargin
    val clipRight = max(leveledLeft, leveledRight) + dropMargin
    for (y in 0 until height) for (x in 0 until width) {
        val dx = x + x0 - pivot.x
        val dy = y + y0 - pivot.y
        val sourceX = pivot.x + c * dx - s * dy
        val sourceY = pivot.y + s * dx + c * dy
        if (sourceX !in 0.0..(turn.width - 1.0) || sourceY !in 0.0..(turn.height - 1.0)) continue
        val ix = sourceX.toInt()
        val iy = sourceY.toInt()
        val rx = min(ix + 1, turn.width - 1)
        val by = min(iy + 1, turn.height - 1)
        val a = iy * turn.width + ix
        val b = iy * turn.width + rx
        val lowA = by * turn.width + ix
        val lowB = by * turn.width + rx
        val wx = sourceX - ix
        val wy = sourceY - iy
        fun interpolate(tl: Int, tr: Int, bl: Int, br: Int): Int {
            val top = tl + wx * (tr - tl)
            val bottom = bl + wx * (br - bl)
            return (top + wy * (bottom - top)).roundToInt()
        }
        val dest = y * width + x
        val sourceFrameX = (x + x0).toDouble()
        val surfaceY = leveledAnchor.y + substrateSlope * (sourceFrameX - leveledAnchor.x)
        if (sourceFrameX in clipLeft..clipRight || y + y0 >= surfaceY) {
            rotatedGray[dest] = interpolate(cleanGray[a], cleanGray[b], cleanGray[lowA], cleanGray[lowB])
        }
        var pixel = 0
        for (shift in 0..24 step 8) {
            val level = interpolate((pixels[a] ushr shift) and 255, (pixels[b] ushr shift) and 255,
                (pixels[lowA] ushr shift) and 255, (pixels[lowB] ushr shift) and 255)
            pixel = pixel or (level shl shift)
        }
        rotatedPixels[dest] = pixel
    }
    val surfaceStart = leveledAnchor.y - y0 + substrateSlope * (x0 - leveledAnchor.x)
    return OmniBaseline(
        RgbImage(width, height, rotatedPixels), rotatedGray, pivot.y - y0,
        surfaceStart to (surfaceStart + substrateSlope * (width - 1)),
        tilt, orientation + baselineTiltOffsetDeg, confidence, note,
    )
}
