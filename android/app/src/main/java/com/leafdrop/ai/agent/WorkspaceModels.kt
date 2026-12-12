package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*

/** Device-independent inputs and cached results shared by the screens and tools. */
data class OptimizerState(
    val targets: List<String> = listOf(ANGLE, "retention_mg_cm2"),
    val acquisition: String = "ehvi_mc",
    val batchSize: Int = 3,
    val autoExcludeHighRisk: Boolean = true,
    val allowSilicone: Boolean = true,
    val manualExcluded: Set<String> = emptySet(),
    val result: OptimizationResult? = null,
    val surfaceX: String = "adjuvant_pct",
    val surfaceY: String = "oil_phase_pct",
    val surfaceTarget: String = ANGLE,
    val surface: PredictionSurface? = null,
)

data class AdjuvantState(
    val crop: String = "wheat_wax",
    val category: String? = null,
    val maxEcoScore: Float = 4.5f,
    val allowSilicone: Boolean = true,
    val replaceKey: String? = null,
    val query: String = "",
    val recommendations: List<AdjuvantRecommendation> = emptyList(),
)

enum class LedgerField(val label: String, val initial: String) {
    AREA("种植面积 (亩)", "10000"),
    SPRAYS("年施药次数", "4"),
    BASE_AI("基准有效成分 (g/亩·次)", "30"),
    BASE_RETENTION("基准田间滞留率 (%)", "32"),
    OPT_RETENTION("优化田间滞留率 (%)", "64"),
    PRICE("原药单价 (元/kg)", "120"),
    BASE_COST("基准助剂成本 (元/亩·次)", "2.5"),
    OPT_COST("优化助剂成本 (元/亩·次)", "3.2"),
}

data class BenchmarkState(
    val seeds: Int = 8,
    val budget: Int = 16,
    val result: BenchmarkResult? = null,
    val inputs: Map<LedgerField, String> = LedgerField.entries.associateWith { it.initial },
    val baselineRun: Long? = null,
    val optimizedRun: Long? = null,
    val ledger: FieldLedgerResult? = null,
    val ledgerError: String? = null,
)

data class FitSettings(
    val method: FitMethod = FitMethod.ELLIPSE,
    val polarity: DropletPolarity = DropletPolarity.BACKLIGHT_DARK_DROP,
    val baselineY: Float = 0f,
    val baselineTilt: Float = 0f,
)

enum class AgentInput(val label: String, val mimeTypes: List<String>) {
    IMAGE("图片", listOf("image/*")), VIDEO("视频", listOf("video/*")),
    CSV("配方 CSV", listOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream")),
}

enum class AgentExport(val label: String) {
    DATASET("当前配方表 CSV"), TEMPLATE("配方模板 CSV"), ANNOTATED("标注图 PNG"),
    WETTING("含原图的润湿报告 HTML"), RECOMMENDATIONS("推荐配方 CSV"),
    COMPREHENSIVE_HTML("综合报告 HTML"), COMPREHENSIVE_CSV("综合摘要 CSV"),
    CALIBRATION_HTML("标定报告 HTML"), CALIBRATION_CSV("标定对照 CSV"),
    AGENT_REPORT_MD("聊天纪要 Markdown"),
}

/** Keep manually entered rates. Invalidate rates bound to a removed row or a cleared field. */
internal fun BenchmarkState.afterTrialChanges(before: FormulationDataset, after: FormulationDataset): BenchmarkState {
    val values = inputs.toMutableMap()
    fun refresh(id: Long?, field: LedgerField): Long? {
        val old = before.rows.find { it.runId == id }?.objectives?.get(FIELD_RETENTION)
        val row = after.rows.find { it.runId == id }
        val rate = row?.objectives?.get(FIELD_RETENTION)
        if (old != rate && (old == null || values[field]?.toDoubleOrNull() == old)) {
            values[field] = rate?.toString().orEmpty()
        }
        return row?.runId
    }
    return copy(baselineRun = refresh(baselineRun, LedgerField.BASE_RETENTION),
        optimizedRun = refresh(optimizedRun, LedgerField.OPT_RETENTION), inputs = values,
        budget = minOf(budget, after.rows.size), result = null, ledger = null, ledgerError = null)
}
