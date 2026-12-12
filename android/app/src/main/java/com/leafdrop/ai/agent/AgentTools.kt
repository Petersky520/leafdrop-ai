package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val ANGLE = "contact_angle_deg"
internal const val FIELD_RETENTION = "field_retention_pct"

data class OverviewSnapshot(
    val dataset: FormulationDataset?,
    val measurementSource: String? = null,
    val measurement: ContactAngleResult? = null,
    val sequence: SequenceResult? = null,
    val hasOptimization: Boolean = false,
    val hasBacktest: Boolean = false,
    val hasCalibration: Boolean = false,
    val datasets: Map<String, FormulationDataset> = dataset?.let { mapOf(it.caseKey to it) }.orEmpty(),
    val customCases: Set<String> = emptySet(),
    val fit: FitSettings = FitSettings(),
    val optimizer: OptimizerState = OptimizerState(),
    val benchmark: BenchmarkState = BenchmarkState(),
    val adjuvant: AdjuvantState = AdjuvantState(),
    val cameraPitchDeg: Double? = null,
    val busy: Set<String> = emptySet(),
)

data class CalibrationSnapshot(
    val fitMethod: FitMethod,
    val geometric: CalibrationResult?,
    val pairs: List<PhysicalPair>,
    val statistics: PairStatistics,
)

interface AgentWorkspacePort {
    suspend fun sprayReport(): String = error("请先在拍测页单拍或选择绿叶照片。")
    suspend fun getOverview(): OverviewSnapshot
    suspend fun getDataset(): FormulationDataset?
    suspend fun runOptimization(
        includeEcoCost: Boolean, acquisition: String, batchSize: Int, autoExcludeHighRisk: Boolean,
        allowSilicone: Boolean, manualExcluded: Set<String>, includePrimary: Boolean,
    ): Pair<FormulationDataset, OptimizationResult>
    suspend fun runBacktest(nSeeds: Int, nBudget: Int): Pair<FormulationDataset, BenchmarkResult>
    suspend fun computeFieldLedger(
        baselineRunId: Long?, optimizedRunId: Long?, areaMu: Double?, spraysPerYear: Int?,
        baselineAiGPerMu: Double?, baselineRetentionPct: Double?, optimizedRetentionPct: Double?,
        aiPriceCnyPerKg: Double?, baselineAdjuvantCostPerMu: Double?, optimizedAdjuvantCostPerMu: Double?,
    ): FieldLedgerResult
    suspend fun getCalibration(runGeometric: Boolean, fitMethod: FitMethod?): CalibrationSnapshot
    suspend fun saveTrials(expected: FormulationDataset, updated: FormulationDataset, reset: Boolean)
    suspend fun replacePairs(expected: List<PhysicalPair>, updated: List<PhysicalPair>): PairStatistics
    suspend fun refit(expected: OverviewSnapshot, fit: FitSettings, demo: String?): OverviewSnapshot
    suspend fun changeAdjuvants(options: AdjuvantState): AdjuvantState
    suspend fun changeSurface(x: String, y: String, target: String): OptimizerState
    suspend fun importFile(kind: AgentInput, expected: OverviewSnapshot): OverviewSnapshot?
    suspend fun saveExport(kind: AgentExport): Boolean
    suspend fun executeSwitchCase(caseKey: String): FormulationDataset
    suspend fun executeAppendMeasurement(
        params: Map<String, Any>, measuredRetention: Double?,
    ): Pair<FormulationDataset, FormulationSample>
    suspend fun executeAddPhysicalPair(
        surface: String, referenceAngleDeg: Double, leafdropAngleDeg: Double, notes: String,
    ): Pair<PhysicalPair, PairStatistics>
}

internal fun schema(type: String, description: String, choices: List<String> = emptyList()) =
    json("type" to type, "description" to description).apply {
        if (choices.isNotEmpty()) put("enum", org.json.JSONArray(choices))
    }

internal fun spec(name: String, description: String, vararg fields: Pair<String, JSONObject>, required: List<String> = emptyList()) =
    ToolSpec(name, description, json("type" to "object", "properties" to fields.toMap()).apply {
        if (required.isNotEmpty()) put("required", org.json.JSONArray(required))
    })

internal val measurementParamsSchema = schema("object", "当前案例的全部配方参数，具体字段和范围见工作区概览。").apply {
    val fields = BUILTIN_CASES.values.flatMap { case ->
        case.featureSpecs.map { spec ->
            val type = if (spec is FeatureSpec.Categorical) "string" else "number"
            spec.name to schema(type, case.fieldLabels.getValue(spec.name))
        }
    }.toMap()
    put("properties", json(*fields.toList().toTypedArray()))
}

