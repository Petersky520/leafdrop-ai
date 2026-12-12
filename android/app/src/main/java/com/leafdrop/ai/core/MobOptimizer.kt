package com.leafdrop.ai.core

import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

fun computeParetoMask(objectives: Array<DoubleArray>, maximize: List<Boolean>): BooleanArray {
    require(maximize.isNotEmpty()) { "请指定目标优化方向。" }
    validateMatrix(objectives, maximize.size, "Pareto 目标")
    return paretoMaskMin(toMinimization(objectives, maximize))
}

fun computeHypervolume(pointsMin: Array<DoubleArray>, refPoint: DoubleArray): Double {
    val points = hypervolumePoints(pointsMin, refPoint)
    if (refPoint.size == 2) return hyperarea(points, refPoint[0], refPoint[1])

    val front = nondominated(points).sortedWith(compareBy { it[0] })
    val active = mutableListOf<DoubleArray>()
    var volume = 0.0
    var index = 0
    while (index < front.size) {
        val left = front[index][0]
        do {
            val point = front[index++]
            active.add(doubleArrayOf(point[1], point[2]))
        } while (index < front.size && front[index][0] == left)
        val right = front.getOrNull(index)?.get(0) ?: refPoint[0]
        volume += (right - left) * hyperarea(active, refPoint[1], refPoint[2])
    }
    return volume
}

fun hypervolumeGain(
    samplesMin: Array<DoubleArray>,
    observedMin: Array<DoubleArray>,
    refPoint: DoubleArray
): DoubleArray {
    validateMatrix(samplesMin, refPoint.size, "候选目标")
    val staircase = HypervolumeStaircase(observedMin, refPoint)
    return DoubleArray(samplesMin.size) { staircase.gain(samplesMin[it]) }
}

internal fun objectiveScaling(valuesMin: Array<DoubleArray>): Pair<DoubleArray, DoubleArray> {
    require(valuesMin.isNotEmpty() && valuesMin[0].isNotEmpty()) { "目标归一化需要非空矩阵。" }
    val dimension = valuesMin[0].size
    validateMatrix(valuesMin, dimension, "观测目标")
    val ideal = DoubleArray(dimension) { goal -> valuesMin.minOf { it[goal] } }
    val scale = DoubleArray(dimension) { goal ->
        val span = valuesMin.maxOf { it[goal] } - ideal[goal]
        require(span.isFinite()) { "目标数值跨度过大。" }
        if (span > 0.0) span else max(1.0, abs(ideal[goal]) * .05)
    }
    return ideal to scale
}

private fun validateMatrix(values: Array<DoubleArray>, dimension: Int, label: String) {
    require(values.all { row -> row.size == dimension && row.all(Double::isFinite) }) {
        "${label}列数须一致，且数值必须有限。"
    }
}

private fun toMinimization(values: Array<DoubleArray>, maximize: List<Boolean>): Array<DoubleArray> =
    Array(values.size) { row ->
        DoubleArray(maximize.size) { goal -> if (maximize[goal]) -values[row][goal] else values[row][goal] }
    }

private fun paretoMaskMin(points: Array<DoubleArray>): BooleanArray = BooleanArray(points.size) { index ->
    val point = points[index]
    points.none { other ->
        other !== point && point.indices.all { other[it] <= point[it] } && point.indices.any { other[it] < point[it] }
    }
}

private fun nondominated(points: List<DoubleArray>): List<DoubleArray> {
    val mask = paretoMaskMin(points.toTypedArray())
    return points.filterIndexed { index, _ -> mask[index] }
}

private fun hypervolumePoints(points: Array<DoubleArray>, reference: DoubleArray): List<DoubleArray> {
    require(reference.size in 2..3 && reference.all(Double::isFinite)) { "超体积需要有限的二维或三维参考点。" }
    validateMatrix(points, reference.size, "超体积目标")
    return points.filter { point -> point.indices.all { point[it] < reference[it] } }
}

private fun hyperarea(points: List<DoubleArray>, refX: Double, refY: Double): Double {
    var area = 0.0
    var ceiling = refY
    for (point in points.sortedWith(compareBy<DoubleArray> { it[0] }.thenBy { it[1] })) {
        if (point[1] < ceiling) {
            area += (refX - point[0]) * (ceiling - point[1])
            ceiling = point[1]
        }
    }
    return area
}

private class HypervolumeStaircase(observed: Array<DoubleArray>, reference: DoubleArray) {
    private class Strip(val lower: Double, val upper: Double, val ceiling: Double)
    private class Slab(val lower: Double, val upper: Double, val strips: List<Strip>)

    private val front = nondominated(hypervolumePoints(observed, reference))
    private val strips = if (reference.size == 2) stairs(front, reference[0], reference[1]) else emptyList()
    private val slabs = if (reference.size == 3) {
        val ordered = front.sortedBy { it[0] }
        val edges = listOf(Double.NEGATIVE_INFINITY) + ordered.map { it[0] }.distinct() + reference[0]
        val active = mutableListOf<DoubleArray>()
        var index = 0
        edges.zipWithNext { lower, upper ->
            while (index < ordered.size && ordered[index][0] <= lower) {
                val point = ordered[index++]
                active.add(doubleArrayOf(point[1], point[2]))
            }
            Slab(lower, upper, stairs(active, reference[1], reference[2]))
        }
    } else emptyList()

    fun gain(sample: DoubleArray): Double {
        if (slabs.isEmpty()) return gainArea(strips, sample[0], sample[1])
        var result = 0.0
        for (slab in slabs) {
            val width = slab.upper - max(sample[0], slab.lower)
            if (width > 0.0) result += width * gainArea(slab.strips, sample[1], sample[2])
        }
        return result
    }

    private fun gainArea(strips: List<Strip>, x: Double, y: Double): Double {
        var result = 0.0
        for (strip in strips) {
            val width = strip.upper - max(x, strip.lower)
            if (width > 0.0 && y < strip.ceiling) result += width * (strip.ceiling - y)
        }
        return result
    }

