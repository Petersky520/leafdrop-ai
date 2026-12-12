package com.leafdrop.ai.core

import kotlin.math.roundToInt

// 集合与像素缓冲区作为只读数据交接。调用方须停止修改传入的集合和缓冲区。

enum class FitMethod(val label: String) {
    ELLIPSE("椭圆切线法（推荐）"),
    CIRCLE("Taubin 圆拟合"),
    HEIGHT_WIDTH("θ/2 高宽法"),
    POLYNOMIAL("局部多项式切线法"),
}

enum class DropletPolarity(val label: String) {
    BACKLIGHT_DARK_DROP("背光暗液滴"),
    BRIGHT_DROP("亮液滴"),
}

enum class BaselineConfidence(val label: String) {
    HIGH("高置信"),
    MEDIUM("中等置信"),
    LOW("低置信"),
}

enum class CapturePerspectiveMode(val label: String) {
    SIDE_VIEW("平视侧拍"),
    OBLIQUE_CORRECTED("俯拍透视校正"),
    TOP_DOWN_FALLBACK("顶视铺展参考"),
}

/** 像素数组由调用方持有，构造后请勿修改。像素按行存储，读取时用 and 0xff 转为无符号值。 */
data class GrayImage(val width: Int, val height: Int, val data: ByteArray) {
    init {
        validateImageSize(width, height, data.size)
    }
}

/** 像素数组由调用方持有，构造后请勿修改。像素按行存储，格式为 0xAARRGGBB。 */
data class RgbImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        validateImageSize(width, height, pixels.size)
    }

    fun toGray(): GrayImage = GrayImage(width, height, ByteArray(pixels.size) { index ->
        val pixel = pixels[index]
        val red = pixel ushr 16 and 0xff
        val green = pixel ushr 8 and 0xff
        val blue = pixel and 0xff
        (0.299 * red + 0.587 * green + 0.114 * blue).roundToInt().toByte()
    })
}

private fun validateImageSize(width: Int, height: Int, size: Int) {
    require(width > 0 && height > 0 && width.toLong() * height == size.toLong()) {
        "图像尺寸须为正，且与像素数量一致。"
    }
}

data class Point2D(val x: Double, val y: Double) {
    init {
        require(x.isFinite() && y.isFinite()) { "坐标须为有限数值。" }
    }
}

data class RoiRect(val x: Int, val y: Int, val width: Int, val height: Int) {
    init {
        require(x >= 0 && y >= 0 && width > 0 && height > 0) { "ROI 坐标或尺寸无效。" }
    }
}

/** 手动基线使用原图坐标。 */
data class ManualBaseline(val p1: Point2D, val p2: Point2D) {
    init {
        require(p1.x != p2.x) { "手动基线两点的横坐标须不同。" }
    }
}

data class ContactAngleResult(
    val thetaLeft: Double,
    val thetaRight: Double,
    val thetaAvg: Double,
    val thetaAsymmetry: Double,
    val thetaCircle: Double,
    val thetaEllipseLeft: Double,
    val thetaEllipseRight: Double,
    val thetaEllipseAvg: Double,
    val thetaHeightWidth: Double,
    val thetaPolyLeft: Double,
    val thetaPolyRight: Double,
    val thetaPolyAvg: Double,
    val method: FitMethod,
    val polarity: DropletPolarity,
    val baselineTiltDeg: Double,
    val baselineYPx: Double,
    val leftContactPx: Point2D,
    val rightContactPx: Point2D,
    val dropHeightPx: Double,
    val baseWidthPx: Double,
    val aspectRatio: Double,
    val spreadingFactor: Double,
    val wettingGrade: String,
    val rotatedImage: RgbImage,
    val contourPoints: List<Point2D>,
    val leftTangent: Point2D,
    val rightTangent: Point2D,
    val warnings: List<String>,
    val originalImage: RgbImage,
    val orientationCorrectionDeg: Double = 0.0,
    val baselineConfidence: BaselineConfidence = BaselineConfidence.HIGH,
    val baselineMethodNote: String = "标准水平基线",
    val estimatedPitchDeg: Double = 0.0,
    val perspectiveMode: CapturePerspectiveMode = CapturePerspectiveMode.SIDE_VIEW,
    val apparentThetaAvg: Double? = null,
) {
    init {
        requireAngles(thetaLeft, thetaRight, thetaAvg, thetaAsymmetry, thetaCircle, thetaEllipseLeft,
            thetaEllipseRight, thetaEllipseAvg, thetaHeightWidth, thetaPolyLeft, thetaPolyRight, thetaPolyAvg)
        require(baselineTiltDeg > -90.0 && baselineTiltDeg < 90.0 &&
            baselineYPx >= 0.0 && baselineYPx < rotatedImage.height) { "基线位置或倾角无效。" }
        require(listOf(dropHeightPx, baseWidthPx, aspectRatio, spreadingFactor).all { it > 0 && it.isFinite() }) {
            "液滴几何量须为正的有限数值。"
        }
        require(wettingGrade.isNotBlank() && contourPoints.isNotEmpty() && warnings.none { it.isBlank() }) {
            "润湿等级、轮廓或预警文本无效。"
        }
        require(orientationCorrectionDeg.isFinite() && estimatedPitchDeg in -90.0..90.0 &&
            baselineMethodNote.isNotBlank() && (apparentThetaAvg == null || apparentThetaAvg in 0.0..180.0)
        ) { "自动纠偏、基线说明或拍摄视角数据无效。" }
    }
}