val AGENT_TOOL_SPECS: List<ToolSpec> = listOf(
    spec("get_workspace_overview", "获取激活配方案例、字段及范围、拍测结果和计算缓存。"),
    spec("query_formulation_data", "查指定案例的记录、筛选统计和全库分布，无需切换案例。编号精查用 run_id。",
        "case_key" to caseSchema(),
        "run_id" to schema("integer", "试验编号"),
        "offset" to offsetSchema(),
        "source" to schema("string", "来源包含的文本"),
        "adjuvant_key" to schema("string", "助剂或壁材键，可用别名"),
        "max_angle_deg" to schema("number", "最大接触角（°）"),
        "min_retention" to schema("number", "最低主性能列数值，单位见案例字段"),
        "sort_by" to schema("string", "字段键，可用 run_id、接触角、主性能、生态成本等。默认 contact_angle_deg"),
        "descending" to schema("boolean", "降序排列，默认 false"),
        "limit" to schema("integer", "返回行数，默认 5，范围 1 至 40")),
    spec("search_green_adjuvants", "查询绿色助剂及替代建议。",
        "crop" to schema("string", "叶面润湿类型，默认随当前案例", CROP_WETTABILITY_PROFILES.keys.toList()),
        "category" to schema("string", "助剂类别", ADJUVANT_CATEGORIES),
        "replace_key" to schema("string", "待替换助剂键或别名，例如 NP-10"),
        "max_eco_score" to schema("number", "生态分上限，默认 4.5"),
        "allow_silicone" to schema("boolean", "允许有机硅，默认 true"),
        "keyword" to schema("string", "匹配助剂、别名、描述或叶面类型的关键字")),
    spec("run_bayesian_optimization", "拟合当前数据并推荐下一批配方，结果同步到寻优页。",
        "include_primary" to schema("boolean", "纳入主性能目标，默认 true"),
        "include_eco_cost" to schema("boolean", "纳入生态成本目标，默认 true"),
        "acquisition" to schema("string", "采集函数，默认 ehvi_mc", listOf("ehvi_mc", "parego")),
        "batch_size" to schema("integer", "每批 1 至 5 组，默认 3"),
        "auto_exclude_high_risk" to schema("boolean", "自动排除传统高风险助剂，默认沿用页面设置"),
        "allow_silicone" to schema("boolean", "允许有机硅，默认沿用页面设置"),
        "manual_excluded" to schema("array", "手动排除的助剂或类别，默认沿用页面设置").put("items", schema("string", "材料或类别"))),
    spec("run_strategy_backtest", "用当前案例运行四策略序贯回测，结果同步到回测页。",
        "n_seeds" to schema("integer", "随机种子数，1 至 30，默认 8"),
        "n_budget" to schema("integer", "试验预算，至少 2 且不得超过试验池，默认最多 16")),
    spec("calculate_field_ledger", "按相同叶面有效沉积折算等效减施，结果同步到回测页。",
        "baseline_run_id" to schema("integer", "基准试验编号，仅提取 field_retention_pct"),
        "optimized_run_id" to schema("integer", "优化试验编号，仅提取 field_retention_pct"),
        "area_mu" to schema("number", "种植面积（亩）"),
        "sprays_per_year" to schema("integer", "年度喷施次数"),
        "baseline_ai_g_per_mu" to schema("number", "基准单次有效成分（g/亩）"),
        "baseline_retention_pct" to schema("number", "显式基准田间滞留率（0 至 100%）"),
        "optimized_retention_pct" to schema("number", "显式优化田间滞留率（0 至 100%）"),
        "ai_price_cny_per_kg" to schema("number", "有效成分单价（元/kg）"),
        "baseline_adjuvant_cost_per_mu" to schema("number", "基准单次助剂成本（元/亩）"),
        "optimized_adjuvant_cost_per_mu" to schema("number", "优化单次助剂成本（元/亩）")),
    spec("inspect_calibration", "查看几何靶标标定与实体配对统计，以区分两类证据。",
        "offset" to offsetSchema(), "limit" to limitSchema(),
        "run_geometric" to schema("boolean", "重新运行 15 组几何靶标，默认 false"),
        "fit_method" to schema("string", "拟合方法，默认 ELLIPSE", FitMethod.entries.map { it.name })),
    spec("request_switch_case", "发起切换激活案例的确认。",
        "case_key" to schema("string", "目标案例键", BUILTIN_CASES.keys.toList()), required = listOf("case_key")),
    spec("request_append_measurement", "发起拍测结果写回确认。先查询工作区获取当前全部参数键和范围。",
        "params" to measurementParamsSchema,
        "measured_retention" to schema("number", "可选的实测主性能（滞留量或包封率，单位见概览）"),
        required = listOf("params")),
    spec("request_add_physical_pair", "发起新增商用仪器实体对照配对的确认。",
        "surface" to schema("string", "表面或样品名称"),
        "reference_angle_deg" to schema("number", "商用仪器接触角（°）"),
        "leafdrop_angle_deg" to schema("number", "LeafDrop 接触角（°）"),
        "notes" to schema("string", "配对备注"),
        required = listOf("surface", "reference_angle_deg", "leafdrop_angle_deg")),
) + analysisSpecs + actionSpecs

