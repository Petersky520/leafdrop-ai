package com.leafdrop.ai.core

import com.leafdrop.ai.core.ContactAngleEngine.computePairStatistics
import java.util.Base64
import java.util.Locale

fun escapeHtml(value: String): String = buildString(value.length) {
    for (character in value) {
        append(when (character) {
            '&' -> "&amp;"
            '<' -> "&lt;"
            '>' -> "&gt;"
            '"' -> "&quot;"
            '\'' -> "&#39;"
            else -> character.toString()
        })
    }
}

fun exportWettingReportHtml(
    result: ContactAngleResult,
    title: String = "LeafDrop AI 叶面润湿与接触角检测报告",
    originalPngBytes: ByteArray,
    annotatedPngBytes: ByteArray,
    sequenceFrames: List<SequenceFrame>? = null,
    notes: String = "",
): String {
    val topDown = result.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK
    val sideMetrics = listOf(
        "拟合方法" to result.method.label,
        "左接触角 (°)" to result.thetaLeft,
        "右接触角 (°)" to result.thetaRight,
        "平均接触角 (°)" to result.thetaAvg,
        "左右角差 (°)" to result.thetaAsymmetry,
        "圆拟合角 (°)" to result.thetaCircle,
        "椭圆左角 (°)" to result.thetaEllipseLeft,
        "椭圆右角 (°)" to result.thetaEllipseRight,
        "椭圆平均角 (°)" to result.thetaEllipseAvg,
        "高宽法角 (°)" to result.thetaHeightWidth,
        "多项式左角 (°)" to result.thetaPolyLeft,
        "多项式右角 (°)" to result.thetaPolyRight,
        "多项式平均角 (°)" to result.thetaPolyAvg,
        "叶面倾角 (°)" to result.baselineTiltDeg,
        "基线坐标 (px)" to result.baselineYPx,
        "左接触点 x (px)" to result.leftContactPx.x,
        "右接触点 x (px)" to result.rightContactPx.x,
        "液滴高度 (px)" to result.dropHeightPx,
        "接触线宽度 (px)" to result.baseWidthPx,
        "高宽比" to result.aspectRatio,
        "铺展因子" to result.spreadingFactor,
        "润湿等级" to result.wettingGrade,
    )
    val geometryMetrics = if (topDown) listOf(
        "等效铺展直径 (px)" to result.baseWidthPx,
        "投影覆盖面积 (px²)" to kotlin.math.PI * result.baseWidthPx * result.baseWidthPx / 4,
        "投影高度或短轴 (px)" to result.dropHeightPx,
    ) else sideMetrics
    val metrics = buildList {
        add("液滴极性" to result.polarity.label)
        addAll(geometryMetrics)
        add("自动纠偏总角 (°)" to result.orientationCorrectionDeg)
        add("基线置信度" to result.baselineConfidence.label)
        add("基线识别方式" to result.baselineMethodNote)
        add("拍摄视角模式" to result.perspectiveMode.label)
        add("估算俯角 (°)" to result.estimatedPitchDeg)
        result.apparentThetaAvg?.let { add("校正前表观角 (°)" to it) }
    }
    val content = buildString {
        val figures = "<div class=\"figures\">" + embeddedPng(originalPngBytes, "原始图像") +
            embeddedPng(annotatedPngBytes, if (topDown) "顶视铺展轮廓" else "水平校正、接触点与切线") + "</div>"
        append(section("光学测量", figures + metricTable("指标", metrics)))
        if (result.warnings.isNotEmpty()) {
            val warnings = result.warnings.joinToString("") { "<li>${escapeHtml(it)}</li>" }
            append(section("复核提示", "<ul>$warnings</ul>"))
        }
        if (!sequenceFrames.isNullOrEmpty()) {
            val headers = listOf("帧序号", "时间 (s)", "平均角 (°)", "左角 (°)", "右角 (°)", "左右角差 (°)",
                "接触线宽度或等效直径 (px)", "液滴高度或投影短轴 (px)", "叶面倾角 (°)", "铺展因子", "润湿等级", "拍摄视角模式")
            append(section("动态润湿", htmlTable(headers, sequenceFrames.map {
                val hasSideAngle = it.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK
                listOf(it.frameIndex, it.tS, it.thetaAvg.takeIf { _ -> hasSideAngle }, it.thetaLeft.takeIf { _ -> hasSideAngle },
                    it.thetaRight.takeIf { _ -> hasSideAngle }, it.thetaAsymmetry.takeIf { _ -> hasSideAngle },
                    it.baseWidthPx, it.dropHeightPx, it.baselineTiltDeg.takeIf { _ -> hasSideAngle },
                    it.spreadingFactor.takeIf { _ -> hasSideAngle }, it.wettingGrade, it.perspectiveMode.label)
            })))
        }
        if (notes.isNotEmpty()) append(section("实验备注", "<p class=\"notes\">${escapeHtml(notes)}</p>"))
    }
    return htmlDocument(title, content)
}

