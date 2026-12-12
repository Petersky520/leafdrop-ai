package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolsAndOrchestratorTest {
    private val config = AgentConfig(apiKey = "test-key-never-export")

    @Test fun queryFiltersAndSortsWhileReportingFullDatasetPareto() = runBlocking {
        val workspace = FakeWorkspacePort()
        val dataset = workspace.dataset
        val args = json("adjuvant_key" to "NP-10", "max_angle_deg" to 150, "min_retention" to 0.5,
            "sort_by" to ANGLE, "descending" to true, "limit" to 2)
        val answer = AgentTools(workspace).calculate("query_formulation_data", args)
        val expected = dataset.rows.filter {
            it.params[dataset.case.categoricalCol] == "np_10" && it.objectives.getValue(ANGLE) <= 150 &&
                it.objectives.getValue(dataset.case.primaryRetentionCol) >= 0.5
        }.sortedByDescending { it.objectives.getValue(ANGLE) }
        assertTrue(expected.size > 2)
        assertEquals(expected.size, answer.optInt("matched_count"))
        assertEquals(expected.take(2).map { it.runId }, answer.reqArr("rows").objects().map { it.optLong("run_id") })
        val mask = computeParetoMask(dataset.rows.map { row ->
            dataset.case.objectiveCols.map(row.objectives::getValue).toDoubleArray()
        }.toTypedArray(), dataset.case.maximize)
        val ids = answer.reqArr("pareto_run_ids")
        assertEquals(dataset.rows.filterIndexed { index, _ -> mask[index] }.map { it.runId }, (0 until ids.length()).map(ids::optLong))
        val avg = dataset.rows.map { it.objectives.getValue(ANGLE) }.average()
        assertEquals(avg, answer.reqObj("objective_stats").reqObj(ANGLE).optDouble("mean"), 1e-10)
        assertEquals(dataset.rows.size, answer.reqObj("high_risk_controls").optInt("count") +
            answer.reqObj("green_formulations").optInt("count"))
    }

    @Test fun calculationToolsReuseRealWorkspaceEngines() = runBlocking {
        val workspace = FakeWorkspacePort()
        val tools = AgentTools(workspace)
        val recommendation = tools.calculate("search_green_adjuvants", json("replace_key" to "NP-10", "allow_silicone" to false))
        val expected = recommendGreenAdjuvants(allowSilicone = false, replaceKey = "NP-10")
        assertEquals(expected.map { it.adjuvant.key }, recommendation.reqArr("recommendations").objects().map { it.optString("key") })
        val keyword = tools.calculate("search_green_adjuvants", json("keyword" to "APG-0810"))
        assertEquals("apg_0810", keyword.reqArr("recommendations").reqObj(0).optString("key"))
        val optimization = tools.calculate("run_bayesian_optimization", json("batch_size" to 1))
        assertEquals(1, optimization.reqArr("recommendations").length())
        assertEquals(workspace.optimization!!.recommendations.first().predMean.getValue(ANGLE),
            optimization.reqArr("recommendations").reqObj(0).reqObj("predMean").optDouble(ANGLE), 1e-10)
        assertTrue(optimization.reqObj("featureImportance").has(ANGLE))
        val backtest = tools.calculate("run_strategy_backtest", json("n_seeds" to 1, "n_budget" to 5))
        val name = STRATEGIES.first()
        assertEquals(4, backtest.reqObj("strategies").length())
        assertEquals(workspace.benchmark!!.summary.getValue(name).finalHvMean,
            backtest.reqObj("strategies").reqObj(name).optDouble("finalHvMean"), 1e-12)
        val ledger = tools.calculate("calculate_field_ledger", json("baseline_run_id" to 1, "optimized_run_id" to 2,
            "baseline_retention_pct" to 25.0, "area_mu" to 10_000, "ai_price_cny_per_kg" to 130))
        assertEquals(25.0, ledger.optDouble("baselineRetentionPct"), 0.0)
        assertEquals(60.0, ledger.optDouble("optimizedRetentionPct"), 0.0)
        assertEquals(fieldReductionLedger(10_000.0, 4, 30.0, 25.0, 60.0, 130.0).reductionRatioPct,
            ledger.optDouble("reductionRatioPct"), 1e-12)
        val calibration = tools.calculate("inspect_calibration", json("run_geometric" to true))
        assertEquals(15, calibration.reqObj("geometric").optInt("nTargets"))
        assertEquals(workspace.geometric!!.maeDeg, calibration.reqObj("geometric").optDouble("maeDeg"), 1e-12)
        assertEquals(workspace.pairs.size, calibration.reqArr("physicalPairs").length())
        assertEquals(workspace.pairs.size, calibration.reqObj("physicalStatistics").optInt("nPairs"))
    }

    @Test fun inspectCalibrationRespectsExplicitFitMethodWithoutRunning() = runBlocking {
        val workspace = FakeWorkspacePort()
        val tools = AgentTools(workspace)
        tools.calculate("inspect_calibration", json("run_geometric" to true, "fit_method" to "ELLIPSE"))
        val cached = tools.calculate("inspect_calibration", json("run_geometric" to false))
        assertEquals("ELLIPSE", cached.optString("fit_method"))
        assertFalse(cached.isNull("geometric"))
        val mismatched = tools.calculate("inspect_calibration", json("run_geometric" to false, "fit_method" to "CIRCLE"))
        assertEquals("CIRCLE", mismatched.optString("fit_method"))
        assertTrue(mismatched.isNull("geometric"))
    }

    @Test fun invalidAppendNeverPausesAndReturnsErrorToModel() = runBlocking {
        val workspace = FakeWorkspacePort()
        val measured = workspace.measurement!!
        val valid = workspace.dataset.rows.first().params
        val invalid = listOf(
            Triple(null, valid, "没有拍测"),
            Triple(measured.copy(perspectiveMode = CapturePerspectiveMode.TOP_DOWN_FALLBACK), valid, "顶视"),
            Triple(measured, valid + ("adjuvant_pct" to 99), "超出"),
            Triple(measured, valid - "shear_rpm", "缺失"),
        )
        for ((measurement, params, expectedError) in invalid) {
            workspace.measurement = measurement
            val transport = RecordingTransport(calls("request_append_measurement" to json("params" to params)), textReply("请检查输入"))
            val orchestrator = AgentOrchestrator(workspace, LlmClient(transport))
            val result = orchestrator.sendMessage(config, "追加拍测") as AgentTurnResult.Completed
            assertFalse(result.message.toolCalls.single().succeeded)
            assertEquals("error", transport.toolResults(1).single().optString("status"))
            assertTrue(transport.toolResults(1).single().optString("message").contains(expectedError))
        }
        assertEquals(0, workspace.appends)
    }

    @Test fun mixedToolBatchExecutesInOrderAndPausesForEachMutation() = runBlocking {
        val workspace = FakeWorkspacePort()
        val params = workspace.dataset.rows.first().params
        val originalSize = workspace.dataset.rows.size
        val originalPairs = workspace.pairs.size
        val transport = RecordingTransport(
            calls(
                "get_workspace_overview" to JSONObject(),
                "request_append_measurement" to json("params" to params),
                "request_add_physical_pair" to json("surface" to "小麦", "reference_angle_deg" to 50, "leafdrop_angle_deg" to 51),
                "request_switch_case" to json("case_key" to "apple_leaf_microcapsule"),
            ),
            textReply("写回和标定完成，保留当前案例。"),
            textReply("这是后续分析。"),
        )
        val orchestrator = AgentOrchestrator(workspace, LlmClient(transport))
        val append = orchestrator.sendMessage(config, "处理工作区") as AgentTurnResult.AwaitingConfirmation
        assertEquals(PendingActionType.APPEND_MEASUREMENT, append.confirmation.actionType)
        assertEquals(1, transport.requests.size)
        assertEquals(originalSize, workspace.dataset.rows.size)
        assertEquals(originalPairs, workspace.pairs.size)
        val pair = orchestrator.resolveConfirmation(true) as AgentTurnResult.AwaitingConfirmation
        assertEquals(PendingActionType.ADD_PHYSICAL_PAIR, pair.confirmation.actionType)
        assertEquals(originalSize + 1, workspace.dataset.rows.size)
        assertEquals(originalPairs, workspace.pairs.size)
        val switch = orchestrator.resolveConfirmation(true) as AgentTurnResult.AwaitingConfirmation
        assertEquals(PendingActionType.SWITCH_CASE, switch.confirmation.actionType)
        assertEquals(originalPairs + 1, workspace.pairs.size)
        assertEquals("wheat_wax_nanoemulsion", workspace.dataset.caseKey)
        val result = orchestrator.resolveConfirmation(false) as AgentTurnResult.Completed
        assertEquals("写回和标定完成，保留当前案例。", result.message.content)
        assertEquals("wheat_wax_nanoemulsion", workspace.dataset.caseKey)
        assertEquals(4, result.message.toolCalls.size)
        assertEquals(listOf("ok", "ok", "ok", "rejected_by_user"), transport.toolResults(1).map { it.optString("status") })
        assertEquals(originalSize + 1, transport.toolResults(1)[1].reqObj("sample").optInt("run_id"))
        orchestrator.sendMessage(config, "继续分析")
        val history = JSONObject(transport.requests.last().bodyJson).reqArr("messages").objects()
        assertTrue(history.any { it.optString("role") == "assistant" && it.optString("content") == result.message.content })
        assertEquals("继续分析", history.last().optString("content"))
    }

    @Test fun rejectAppendAndStaleApprovalDoNotMutateAndContinue() = runBlocking {
        for (approve in listOf(false, true)) {
            val workspace = FakeWorkspacePort()
            val transport = RecordingTransport(
                calls("request_append_measurement" to json("params" to workspace.dataset.rows.first().params)),
                textReply("已收到结果。"),
            )
            val orchestrator = AgentOrchestrator(workspace, LlmClient(transport))
            assertTrue(orchestrator.sendMessage(config, "追加测量") is AgentTurnResult.AwaitingConfirmation)
            if (approve) workspace.measurement = workspace.measurement!!.copy(thetaAvg = 77.0)
            val result = orchestrator.resolveConfirmation(approve) as AgentTurnResult.Completed
            assertFalse(result.message.toolCalls.single().succeeded)
            assertEquals(if (approve) "error" else "rejected_by_user", transport.toolResults(1).single().optString("status"))
            assertEquals(0, workspace.appends)
        }
    }

    @Test fun invalidPairsAndCasesReturnErrorsAndValidSwitchRequiresApproval() = runBlocking {
        val workspace = FakeWorkspacePort()
        val transport = RecordingTransport(calls(
            "request_add_physical_pair" to json("surface" to "叶片", "reference_angle_deg" to 181, "leafdrop_angle_deg" to 55),
            "request_switch_case" to json("case_key" to workspace.dataset.caseKey),
            "request_switch_case" to json("case_key" to "apple_leaf_microcapsule"),
        ), textReply("切换完成。"))
        val orchestrator = AgentOrchestrator(workspace, LlmClient(transport))
        assertTrue(orchestrator.sendMessage(config, "请换一个案例") is AgentTurnResult.AwaitingConfirmation)
        assertEquals(0, workspace.switches)
        assertTrue(orchestrator.resolveConfirmation(true) is AgentTurnResult.Completed)
        assertEquals("apple_leaf_microcapsule", workspace.dataset.caseKey)
        assertEquals(1, workspace.switches)
        assertEquals(listOf("error", "error", "ok"), transport.toolResults(1).map { it.optString("status") })
    }

    @Test fun stepLimitSkipsRemainingMutationAndSummarizesWithoutTools() = runBlocking {
        val workspace = FakeWorkspacePort()
        val first = calls("get_workspace_overview" to JSONObject(),
            "request_switch_case" to json("case_key" to "apple_leaf_microcapsule"))
        val transport = RecordingTransport(first, first)
        val orchestrator = AgentOrchestrator(workspace, LlmClient(transport))
        val result = orchestrator.sendMessage(config.copy(maxToolSteps = 1), "分析然后切换") as AgentTurnResult.Completed
        assertTrue(result.message.content.contains("工具调用上限"))
        assertEquals(0, workspace.switches)
        assertEquals(2, transport.requests.size)
        assertFalse(JSONObject(transport.requests.last().bodyJson).has("tools"))
        assertEquals("step_limit", transport.toolResults(1).last().optString("status"))
    }

    @Test fun markdownRedactsSecretsFromEverySectionAndKeepsOnlyEndpointHost() {
        val key = config.apiKey
        val record = ToolCallRecord("test-id", "query", """{"password":"$key"}""", "x-goog-api-key: header-key", false, 12)
        val message = ChatMessage("message", ChatRole.ASSISTANT, "分析 $key", listOf(record), "Bearer leaked-token", 0)
        val report = exportAgentMarkdown(listOf(message), config.copy(baseUrl = "https://example.com/private?key=$key"),
            loadBuiltinDataset("wheat_wax_nanoemulsion"))
        for (secret in listOf(key, "leaked-token", "header-key", "/private", "?key=")) assertFalse(report.contains(secret))
        assertTrue(report.contains("example.com"))
        assertTrue(report.contains("query"))
    }

    private suspend fun AgentTools.calculate(name: String, args: JSONObject) =
        (execute(WireToolCall("test", name, args.toString()), "test") as ToolOutcome.Result).json

    private fun calls(vararg tools: Pair<String, JSONObject>): String = json("choices" to listOf(
        json("message" to json("tool_calls" to tools.mapIndexed { index, (name, args) ->
            json("id" to "call_$index", "function" to json("name" to name, "arguments" to args.toString()))
        })),
    )).toString()

    private fun textReply(text: String) = json("choices" to listOf(json("message" to json("content" to text)))).toString()

    private fun RecordingTransport.toolResults(index: Int) = JSONObject(requests[index].bodyJson)
        .reqArr("messages").objects().filter { it.optString("role") == "tool" }.map { JSONObject(it.optString("content")) }
}