internal val readTools = AGENT_TOOL_SPECS.filter {
    it.name in setOf("get_workspace_overview", "query_formulation_data", "search_green_adjuvants",
        "inspect_calibration", "analyze_formulations", "inspect_measurement", "read_analysis")
}.map { tool ->
    if (tool.name != "inspect_calibration") tool else spec(tool.name, "只读查看已有标定结果和配对。",
        "offset" to offsetSchema(), "limit" to limitSchema())
}

internal sealed interface ToolOutcome {
    data class Result(val json: JSONObject, val summary: String, val succeeded: Boolean = true) : ToolOutcome
    data class Awaiting(val action: PreparedAction) : ToolOutcome
}

internal class PreparedAction(
    val confirmation: PendingConfirmation,
    val apply: suspend () -> ToolOutcome.Result,
)

class AgentTools(private val workspace: AgentWorkspacePort) {
    internal suspend fun execute(call: WireToolCall, confirmationId: String, readOnly: Boolean = false): ToolOutcome {
        val args = jsonObject(call.argumentsJson)
        val enabled = if (readOnly) readTools else AGENT_TOOL_SPECS
        val spec = requireNotNull(enabled.find { it.name == call.name }) { if (readOnly) "当前仅允许查询已有数据。" else "未识别工具：${call.name}" }
        args.requireKeys(spec.parametersSchemaJson.optJSONObject("properties")!!.keys().asSequence().toSet())
        if (call.name == "inspect_measurement" && args.optString("section") == "spray") {
            return result(json("report" to workspace.sprayReport()),"已读取雾滴统计")
        }
        return when (call.name) {
            "get_workspace_overview" -> workspace.getOverview().let { result(it.toJson(), "已读取工作区概览") }
            "query_formulation_data" -> workspace.getOverview().selectDataset(args).let { dataset ->
                withContext(Dispatchers.Default) { query(dataset, args) }
            }
            "search_green_adjuvants" -> search(workspace.getDataset(), args)
            "run_bayesian_optimization" -> optimize(args)
            "run_strategy_backtest" -> backtest(args)
            "calculate_field_ledger" -> ledger(args)
            "inspect_calibration" -> calibration(args)
            "request_switch_case" -> switchCase(call, confirmationId, args)
            "request_append_measurement" -> appendMeasurement(call, confirmationId, args)
            "request_add_physical_pair" -> addPair(call, confirmationId, args)
            "analyze_formulations", "inspect_measurement", "read_analysis", "set_adjuvant_filters",
            "calculate_surface" -> analyzeWorkspace(workspace, call.name, args)
            else -> prepareWorkspaceAction(workspace, call, confirmationId, args)
        }
    }

    private suspend fun requireDataset() = checkNotNull(workspace.getDataset()) { "配方数据仍在加载。" }

    private suspend fun optimize(args: JSONObject): ToolOutcome.Result {
        requireDataset()
        val acquisition = args.optNonBlank("acquisition") ?: "ehvi_mc"
        require(acquisition in listOf("ehvi_mc", "parego")) { "采集函数仅支持 ehvi_mc 或 parego。" }
        val batch = (args.integer("batch_size") ?: 3).also {
            require(it in 1..5) { "每批建议试验数须为 1 至 5。" }
        }
        val includePrimary = args.boolean("include_primary", true)
        val includeEco = args.boolean("include_eco_cost", true)
        require(includePrimary || includeEco) { "请在接触角之外再选一个目标。" }
        val options = workspace.getOverview().optimizer
        val excluded = if (args.isNull("manual_excluded")) options.manualExcluded else args.array("manual_excluded").toSet()
        val (dataset, optimization) = workspace.runOptimization(
            includeEco, acquisition, batch, args.boolean("auto_exclude_high_risk", options.autoExcludeHighRisk),
            args.boolean("allow_silicone", options.allowSilicone), excluded, includePrimary,
        )
        val case = dataset.case
        return result(optimization.toJson(case, acquisition), "已生成 ${optimization.recommendations.size} 组配方建议")
    }

    private suspend fun backtest(args: JSONObject): ToolOutcome.Result {
        val dataset = requireDataset()
        val seeds = args.integer("n_seeds") ?: 8
        val budget = args.integer("n_budget") ?: minOf(16, dataset.rows.size)
        require(seeds in 1..30) { "随机种子数须为 1 至 30。" }
        require(budget in 2..dataset.rows.size) { "预算须至少为 2 且不超过当前试验池大小。" }
        val (used, report) = workspace.runBacktest(seeds, budget)
        return result(report.toJson(used.caseKey), "已完成四策略回测")
    }