fun exportCalibrationReportHtml(
    targetResult: CalibrationResult?,
    physicalStats: PairStatistics?,
    physicalPairs: List<PhysicalPair>,
): String {
    val stats = physicalStats ?: computePairStatistics(physicalPairs)
    val content = buildString {
        if (targetResult != null) {
            val targetMetrics = listOf(
                "平均绝对误差 MAE (°)" to targetResult.maeDeg,
                "均方根误差 RMSE (°)" to targetResult.rmseDeg,
                "最大绝对误差 (°)" to targetResult.maxErrorDeg,
                "精度判定" to if (targetResult.passed) "通过" else "未通过",
            )
            val headers = listOf("标准靶标角 (°)", "设定倾角 (°)", "实测接触角 (°)", "误差 (°)", "绝对误差 (°)",
                "实测倾角 (°)", "圆拟合角 (°)", "高宽法角 (°)", "多项式平均角 (°)")
            val records = targetResult.records.map { record ->
                listOf(record.trueAngleDeg, record.tiltDeg, record.measuredAngleDeg, record.errorDeg, record.absErrorDeg,
                    record.measuredTiltDeg, record.thetaCircle, record.thetaHeightWidth, record.thetaPolyAvg)
            }
            append(section("第一层 · 几何靶标标定", metricTable("标准靶标指标", targetMetrics) + htmlTable(headers, records)))
        }
        val physicalMetrics = listOf(
            "配对测量数" to stats.nPairs,
            "平均绝对误差 MAE (°)" to stats.maeDeg,
            "均方根误差 RMSE (°)" to stats.rmseDeg,
            "决定系数 R²" to stats.r2,
            "平均差 Bias (°)" to stats.biasDeg,
            "Bland–Altman 一致性下限 (°)" to stats.loaLowerDeg,
            "Bland–Altman 一致性上限 (°)" to stats.loaUpperDeg,
            "回归斜率" to stats.regressionSlope,
            "回归截距 (°)" to stats.regressionIntercept,
        )
        append(section("第二层 · 实体与商用仪器对照", metricTable("实体对照指标", physicalMetrics) +
            htmlTable(physicalHeaders, physicalRows(physicalPairs))))
    }
    return htmlDocument("LeafDrop AI 双层光学标定验证报告", content)
}

fun exportComprehensiveReportHtml(
    caseTitle: String,
    disclaimer: String,
    historySize: Int,
    recs: List<OptimizationRecommendation>,
    benchmarkResult: BenchmarkResult?,
    ledgerResult: FieldLedgerResult?,
): String {
    require(caseTitle.isNotBlank() && historySize >= 0) { "案例名称或历史试验数无效。" }
    val content = buildString {
        append(section("配方案例", metricTable("项目", listOf(
            "案例" to caseTitle, "历史试验数" to historySize, "数据声明" to disclaimer,
        ))))
        val (headers, rows) = recommendationTable(recs)
        append(section("配方推荐", htmlTable(headers, rows)))
        if (benchmarkResult != null) {
            val benchmarkMetrics = listOf(
                "共同初始试验数" to benchmarkResult.nInit, "试验预算" to benchmarkResult.nBudget,
                "随机种子数" to benchmarkResult.nSeeds, "全池超体积" to benchmarkResult.fullPoolHypervolume,
                "达标超体积" to benchmarkResult.targetHypervolume, "达标比例 (%)" to benchmarkResult.targetFraction * 100.0,
            )
            append(section("四策略序贯回测", metricTable("回测配置", benchmarkMetrics) +
                htmlTable(benchmarkHeaders, benchmarkRows(benchmarkResult))))
            val curveHeaders = listOf("策略", "试验轮次", "平均超体积", "超体积标准差", "平均最低接触角 (°)",
                "最低接触角标准差 (°)", "平均最佳滞留量或包封率", "最佳滞留量或包封率标准差")
            val curveRows = benchmarkResult.curves.flatMap { (strategy, points) ->
                points.map { listOf(strategy, it.step, it.hvMean, it.hvStd, it.minAngleMean, it.minAngleStd,
                    it.bestRetentionMean, it.bestRetentionStd) }
            }
            append(section("回测收敛曲线数据", htmlTable(curveHeaders, curveRows)))
        }
        if (ledgerResult != null) append(section("田间减施生态经济账本", metricTable("项目", ledgerMetrics(ledgerResult))))
    }
    return htmlDocument("LeafDrop AI 配方与减施综合报告", content)
}