    private fun stairs(points: List<DoubleArray>, refX: Double, refY: Double): List<Strip> = buildList {
        var left = Double.NEGATIVE_INFINITY
        var ceiling = refY
        for (point in points.sortedWith(compareBy<DoubleArray> { it[0] }.thenBy { it[1] })) {
            if (point[1] < ceiling) {
                add(Strip(left, point[0], ceiling))
                left = point[0]
                ceiling = point[1]
            }
        }
        add(Strip(left, refX, ceiling))
    }
}

class FeatureSpace(featureSpecs: List<FeatureSpec>) {
    val specs: Map<String, FeatureSpec> = featureSpecs.associateBy { it.name }
    val continuous: Map<String, Pair<Double, Double>> = featureSpecs.filterIsInstance<FeatureSpec.Continuous>()
        .associate { it.name to (it.low to it.high) }
    val categorical: Map<String, List<String>> = featureSpecs.filterIsInstance<FeatureSpec.Categorical>()
        .associate { spec -> spec.name to spec.choices.distinctBy(::categoryToken) }

    private val encodings = categorical.mapValues { (_, choices) -> CategoryEncoding(choices) }
    private val encodedSize = continuous.size + encodings.values.sumOf { it.size }

    init {
        require(specs.isNotEmpty() && specs.size == featureSpecs.size && specs.keys.none(String::isBlank)) {
            "制剂因子名必须非空且不重复。"
        }
        require(continuous.values.all { (low, high) -> low.isFinite() && high >= low && (high - low).isFinite() }) {
            "连续因子需要有序且有限的上下界。"
        }
        require(categorical.values.all(List<String>::isNotEmpty)) { "分类因子需要非空文本选项。" }
    }

    fun encode(rows: List<Map<String, Any>>): Array<DoubleArray> = Array(rows.size) { index ->
        val row = rows[index]
        val result = DoubleArray(encodedSize)
        var offset = 0
        for ((name, spec) in specs) {
            when (spec) {
                is FeatureSpec.Continuous -> result[offset++] = continuousValue(row, name)
                is FeatureSpec.Categorical -> {
                    val coded = encodings.getValue(name).encode(categoryValue(row, name))
                    coded.copyInto(result, offset)
                    offset += coded.size
                }
            }
        }
        result
    }

    fun designCoordinates(rows: List<Map<String, Any>>): Array<DoubleArray> = Array(rows.size) { index ->
        val row = rows[index]
        val result = DoubleArray(specs.size)
        var offset = 0
        for ((name, bounds) in continuous) {
            val (low, high) = bounds
            result[offset++] = (continuousValue(row, name) - low) / (if (high > low) high - low else 1.0)
        }
        for ((name, encoding) in encodings) result[offset++] = encoding.label(categoryValue(row, name))
        result
    }

    fun factorDifferences(designs: Array<DoubleArray>, design: DoubleArray): Array<DoubleArray> {
        validateMatrix(designs, specs.size, "制剂坐标")
        require(design.size == specs.size && design.all(Double::isFinite)) { "制剂坐标须与因子数量一致且有限。" }
        return Array(designs.size) { row ->
            DoubleArray(specs.size) { column ->
                if (column < continuous.size) abs(designs[row][column] - design[column])
                else if (designs[row][column] == design[column]) 0.0 else 1.0
            }
        }
    }

    fun distances(first: Array<DoubleArray>, second: Array<DoubleArray>): Array<DoubleArray> {
        validateMatrix(first, specs.size, "制剂坐标")
        validateMatrix(second, specs.size, "制剂坐标")
        return Array(first.size) { row -> DoubleArray(second.size) { col -> distance(first[row], second[col]) } }
    }

    internal fun distance(first: DoubleArray, second: DoubleArray): Double {
        var squared = 0.0
        for (index in 0 until continuous.size) {
            val difference = first[index] - second[index]
            squared += difference * difference
        }
        for (index in continuous.size until specs.size) if (first[index] != second[index]) squared += 1.0
        return sqrt(squared)
    }

    fun candidatePool(
        history: List<Map<String, Any>>,
        paretoMask: BooleanArray,
        rng: Random = Random(42),
        allowedChoices: Map<String, List<String>> = emptyMap()
    ): List<Map<String, Any>> {
        require(allowedChoices.keys.all(categorical::containsKey)) { "候选约束必须引用已有的分类因子。" }
        val categories = categorical.mapValues { (name, choices) ->
            val allowed = allowedChoices[name]?.map(::categoryToken)?.toSet()
            choices.filter { allowed == null || categoryToken(it) in allowed }.also {
                require(it.isNotEmpty()) { "分类因子 $name 没有满足约束的选项。" }
            }
        }
        val varying = continuous.filterValues { (low, high) -> high > low }
        val combinations = categories.values.fold(1L) { count, choices -> minOf(4097L, count * choices.size) }
        if (varying.isEmpty() && combinations <= 4096L) {
            val fixed = continuous.mapValues { (_, bounds) -> bounds.first }
            return categories.entries.fold(listOf<Map<String, Any>>(fixed)) { rows, (name, choices) ->
                rows.flatMap { row -> choices.map { choice -> row + (name to choice) } }
            }
        }

        require(paretoMask.size == history.size && paretoMask.any { it }) { "局部采样需要与历史表对应的非空 Pareto 前沿。" }
        val anchors = history.filterIndexed { index, _ -> paretoMask[index] }
        val localAnchors = List(512) { anchors[rng.nextInt(anchors.size)] }
        val global = List(1536) { linkedMapOf<String, Any>() }
        val local = List(localAnchors.size) { linkedMapOf<String, Any>() }
        for ((name, bounds) in continuous) {
            val (low, high) = bounds
            val span = high - low
            val strata = if (span > 0.0) global.indices.shuffled(rng) else emptyList()
            global.forEachIndexed { index, row ->
                row[name] = if (span == 0.0) low else low + (strata[index] + rng.nextDouble()) * span / global.size
            }
            local.forEachIndexed { index, row ->
                row[name] = (continuousValue(localAnchors[index], name) + rng.nextGaussian() * .10 * span).coerceIn(low, high)
            }
        }
        for ((name, choices) in categories) {
            val shuffled = List(global.size) { choices[it % choices.size] }.shuffled(rng)
            val byToken = choices.associateBy(::categoryToken)
            global.forEachIndexed { index, row -> row[name] = shuffled[index] }
            local.forEachIndexed { index, row ->
                val anchor = byToken[categoryToken(categoryValue(localAnchors[index], name))]
                row[name] = if (anchor != null && rng.nextDouble() < .75) anchor else choices[rng.nextInt(choices.size)]
            }
        }
        return (global + local).distinct()
    }

