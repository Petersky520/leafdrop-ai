package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import com.leafdrop.ai.data.decodeDatasetJson
import com.leafdrop.ai.data.encodeDatasetJson
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkspaceAutomationTest {
    private val port = FakeWorkspacePort()
    private val tools = AgentTools(port)
    private val config = AgentConfig(apiKey = "never-send-this-key")

    private suspend fun execute(name: String, args: JSONObject = json(), readOnly: Boolean = false) =
        tools.execute(WireToolCall("one", name, args.toString()), "approval", readOnly)

    private suspend fun query(name: String, args: JSONObject = json()) =
        (execute(name, args) as ToolOutcome.Result).json

    private suspend fun prepare(name: String, args: JSONObject) = (execute(name, args) as ToolOutcome.Awaiting).action

    private fun changes(vararg rows: JSONObject) = json("case_key" to port.dataset.caseKey, "changes" to rows.toList())

    private fun update(id: Int, vararg values: Pair<String, Any?>) =
        json("operation" to "update", "run_id" to id, "objectives" to json(*values))

    private suspend fun rejected(action: suspend () -> Unit) {
        try {
            action()
            fail("invalid or stale action succeeded")
        } catch (_: IllegalArgumentException) {
            // Validation rejects before a mutation.
        }
    }

    @Test fun readsInactiveCustomDatasetAndPagesBeyondFortyWithFullStatistics() = runBlocking {
        val first = port.other.rows.first()
        port.other = port.other.copy(rows = List(46) { first.copy(runId = it + 101L, measurementSource = "外部记录") })
        val answer = query("query_formulation_data", json("case_key" to port.other.caseKey, "sort_by" to "run_id",
            "source" to "外部", "offset" to 40, "limit" to 3))
        assertEquals(43, answer.optInt("next_offset"))
        assertEquals(46, answer.reqObj("matched_stats").reqObj(ANGLE).optInt("n"))
        assertEquals(141L, answer.reqArr("rows").reqObj(0).optLong("run_id"))
        val id = query("query_formulation_data", json("case_key" to port.other.caseKey, "run_id" to 146))
        assertEquals(1, id.optInt("matched_count"))
        assertTrue(id.isNull("next_offset"))
        val cases = query("analyze_formulations").reqArr("groups").objects()
        assertEquals(listOf(46, 32), cases.map { it.optInt("total") })
        val byMaterial = query("analyze_formulations", json("group_by" to "material"))
            .reqArr("groups").reqObj(0).reqArr("groups").objects()
        assertEquals(32, byMaterial.sumOf { it.optInt("count") })
        assertEquals(0, port.switches)
        rejected { query("query_formulation_data", json("offset" to -1)) }
    }

    @Test fun batchShowsDiffBeforeWritingAndSurvivesCodecRoundTrip() = runBlocking {
        val before = port.dataset
        val sample = before.rows.first()
        val action = prepare("request_edit_trials", changes(
            update(1, FIELD_RETENTION to 45.5),
            json("run_id" to 2, "operation" to "delete"),
            json("operation" to "add", "params" to sample.params, "objectives" to sample.objectives, "note" to "批次 A"),
        ))
        assertSame(before, port.dataset)
        assertTrue(action.confirmation.summary.contains("30.0 → 45.5"))
        assertTrue(action.confirmation.summary.contains("删除 #2"))
        assertTrue(action.apply().succeeded)
        val data = decodeDatasetJson(encodeDatasetJson(port.dataset))
        assertEquals(32, data.rows.size)
        assertEquals(45.5, data.rows.first().objectives[FIELD_RETENTION]!!, 0.0)
        assertTrue(data.rows.none { it.runId == 2L })
        assertTrue(data.rows.last().measurementSource.contains("批次 A"))
        assertTrue(data.rows.first().measurementSource.startsWith(sample.measurementSource))
        assertEquals(33L, data.rows.last().runId)
    }

    @Test fun invalidFieldDuplicateOrStaleRowCancelsEntireBatch() = runBlocking {
        val current = port.dataset
        for (bad in listOf(update(2, FIELD_RETENTION to 0), update(2, ANGLE to 180),
            update(1, ANGLE to 53.0), update(2, "made_up" to 1), update(2, "emulsion_stability_pct" to 111),
            json("operation" to "update", "run_id" to 2, "params" to json("shear_rpm" to -1)),
            json("operation" to "add", "params" to current.rows[0].params),
            json("operation" to "delete", "run_id" to 4444),
            json("operation" to "update", "run_id" to 2, "source" to "伪造来源"))) {
            rejected { prepare("request_edit_trials", changes(update(1, ANGLE to 77), bad)) }
            assertSame(current, port.dataset)
        }
        val action = prepare("request_edit_trials", changes(update(1, ANGLE to 77)))
        port.dataset = current.copy(rows = current.rows.drop(1))
        rejected { action.apply() }
        assertEquals(2L, port.dataset.rows.first().runId)
    }

    @Test fun inactiveEditsAndResetDoNotSwitchCase() = runBlocking {
        val active = port.dataset
        val args = json("case_key" to port.other.caseKey)
        rejected { prepare("request_reset_dataset", args) }
        val edit = changes(update(1, "encapsulation_eff_pct" to 95.0)).put("case_key", port.other.caseKey)
        prepare("request_edit_trials", edit).apply()
        assertEquals(95.0, port.other.rows[0].objectives.getValue("encapsulation_eff_pct"), 0.0)
        prepare("request_reset_dataset", args).apply()
        assertEquals(loadBuiltinDataset(port.other.caseKey), port.other)
        assertSame(active, port.dataset)
    }

    @Test fun topDownCannotSupplyAnglesThroughDetailsFramesOrBatch() = runBlocking {
        val mode = CapturePerspectiveMode.TOP_DOWN_FALLBACK
        port.measurement = port.measurement!!.copy(perspectiveMode = mode)
        val frame = SequenceFrame(0, 0.0, 88.0, 87.0, 89.0, 2.0, 120.0, 60.0, 1.0, 1.0, "示例", mode)
        port.sequence = SequenceResult(listOf(frame), null, 88.0, null, null, null)
        val detail = query("inspect_measurement")
        assertTrue(detail.reqObj("measurement").isNull("thetaAvg"))
        assertFalse(detail.has("fit") || detail.has("dynamic"))
        val row = query("inspect_measurement", json("section" to "frames")).reqObj("frames").reqArr("rows").reqObj(0)
        assertTrue(row.isNull("angle_deg"))
        assertEquals(120.0, row.optDouble("width_px"), 0.0)
        rejected { prepare("request_edit_trials", changes(update(1, ANGLE to 88.0))) }
    }

    @Test fun refitChecksBoundsAndOnlyAppliesAfterApproval() = runBlocking {
        val before = port.measurement
        rejected { prepare("request_refit_measurement", json("baseline_y_px" to 31)) }
        val action = prepare("request_refit_measurement", json("fit_method" to "CIRCLE", "demo" to "optimized_wetting"))
        assertSame(before, port.measurement)
        assertTrue(action.apply().json.has("fit"))
        assertEquals(FitMethod.CIRCLE, port.measurement!!.method)
        val contour = query("inspect_measurement", json("section" to "contour", "limit" to 3))
        assertEquals(3, contour.reqObj("contour").reqArr("xy_px").length())
        assertFalse(contour.toString().contains("pixels"))
    }

    @Test fun optimizationCanSelectAngleAndEcoOnly() = runBlocking {
        rejected { query("run_bayesian_optimization", json("include_primary" to false, "include_eco_cost" to false)) }
        query("run_bayesian_optimization", json("include_primary" to false, "batch_size" to 1))
        assertEquals(setOf(ANGLE, "eco_cost_index"), port.optimization!!.recommendations.first().predMean.keys)
    }

    @Test fun cachedResultsAndGridMatchLocalEngines() = runBlocking {
        query("run_bayesian_optimization", json("batch_size" to 1))
        query("run_strategy_backtest", json("n_budget" to 5, "n_seeds" to 1))
        port.ledger = fieldReductionLedger(100.0, 4, 30.0, 32.0, 64.0, 120.0, 2.5, 3.2)
        suspend fun read(section: String) = query("read_analysis", json("section" to section))
        assertEquals(port.optimization!!.hypervolume, read("optimizer").optDouble("hypervolume"), 0.0)
        assertEquals(4, read("backtest").reqObj("result").reqObj("strategies").length())
        assertEquals(4, read("curves").reqObj("curves").length())
        assertEquals(4, read("traces").reqArr("seeds").reqObj(0).reqObj("run_ids").length())
        assertEquals(50.0, read("ledger").reqObj("result").optDouble("reductionRatioPct"), 0.0)
        port.surface = PredictionSurface(listOf(0.2, 0.3), listOf(5.0, 8.0), listOf(listOf(34.0, 45.0), listOf(29.0, 38.0)))
        val surface = query("calculate_surface", json("x" to "adjuvant_pct", "y" to "oil_phase_pct", "target" to ANGLE))
        assertEquals(8.0, surface.reqObj("min").optDouble("y"), 0.0)
        assertEquals(2, read("surface").reqArr("z_rows").length())
        rejected { query("calculate_surface", json("x" to "adjuvant_pct", "y" to "adjuvant_pct", "target" to ANGLE)) }
    }

    @Test fun catalogIncludesControlsAndScreenFiltersStayInSync() = runBlocking {
        val catalog = query("read_analysis", json("section" to "materials", "limit" to 40)).reqArr("materials").objects()
        assertEquals(ADJUVANT_DB.size, catalog.size)
        assertTrue(catalog.any { it.optString("key") == "np_10" && it.has("ecoToxicityTier") })
        query("set_adjuvant_filters", json("replace_key" to "NP-10", "allow_silicone" to false, "keyword" to "APG"))
        val screen = query("read_analysis", json("section" to "adjuvants"))
        assertEquals("np_10", screen.optString("replace_key"))
        assertFalse(screen.optBoolean("allow_silicone"))
        assertEquals("APG", port.adjuvants.query)
        rejected { query("set_adjuvant_filters", json("crop" to "unknown")) }
    }

    @Test fun pairNumbersAreOneBasedAndStaleApprovalIsRejected() = runBlocking {
        val before = port.pairs
        val page = query("inspect_calibration", json("offset" to 2, "limit" to 1))
        assertEquals(3, page.reqArr("physicalPairs").reqObj(0).optInt("pair_id"))
        assertEquals(6, page.optInt("example_count"))
        val change = prepare("request_edit_physical_pair", json("operation" to "update", "pair_id" to 3, "notes" to "重复试验"))
        val stale = prepare("request_edit_physical_pair", json("operation" to "delete", "pair_id" to 3))
        assertSame(before, port.pairs)
        change.apply()
        assertEquals("重复试验", port.pairs[2].notes)
        rejected { stale.apply() }
        prepare("request_edit_physical_pair", json("operation" to "delete", "pair_id" to 3)).apply()
        assertEquals(5, port.pairs.size)
        prepare("request_edit_physical_pair", json("operation" to "reset")).apply()
        assertEquals(before, port.pairs)
    }

    @Test fun exportWaitsForConfirmationAndSuccessfulSave() = runBlocking {
        val action = prepare("request_export", json("kind" to "DATASET"))
        assertNull(port.exported)
        assertEquals("saved", action.apply().json.optString("save_state"))
        assertEquals(AgentExport.DATASET, port.exported)
        rejected { prepare("request_export", json("kind" to "DATASET", "path" to "other")) }
    }

    @Test fun importIsScopedToActiveDatasetAndHonorsPickerCancellation() = runBlocking {
        rejected { prepare("request_import", json("kind" to "CSV", "case_key" to port.other.caseKey)) }
        rejected { prepare("request_import", json("kind" to "IMAGE", "uri" to "file:///")) }
        val action = prepare("request_import", json("kind" to "CSV"))
        assertNull(port.imported)
        assertTrue(action.confirmation.summary.contains("覆盖"))
        assertTrue(action.apply().succeeded)
        assertEquals(AgentInput.CSV, port.imported)
        port.cancelledPicker = true
        assertFalse(prepare("request_import", json("kind" to "IMAGE")).apply().succeeded)
        assertFalse(prepare("request_export", json("kind" to "DATASET")).apply().succeeded)
        assertNull(port.exported)
    }

    @Test fun readOnlyRejectsForgedMutationsAndCalibrationRecompute() = runBlocking {
        for (spec in AGENT_TOOL_SPECS.filterNot { tool -> readTools.any { it.name == tool.name } }) {
            rejected { execute(spec.name, json(), true) }
        }
        rejected { execute("inspect_calibration", json("run_geometric" to true), true) }
        assertNull(port.geometric)
        assertTrue(execute("inspect_calibration", json(), true) is ToolOutcome.Result)
        val transport = RecordingTransport("""{"choices":[{"message":{"content":"已读取。"}}]}""")
        AgentOrchestrator(port, LlmClient(transport)).sendMessage(config.copy(readOnly = true), "看一下")
        val body = JSONObject(transport.requests.single().bodyJson)
        assertEquals(7, body.reqArr("tools").length())
        val prompt = body.reqArr("messages").reqObj(0).optString("content")
        assertTrue(prompt.contains("80 字") && prompt.contains("当前只读"))
        assertFalse(prompt.contains("150–300"))
    }

    @Test fun rejectingOneWriteBlocksLaterChangesAndDropsOldToolPayloadsFromNextTurn() = runBlocking {
        val call = json("name" to "request_edit_trials", "arguments" to changes(update(1, ANGLE to 66)).toString())
        val calls = listOf("one", "two").map { json("id" to it, "function" to call) }
        val reply = """{"choices":[{"message":{"content":"未修改。"}}]}"""
        val transport = RecordingTransport(json("choices" to listOf(json("message" to json("tool_calls" to calls)))).toString(), reply, reply)
        val session = AgentOrchestrator(port, LlmClient(transport))
        val before = port.dataset
        assertTrue(session.sendMessage(config, "修改试验") is AgentTurnResult.AwaitingConfirmation)
        val result = session.resolveConfirmation(false) as AgentTurnResult.Completed
        assertTrue(result.message.toolCalls.all { !it.succeeded })
        assertSame(before, port.dataset)
        session.sendMessage(config, "继续")
        val history = JSONObject(transport.requests.last().bodyJson).reqArr("messages").objects()
        assertEquals(listOf("system", "user", "assistant", "user"), history.map { it.optString("role") })
    }

    @Test fun editedAndDeletedRowsRefreshLedgerWithoutStaleRates() = runBlocking {
        val before = port.dataset
        val state = BenchmarkState(baselineRun = 1, optimizedRun = 2, inputs = mapOf(
            LedgerField.BASE_RETENTION to "30", LedgerField.OPT_RETENTION to "60"))
        prepare("request_edit_trials", changes(update(1, FIELD_RETENTION to 50),
            json("operation" to "delete", "run_id" to 2))).apply()
        val updated = state.afterTrialChanges(before, port.dataset)
        assertEquals("50.0", updated.inputs[LedgerField.BASE_RETENTION])
        assertNull(updated.optimizedRun)
        assertEquals("", updated.inputs[LedgerField.OPT_RETENTION])
    }
}