data class CalibrationRecord(
    val trueAngleDeg: Double,
    val tiltDeg: Double,
    val measuredAngleDeg: Double,
    val errorDeg: Double,
    val absErrorDeg: Double,
    val measuredTiltDeg: Double,
    val thetaCircle: Double,
    val thetaHeightWidth: Double,
    val thetaPolyAvg: Double,
) {
    init {
        requireAngles(trueAngleDeg, measuredAngleDeg, thetaCircle, thetaHeightWidth, thetaPolyAvg)
        require(tiltDeg in -90.0..90.0 && measuredTiltDeg in -90.0..90.0 &&
            errorDeg in -180.0..180.0 && absErrorDeg in 0.0..180.0) { "靶标标定倾角或误差无效。" }
    }
}

data class CalibrationResult(
    val records: List<CalibrationRecord>,
    val maeDeg: Double,
    val rmseDeg: Double,
    val maxErrorDeg: Double,
    val passed: Boolean,
) {
    init {
        require(records.isNotEmpty()) { "几何靶标标定记录不能为空。" }
        requireAngles(maeDeg, rmseDeg, maxErrorDeg)
    }
}

data class PhysicalPair(
    val surface: String,
    val referenceAngleDeg: Double,
    val leafdropAngleDeg: Double,
    val notes: String = "",
) {
    init {
        require(surface.isNotBlank()) { "表面或样品名称不能为空。" }
        requireAngles(referenceAngleDeg, leafdropAngleDeg)
    }
}

data class PairStatistics(
    val nPairs: Int,
    val maeDeg: Double?,
    val rmseDeg: Double?,
    val r2: Double?,
    val biasDeg: Double?,
    val loaLowerDeg: Double?,
    val loaUpperDeg: Double?,
    val regressionSlope: Double?,
    val regressionIntercept: Double?,
) {
    init {
        require(nPairs >= 0 && listOfNotNull(maeDeg, rmseDeg, r2, biasDeg, loaLowerDeg, loaUpperDeg,
            regressionSlope, regressionIntercept).all { it.isFinite() }) { "实体配对统计量无效。" }
        require((maeDeg == null || maeDeg >= 0.0) && (rmseDeg == null || rmseDeg >= 0.0) &&
            (loaLowerDeg == null || loaUpperDeg == null || loaLowerDeg <= loaUpperDeg)) {
            "实体配对误差或一致性界限无效。"
        }
    }
}

data class SequenceFrame(
    val frameIndex: Int,
    val tS: Double,
    val thetaAvg: Double,
    val thetaLeft: Double,
    val thetaRight: Double,
    val thetaAsymmetry: Double,
    val baseWidthPx: Double,
    val dropHeightPx: Double,
    val baselineTiltDeg: Double,
    val spreadingFactor: Double,
    val wettingGrade: String,
    val perspectiveMode: CapturePerspectiveMode = CapturePerspectiveMode.SIDE_VIEW,
) {
    init {
        requireAngles(thetaAvg, thetaLeft, thetaRight, thetaAsymmetry)
        require(frameIndex >= 0 && tS.isFinite() && baselineTiltDeg in -90.0..90.0 &&
            listOf(baseWidthPx, dropHeightPx, spreadingFactor).all { it.isFinite() && it > 0 } &&
            wettingGrade.isNotBlank()) { "动态测量帧参数无效。" }
    }
}