    private suspend fun ledger(args: JSONObject): ToolOutcome.Result {
        val baselineId = args.runId("baseline_run_id")
        val optimizedId = args.runId("optimized_run_id")
        val baselineRetention = args.number("baseline_retention_pct", 0.0..100.0, positive = true)
        val optimizedRetention = args.number("optimized_retention_pct", 0.0..100.0, positive = true)
        if (baselineId != null || optimizedId != null) {
            val rows = requireDataset().rows
            for ((id, explicit) in listOf(baselineId to baselineRetention, optimizedId to optimizedRetention)) {
                if (id == null) continue
                val row = requireNotNull(rows.find { it.runId == id }) { "当前案例无试验 #$id。" }
                require(explicit != null || row.objectives[FIELD_RETENTION]?.let { it > 0 && it <= 100 } == true) {
                    "试验 #$id 无有效田间滞留率，请显式提供相应滞留率。"
                }
            }
        }
        val ledger = workspace.computeFieldLedger(
            baselineId, optimizedId, args.number("area_mu", positive = true), args.integer("sprays_per_year")?.also {
                require(it >= 0) { "年施药次数须为非负整数。" }
            }, args.number("baseline_ai_g_per_mu"), baselineRetention, optimizedRetention,
            args.number("ai_price_cny_per_kg"), args.number("baseline_adjuvant_cost_per_mu"),
            args.number("optimized_adjuvant_cost_per_mu"),
        )
        return result(ledger.toJson(), "已计算田间减施账本")
    }

    private suspend fun calibration(args: JSONObject): ToolOutcome.Result {
        val method = args.optNonBlank("fit_method")?.let { methodName ->
            requireNotNull(FitMethod.entries.find { it.name == methodName.uppercase() }) { "未识别拟合方法。" }
        }
        val page = args.page()
        val calibration = workspace.getCalibration(args.boolean("run_geometric", false), method)
        return result(json(
            "fit_method" to calibration.fitMethod.name,
            "geometric" to calibration.geometric?.let {
                json("nTargets" to it.records.size, "maeDeg" to it.maeDeg, "rmseDeg" to it.rmseDeg,
                    "maxErrorDeg" to it.maxErrorDeg, "passed" to it.passed,
                    "targets" to it.records.map { r -> json(
                        "trueAngleDeg" to r.trueAngleDeg, "measuredAngleDeg" to r.measuredAngleDeg,
                        "tiltDeg" to r.tiltDeg, "measuredTiltDeg" to r.measuredTiltDeg,
                        "errorDeg" to r.errorDeg, "absErrorDeg" to r.absErrorDeg, "thetaCircle" to r.thetaCircle,
                        "thetaHeightWidth" to r.thetaHeightWidth, "thetaPolyAvg" to r.thetaPolyAvg)
                    })
            },
            "physicalStatistics" to calibration.statistics.toJson(),
            "example_count" to calibration.pairs.count { it in ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS },
            "physicalPairs" to page.slice(calibration.pairs).mapIndexed { i, pair ->
                pair.toJson().put("pair_id", page.offset + i + 1)
            }, "next_offset" to page.next(calibration.pairs.size),
        ), "已读取双层标定结果")
    }

    private suspend fun switchCase(call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
        val key = args.requiredText("case_key")
        val target = requireNotNull(BUILTIN_CASES[key]) { "未识别内置配方案例。" }
        val current = requireDataset()
        require(key != current.caseKey) { "当前已激活该案例。" }
        return pending(call, id, PendingActionType.SWITCH_CASE, "切换配方案例",
            "从「${current.case.title}」切换到「${target.title}」。寻优和回测将使用新案例。") {
            require(requireDataset() === current) { "激活案例已变化，请重新发起确认。" }
            val changed = workspace.executeSwitchCase(key)
            result(json("case_key" to changed.caseKey, "case_title" to changed.case.title, "sample_count" to changed.rows.size),
                "已切换至${changed.case.title}")
        }
    }