internal class FakeWorkspacePort : AgentWorkspacePort {
    var dataset = loadBuiltinDataset("wheat_wax_nanoemulsion").let {
        it.copy(rows = it.rows.map { row ->
            row.copy(objectives = row.objectives + ("field_retention_pct" to if (row.runId == 1L) 30.0 else 60.0))
        })
    }
    var measurement: ContactAngleResult? = ContactAngleEngine.generateDemoDroplet("optimized_wetting").image!!.let {
        ContactAngleEngine.measureContactAngle(it)
    }
    var optimization: OptimizationResult? = null
    var benchmark: BenchmarkResult? = null
    var geometric: CalibrationResult? = null
    var pairs = ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS
    var appends = 0
    var switches = 0

    var other = loadBuiltinDataset("apple_leaf_microcapsule")
    var customCases = emptySet<String>()
    var exported: AgentExport? = null
    var fit = FitSettings()
    var adjuvants = AdjuvantState()
    var surface: PredictionSurface? = null
    var sequence: SequenceResult? = null
    var ledger: FieldLedgerResult? = null
    override suspend fun getOverview() =
        OverviewSnapshot(dataset, "合成示例", measurement, sequence, hasOptimization = optimization != null,
            hasBacktest = benchmark != null, datasets = listOf(other, dataset).associateBy { it.caseKey },
            customCases = customCases, fit = fit, optimizer = OptimizerState(result = optimization, surface = surface),
            benchmark = BenchmarkState(result = benchmark, ledger = ledger), adjuvant = adjuvants)