data class SequenceResult(
    val frames: List<SequenceFrame>,
    val kDecaySInv: Double?,
    val theta0Deg: Double,
    val thetaInfDeg: Double?,
    val deltaTheta30s: Double?,
    val deltaTheta30sSource: String?,
) {
    init {
        require(frames.isNotEmpty()) { "动态测量至少需要一帧。" }
        requireAngles(theta0Deg)
        require(thetaInfDeg == null || thetaInfDeg in 0.0..180.0) { "指数模型的稳定接触角无效。" }
        require(kDecaySInv == null || (kDecaySInv.isFinite() && kDecaySInv >= 0.0)) { "指数衰减系数无效。" }
        require(deltaTheta30s == null || deltaTheta30s in -180.0..180.0) { "30 秒接触角差值无效。" }
        require(deltaTheta30sSource == null || deltaTheta30sSource.isNotBlank()) { "30 秒差值来源无效。" }
    }
}

private fun requireAngles(vararg angles: Double) {
    require(angles.all { it in 0.0..180.0 }) { "接触角须在 0° 至 180° 之间。" }
}

data class Adjuvant(
    val key: String,
    val nameZh: String,
    val nameEn: String,
    val category: String,
    val hlb: Double,
    val cmcMgL: Double,
    val surfaceTensionMnM: Double,
    val ecoToxicityTier: String,
    val biodegradability: String,
    val ecoScore: Double,
    val costCnyPerKg: Double,
    val recommendedDosagePct: Double,
    val compatibilityNotes: String,
    val aliases: List<String> = emptyList(),
) {
    init {
        require(listOf(key, nameZh, nameEn, category, ecoToxicityTier, biodegradability, compatibilityNotes)
            .none { it.isBlank() } && aliases.none { it.isBlank() }) { "助剂名称或描述不能为空。" }
        require(hlb in 0.0..20.0 && ecoScore in 0.0..10.0 && recommendedDosagePct in 0.0..100.0 &&
            listOf(cmcMgL, surfaceTensionMnM, costCnyPerKg).all { it.isFinite() && it >= 0.0 }) {
            "助剂物性、价格或推荐用量超出范围。"
        }
    }
}

data class CropWettabilityProfile(val name: String, val hlb: Double, val surfaceTensionMnM: Double) {
    init {
        require(name.isNotBlank() && hlb in 0.0..20.0 && surfaceTensionMnM.isFinite() && surfaceTensionMnM >= 0.0) {
            "作物润湿配置无效。"
        }
    }
}

data class AdjuvantRecommendation(
    val adjuvant: Adjuvant,
    val suitabilityScore: Double,
    val reason: String,
    val ecoScoreReduction: Double? = null,
    val tensionDiffMnM: Double? = null,
) {
    init {
        require(reason.isNotBlank() && listOfNotNull(suitabilityScore, ecoScoreReduction, tensionDiffMnM)
            .all { it.isFinite() }) { "助剂适配评分或替换差值无效。" }
    }
}

sealed interface FeatureSpec {
    val name: String

    data class Categorical(override val name: String, val choices: List<String>) : FeatureSpec {
        init {
            require(name.isNotBlank() && choices.isNotEmpty() && choices.none { it.isBlank() } &&
                choices.size == choices.toSet().size) { "分类因子名称或可选类别无效。" }
        }
    }

    data class Continuous(override val name: String, val low: Double, val high: Double) : FeatureSpec {
        init {
            require(name.isNotBlank() && low.isFinite() && high.isFinite() && low <= high &&
                (high - low).isFinite()) { "连续因子名称或取值范围无效。" }
        }
    }
}

data class FormulationCase(
    val key: String,
    val title: String,
    val dataDisclaimer: String,
    val featureSpecs: List<FeatureSpec>,
    val categoricalCol: String,
    val primaryRetentionCol: String,
    val objectiveCols: List<String>,
    val allObjectives: List<String>,
    val maximize: List<Boolean>,
    val objectiveDirections: Map<String, Boolean>,
    val fieldLabels: Map<String, String>,
    val nRuns: Int,
    val runsPerCategory: Int,
    val seed: Int,
) {
    val featureCols: List<String> get() = featureSpecs.map { it.name }
    val name: String get() = title

    init {
        require(listOf(key, title, dataDisclaimer, categoricalCol, primaryRetentionCol).none { it.isBlank() } &&
            featureSpecs.isNotEmpty() && featureCols.size == featureCols.toSet().size &&
            featureSpecs.any { it is FeatureSpec.Categorical && it.name == categoricalCol } &&
            objectiveCols.size in 2..3 && maximize.size == objectiveCols.size &&
            objectiveCols.all { it in allObjectives } && allObjectives.all { it in objectiveDirections } &&
            primaryRetentionCol in allObjectives && allObjectives.none { it in featureCols || it.isBlank() } &&
            objectiveCols.size == objectiveCols.toSet().size && allObjectives.size == allObjectives.toSet().size &&
            fieldLabels.all { (field, label) -> field.isNotBlank() && label.isNotBlank() } &&
            nRuns >= 0 && runsPerCategory >= 0 && seed >= 0) { "配方案例的字段或配置无效。" }
    }
}