fun exportRecommendationsCsv(recs: List<OptimizationRecommendation>): String {
    val (headers, rows) = recommendationTable(recs)
    return reportCsv(headers, rows)
}

fun exportPhysicalCalibrationCsv(pairs: List<PhysicalPair>): String = reportCsv(physicalHeaders, physicalRows(pairs))

fun exportComprehensiveSummaryCsv(
    caseTitle: String,
    disclaimer: String,
    historySize: Int,
    benchmarkResult: BenchmarkResult?,
    ledgerResult: FieldLedgerResult?,
): String {
    require(caseTitle.isNotBlank() && historySize >= 0) { "案例名称或历史试验数无效。" }
    val rows = mutableListOf(
        listOf<Any?>("配方案例", caseTitle, "数据声明", disclaimer),
        listOf("配方案例", caseTitle, "历史试验数", historySize),
    )
    if (benchmarkResult != null) {
        benchmarkRows(benchmarkResult).forEach { row ->
            benchmarkHeaders.drop(1).zip(row.drop(1)).forEach { (label, value) ->
                rows.add(listOf("四策略序贯回测", row.first(), label, value))
            }
        }
        rows.add(listOf("四策略序贯回测", "全池", "全池超体积", benchmarkResult.fullPoolHypervolume))
        rows.add(listOf("四策略序贯回测", "全池", "达标超体积", benchmarkResult.targetHypervolume))
    }
    if (ledgerResult != null) {
        ledgerMetrics(ledgerResult).forEach { (label, value) ->
            rows.add(listOf("田间减施账本", caseTitle, label, value))
        }
    }
    return reportCsv(listOf("分组", "案例或策略", "指标", "结果"), rows)
}

private val physicalHeaders = listOf("表面/样品名称", "对照仪器接触角 (°)", "LeafDrop 接触角 (°)", "差值 (°)", "备注")

private fun physicalRows(pairs: List<PhysicalPair>): List<List<Any?>> = pairs.map {
    listOf(it.surface, it.referenceAngleDeg, it.leafdropAngleDeg, it.leafdropAngleDeg - it.referenceAngleDeg, it.notes)
}

private val benchmarkHeaders = listOf(
    "策略", "达标种子的平均试验数", "达标率 (%)", "计入未达标的平均试验数", "预算终点平均超体积",
    "预算终点平均最低接触角 (°)", "预算终点平均最佳滞留量或包封率", "试验次数节省 (%)", "超体积提升 (%)", "接触角降幅 (%)",
)

private fun benchmarkRows(result: BenchmarkResult): List<List<Any?>> = result.summary.map { (strategy, stats) ->
    listOf(strategy, stats.meanRoundsToTarget, stats.reachRatePct, stats.censoredMeanRounds, stats.finalHvMean,
        stats.finalMinAngleMean, stats.finalBestRetentionMean, stats.experimentReductionPct,
        stats.hypervolumeGainPct, stats.angleReductionPct)
}

private fun ledgerMetrics(ledger: FieldLedgerResult): List<Pair<String, Any?>> = with(ledger) {
    listOf(
        "种植面积 (亩)" to areaMu,
        "年度喷施次数" to spraysPerYear,
        "基准单次有效成分用量 (g/亩)" to baselineAiGPerMu,
        "基准滞留率 (%)" to baselineRetentionPct,
        "优化后滞留率 (%)" to optimizedRetentionPct,
        "有效成分单价 (元/kg)" to aiPriceCnyPerKg,
        "基准单次助剂成本 (元/亩)" to baselineAdjuvantCostPerMu,
        "优化后单次助剂成本 (元/亩)" to optimizedAdjuvantCostPerMu,
        "基准与优化滞留率之比" to retentionRatio,
        "等效减施率" to reductionRatio,
        "等效减施率 (%)" to reductionRatioPct,
        "基准年用药量 (g/亩)" to baselineAnnualAiGPerMu,
        "优化后单次用药量 (g/亩)" to optimizedAiGPerMu,
        "年省药量 (g/亩)" to annualAiSavedGPerMu,
        "年省药总量 (kg)" to annualAiSavedTotalKg,
        "年省药成本 (元/亩)" to aiCostSavedCnyPerMu,
        "年助剂成本差额 (元/亩)" to adjuvantDeltaCnyPerMu,
        "年净收益 (元/亩)" to netSavingsCnyPerMu,
        "总年净收益 (万元)" to totalAnnualNetSavingsWan,
        "万亩年环境减排 (kg)" to annualEnvLossReductionKgPer10kMu,
        "测算口径" to assumptions,
    )
}