    private fun continuousValue(row: Map<String, Any>, name: String): Double {
        val value = (row[name] as? Number)?.toDouble()
        val (low, high) = continuous.getValue(name)
        require(value != null && value.isFinite() && value in low..high) { "连续因子 $name 须为 [$low, $high] 内的有限数值。" }
        return value
    }

    private fun categoryValue(row: Map<String, Any>, name: String): String =
        row[name] as? String ?: throw IllegalArgumentException("分类因子 $name 须为非空文本。")

    private class CategoryEncoding(choices: List<String>) {
        private val registered = choices.map(::categoryToken)
        private val records = choices.map(::getAdjuvant)
        private val known = records.filterNotNull().map(::descriptors)
        private val center = if (known.isEmpty()) DoubleArray(0) else DoubleArray(4) { col -> known.map { it[col] }.average() }
        private val other = registered.filterIndexed { index, _ -> records[index] == null }
        val size = center.size + other.size
        private val labels = registered.withIndex().associate { (index, token) -> token to index.toDouble() }
        private val codes = registered.indices.associate { index ->
            val token = registered[index]
            val indicator = other.indexOf(token)
            val code = (records[index]?.let(::descriptors) ?: center).copyOf(size)
            if (indicator >= 0) code[center.size + indicator] = 1.0
            token to code
        }

        fun encode(raw: String): DoubleArray = codes[categoryToken(raw)] ?: run {
            val values = if (center.isNotEmpty()) getAdjuvant(raw)?.let(::descriptors) ?: center else center
            values.copyOf(size)
        }

        fun label(raw: String): Double {
            val token = categoryToken(raw)
            return labels[token] ?: run {
                val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
                val number = (0 until 6).fold(0L) { hash, index -> (hash shl 8) + (digest[index].toInt() and 255) }
                -1.0 - number
            }
        }
    }
}

private fun categoryToken(value: String): String {
    require(value.isNotBlank()) { "分类因子须为非空文本。" }
    return getAdjuvant(value)?.key ?: CATEGORY_WHITESPACE.replace(value.trim().lowercase(Locale.ROOT), " ")
}

private val CATEGORY_WHITESPACE = Regex("[\\s\\p{Z}]+")

private fun descriptors(adjuvant: Adjuvant): DoubleArray =
    doubleArrayOf(adjuvant.hlb, adjuvant.surfaceTensionMnM, adjuvant.cmcMgL, adjuvant.ecoScore)

private fun <T> Iterable<T>.shuffled(rng: Random): List<T> = toMutableList().also { java.util.Collections.shuffle(it, rng) }

internal class ColumnScaler(training: Array<DoubleArray>) {
    private val constant = BooleanArray(training[0].size) { column -> training.all { it[column] == training[0][column] } }
    private val means = DoubleArray(training[0].size) { column ->
        if (constant[column]) training[0][column] else training.sumOf { it[column] } / training.size
    }
    private val scales = DoubleArray(means.size) { column ->
        val variance = training.sumOf { square(it[column] - means[column]) } / training.size
        val tolerance = training.size * Math.ulp(1.0)
        val errorBound = tolerance * variance + square(tolerance * means[column])
        if (constant[column] || variance <= errorBound) 1.0 else sqrt(variance)
    }

    fun transform(rows: Array<DoubleArray>): Array<DoubleArray> = Array(rows.size) { transform(rows[it]) }

    fun transform(row: DoubleArray): DoubleArray = DoubleArray(means.size) { (row[it] - means[it]) / scales[it] }
}

private fun square(value: Double): Double = value * value

private fun dot(first: DoubleArray, second: DoubleArray): Double {
    var sum = 0.0
    for (index in first.indices) sum += first[index] * second[index]
    return sum
}

private fun squaredDistance(first: DoubleArray, second: DoubleArray): Double {
    var sum = 0.0
    for (index in first.indices) sum += square(first[index] - second[index])
    return sum
}

private fun cholesky(matrix: Array<DoubleArray>): Array<DoubleArray>? {
    val lower = Array(matrix.size) { DoubleArray(matrix.size) }
    var jitter = 0.0
    repeat(8) {
        var positive = true
        for (row in lower.indices) {
            for (column in 0..row) {
                var residual = matrix[row][column]
                for (k in 0 until column) residual -= lower[row][k] * lower[column][k]
                if (row == column) {
                    residual += jitter
                    if (!(residual > 0.0 && residual.isFinite())) {
                        positive = false
                        break
                    }
                    lower[row][column] = sqrt(residual)
                } else {
                    lower[row][column] = residual / lower[column][column]
                }
            }
            if (!positive) break
        }
        if (positive) return lower
        jitter = if (jitter == 0.0) 1e-10 else jitter * 10.0
    }
    return null
}

private fun forwardSolve(lower: Array<DoubleArray>, rhs: DoubleArray): DoubleArray {
    val result = DoubleArray(rhs.size)
    for (row in rhs.indices) {
        var value = rhs[row]
        for (column in 0 until row) value -= lower[row][column] * result[column]
        result[row] = value / lower[row][row]
    }
    return result
}

private fun choleskySolve(lower: Array<DoubleArray>, rhs: DoubleArray): DoubleArray {
    val result = forwardSolve(lower, rhs)
    for (row in result.indices.reversed()) {
        var value = result[row]
        for (column in row + 1 until result.size) value -= lower[column][row] * result[column]
        result[row] = value / lower[row][row]
    }
    return result
}