data class FormulationSample(
    val runId: Long,
    val params: Map<String, Any>,
    val objectives: Map<String, Double>,
    val measurementSource: String,
) {
    init {
        require(runId in 1 until (1L shl 53)) { "试验编号须为小于 2^53 的正整数。" }
        require(measurementSource.isNotBlank()) { "测量来源不能为空。" }
        requireParameters(params)
        require(objectives.isNotEmpty() && objectives.all { (name, value) -> name.isNotBlank() && value.isFinite() }) {
            "配方目标须包含有限数值。"
        }
    }
}

data class FormulationDataset(val case: FormulationCase, val rows: List<FormulationSample>) {
    val caseKey: String get() = case.key

    init {
        require(rows.map { it.runId }.toSet().size == rows.size) { "配方数据包含重复试验编号。" }
        val fields = case.featureCols.toSet()
        require(rows.all { it.params.keys == fields && it.objectives.keys.containsAll(case.allObjectives) }) {
            "配方数据缺少案例所需的因子或目标。"
        }
    }
}

data class OptimizationRecommendation(
    val params: Map<String, Any>,
    val predMean: Map<String, Double>,
    val predStd: Map<String, Double>,
    val acqScore: Double,
    val improvesPareto: Double,
) {
    init {
        requireParameters(params)
        require(predMean.isNotEmpty() && predMean.keys == predStd.keys &&
            predMean.values.all { it.isFinite() } && predStd.values.all { it.isFinite() && it >= 0.0 } &&
            acqScore.isFinite() && improvesPareto in 0.0..1.0) { "优化推荐的预测或采集指标无效。" }
    }
}

data class OptimizationResult(
    val recommendations: List<OptimizationRecommendation>,
    val paretoMask: List<Boolean>,
    val referencePoint: List<Double>,
    val hypervolume: Double,
    val featureImportance: Map<String, Map<String, Double>>,
) {
    init {
        require(referencePoint.size in 2..3 && referencePoint.all { it.isFinite() } &&
            hypervolume.isFinite() && hypervolume >= 0.0 &&
            featureImportance.values.all { scores -> scores.values.all { it.isFinite() && it >= 0.0 } }) {
            "优化结果的超体积、参考点或重要性无效。"
        }
    }
}

data class PredictionSurface(val x: List<Double>, val y: List<Double>, val z: List<List<Double>>) {
    init {
        require(x.isNotEmpty() && y.isNotEmpty() && x.all { it.isFinite() } && y.all { it.isFinite() } &&
            z.size == y.size && z.all { row -> row.size == x.size && row.all { it.isFinite() } }) {
            "响应面预测网格无效。"
        }
    }
}

private fun requireParameters(params: Map<String, Any>) {
    require(params.isNotEmpty() && params.all { (name, value) ->
        name.isNotBlank() && when (value) {
            is String -> value.isNotBlank()
            is Number -> value.toDouble().isFinite()
            else -> false
        }
    }) { "配方因子须为非空文本或有限数值。" }
}

data class BenchmarkCurvePoint(
    val step: Int,
    val hvMean: Double,
    val hvStd: Double,
    val minAngleMean: Double,
    val minAngleStd: Double,
    val bestRetentionMean: Double,
    val bestRetentionStd: Double,
) {
    init {
        require(step > 0 && hvMean.isFinite() && hvMean >= 0.0 && minAngleMean in 0.0..180.0 &&
            bestRetentionMean.isFinite() && listOf(hvStd, minAngleStd, bestRetentionStd).all { it.isFinite() && it >= 0.0 }) {
            "回测曲线的轮次、均值或标准差无效。"
        }
    }
}

