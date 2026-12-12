package com.leafdrop.ai.core

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

val STRATEGIES = listOf("LeafDrop MOBO", "RSM 响应面法", "OFAT 单因素轮换法", "Random 随机筛选")

fun runBenchmark(
    dataset: FormulationDataset,
    objectiveCols: List<String>,
    maximize: List<Boolean>,
    nInit: Int = 4,
    nBudget: Int = 16,
    nSeeds: Int = 8,
    angleCol: String = "contact_angle_deg",
    retentionCol: String? = null,
): BenchmarkResult {
    val rows = dataset.rows
    val specs = dataset.case.featureSpecs
    require(nInit in 2..nBudget && nBudget <= rows.size && nSeeds >= 1) {
        "需满足 2 ≤ 初始点数 ≤ 试验预算 ≤ 池大小，种子数至少为 1。"
    }
    require(objectiveCols.size in 2..3 && objectiveCols.toSet().size == objectiveCols.size &&
        maximize.size == objectiveCols.size && objectiveCols.none { it in dataset.case.featureCols }) {
        "回测需要两个或三个不同于制剂因子的优化目标及其方向。"
    }
    val retention = retentionCol ?: listOf("retention_mg_cm2", "encapsulation_eff_pct")
        .firstOrNull { it in rows.first().objectives } ?: objectiveCols[1]
    val columns = (objectiveCols + angleCol + retention).toSet()
    require(rows.all { it.objectives.keys.containsAll(columns) }) { "回测配方表缺少优化或统计目标列。" }

    val space = FeatureSpace(specs)
    val parameters = rows.map { it.params }
    val encoded = space.encode(parameters)
    val coordinates = space.designCoordinates(parameters)
    val distances = space.distances(coordinates, coordinates)
    val initialIndices = LinkedHashMap<Int, List<Int>>()
    val traces = LinkedHashMap<Int, Map<String, List<Int>>>()
    val directions = DoubleArray(maximize.size) { if (maximize[it]) -1.0 else 1.0 }
    for (seed in 0 until nSeeds) {
        val initial = rows.indices.shuffled(Random(seed)).take(nInit)
        initialIndices[seed] = initial
        traces[seed] = STRATEGIES.mapIndexed { strategy, name ->
            val random = Random(2026L + 4L * seed + strategy)
            name to benchmarkTrace(strategy, initial, nBudget, random, encoded, coordinates, distances,
                space, specs, objectiveCols, maximize, directions) { index ->
                DoubleArray(objectiveCols.size) { rows[index].objectives.getValue(objectiveCols[it]) }
            }
        }.toMap()
    }

    val targetsMin = Array(rows.size) { row ->
        DoubleArray(objectiveCols.size) { columnsIndex ->
            rows[row].objectives.getValue(objectiveCols[columnsIndex]) * directions[columnsIndex]
        }
    }
    val (ideal, span) = objectiveScaling(targetsMin)
    val normalized = Array(rows.size) { i ->
        DoubleArray(objectiveCols.size) { j -> (targetsMin[i][j] - ideal[j]) / span[j] }
    }
    val reference = DoubleArray(objectiveCols.size) { 1.1 }
    val fullVolume = computeHypervolume(normalized, reference)
    val targetFraction = 0.90
    val targetVolume = fullVolume * targetFraction
    val angles = DoubleArray(rows.size) { rows[it].objectives.getValue(angleCol) }
    val retentions = DoubleArray(rows.size) { rows[it].objectives.getValue(retention) }
    val steps = nInit..nBudget
    val curves = STRATEGIES.associateWith { name ->
        steps.map { step ->
            val volumes = DoubleArray(nSeeds)
            val bestAngles = DoubleArray(nSeeds)
            val bestRetentions = DoubleArray(nSeeds)
            for (seed in 0 until nSeeds) {
                val prefix = traces.getValue(seed).getValue(name).take(step)
                volumes[seed] = computeHypervolume(Array(step) { normalized[prefix[it]] }, reference)
                bestAngles[seed] = prefix.minOf { angles[it] }
                bestRetentions[seed] = prefix.maxOf { retentions[it] }
            }
            val hv = volumes.average()
            val angle = bestAngles.average()
            val retained = bestRetentions.average()
            BenchmarkCurvePoint(step, hv, populationDeviation(volumes, hv), angle,
                populationDeviation(bestAngles, angle), retained, populationDeviation(bestRetentions, retained))
        }
    }
    val rawSummary = STRATEGIES.associateWith { name ->
        val hits = (0 until nSeeds).mapNotNull { seed ->
            val selected = traces.getValue(seed).getValue(name)
            steps.firstOrNull { step ->
                computeHypervolume(Array(step) { normalized[selected[it]] }, reference) >= targetVolume - 1e-12
            }
        }
        val final = curves.getValue(name).last()
        val censoredRounds = (hits.sumOf { it.toDouble() } + (nSeeds - hits.size) * (nBudget + 1.0)) / nSeeds
        BenchmarkSummary(hits.takeIf { it.isNotEmpty() }?.average(), 100.0 * hits.size / nSeeds,
            censoredRounds, final.hvMean, final.minAngleMean, final.bestRetentionMean, null, null, null)
    }
    val baseline = rawSummary.getValue(STRATEGIES.last())
    val summary = rawSummary.mapValues { (_, stats) ->
        stats.copy(
            experimentReductionPct = relativeChange(stats.censoredMeanRounds, baseline.censoredMeanRounds, true),
            hypervolumeGainPct = relativeChange(stats.finalHvMean, baseline.finalHvMean),
            angleReductionPct = relativeChange(stats.finalMinAngleMean, baseline.finalMinAngleMean, true),
        )
    }
    return BenchmarkResult(curves, summary, traces, initialIndices, fullVolume, targetVolume, targetFraction,
        reference.toList(), objectiveCols.toList(), maximize.toList(), angleCol, retention, nInit, nBudget, nSeeds)
}