    override suspend fun getDataset() = dataset

    override suspend fun runOptimization(
        includeEcoCost: Boolean, acquisition: String, batchSize: Int, autoExcludeHighRisk: Boolean,
        allowSilicone: Boolean, manualExcluded: Set<String>, includePrimary: Boolean,
    ): Pair<FormulationDataset, OptimizationResult> {
        val case = dataset.case
        val cols = listOfNotNull(ANGLE, case.primaryRetentionCol.takeIf { includePrimary }, "eco_cost_index".takeIf { includeEcoCost })
        val optimizer = MultiObjectiveBayesianOptimizer(case.featureSpecs, cols, cols.map(case.objectiveDirections::getValue), acquisition)
        val result = optimizer.suggest(dataset, batchSize, autoExcludeHighRisk, allowSilicone, manualExcluded)
        optimization = result
        return dataset to result
    }

    override suspend fun runBacktest(nSeeds: Int, nBudget: Int): Pair<FormulationDataset, BenchmarkResult> {
        val case = dataset.case
        val result = runBenchmark(dataset, case.objectiveCols, case.maximize, minOf(4, nBudget), nBudget, nSeeds,
            retentionCol = case.primaryRetentionCol)
        benchmark = result
        return dataset to result
    }

    override suspend fun computeFieldLedger(
        baselineRunId: Long?, optimizedRunId: Long?, areaMu: Double?, spraysPerYear: Int?, baselineAiGPerMu: Double?,
        baselineRetentionPct: Double?, optimizedRetentionPct: Double?, aiPriceCnyPerKg: Double?,
        baselineAdjuvantCostPerMu: Double?, optimizedAdjuvantCostPerMu: Double?,
    ): FieldLedgerResult {
        fun retention(id: Long?) = dataset.rows.find { it.runId == id }?.objectives?.get("field_retention_pct")
        return fieldReductionLedger(areaMu ?: 10_000.0, spraysPerYear ?: 4, baselineAiGPerMu ?: 30.0,
            baselineRetentionPct ?: retention(baselineRunId) ?: 32.0, optimizedRetentionPct ?: retention(optimizedRunId) ?: 64.0,
            aiPriceCnyPerKg ?: 120.0, baselineAdjuvantCostPerMu ?: 2.5, optimizedAdjuvantCostPerMu ?: 3.2)
    }