internal fun solvePositiveDefinite(matrix: Array<DoubleArray>, rhs: DoubleArray): DoubleArray {
    val lower = checkNotNull(cholesky(matrix)) { "正定线性方程分解失败。" }
    return choleskySolve(lower, rhs)
}

class GaussianProcessRegressor(
    private val normalizeY: Boolean = true,
    private val randomState: Long = 42L,
    private val optimizerRestarts: Int = 3,
    private val optimizerIterations: Int = 75
) {
    private data class Kernel(val amplitude: Double, val lengthScale: Double, val noiseLevel: Double) {
        fun signal(squareDistance: Double): Double {
            val a = sqrt(5.0 * squareDistance) / lengthScale
            return if (a < 745.0) amplitude * (1 + a + a * a / 3.0) * exp(-a) else 0.0
        }
    }

    private data class Likelihood(val value: Double, val gradient: DoubleArray)
    private data class State(
        val training: Array<DoubleArray>,
        val kernel: Kernel,
        val lower: Array<DoubleArray>,
        val alpha: DoubleArray,
        val targetMean: Double,
        val targetScale: Double,
        val logMarginalLikelihood: Double
    )

    private var state: State? = null
    val logMarginalLikelihood: Double get() = fittedState().logMarginalLikelihood
    val kernelParameters: DoubleArray get() = fittedState().kernel.let { doubleArrayOf(it.amplitude, it.lengthScale, it.noiseLevel) }

    init {
        require(optimizerRestarts >= 0 && optimizerIterations >= 0) { "核参数优化次数不能为负。" }
    }

    fun fit(x: Array<DoubleArray>, y: DoubleArray): GaussianProcessRegressor {
        require(x.size >= 2 && x.size == y.size && x[0].isNotEmpty() && y.all(Double::isFinite)) {
            "高斯过程需要至少两条对应的有限观测。"
        }
        validateMatrix(x, x[0].size, "高斯过程特征")
        val targetMean = if (normalizeY) y.average() else 0.0
        val deviation = sqrt(y.sumOf { square(it - targetMean) } / y.size)
        val targetScale = if (normalizeY && deviation > 2.2e-15) deviation else 1.0
        require(targetMean.isFinite() && targetScale.isFinite()) { "高斯过程目标数值跨度过大。" }
        val target = DoubleArray(y.size) { (y[it] - targetMean) / targetScale }
        val training = Array(x.size) { x[it].copyOf() }
        val distances = Array(x.size) { row -> DoubleArray(x.size) { column -> squaredDistance(x[row], x[column]) } }
        val rng = Random(randomState)
        var parameters = doubleArrayOf(0.0, 0.0, ln(.001))
        var bestValue = Double.POSITIVE_INFINITY
        repeat(optimizerRestarts + 1) { attempt ->
            val start = if (attempt == 0) parameters else DoubleArray(3) { lowerBound + rng.nextDouble() * (upperBound - lowerBound) }
            val (trial, likelihood) = optimize(start, distances, target)
            if (likelihood < bestValue) {
                bestValue = likelihood
                parameters = trial
            }
        }
        check(bestValue.isFinite()) { "高斯过程核参数拟合未得到有限似然。" }
        val kernel = kernel(parameters)
        val lower = checkNotNull(cholesky(covariance(distances, kernel))) { "高斯过程协方差矩阵分解失败。" }
        state = State(training, kernel, lower, choleskySolve(lower, target), targetMean, targetScale, -bestValue)
        return this
    }

    fun predict(x: Array<DoubleArray>): Pair<DoubleArray, DoubleArray> {
        val value = project(x)
        return value.means to DoubleArray(value.variances.size) { sqrt(value.variances[it]) }
    }

    fun predictMean(x: Array<DoubleArray>): DoubleArray {
        val fitted = fittedState()
        validateMatrix(x, fitted.training[0].size, "高斯过程特征")
        return DoubleArray(x.size) { fitted.targetMean + fitted.targetScale * dot(cross(fitted, x[it]), fitted.alpha) }
    }

    internal class Projection(val means: DoubleArray, val variances: DoubleArray, val vectors: Array<DoubleArray>)

    internal fun project(x: Array<DoubleArray>): Projection {
        val fitted = fittedState()
        validateMatrix(x, fitted.training[0].size, "高斯过程特征")
        val means = DoubleArray(x.size)
        val variances = DoubleArray(x.size)
        val vectors = Array(x.size) { index ->
            val cross = cross(fitted, x[index])
            val vector = forwardSolve(fitted.lower, cross)
            means[index] = fitted.targetMean + fitted.targetScale * dot(cross, fitted.alpha)
            val variance = fitted.kernel.amplitude + fitted.kernel.noiseLevel - dot(vector, vector)
            variances[index] = max(0.0, variance) * square(fitted.targetScale)
            vector
        }
        return Projection(means, variances, vectors)
    }

    internal fun predictiveCovariance(
        first: DoubleArray,
        second: DoubleArray,
        projectionFirst: DoubleArray,
        projectionSecond: DoubleArray
    ): Double {
        val fitted = fittedState()
        val kernel = fitted.kernel.signal(squaredDistance(first, second))
        return (kernel - dot(projectionFirst, projectionSecond)) * square(fitted.targetScale)
    }

    private fun fittedState(): State = checkNotNull(state) { "请先拟合高斯过程。" }

    private fun cross(fitted: State, sample: DoubleArray): DoubleArray = DoubleArray(fitted.training.size) {
        fitted.kernel.signal(squaredDistance(fitted.training[it], sample))
    }

    private fun kernel(parameters: DoubleArray): Kernel = Kernel(exp(parameters[0]), exp(parameters[1]), exp(parameters[2]))

    private fun covariance(distances: Array<DoubleArray>, kernel: Kernel): Array<DoubleArray> = Array(distances.size) { row ->
        DoubleArray(distances.size) { column ->
            if (row == column) kernel.amplitude + kernel.noiseLevel + 1e-10 else kernel.signal(distances[row][column])
        }
    }

    private fun likelihood(parameters: DoubleArray, distances: Array<DoubleArray>, target: DoubleArray): Likelihood {
        val kernel = kernel(parameters)
        val covariance = covariance(distances, kernel)
        val lower = cholesky(covariance) ?: return Likelihood(Double.POSITIVE_INFINITY, DoubleArray(3))
        val alpha = choleskySolve(lower, target)
        val value = .5 * dot(target, alpha) + lower.indices.sumOf { ln(lower[it][it]) } + target.size * HALF_LOG_TWO_PI
        val gradient = DoubleArray(3)
        for (column in target.indices) {
            val inverseColumn = choleskySolve(lower, DoubleArray(target.size).also { it[column] = 1.0 })
            val diagonal = .5 * (inverseColumn[column] - square(alpha[column]))
            gradient[0] += diagonal * kernel.amplitude
            gradient[2] += diagonal * kernel.noiseLevel
            for (row in column + 1 until target.size) {
                val weight = inverseColumn[row] - alpha[row] * alpha[column]
                val a = sqrt(5.0 * distances[row][column]) / kernel.lengthScale
                val lengthDerivative = if (a < 745.0) kernel.amplitude * a * a * (1 + a) * exp(-a) / 3.0 else 0.0
                gradient[0] += weight * covariance[row][column]
                gradient[1] += weight * lengthDerivative
            }
        }
        return Likelihood(value, gradient)
    }

    // BFGS in log hyperparameter space with projected gradients and bounded line search.
    private fun optimize(start: DoubleArray, distances: Array<DoubleArray>, target: DoubleArray): Pair<DoubleArray, Double> {
        var point = start
        var fit = likelihood(point, distances, target)
        var inverseHessian = identity()
        repeat(optimizerIterations) {
            val projected = DoubleArray(3) { index ->
                val gradient = fit.gradient[index]
                if ((point[index] <= lowerBound && gradient > 0) || (point[index] >= upperBound && gradient < 0)) 0.0 else gradient
            }
            if (projected.maxOf(::abs) <= 1e-5) return point to fit.value
            val direction = DoubleArray(3) { index ->
                val value = -dot(inverseHessian[index], projected)
                if (projected[index] == 0.0) 0.0 else value
            }
            var trial = lineSearch(point, fit, direction, distances, target)
            if (trial == null) {
                inverseHessian = identity()
                trial = lineSearch(point, fit, DoubleArray(3) { -projected[it] }, distances, target)
                    ?: return point to fit.value
            }
            val (next, result) = trial
            val step = DoubleArray(3) { index -> next[index] - point[index] }
            val delta = DoubleArray(3) { index -> result.gradient[index] - fit.gradient[index] }
            val curvature = dot(delta, step)
            if (curvature > 1e-12) {
                val gh = DoubleArray(3) { index -> dot(inverseHessian[index], delta) }
                val coefficient = (curvature + dot(delta, gh)) / square(curvature)
                for (row in 0..2) for (column in 0..2) {
                    inverseHessian[row][column] += coefficient * step[row] * step[column] -
                        (gh[row] * step[column] + step[row] * gh[column]) / curvature
                }
            }
            val tolerance = 1e-9 * max(1.0, abs(fit.value))
            if (fit.value - result.value < tolerance) return next to result.value
            point = next
            fit = result
        }
        return point to fit.value
    }

    private fun lineSearch(
        point: DoubleArray,
        fit: Likelihood,
        direction: DoubleArray,
        distances: Array<DoubleArray>,
        target: DoubleArray
    ): Pair<DoubleArray, Likelihood>? {
        var size = min(1.0, 3.0 / direction.maxOf(::abs))
        repeat(22) {
            val next = DoubleArray(3) { index -> (point[index] + size * direction[index]).coerceIn(lowerBound, upperBound) }
            val directional = point.indices.sumOf { (next[it] - point[it]) * fit.gradient[it] }
            if (directional < 0.0) {
                val result = likelihood(next, distances, target)
                if (result.value <= fit.value + 1e-4 * directional) return next to result
            }
            size *= .5
        }
        return null
    }

    private fun identity(): Array<DoubleArray> = Array(3) { row -> DoubleArray(3) { column -> if (row == column) 1.0 else 0.0 } }

    private companion object {
        val lowerBound = ln(1e-5)
        val upperBound = ln(1e5)
        const val HALF_LOG_TWO_PI = .9189385332046727
    }
}