    private suspend fun appendMeasurement(call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
        val snapshot = workspace.getOverview()
        val dataset = checkNotNull(snapshot.dataset) { "配方数据仍在加载。" }
        val measurement = snapshot.requireSideMeasurement()
        val rawParams = requireNotNull(args.optJSONObject("params")) { "params 须为配方参数对象。" }
        require(rawParams.keys().asSequence().all { it in dataset.case.featureCols }) { "params 含未知配方参数。" }
        val params = dataset.case.featureSpecs.mapNotNull { spec ->
            require(rawParams.optJSONObject(spec.name) == null && rawParams.optJSONArray(spec.name) == null) {
                "${spec.name} 须为分类值或数值。"
            }
            rawParams.optNonBlank(spec.name)?.let { spec.name to it }
        }.toMap()
        val retention = args.number("measured_retention")
        // Use the same normalization, design-window and physical validation as the measurement tab.
        val row = appendMeasuredSample(dataset, params, measurement.thetaAvg, retention).rows.last()
        val labels = dataset.case.fieldLabels
        val formatted = row.params.entries.joinToString("、") { (key, value) -> "${labels[key]} ${getAdjuvant(value as? String)?.nameZh ?: value}" }
        val performance = if (retention == null) "主性能将按模型估算。" else "${labels[dataset.case.primaryRetentionCol]} $retention。"
        return pending(call, id, PendingActionType.APPEND_MEASUREMENT, "追加拍测结果",
            "写入「${dataset.case.title}」的试验 #${row.runId}。${snapshot.measurementSource.orEmpty()}接触角 ${measurement.thetaAvg}°。$formatted。$performance") {
            val current = workspace.getOverview()
            val currentMeasurement = current.requireSideMeasurement()
            require(current.dataset === dataset && currentMeasurement === measurement) {
                "案例数据或拍测结果已变化，请重新发起确认。"
            }
            appendMeasuredSample(dataset, row.params, currentMeasurement.thetaAvg, retention)
            val (updated, added) = workspace.executeAppendMeasurement(row.params, retention)
            result(json("case_key" to updated.caseKey, "sample" to added.toJson()), "已追加试验 #${added.runId}")
        }
    }

    private suspend fun addPair(call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
        val pair = PhysicalPair(
            args.requiredText("surface"), args.requiredAngle("reference_angle_deg"), args.requiredAngle("leafdrop_angle_deg"),
            args.optNonBlank("notes").orEmpty(),
        )
        val before = workspace.getCalibration(false, null).pairs
        val notes = if (pair.notes.isEmpty()) "" else "备注 ${pair.notes}。"
        return pending(call, id, PendingActionType.ADD_PHYSICAL_PAIR, "新增实体标定对照",
            "${pair.surface}，商用仪器 ${pair.referenceAngleDeg}°，LeafDrop ${pair.leafdropAngleDeg}°。$notes") {
            require(workspace.getCalibration(false, null).pairs == before) { "标定记录已变化，请重新确认。" }
            val (added, stats) = workspace.executeAddPhysicalPair(pair.surface, pair.referenceAngleDeg, pair.leafdropAngleDeg, pair.notes)
            result(json("pair" to added.toJson(), "physicalStatistics" to stats.toJson()), "已新增实体标定对照")
        }
    }
}

private fun OverviewSnapshot.requireSideMeasurement(): ContactAngleResult {
    val result = checkNotNull(measurement) { "当前没有拍测结果，请先完成侧视拍测。" }
    require(result.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK) { "顶视图仅提供铺展尺寸，写回需要侧视接触角。" }
    return result
}

internal fun result(data: JSONObject, summary: String) = ToolOutcome.Result(data.put("status", "ok"), summary)

internal fun pending(
    call: WireToolCall, id: String, type: PendingActionType, title: String, summary: String,
    apply: suspend () -> ToolOutcome.Result,
): ToolOutcome.Awaiting = ToolOutcome.Awaiting(
    PreparedAction(PendingConfirmation(id, call.id, call.name, type, title, summary, call.argumentsJson), apply),
)