private fun recommendationTable(recs: List<OptimizationRecommendation>): Pair<List<String>, List<List<Any?>>> {
    val factors = recs.flatMap { it.params.keys }.distinct()
    val objectives = recs.flatMap { it.predMean.keys }.distinct()
    val headers = listOf("推荐序号") + factors + objectives.flatMap { listOf("预测均值 $it", "预测标准差 $it") } +
        listOf("采集分数", "Pareto 改善概率")
    val rows = recs.mapIndexed { index, rec ->
        listOf<Any?>(index + 1) + factors.map { rec.params[it] } +
            objectives.flatMap { listOf(rec.predMean[it], rec.predStd[it]) } + listOf(rec.acqScore, rec.improvesPareto)
    }
    return headers to rows
}

private fun reportCsv(headers: List<String>, rows: List<List<Any?>>): String =
    (listOf(headers) + rows).joinToString("\r\n", postfix = "\r\n") { row -> row.joinToString(",") { safeCsvCell(it) } }

private fun section(title: String, body: String): String = "<section><h2>${escapeHtml(title)}</h2>$body</section>\n"

private fun metricTable(firstHeader: String, metrics: List<Pair<String, Any?>>): String =
    htmlTable(listOf(firstHeader, "结果"), metrics.map { (label, value) -> listOf(label, value) })

private fun htmlTable(headers: List<String>, rows: List<List<Any?>>): String = buildString {
    append("<div class=\"table-wrap\"><table><thead><tr>")
    headers.forEach { append("<th scope=\"col\">${escapeHtml(it)}</th>") }
    append("</tr></thead><tbody>")
    rows.forEach { row ->
        append("<tr>")
        row.forEach { cell ->
            val formatted = when (cell) {
                null -> "—"
                is Double -> String.format(Locale.ROOT, "%.4f", cell)
                else -> cell.toString()
            }
            append("<td>${escapeHtml(formatted)}</td>")
        }
        append("</tr>")
    }
    append("</tbody></table></div>")
}

private fun embeddedPng(bytes: ByteArray, caption: String): String {
    require(bytes.isNotEmpty()) { "报告图片数据不能为空。" }
    val label = escapeHtml(caption)
    val image = Base64.getEncoder().encodeToString(bytes)
    return "<figure><img src=\"data:image/png;base64,$image\" alt=\"$label\"><figcaption>$label</figcaption></figure>"
}

private fun htmlDocument(title: String, content: String): String {
    val heading = escapeHtml(title)
    return """
        <!doctype html>
        <html lang="zh-CN">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
        <title>$heading</title>
        <style>
        :root { color: #183935; background: #eef6f4; font-family: "Microsoft YaHei", "Noto Sans CJK SC", sans-serif; }
        body { max-width: 1040px; margin: 2rem auto; padding: 0 1rem 2rem; }
        header { background: #0f766e; color: white; padding: 1rem 1.5rem; border-radius: .5rem; }
        h1 { margin: .25rem 0; }
        h2 { color: #0f625a; }
        section { background: white; margin: 1rem 0; padding: .1rem 1.1rem 1rem; }
        .table-wrap { overflow-x: auto; margin-bottom: .6rem; }
        table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
        th, td { text-align: left; padding: .45rem .55rem; border-bottom: 1px solid #d9e7e5; }
        th { background: #e2f1ed; }
        .figures { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 1rem; }
        figure { margin: 1rem 0; }
        img { display: block; width: 100%; height: auto; }
        figcaption { text-align: center; margin-top: .4rem; }
        .notes { white-space: pre-wrap; }
        @media (max-width: 560px) { .figures { grid-template-columns: minmax(0, 1fr); } }
        @media print {
            :root, header { color: black; background: white; }
            body { margin: 0; padding: 0; }
            figure, tr { break-inside: avoid; }
            h2 { break-after: avoid; }
            thead { display: table-header-group; }
            .table-wrap { overflow: visible; }
        }
        </style>
        </head>
        <body><header><h1>$heading</h1></header>
        $content</body>
        </html>
    """.trimIndent().trimStart()
}