    var cachedGeometricMethod: FitMethod? = null
    override suspend fun getCalibration(runGeometric: Boolean, fitMethod: FitMethod?): CalibrationSnapshot {
        val targetMethod = fitMethod ?: cachedGeometricMethod ?: FitMethod.ELLIPSE
        if (runGeometric) {
            geometric = ContactAngleEngine.runBenchmarkCalibration(method = targetMethod)
            cachedGeometricMethod = targetMethod
        }
        return CalibrationSnapshot(
            targetMethod,
            geometric.takeIf { cachedGeometricMethod == targetMethod },
            pairs,
            ContactAngleEngine.computePairStatistics(pairs),
        )
    }

    override suspend fun saveTrials(expected: FormulationDataset, updated: FormulationDataset, reset: Boolean) {
        if (expected === dataset) dataset = updated else if (expected === other) other = updated else error("stale")
        customCases = if (reset) customCases - updated.caseKey else customCases + updated.caseKey
    }

    override suspend fun replacePairs(expected: List<PhysicalPair>, updated: List<PhysicalPair>): PairStatistics {
        check(expected == pairs)
        pairs = updated
        return ContactAngleEngine.computePairStatistics(pairs)
    }

    override suspend fun refit(expected: OverviewSnapshot, fit: FitSettings, demo: String?): OverviewSnapshot {
        this.fit = fit
        val image = demo?.let { ContactAngleEngine.generateDemoDroplet(it).image } ?: measurement!!.originalImage
        measurement = ContactAngleEngine.measureContactAngle(image, method = fit.method, polarity = fit.polarity,
            baselineYOffsetPx = fit.baselineY.toDouble(), baselineTiltOffsetDeg = fit.baselineTilt.toDouble())
        return getOverview()
    }