private fun benchmarkTrace(
    strategy: Int,
    initial: List<Int>,
    budget: Int,
    random: Random,
    encoded: Array<DoubleArray>,
    coordinates: Array<DoubleArray>,
    distances: Array<DoubleArray>,
    space: FeatureSpace,
    specs: List<FeatureSpec>,
    objectives: List<String>,
    maximize: List<Boolean>,
    directions: DoubleArray,
    observe: (Int) -> DoubleArray,
): List<Int> {
    val selected = initial.toMutableList()
    val remaining = encoded.indices.filterNot { it in initial }.toMutableList()
    val observations = initial.map(observe).toMutableList()
    while (selected.size < budget) {
        val position = when (strategy) {
            0 -> {
                val optimizer = MultiObjectiveBayesianOptimizer(specs, objectives, maximize,
                    randomState = random.nextLong())
                optimizer.selectFromEncodedPool(
                    Array(selected.size) { encoded[selected[it]] },
                    observations.toTypedArray(),
                    Array(remaining.size) { encoded[remaining[it]] },
                )
            }
            1 -> {
                val nearest = DoubleArray(remaining.size) { candidate -> selected.minOf { distances[remaining[candidate]][it] } }
                selectResponseSurface(toMinimization(observations, directions),
                    Array(selected.size) { encoded[selected[it]] }, Array(remaining.size) { encoded[remaining[it]] },
                    nearest, specs.size)
            }
            2 -> selectOneFactor(toMinimization(observations, directions),
                Array(selected.size) { coordinates[selected[it]] }, Array(remaining.size) { coordinates[remaining[it]] },
                selected.size - initial.size, space)
            else -> random.nextInt(remaining.size)
        }
        val next = remaining.removeAt(position)
        selected += next
        observations += observe(next)
    }
    return selected
}

private fun toMinimization(observed: List<DoubleArray>, directions: DoubleArray): Array<DoubleArray> =
    Array(observed.size) { i -> DoubleArray(directions.size) { j -> observed[i][j] * directions[j] } }