class MultiObjectiveBayesianOptimizer(
    featureSpecs: List<FeatureSpec>,
    objectiveCols: List<String>,
    maximize: List<Boolean>? = null,
    private val acquisition: String = "ehvi_mc",
    private val randomState: Long = 42L
) {
    val space = FeatureSpace(featureSpecs)
    val objectiveCols = objectiveCols.toList()
    val maximize = maximize?.toList() ?: objectiveCols.map { it in maxObjectives }

    private data class Scaling(val ideal: DoubleArray, val scale: DoubleArray, val observed: Array<DoubleArray>)
    private data class Training(
        val features: List<Map<String, Any>>,
        val targets: Array<DoubleArray>,
        val x: Array<DoubleArray>,
        val scaler: ColumnScaler,
        val scaling: Scaling,
        val models: List<GaussianProcessRegressor>
    )

    private var training: Training? = null
    private val reference = DoubleArray(objectiveCols.size) { 1.1 }

    init {
        require(objectiveCols.size in 2..3 && objectiveCols.distinct().size == objectiveCols.size &&
            objectiveCols.none(String::isBlank) && this.maximize.size == objectiveCols.size
        ) { "请指定两个或三个不同的目标及相应优化方向。" }
        require(objectiveCols.none(space.specs::containsKey)) { "优化目标和制剂因子须使用不同列。" }
        require(acquisition in listOf("ehvi_mc", "parego")) { "采集函数仅支持 ehvi_mc 或 parego。" }
    }

    fun fit(dataset: FormulationDataset): MultiObjectiveBayesianOptimizer = fit(datasetRows(dataset))

    fun fit(rows: List<Map<String, Any>>): MultiObjectiveBayesianOptimizer {
        require(rows.size >= 2) { "高斯过程需要至少两条已观测试验。" }
        val features = rows.map { row -> row.filterKeys(space.specs::containsKey) }
        val targets = targets(rows)
        val encoded = space.encode(features)
        val scaler = ColumnScaler(encoded)
        val x = scaler.transform(encoded)
        val rng = Random(randomState)
        training = Training(features, targets, x, scaler, scaling(targets), fitGoals(x, targets, rng))
        return this
    }

    fun selectFromPool(observed: List<Map<String, Any>>, candidateFeatures: List<Map<String, Any>>): Int {
        require(candidateFeatures.isNotEmpty()) { "候选试验池为空。" }
        fit(observed)
        val fitted = fittedTraining()
        val candidates = fitted.scaler.transform(space.encode(candidateFeatures))
        return selectScaledPool(fitted.x, fitted.targets, candidates, fitted.scaling, fitted.models)
    }

    internal fun selectFromEncodedPool(
        observedEncoded: Array<DoubleArray>,
        observedTargets: Array<DoubleArray>,
        candidateEncoded: Array<DoubleArray>
    ): Int {
        require(observedEncoded.size >= 2 && observedEncoded.size == observedTargets.size) { "至少需要两条对应的已观测试验。" }
        require(candidateEncoded.isNotEmpty()) { "候选试验池为空。" }
        val dimension = observedEncoded[0].size
        validateMatrix(observedEncoded, dimension, "已观察试验因子")
        validateMatrix(candidateEncoded, dimension, "候选试验因子")
        validateMatrix(observedTargets, objectiveCols.size, "已观察优化目标")
        val scaler = ColumnScaler(observedEncoded)
        val observed = scaler.transform(observedEncoded)
        val candidates = scaler.transform(candidateEncoded)
        return selectScaledPool(observed, observedTargets, candidates, scaling(observedTargets))
    }

    private fun selectScaledPool(
        observed: Array<DoubleArray>,
        targets: Array<DoubleArray>,
        candidates: Array<DoubleArray>,
        scaling: Scaling,
        models: List<GaussianProcessRegressor>? = null
    ): Int {
        val rng = Random(randomState)
        val scores = if (acquisition == "parego") {
            paregoScores(candidates, observed, scaling.observed, rng, fast = models == null)
        } else {
            val projections = (models ?: fitGoals(observed, targets, rng, fast = true)).map { it.project(candidates) }
            val mean = predictionMeans(projections, scaling)
            val variance = Array(projections.size) { projections[it].variances }
            val staircase = HypervolumeStaircase(scaling.observed, reference)
            val draws = normalDraws(rng)
            DoubleArray(candidates.size) { sample ->
                expectedHypervolume(mean[sample], normalizedSpread(variance, sample, scaling.scale), draws, staircase)
            }
        }
        return scores.indices.maxBy { scores[it] }
    }

    fun suggest(
        dataset: FormulationDataset,
        batchSize: Int = 3,
        autoExcludeHighRisk: Boolean = true,
        allowSilicone: Boolean = true,
        manualExcludedCategories: Set<String> = emptySet(),
        allowedChoices: Map<String, List<String>> = emptyMap()
    ): OptimizationResult = suggest(datasetRows(dataset), batchSize, autoExcludeHighRisk, allowSilicone, manualExcludedCategories, allowedChoices)

    fun suggest(
        rows: List<Map<String, Any>>,
        batchSize: Int = 3,
        autoExcludeHighRisk: Boolean = true,
        allowSilicone: Boolean = true,
        manualExcludedCategories: Set<String> = emptySet(),
        allowedChoices: Map<String, List<String>> = emptyMap()
    ): OptimizationResult {
        require(batchSize in 1..5) { "每批建议试验数须为 1 至 5。" }
        val constraints = constrainedChoices(autoExcludeHighRisk, allowSilicone, manualExcludedCategories, allowedChoices)
        fit(rows)
        val fitted = fittedTraining()
        val rng = Random(randomState)
        val mask = computeParetoMask(fitted.targets, maximize)
        val pool = space.candidatePool(fitted.features, mask, rng, constraints)
        val coordinates = space.designCoordinates(pool)
        val history = space.designCoordinates(fitted.features)
        val available = BooleanArray(pool.size) { index -> history.all { space.distance(coordinates[index], it) >= .035 } }
        require(available.count { it } >= batchSize) { "与历史试验保持足够间距的候选不足，请减少批量或调整约束。" }

        val x = fitted.scaler.transform(space.encode(pool))
        val projections = fitted.models.map { it.project(x) }
        val predictions = predictionMeans(projections, fitted.scaling)
        val variances = Array(projections.size) { projections[it].variances.copyOf() }
        val conditionedFactors = List(projections.size) { mutableListOf<DoubleArray>() }
        val draws = normalDraws(rng)
        val initialStaircase = HypervolumeStaircase(fitted.scaling.observed, reference)
        var staircase = initialStaircase
        var observed = fitted.scaling.observed
        val penalty = DoubleArray(pool.size) { 1.0 }
        val selected = mutableListOf<Int>()
        val recommendations = buildList {
            repeat(batchSize) { step ->
                val scores = if (acquisition == "ehvi_mc") {
                    DoubleArray(pool.size) { index ->
                        if (!available[index]) 0.0 else expectedHypervolume(
                            predictions[index], normalizedSpread(variances, index, fitted.scaling.scale), draws, staircase
                        )
                    }
                } else {
                    val augmentedX = fitted.x + selected.map { x[it] }.toTypedArray()
                    val augmentedY = observed + selected.map { predictions[it] }.toTypedArray()
                    paregoScores(x, augmentedX, augmentedY, rng)
                }
                val best = pool.indices.filter { available[it] }.maxByOrNull { scores[it] * penalty[it] }
                    ?: throw IllegalArgumentException("候选点间距不足，无法选满本批试验。")
                selected.add(best)
                val mean = objectiveCols.indices.associate { goal -> objectiveCols[goal] to projections[goal].means[best] }
                val std = objectiveCols.indices.associate { goal -> objectiveCols[goal] to sqrt(projections[goal].variances[best]) }
                val originalSpread = DoubleArray(projections.size) { goal ->
                    sqrt(projections[goal].variances[best]) / fitted.scaling.scale[goal]
                }
                val nonDominatedProb = probabilityOfGain(predictions[best], originalSpread, draws, initialStaircase)
                add(OptimizationRecommendation(pool[best].toMap(), mean, std, scores[best], nonDominatedProb))

                if (step + 1 < batchSize) {
                    for (index in pool.indices) {
                        val distance = space.distance(coordinates[index], coordinates[best])
                        available[index] = available[index] && distance >= .10
                        penalty[index] *= -expm1(-.5 * square(distance / .20))
                    }
                    if (acquisition == "ehvi_mc") {
                        conditionVariances(x, best, fitted.models, projections, variances, conditionedFactors)
                        observed += predictions[best]
                        staircase = HypervolumeStaircase(observed, reference)
                    }
                }
            }
        }
        val physicalReference = DoubleArray(reference.size) { fitted.scaling.ideal[it] + reference[it] * fitted.scaling.scale[it] }
        return OptimizationResult(
            recommendations, mask.toList(), physicalReference.toList(),
            computeHypervolume(toMinimization(fitted.targets, maximize), physicalReference), featureImportance(fitted, rng)
        )
    }

    fun featureImportance(): Map<String, Map<String, Double>> = featureImportance(fittedTraining(), Random(randomState))

    fun predictSurface(
        featureX: String,
        featureY: String,
        fixedValues: Map<String, Any> = emptyMap(),
        targetCol: String,
        gridSize: Int = 25
    ): PredictionSurface {
        val fitted = fittedTraining()
        require(featureX != featureY && featureX in space.continuous && featureY in space.continuous) {
            "预测响应面需要两个不同的连续因子。"
        }
        require(targetCol in objectiveCols && gridSize >= 2 && gridSize.toLong() * gridSize <= Int.MAX_VALUE) {
            "目标须已拟合，且网格边长必须至少为 2。"
        }
        require(fixedValues.keys.all(space.specs::containsKey)) { "响应面固定参数含未知因子。" }
        val defaults = linkedMapOf<String, Any>()
        for (name in space.continuous.keys) {
            val values = fitted.features.map { (it.getValue(name) as Number).toDouble() }.sorted()
            val middle = values.size / 2
            defaults[name] = if (values.size % 2 == 1) values[middle] else values[middle - 1] / 2 + values[middle] / 2
        }
        for ((name, choices) in space.categorical) {
            val values = fitted.features.map { it.getValue(name) as String }
            val counts = values.groupingBy { it }.eachCount()
            defaults[name] = counts.keys.sorted().maxBy { counts.getValue(it) }
            fixedValues[name]?.let { value ->
                require(value is String && categoryToken(value) in (choices + values).map(::categoryToken)) {
                    "响应面因子 $name 的固定分类未注册。"
                }
            }
        }
        defaults.putAll(fixedValues)
        fun axis(feature: String): List<Double> {
            val (low, high) = space.continuous.getValue(feature)
            return List(gridSize) { index ->
                if (index == gridSize - 1) high else low + (high - low) * (index.toDouble() / (gridSize - 1))
            }
        }
        val x = axis(featureX)
        val y = axis(featureY)
        val rows = y.flatMap { row -> x.map { column -> defaults + mapOf(featureX to column, featureY to row) } }
        val predictions = fitted.models[objectiveCols.indexOf(targetCol)].predictMean(fitted.scaler.transform(space.encode(rows)))
        return PredictionSurface(x, y, predictions.toList().chunked(gridSize))
    }

    private fun datasetRows(dataset: FormulationDataset): List<Map<String, Any>> = dataset.rows.map { it.params + it.objectives }

    private fun fittedTraining(): Training = checkNotNull(training) { "请先拟合优化模型。" }

    private fun targets(rows: List<Map<String, Any>>): Array<DoubleArray> = Array(rows.size) { index ->
        DoubleArray(objectiveCols.size) { goal ->
            val name = objectiveCols[goal]
            val value = (rows[index][name] as? Number)?.toDouble()
            require(value != null && value.isFinite()) { "优化目标 $name 缺失或不是有限数值。" }
            value
        }
    }

    private fun scaling(target: Array<DoubleArray>): Scaling {
        val minimized = toMinimization(target, maximize)
        val (ideal, scale) = objectiveScaling(minimized)
        val normalized = Array(minimized.size) { index ->
            DoubleArray(scale.size) { goal -> (minimized[index][goal] - ideal[goal]) / scale[goal] }
        }
        return Scaling(ideal, scale, normalized)
    }

    private fun fitGoals(
        x: Array<DoubleArray>,
        targets: Array<DoubleArray>,
        rng: Random,
        fast: Boolean = false
    ): List<GaussianProcessRegressor> = List(objectiveCols.size) { goal ->
        fitGp(x, DoubleArray(targets.size) { targets[it][goal] }, rng, fast)
    }

    private fun fitGp(x: Array<DoubleArray>, y: DoubleArray, rng: Random, fast: Boolean): GaussianProcessRegressor =
        GaussianProcessRegressor(randomState = rng.nextLong(), optimizerRestarts = if (fast) 0 else 3,
            optimizerIterations = if (fast) 24 else 75).fit(x, y)

    private fun predictionMeans(projections: List<GaussianProcessRegressor.Projection>, scaling: Scaling): Array<DoubleArray> =
        Array(projections[0].means.size) { index ->
            DoubleArray(projections.size) { goal ->
                val value = projections[goal].means[index] * (if (maximize[goal]) -1 else 1)
                (value - scaling.ideal[goal]) / scaling.scale[goal]
            }
        }

    private fun normalizedSpread(variances: Array<DoubleArray>, index: Int, scale: DoubleArray): DoubleArray =
        DoubleArray(variances.size) { goal -> sqrt(variances[goal][index]) / scale[goal] }

    private fun normalDraws(rng: Random): Array<DoubleArray> {
        val first = Array(32) { DoubleArray(objectiveCols.size) { rng.nextGaussian() } }
        return first + Array(32) { index -> DoubleArray(objectiveCols.size) { goal -> -first[index][goal] } }
    }

    private fun expectedHypervolume(
        mean: DoubleArray,
        spread: DoubleArray,
        draws: Array<DoubleArray>,
        staircase: HypervolumeStaircase
    ): Double {
        val sample = DoubleArray(mean.size)
        var gain = 0.0
        for (draw in draws) {
            for (goal in mean.indices) sample[goal] = mean[goal] + spread[goal] * draw[goal]
            gain += staircase.gain(sample)
        }
        return gain / draws.size
    }

    private fun probabilityOfGain(
        mean: DoubleArray,
        spread: DoubleArray,
        draws: Array<DoubleArray>,
        staircase: HypervolumeStaircase
    ): Double = draws.count { draw ->
        staircase.gain(DoubleArray(mean.size) { goal -> mean[goal] + spread[goal] * draw[goal] }) > 0.0
    }.toDouble() / draws.size

    private fun conditionVariances(
        x: Array<DoubleArray>,
        best: Int,
        models: List<GaussianProcessRegressor>,
        projections: List<GaussianProcessRegressor.Projection>,
        variances: Array<DoubleArray>,
        factors: List<MutableList<DoubleArray>>
    ) {
        for ((goal, model) in models.withIndex()) {
            val vectors = projections[goal].vectors
            val variance = variances[goal]
            val divisor = sqrt(max(variance[best], 1e-24))
            val factor = DoubleArray(x.size) { index ->
                val cross = if (index == best) variance[best] else {
                    val base = model.predictiveCovariance(x[index], x[best], vectors[index], vectors[best])
                    base - factors[goal].sumOf { it[index] * it[best] }
                }
                cross / divisor
            }
            factors[goal].add(factor)
            for (index in x.indices) variance[index] = max(0.0, variance[index] - square(factor[index]))
        }
    }

    private fun paregoScores(
        x: Array<DoubleArray>,
        observedX: Array<DoubleArray>,
        observedY: Array<DoubleArray>,
        rng: Random,
        fast: Boolean = false
    ): DoubleArray {
        val weights = DoubleArray(objectiveCols.size) { -ln(1.0 - rng.nextDouble()) }
        val weightSum = weights.sum()
        for (goal in weights.indices) weights[goal] = if (weightSum > 0.0) weights[goal] / weightSum else 1.0 / weights.size
        val scalar = DoubleArray(observedY.size) { index ->
            val row = observedY[index]
            weights.indices.maxOf { row[it] * weights[it] } + .05 * dot(row, weights)
        }
        val (mean, std) = fitGp(observedX, scalar, rng, fast).predict(x)
        val best = scalar.min()
        return DoubleArray(x.size) { index ->
            val deviation = max(std[index], 1e-12)
            val improvement = best - mean[index]
            val z = improvement / deviation
            max(0.0, improvement * standardNormalCdf(z) + deviation * exp(-.5 * z * z) * .3989422804014327)
        }
    }

    private fun featureImportance(fitted: Training, rng: Random): Map<String, Map<String, Double>> {
        val base = fitted.models.map { it.predictMean(fitted.x) }
        val weights = space.specs.keys.associateWith { name ->
            val values = fitted.features.map { it.getValue(name) }
            val permutations = List(4) { values.shuffled(rng) }
            val rows = permutations.flatMap { permutation ->
                fitted.features.mapIndexed { index, row -> row + (name to permutation[index]) }
            }
            val x = fitted.scaler.transform(space.encode(rows))
            DoubleArray(fitted.models.size) { goal ->
                val shifted = fitted.models[goal].predictMean(x)
                sqrt(shifted.indices.sumOf { square(shifted[it] - base[goal][it % fitted.x.size]) } / shifted.size)
            }
        }
        return objectiveCols.indices.associate { goal ->
            val total = weights.values.sumOf { it[goal] }
            objectiveCols[goal] to weights.mapValues { (_, value) -> if (total > 0) value[goal] / total else 0.0 }
        }
    }

    private fun constrainedChoices(
        autoExcludeHighRisk: Boolean,
        allowSilicone: Boolean,
        manuallyExcluded: Set<String>,
        allowedChoices: Map<String, List<String>>
    ): Map<String, List<String>> {
        require(allowedChoices.keys.all(space.categorical::containsKey)) { "候选约束必须引用已有的分类因子。" }
        val excluded = manuallyExcluded.map(::categoryToken).toSet()
        return space.categorical.mapValues { (name, registered) ->
            val allowed = (allowedChoices[name] ?: registered).map(::categoryToken).toSet()
            registered.filter { value ->
                val key = categoryToken(value)
                val record = getAdjuvant(value)
                key in allowed && key !in excluded && record?.category?.let(::categoryToken) !in excluded &&
                    (!autoExcludeHighRisk || !isHighRiskAdjuvant(value)) && (allowSilicone || key != "trisiloxane_silwet")
            }.also { require(it.isNotEmpty()) { "分类因子 $name 没有满足约束的选项。" } }
        }
    }

    private companion object {
        val maxObjectives = setOf("retention_mg_cm2", "encapsulation_eff_pct", "emulsion_stability_pct", "rainfastness_pct")
    }
}

// Abramowitz and Stegun 26.2.17, with absolute CDF error below 8e-8.
private fun standardNormalCdf(value: Double): Double {
    val x = abs(value)
    val t = 1.0 / (1.0 + .2316419 * x)
    val poly = t * (.319381530 + t * (-.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))))
    val tail = .3989422804014327 * exp(-.5 * x * x) * poly
    return if (value < 0.0) tail else 1.0 - tail
}