internal fun OverviewSnapshot.toJson(): JSONObject = json(
    "active_case" to dataset?.let { data ->
        val case = data.case
        json("case_key" to case.key, "title" to case.title, "sample_count" to data.rows.size,
            "field_labels" to case.fieldLabels, "primary_retention_col" to case.primaryRetentionCol,
            "data_disclaimer" to case.dataDisclaimer, "objectives" to case.allObjectives,
            "objective_directions_maximize" to case.objectiveDirections, "feature_specs" to case.featureSpecs.map { spec ->
                when (spec) {
                    is FeatureSpec.Categorical -> json("name" to spec.name, "choices" to spec.choices)
                    is FeatureSpec.Continuous -> json("name" to spec.name, "min" to spec.low, "max" to spec.high)
                }
            })
    },
    "available_cases" to BUILTIN_CASES.values.map {
        json("case_key" to it.key, "title" to it.title, "sample_count" to datasets[it.key]?.rows?.size,
            "custom" to (it.key in customCases))
    },
    "busy" to busy, "hasLedger" to (benchmark.ledger != null), "hasSurface" to (optimizer.surface != null),
    "measurement" to measurement?.let {
        val side = it.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK
        json("source" to measurementSource, "thetaAvg" to it.thetaAvg.takeIf { side },
            "thetaLeft" to it.thetaLeft.takeIf { side }, "thetaRight" to it.thetaRight.takeIf { side },
            "thetaAsymmetry" to it.thetaAsymmetry.takeIf { side }, "baselineTiltDeg" to it.baselineTiltDeg.takeIf { side },
            "wettingGrade" to it.wettingGrade.takeIf { side }, "spreadingFactor" to it.spreadingFactor.takeIf { side },
            "baseWidthPx" to it.baseWidthPx, "perspectiveMode" to it.perspectiveMode.name,
            "baselineConfidence" to it.baselineConfidence.name, "orientationCorrectionDeg" to it.orientationCorrectionDeg,
            "estimatedPitchDeg" to it.estimatedPitchDeg, "frame_count" to sequence?.frames?.size,
            "method" to it.method.name, "warnings" to it.warnings,
            "kDecaySInv" to sequence?.kDecaySInv.takeIf { side }, "deltaTheta30s" to sequence?.deltaTheta30s.takeIf { side })
    },
    "hasOptimization" to hasOptimization, "hasBacktest" to hasBacktest, "hasCalibration" to hasCalibration,
)

private fun query(dataset: FormulationDataset, args: JSONObject): ToolOutcome.Result {
    val case = dataset.case
    val rows = dataset.rows
    val adjuvant = args.optNonBlank("adjuvant_key")?.let { getAdjuvant(it)?.key ?: it }
    val maxAngle = args.number("max_angle_deg", 0.0..180.0) ?: 180.0
    val minRetention = args.number("min_retention") ?: 0.0
    val primary = case.primaryRetentionCol
    val objectives = (case.allObjectives + rows.flatMap { it.objectives.keys }).distinct()
    val sortKey = args.optNonBlank("sort_by") ?: ANGLE
    require(sortKey in objectives || sortKey == "run_id") { "sort_by 须为当前案例的目标列或 run_id。" }
    val descending = args.boolean("descending", false)
    val run = args.runId("run_id")
    val source = args.optNonBlank("source")
    val matches = rows.filter {
        (run == null || it.runId == run) && (source == null || it.measurementSource.contains(source, true)) &&
        (adjuvant == null || it.params[case.categoricalCol].toString().equals(adjuvant, ignoreCase = true)) &&
            it.objectives.getValue(ANGLE) <= maxAngle && it.objectives.getValue(primary) >= minRetention
    }
    fun sortValue(row: FormulationSample) = if (sortKey == "run_id") row.runId.toDouble() else row.objectives[sortKey]
    val ordered = matches.sortedWith(compareBy<FormulationSample> {
        sortValue(it)?.let { value -> if (descending) -value else value } ?: Double.POSITIVE_INFINITY
    }.thenBy { it.runId })
    val page = args.page(5)
    val records = page.slice(ordered)
    val pareto = computeParetoMask(Array(rows.size) { i ->
        case.objectiveCols.map { rows[i].objectives.getValue(it) }.toDoubleArray()
    }, case.maximize)
    val (highRisk, other) = rows.partition { isHighRiskAdjuvant(it.params[case.categoricalCol] as? String) }
    val (green, unclassified) = other.partition { getAdjuvant(it.params[case.categoricalCol] as? String) != null }
    return result(json(
        "case_key" to case.key, "field_labels" to case.fieldLabels, "primary_retention_col" to primary,
        "data_disclaimer" to case.dataDisclaimer, "total_count" to rows.size, "matched_count" to matches.size,
        "rows" to records.map(FormulationSample::toJson), "next_offset" to page.next(matches.size),
        "matched_stats" to stats(matches, objectives),
        "objective_stats" to stats(rows, objectives),
        "pareto_objectives" to case.objectiveCols,
        "pareto_run_ids" to rows.filterIndexed { index, _ -> pareto[index] }.map { it.runId },
        "best_wetting" to rows.minByOrNull { it.objectives.getValue(ANGLE) }?.toJson(),
        "best_primary_performance" to rows.maxByOrNull { it.objectives.getValue(primary) }?.toJson(),
        "high_risk_controls" to distribution(highRisk, objectives), "green_formulations" to distribution(green, objectives),
        "unclassified_count" to unclassified.size,
    ), "匹配 ${matches.size} / ${rows.size} 组试验，返回 ${records.size} 组及全库统计")
}

internal fun distribution(rows: List<FormulationSample>, objectives: List<String>) =
    json("count" to rows.size, "objective_stats" to stats(rows, objectives))

