package com.leafdrop.ai.core

import com.leafdrop.ai.core.ContactAngleEngine.computePairStatistics
import com.leafdrop.ai.core.ContactAngleEngine.generateSyntheticDropletTarget
import com.leafdrop.ai.core.ContactAngleEngine.measureContactAngle
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportExporterTest {
    private val unsafe = "<script>alert(\"叶面&'\")</script>"

    @Test
    fun wettingReportEmbedsBothPngFilesAndEscapesText() {
        val target = generateSyntheticDropletTarget(90.0, 0.0, width = 320, height = 240)
        val result = measureContactAngle(target).copy(
            warnings = listOf(unsafe),
            orientationCorrectionDeg = 35.0,
            baselineConfidence = BaselineConfidence.MEDIUM,
            baselineMethodNote = unsafe,
            estimatedPitchDeg = 18.0,
            perspectiveMode = CapturePerspectiveMode.OBLIQUE_CORRECTED,
            apparentThetaAvg = 89.4,
        )
        val frame = SequenceFrame(0, 0.0, 90.0, 90.0, 90.0, 0.0, 48.0, 24.0, 0.0, 1.0, unsafe)
        val original = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aBcUAAAAASUVORK5CYII="
        val annotated = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII="
        val report = exportWettingReportHtml(result, unsafe, Base64.getDecoder().decode(original),
            Base64.getDecoder().decode(annotated), listOf(frame), unsafe)
        assertTrue(report.startsWith("<!doctype html>"))
        assertTrue(report.contains("name=\"viewport\""))
        assertTrue(report.contains("grid-template-columns: repeat(2"))
        assertTrue(report.contains("src=\"data:image/png;base64,$original\""))
        assertTrue(report.contains("src=\"data:image/png;base64,$annotated\""))
        assertTrue(report.contains("动态润湿"))
        assertTrue(report.contains("多项式右角"))
        assertTrue(report.contains("自动纠偏总角 (°)"))
        assertTrue(report.contains("基线置信度"))
        assertTrue(report.contains("中等置信"))
        assertTrue(report.contains("基线识别方式"))
        assertTrue(report.contains("拍摄视角模式"))
        assertTrue(report.contains("俯拍透视校正"))
        assertTrue(report.contains("估算俯角 (°)"))
        assertTrue(report.contains("校正前表观角 (°)"))
        assertEquals(6, Regex(Regex.escape(escapeHtml(unsafe))).findAll(report).count())
        assertFalse(report.contains("<script"))
        assertFalse(report.contains("https://"))
        assertEquals("&amp;&lt;&gt;&quot;&#39;", escapeHtml("&<>\"'"))
    }

    @Test
    fun calibrationAndComprehensiveReportsEscapeEveryDataTable() {
        val pair = PhysicalPair(unsafe, 42.0, 41.0, unsafe)
        val record = CalibrationRecord(30.0, 3.0, 30.1, 0.1, 0.1, 3.02, 30.12, 30.14, 30.5)
        val target = CalibrationResult(listOf(record), 0.1, 0.1, 0.1, true)
        val calibration = exportCalibrationReportHtml(target, computePairStatistics(listOf(pair)), listOf(pair))
        assertTrue(calibration.contains("第一层 · 几何靶标标定"))
        assertTrue(calibration.contains("Bland–Altman"))
        assertTrue(calibration.contains("30.1000"))
        assertEquals(2, Regex(Regex.escape(escapeHtml(unsafe))).findAll(calibration).count())
        assertFalse(calibration.contains("<script"))

        val recommendation = OptimizationRecommendation(mapOf(unsafe to unsafe), mapOf(unsafe to 31.0),
            mapOf(unsafe to 1.1), 0.2, 0.5)
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val benchmark = runBenchmark(dataset, dataset.case.objectiveCols, dataset.case.maximize, nBudget = 4, nSeeds = 1)
        val ledger = fieldReductionLedger(10000.0, 4, 20.0, 25.0, 50.0, 500.0)
        val comprehensive = exportComprehensiveReportHtml(unsafe, unsafe, dataset.rows.size, listOf(recommendation),
            benchmark, ledger)
        assertTrue(comprehensive.contains("年度喷施次数"))
        assertTrue(comprehensive.contains("回测收敛曲线数据"))
        assertTrue(comprehensive.contains("50.0000"))
        assertTrue(comprehensive.contains("预测标准差 ${escapeHtml(unsafe)}"))
        assertFalse(comprehensive.contains("<script"))
    }

    @Test
    fun reportCsvEscapesFormulasQuotesAndPreservesNumericSigns() {
        val pair = PhysicalPair("=HYPERLINK(\"x\")", 42.0, 41.0, "@公式,\n第二行")
        val csv = exportPhysicalCalibrationCsv(listOf(pair))
        assertTrue(csv.contains("\"'=HYPERLINK(\"\"x\"\")\""))
        assertTrue(csv.contains("\"'@公式,\n第二行\""))
        assertTrue(csv.contains("42.0,41.0,-1.0,"))

        val recommendation = OptimizationRecommendation(mapOf("+因子" to "-指令"), mapOf("角度" to 31.0),
            mapOf("角度" to 1.1), 0.2, 0.5)
        val suggestions = exportRecommendationsCsv(listOf(recommendation))
        assertTrue(suggestions.contains("'+因子"))
        assertTrue(suggestions.contains("'-指令"))
        val summary = exportComprehensiveSummaryCsv("＝案例", " +注释", 1, null, null)
        assertTrue(summary.contains("'＝案例"))
        assertTrue(summary.contains("' +注释"))
    }
}