private fun desirability(predictions: Array<DoubleArray>, observed: Array<DoubleArray>): DoubleArray {
    val (ideal, span) = objectiveScaling(observed)
    return DoubleArray(predictions.size) { i ->
        exp(ideal.indices.sumOf { j ->
            ln((1.1 - (predictions[i][j] - ideal[j]) / span[j]).coerceIn(1e-6, 1.0))
        } / ideal.size)
    }
}

private fun selectResponseSurface(
    observedY: Array<DoubleArray>,
    observedX: Array<DoubleArray>,
    candidates: Array<DoubleArray>,
    nearest: DoubleArray,
    factorCount: Int,
): Int {
    if (observedY.size < maxOf(5, factorCount + 1) || observedX.map { it.toList() }.toSet().size < 4) {
        return nearest.indices.maxBy { nearest[it] }
    }
    val features = observedX.first().size
    val scaler = ColumnScaler(observedX)
    fun expand(x: DoubleArray): DoubleArray {
        val factors = scaler.transform(x)
        val expansion = factors.copyOf(features + features * (features + 1) / 2)
        var position = features
        for (i in factors.indices) {
            for (j in i until factors.size) expansion[position++] = factors[i] * factors[j]
        }
        return expansion
    }
    val design = Array(observedX.size) { expand(observedX[it]) }
    val designMeans = DoubleArray(design.first().size) { col -> design.sumOf { it[col] } / design.size }
    design.forEach { row -> row.indices.forEach { j -> row[j] -= designMeans[j] } }
    // Dual ridge makes the factorization scale with the number of observed trials.
    val gram = Array(design.size) { i ->
        DoubleArray(design.size) { j -> dot(design[i], design[j]) + if (i == j) 1.0 else 0.0 }
    }
    val targetMeans = DoubleArray(observedY.first().size) { col -> observedY.sumOf { it[col] } / observedY.size }
    val coefficients = Array(targetMeans.size) { col ->
        val dual = solvePositiveDefinite(gram, DoubleArray(design.size) { observedY[it][col] - targetMeans[col] })
        DoubleArray(designMeans.size) { j -> design.indices.sumOf { i -> design[i][j] * dual[i] } }
    }
    val predictions = Array(candidates.size) { i ->
        val expanded = expand(candidates[i])
        expanded.indices.forEach { j -> expanded[j] -= designMeans[j] }
        DoubleArray(targetMeans.size) { j -> targetMeans[j] + dot(expanded, coefficients[j]) }
    }
    val scores = desirability(predictions, observedY)
    return scores.indices.maxWith(compareBy<Int> { scores[it] }.thenBy { nearest[it] }.thenBy { -it })
}

private fun selectOneFactor(
    observedY: Array<DoubleArray>,
    observedCoordinates: Array<DoubleArray>,
    candidates: Array<DoubleArray>,
    startAxis: Int,
    space: FeatureSpace,
): Int {
    val scores = desirability(observedY, observedY)
    val best = observedCoordinates[scores.indices.maxBy { scores[it] }]
    val differences = space.factorDifferences(candidates, best)
    var lowestDeviation = Double.POSITIVE_INFINITY
    var relaxed = 0
    for (offset in best.indices) {
        val axis = (startAxis + offset) % best.size
        var bestDeviation = Double.POSITIVE_INFINITY
        var bestOnAxis = Double.POSITIVE_INFINITY
        var choice = 0
        for (i in differences.indices) {
            val onAxis = differences[i][axis]
            if (onAxis <= 1e-12) continue
            val offAxis = differences[i].sum() - onAxis
            if (offAxis < bestDeviation || (offAxis == bestDeviation && onAxis < bestOnAxis)) {
                bestDeviation = offAxis
                bestOnAxis = onAxis
                choice = i
            }
        }
        if (bestDeviation <= 1e-12) return choice
        if (bestDeviation < lowestDeviation) {
            lowestDeviation = bestDeviation
            relaxed = choice
        }
    }
    return relaxed
}