internal fun stats(rows: List<FormulationSample>, objectives: List<String>) = objectives.associateWith { field ->
    val sorted = rows.mapNotNull { it.objectives[field] }.sorted()
    val middle = sorted.size / 2
    if (sorted.isEmpty()) null else json(
        "n" to sorted.size, "min" to sorted.first(), "max" to sorted.last(),
        "median" to if (sorted.size % 2 == 0) sorted[middle - 1] / 2 + sorted[middle] / 2 else sorted[middle],
        "mean" to sorted.sumOf { it / sorted.size },
    )
}

private fun search(dataset: FormulationDataset?, args: JSONObject): ToolOutcome.Result {
    val crop = args.optNonBlank("crop") ?: when (dataset?.caseKey) {
        "apple_leaf_microcapsule" -> "apple_cab_hydrophobic"
        "botanical_ew_formulation" -> "general_foliar"
        else -> "wheat_wax"
    }
    val replace = args.optNonBlank("replace_key")
    val filter = args.optNonBlank("keyword")
    val eco = args.number("max_eco_score", 0.0..10.0) ?: 4.5
    val allowSilicone = args.boolean("allow_silicone", true)
    val category = args.optNonBlank("category")
    val recommendations = recommendGreenAdjuvants(crop, eco, allowSilicone, category, replace, ADJUVANT_DB.size)
    fun matches(vararg values: String) = filter == null || values.any { it.contains(filter, ignoreCase = true) }
    fun Adjuvant.matchesKeyword() = matches(key, nameZh, nameEn, this.category, compatibilityNotes, *aliases.toTypedArray()) ||
        (filter != null && getAdjuvant(filter)?.key == key)
    val profileMatches = CROP_WETTABILITY_PROFILES.filter { (key, profile) -> matches(key, profile.name) }
    val ranked = recommendations.filter { it.adjuvant.matchesKeyword() || crop in profileMatches }.take(if (filter == null) 6 else 15)
    val records = if (filter == null) emptyList() else ADJUVANT_DB.values.filter {
        it.matchesKeyword() && it.ecoScore <= eco && (allowSilicone || it.key != "trisiloxane_silwet") &&
            (category == null || it.category == category)
    }
    return result(json(
        "crop" to crop,
        "crop_profiles" to profileMatches.mapValues { (_, profile) ->
            json("name" to profile.name, "hlb" to profile.hlb, "surfaceTensionMnM" to profile.surfaceTensionMnM)
        },
        "replaces" to getAdjuvant(replace)?.toJson(), "matches" to records.map(Adjuvant::toJson),
        "recommendations" to ranked.map {
            it.adjuvant.toJson().put("reason", it.reason).put("suitabilityScore", it.suitabilityScore)
                .put("ecoScoreReduction", it.ecoScoreReduction ?: JSONObject.NULL)
        },
    ), "已找到 ${ranked.size} 项绿色助剂推荐")
}

internal fun FormulationSample.toJson() = json("run_id" to runId, "params" to params, "objectives" to objectives, "source" to measurementSource)

internal fun Adjuvant.toJson() = json(
    "key" to key, "nameZh" to nameZh, "nameEn" to nameEn, "category" to category, "hlb" to hlb, "cmcMgL" to cmcMgL,
    "surfaceTensionMnM" to surfaceTensionMnM, "ecoScore" to ecoScore, "costCnyPerKg" to costCnyPerKg,
    "compatibilityNotes" to compatibilityNotes, "aliases" to aliases, "biodegradability" to biodegradability,
    "ecoToxicityTier" to ecoToxicityTier, "recommendedDosagePct" to recommendedDosagePct,
)

internal fun PhysicalPair.toJson() = json(
    "surface" to surface, "referenceAngleDeg" to referenceAngleDeg, "leafdropAngleDeg" to leafdropAngleDeg,
    "example" to (this in ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS), "differenceDeg" to leafdropAngleDeg - referenceAngleDeg, "notes" to notes,
)

internal fun PairStatistics.toJson() = json(
    "nPairs" to nPairs, "maeDeg" to maeDeg, "rmseDeg" to rmseDeg, "r2" to r2, "biasDeg" to biasDeg,
    "loaLowerDeg" to loaLowerDeg, "loaUpperDeg" to loaUpperDeg,
    "regressionSlope" to regressionSlope, "regressionIntercept" to regressionIntercept,
)

internal fun JSONObject.requiredText(key: String): String {
    require(optJSONObject(key) == null && optJSONArray(key) == null) { "$key 须为文本。" }
    return requireNotNull(optNonBlank(key)) { "请提供 $key。" }
}

internal fun JSONObject.requiredAngle(key: String): Double =
    requireNotNull(number(key, 0.0..180.0)) { "请提供 $key。" }

internal fun JSONObject.number(key: String, range: ClosedFloatingPointRange<Double> = 0.0..Double.MAX_VALUE, positive: Boolean = false): Double? {
    if (isNull(key)) return null
    return optDouble(key).also {
        require(it.isFinite() && it in range && (!positive || it > 0)) { "$key 数值超出有效范围。" }
    }
}