data class BenchmarkSummary(
    val meanRoundsToTarget: Double?,
    val reachRatePct: Double,
    val censoredMeanRounds: Double,
    val finalHvMean: Double,
    val finalMinAngleMean: Double,
    val finalBestRetentionMean: Double,
    val experimentReductionPct: Double?,
    val hypervolumeGainPct: Double?,
    val angleReductionPct: Double?,
) {
    init {
        require(reachRatePct in 0.0..100.0 && finalMinAngleMean in 0.0..180.0 &&
            censoredMeanRounds.isFinite() && censoredMeanRounds > 0.0 &&
            finalHvMean.isFinite() && finalHvMean >= 0.0 && finalBestRetentionMean.isFinite() &&
            (meanRoundsToTarget == null || meanRoundsToTarget.isFinite() && meanRoundsToTarget > 0.0) &&
            listOfNotNull(experimentReductionPct, hypervolumeGainPct, angleReductionPct).all { it.isFinite() }) {
            "回测达标率、试验轮次或汇总指标无效。"
        }
    }
}

data class BenchmarkResult(
    val curves: Map<String, List<BenchmarkCurvePoint>>,
    val summary: Map<String, BenchmarkSummary>,
    val traces: Map<Int, Map<String, List<Int>>>,
    val initialIndices: Map<Int, List<Int>>,
    val fullPoolHypervolume: Double,
    val targetHypervolume: Double,
    val targetFraction: Double,
    val referencePoint: List<Double>,
    val objectiveCols: List<String>,
    val maximize: List<Boolean>,
    val angleCol: String,
    val retentionCol: String,
    val nInit: Int,
    val nBudget: Int,
    val nSeeds: Int,
) {
    init {
        require(nInit in 2..nBudget && nSeeds > 0 && objectiveCols.size in 2..3 &&
            objectiveCols.size == objectiveCols.toSet().size && objectiveCols.none { it.isBlank() } &&
            maximize.size == objectiveCols.size && referencePoint.size == objectiveCols.size &&
            referencePoint.all { it.isFinite() } && angleCol.isNotBlank() && retentionCol.isNotBlank() &&
            fullPoolHypervolume.isFinite() && targetHypervolume in 0.0..fullPoolHypervolume &&
            targetFraction in 0.0..1.0 && curves.isNotEmpty() && curves.keys == summary.keys &&
            traces.keys == initialIndices.keys && traces.size == nSeeds) { "回测结果或达标线无效。" }
    }
}

data class FieldLedgerResult(
    val areaMu: Double,
    val spraysPerYear: Int,
    val baselineAiGPerMu: Double,
    val baselineRetentionPct: Double,
    val optimizedRetentionPct: Double,
    val aiPriceCnyPerKg: Double,
    val baselineAdjuvantCostPerMu: Double,
    val optimizedAdjuvantCostPerMu: Double,
    val retentionRatio: Double,
    val reductionRatio: Double,
    val reductionRatioPct: Double,
    val baselineAnnualAiGPerMu: Double,
    val optimizedAiGPerMu: Double,
    val annualAiSavedGPerMu: Double,
    val annualAiSavedTotalKg: Double,
    val aiCostSavedCnyPerMu: Double,
    val adjuvantDeltaCnyPerMu: Double,
    val netSavingsCnyPerMu: Double,
    val totalAnnualNetSavingsWan: Double,
    val annualEnvLossReductionKgPer10kMu: Double,
    val assumptions: String,
) {
    init {
        require(areaMu.isFinite() && areaMu > 0.0 && spraysPerYear >= 0 &&
            baselineRetentionPct > 0.0 && baselineRetentionPct <= 100.0 &&
            optimizedRetentionPct > 0.0 && optimizedRetentionPct <= 100.0 &&
            listOf(baselineAiGPerMu, aiPriceCnyPerKg, baselineAdjuvantCostPerMu, optimizedAdjuvantCostPerMu,
                retentionRatio, baselineAnnualAiGPerMu, optimizedAiGPerMu).all { it.isFinite() && it >= 0.0 } &&
            listOf(reductionRatio, reductionRatioPct, annualAiSavedGPerMu, annualAiSavedTotalKg, aiCostSavedCnyPerMu,
                adjuvantDeltaCnyPerMu, netSavingsCnyPerMu, totalAnnualNetSavingsWan,
                annualEnvLossReductionKgPer10kMu).all { it.isFinite() } && assumptions.isNotBlank()) {
            "田间减施账本的输入或测算结果无效。"
        }
    }
}