    override suspend fun changeAdjuvants(options: AdjuvantState): AdjuvantState {
        adjuvants = options.copy(recommendations = recommendGreenAdjuvants(options.crop, options.maxEcoScore.toDouble(),
            options.allowSilicone, options.category, options.replaceKey))
        return adjuvants
    }

    override suspend fun changeSurface(x: String, y: String, target: String) =
        getOverview().optimizer.copy(surfaceX = x, surfaceY = y, surfaceTarget = target)

    var cancelledPicker = false
    var imported: AgentInput? = null

    override suspend fun saveExport(kind: AgentExport): Boolean {
        if (cancelledPicker) return false
        exported = kind
        return true
    }

    override suspend fun importFile(kind: AgentInput, expected: OverviewSnapshot): OverviewSnapshot? {
        if (cancelledPicker) return null
        imported = kind
        return getOverview()
    }

    override suspend fun executeSwitchCase(caseKey: String): FormulationDataset {
        dataset = loadBuiltinDataset(caseKey)
        switches++
        return dataset
    }

    override suspend fun executeAppendMeasurement(
        params: Map<String, Any>, measuredRetention: Double?,
    ): Pair<FormulationDataset, FormulationSample> {
        dataset = appendMeasuredSample(dataset, params, measurement!!.thetaAvg, measuredRetention)
        appends++
        return dataset to dataset.rows.last()
    }

    override suspend fun executeAddPhysicalPair(
        surface: String, referenceAngleDeg: Double, leafdropAngleDeg: Double, notes: String,
    ): Pair<PhysicalPair, PairStatistics> {
        val pair = PhysicalPair(surface, referenceAngleDeg, leafdropAngleDeg, notes)
        pairs = pairs + pair
        return pair to ContactAngleEngine.computePairStatistics(pairs)
    }
}