private fun dot(a: DoubleArray, b: DoubleArray): Double {
    var value = 0.0
    for (i in a.indices) value += a[i] * b[i]
    return value
}

private fun populationDeviation(values: DoubleArray, mean: Double): Double =
    sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)

private fun relativeChange(new: Double, baseline: Double, decrease: Boolean = false): Double? {
    if (baseline == 0.0) return if (new == 0.0) 0.0 else null
    val change = if (decrease) baseline - new else new - baseline
    return 100.0 * change / baseline
}

fun fieldReductionLedger(
    areaMu: Double,
    spraysPerYear: Int,
    baselineAiGPerMu: Double,
    baselineRetentionPct: Double,
    optimizedRetentionPct: Double,
    aiPriceCnyPerKg: Double,
    baselineAdjuvantCostPerMu: Double = 2.5,
    optimizedAdjuvantCostPerMu: Double = 3.2,
): FieldLedgerResult {
    val inputs = listOf(
        "种植面积" to areaMu,
        "每年施用次数" to spraysPerYear.toDouble(),
        "基准有效成分用量" to baselineAiGPerMu,
        "基准滞留率" to baselineRetentionPct,
        "优化后滞留率" to optimizedRetentionPct,
        "有效成分单价" to aiPriceCnyPerKg,
        "基准助剂成本" to baselineAdjuvantCostPerMu,
        "优化后助剂成本" to optimizedAdjuvantCostPerMu,
    )
    for ((label, value) in inputs) require(value.isFinite() && value >= 0.0) { "${label}须为非负有限数值。" }
    require(areaMu > 0.0) { "种植面积须大于 0。" }
    require(baselineRetentionPct > 0.0 && baselineRetentionPct <= 100.0 &&
        optimizedRetentionPct > 0.0 && optimizedRetentionPct <= 100.0) {
        "两种配方的滞留率均须大于 0% 且不超过 100%。"
    }
    val retentionRatio = baselineRetentionPct / optimizedRetentionPct
    val reductionRatio = 1.0 - retentionRatio
    val reductionRatioPct = 100.0 * reductionRatio
    val baselineAnnual = baselineAiGPerMu * spraysPerYear
    val optimizedAi = baselineAiGPerMu * retentionRatio
    val annualSaved = baselineAnnual * reductionRatio
    val totalSaved = annualSaved * areaMu / 1000.0
    val aiSavings = annualSaved / 1000.0 * aiPriceCnyPerKg
    val adjuvantDelta = (optimizedAdjuvantCostPerMu - baselineAdjuvantCostPerMu) * spraysPerYear
    val net = aiSavings - adjuvantDelta
    val totalNet = net * areaMu / 10000.0
    val environmentalReduction = annualSaved * 10.0
    require(listOf(retentionRatio, reductionRatio, reductionRatioPct, baselineAnnual, optimizedAi,
        annualSaved, totalSaved, aiSavings, adjuvantDelta, net, totalNet, environmentalReduction)
        .all { it.isFinite() }) { "输入数值超出账本的可计算范围。" }
    val assumptions = "按相同的叶面有效沉积目标 D = 用量 × 滞留率折算。" +
        "优化用量等于基准用量乘以基准滞留率与优化滞留率之比。" +
        "在目标沉积相同且施用量守恒时，减施量等于未滞留量的减少，" +
        "据此估算可能流入土壤或水体的有效成分减量。"
    return FieldLedgerResult(areaMu, spraysPerYear, baselineAiGPerMu, baselineRetentionPct,
        optimizedRetentionPct, aiPriceCnyPerKg, baselineAdjuvantCostPerMu, optimizedAdjuvantCostPerMu,
        retentionRatio, reductionRatio, reductionRatioPct, baselineAnnual, optimizedAi, annualSaved,
        totalSaved, aiSavings, adjuvantDelta, net, totalNet, environmentalReduction, assumptions)
}