internal fun JSONObject.integer(key: String): Int? {
    if (isNull(key)) return null
    val value = optDouble(key)
    require(value in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() && value == value.toInt().toDouble()) {
        "$key 须为整数。"
    }
    return value.toInt()
}

internal fun JSONObject.runId(key: String): Long? {
    if (isNull(key)) return null
    val value = optDouble(key)
    require(value >= 1 && value < 9_007_199_254_740_992.0 && value == value.toLong().toDouble()) { "$key 须为有效的试验编号。" }
    return value.toLong()
}

internal fun JSONObject.boolean(key: String, fallback: Boolean): Boolean {
    if (isNull(key)) return fallback
    require(optString(key).lowercase() in setOf("true", "false")) { "$key 须为布尔值。" }
    return optBoolean(key, fallback)
}

private fun JSONObject.array(key: String): List<String> {
    if (isNull(key)) return emptyList()
    val values = requireNotNull(optJSONArray(key)) { "$key 须为文本数组。" }
    return (0 until values.length()).map {
        require(!values.isNull(it)) { "$key 不得包含空值。" }
        values.optString(it).trim().also { value -> require(value.isNotEmpty()) { "$key 不得包含空值。" } }
    }
}

internal fun OptimizationResult.toJson(case: FormulationCase, acquisition: String): JSONObject {
    return json(
        "case_key" to case.key, "acquisition" to acquisition, "field_labels" to case.fieldLabels,
        "recommendations" to recommendations.map {
            val paramsZh = it.params.entries.associate { (key, value) ->
                case.fieldLabels.getValue(key) to (getAdjuvant(value as? String)?.nameZh ?: value)
            }
            json("params" to it.params, "paramsZh" to paramsZh, "predMean" to it.predMean,
                "acqScore" to it.acqScore, "predStd" to it.predStd, "improvesPareto" to it.improvesPareto)
        },
        "featureImportance" to featureImportance,
    )
}

internal fun BenchmarkResult.toJson(caseKey: String): JSONObject {
    return json(
        "case_key" to caseKey, "nSeeds" to nSeeds, "nBudget" to nBudget,
        "nInit" to nInit, "targetHypervolume" to targetHypervolume,
        "referencePoint" to referencePoint, "objectiveCols" to objectiveCols,
        "fullPoolHypervolume" to fullPoolHypervolume, "targetFraction" to targetFraction,
        "maximize" to maximize, "angleCol" to angleCol, "retentionCol" to retentionCol,
        "strategies" to summary.mapValues { (_, s) -> json(
            "finalBestRetentionMean" to s.finalBestRetentionMean, "reachRatePct" to s.reachRatePct, "meanRoundsToTarget" to s.meanRoundsToTarget,
            "censoredMeanRounds" to s.censoredMeanRounds, "finalHvMean" to s.finalHvMean,
            "finalMinAngleMean" to s.finalMinAngleMean, "experimentReductionPct" to s.experimentReductionPct,
            "hypervolumeGainPct" to s.hypervolumeGainPct, "angleReductionPct" to s.angleReductionPct,
        ) },
    )
}

internal fun FieldLedgerResult.toJson(): JSONObject =
    json("areaMu" to areaMu, "spraysPerYear" to spraysPerYear, "baselineRetentionPct" to baselineRetentionPct,
        "optimizedRetentionPct" to optimizedRetentionPct, "retentionRatio" to retentionRatio,
        "aiPriceCnyPerKg" to aiPriceCnyPerKg, "baselineAdjuvantCostPerMu" to baselineAdjuvantCostPerMu,
        "optimizedAdjuvantCostPerMu" to optimizedAdjuvantCostPerMu, "reductionRatio" to reductionRatio, "reductionRatioPct" to reductionRatioPct,
        "totalAnnualNetSavingsWan" to totalAnnualNetSavingsWan,
        "annualEnvLossReductionKgPer10kMu" to annualEnvLossReductionKgPer10kMu,
        "annualAiSavedTotalKg" to annualAiSavedTotalKg, "assumptions" to assumptions,
        "perMu" to json("baselineAiGPerMu" to baselineAiGPerMu, "optimizedAiGPerMu" to optimizedAiGPerMu,
            "baselineAnnualAiGPerMu" to baselineAnnualAiGPerMu, "annualAiSavedGPerMu" to annualAiSavedGPerMu,
            "aiCostSavedCnyPerMu" to aiCostSavedCnyPerMu, "adjuvantDeltaCnyPerMu" to adjuvantDeltaCnyPerMu,
            "netSavingsCnyPerMu" to netSavingsCnyPerMu))
