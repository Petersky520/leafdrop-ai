package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val demos = mapOf(
    "control_hydrophobic" to "对照示例", "optimized_wetting" to "优化示例",
    "dynamic_spreading" to "动态示例", "tilted_auto_level" to "斜拍示例",
)
private val objectiveFields = BUILTIN_CASES.values.flatMap { it.allObjectives }.distinct() + FIELD_RETENTION
private val editSchema = json("type" to "object", "required" to listOf("operation"), "properties" to json(
    "operation" to schema("string", "新增、部分更新或删除", listOf("add", "update", "delete")),
    "run_id" to schema("integer", "修改或删除必填，新增自动编号"),
    "params" to measurementParamsSchema,
    "objectives" to json("type" to "object", "properties" to objectiveFields.associateWith {
        schema("number", if (it == FIELD_RETENTION) "田间实测滞留率 %，大于 0 且不超过 100" else it)
    }),
    "clear_field_retention" to schema("boolean", "删除田间实测滞留率"),
    "note" to schema("string", "追加来源备注，保留原始来源"),
))

internal val actionSpecs = listOf(
    spec("request_edit_trials", "批量录入外部试验或修改、删除记录，整批一次确认。新增须给全部因子和目标，不得填预测值。拍测写回另用 request_append_measurement。",
        "case_key" to caseSchema(), "changes" to schema("array", "1–20 条，同一编号一次").put("items", editSchema),
        required = listOf("case_key", "changes")),
    spec("request_reset_dataset", "请求丢弃指定案例全部自定义记录并恢复内置示例。",
        "case_key" to caseSchema(), required = listOf("case_key")),
    spec("request_edit_physical_pair", "按 inspect_calibration 返回的 pair_id 修改、删除标定配对，或恢复全部示例。",
        "operation" to schema("string", "操作", listOf("update", "delete", "reset")),
        "pair_id" to schema("integer", "配对序号，从 1 开始"), "surface" to schema("string", "样品"),
        "reference_angle_deg" to schema("number", "商用仪器读数 °"),
        "leafdrop_angle_deg" to schema("number", "LeafDrop 读数 °"), "notes" to schema("string", "备注，空串清除"),
        required = listOf("operation")),
    spec("request_refit_measurement", "用当前图像或指定合成示例重新拟合，更新拍测页，偏移均为 0 时自动基线。",
        "demo" to schema("string", "替换当前输入为合成示例", demos.keys.toList()),
        "fit_method" to schema("string", "拟合方法", FitMethod.entries.map { it.name }),
        "polarity" to schema("string", "极性", DropletPolarity.entries.map { it.name }),
        "baseline_y_px" to schema("number", "高度偏移 -30 至 30 px"),
        "baseline_tilt_deg" to schema("number", "倾角偏移 -10 至 10°")),
    spec("request_import", "请用户在系统窗口选择图片、视频或当前案例的 CSV。返回后可继续分析，不接受路径。",
        "kind" to schema("string", "输入类型", AgentInput.entries.map { it.name }),
        "case_key" to caseSchema(), required = listOf("kind")),
    spec("request_export", "生成应用报告并打开系统另存为，需用户选择位置。聊天纪要不含尚未完成的回答。",
        "kind" to schema("string", "导出类型", AgentExport.entries.map { it.name }), required = listOf("kind")),
)

internal suspend fun prepareWorkspaceAction(
    workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject,
): ToolOutcome.Awaiting = when (call.name) {
    "request_edit_trials", "request_reset_dataset" -> trials(workspace, call, id, args)
    "request_edit_physical_pair" -> pairs(workspace, call, id, args)
    "request_refit_measurement" -> refit(workspace, call, id, args)
    "request_import" -> importFile(workspace, call, id, args)
    "request_export" -> export(workspace, call, id, args)
    else -> error("未识别工具。")
}

private data class TrialPlan(val updated: FormulationDataset, val preview: String, val changed: List<Long>)

private suspend fun trials(workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
    val snapshot = workspace.getOverview()
    val key = args.requiredText("case_key")
    val before = requireNotNull(snapshot.datasets[key]) { "未找到该案例。" }
    val reset = call.name == "request_reset_dataset"
    val plan = withContext(Dispatchers.Default) {
        if (reset) {
            require(key in snapshot.customCases) { "此案例已是内置示例。" }
            TrialPlan(loadBuiltinDataset(key), "将丢弃整个案例的自定义数据，操作无法撤销。", emptyList())
        } else {
            val changes = requireNotNull(args.optJSONArray("changes")) { "请提供变更列表。" }
            planTrials(before, changes, snapshot.measurement?.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK)
        }
    }
    val title = if (reset) "恢复内置配方表" else "修改配方表 · ${plan.changed.size} 条"
    val summary = "${before.case.title}\n${before.rows.size} → ${plan.updated.rows.size} 组\n${plan.preview}"
    val type = if (reset) PendingActionType.RESET_DATASET else PendingActionType.EDIT_TRIALS
    return pending(call, id, type, title, summary) {
        val current = workspace.getOverview()
        require(current.datasets[key] === before && current.dataset === snapshot.dataset) { "案例或数据已变化，请重新确认。" }
        require(reset || current.measurement?.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK ||
            args.optJSONArray("changes")!!.objects().none { it.optJSONObject("objectives")?.has(ANGLE) == true }
        ) { "当前为顶视图，不能用来写入接触角。" }
        workspace.saveTrials(before, plan.updated, reset)
        result(json("case_key" to key, "sample_count" to plan.updated.rows.size, "affected_ids" to plan.changed),
            if (reset) "已恢复内置配方表" else "已保存 ${plan.changed.size} 条变更")
    }
}

private fun planTrials(dataset: FormulationDataset, changes: JSONArray, topDown: Boolean): TrialPlan {
    require(changes.length() in 1..20) { "一次可修改 1–20 条试验。" }
    val case = dataset.case
    val rows = dataset.rows.associateByTo(linkedMapOf()) { it.runId }
    var next = (rows.keys.maxOrNull() ?: 0L) + 1
    val changed = linkedSetOf<Long>()
    val lines = mutableListOf<String>()
    fun label(name: String) = if (name == FIELD_RETENTION) "田间滞留率 (%)" else case.fieldLabels.getValue(name)
    for (index in 0 until changes.length()) {
        val change = requireNotNull(changes.optJSONObject(index)) { "第 ${index + 1} 项须为对象。" }
        val operation = change.requiredText("operation")
        require(operation in listOf("add", "update", "delete")) { "未知试验操作。" }
        val adding = operation == "add"
        val allowed = if (operation == "delete") setOf("operation", "run_id")
            else editSchema.optJSONObject("properties")!!.keys().asSequence().toSet()
        change.requireKeys(allowed)
        require(!adding || change.isNull("run_id")) { "新增试验自动编号。" }
        val run = if (adding) next++ else requireNotNull(change.runId("run_id")) { "请指定试验编号。" }
        require(changed.add(run)) { "试验 #$run 重复变更。" }
        val old = if (adding) null else requireNotNull(rows[run]) { "没有试验 #$run。" }
        if (operation == "delete") {
            val row = rows.remove(run)!!
            lines += "删除 #$run · ${row.params[case.categoricalCol]} · ${row.objectives[ANGLE]}° · ${row.measurementSource}"
            continue
        }
        val params = change.objectOrEmpty("params")
        val objectives = change.objectOrEmpty("objectives")
        params.requireKeys(case.featureCols)
        objectives.requireKeys(case.allObjectives + FIELD_RETENTION)
        require(!topDown || !objectives.has(ANGLE)) { "当前为顶视图，不能用来写入接触角。" }
        val normalized = normalizeSampleParams(case, old?.params.orEmpty() +
            params.keys().asSequence().associateWith { params.requiredText(it) })
        val values = old?.objectives.orEmpty().toMutableMap()
        for (key in objectives.keys()) {
            val value = requireNotNull(objectives.number(key)) { "缺少${label(key)}。" }
            validateRange(value, key, label(key))
            if (key == FIELD_RETENTION) require(value > 0) { "田间滞留率须大于 0。" }
            values[key] = value
        }
        if (change.boolean("clear_field_retention", false)) {
            require(!objectives.has(FIELD_RETENTION) && values.remove(FIELD_RETENTION) != null) { "无法同时设置和清除，或该行没有田间滞留率。" }
        }
        val missing = case.allObjectives - values.keys
        require(missing.isEmpty()) { "试验 #$run 缺少 ${missing.joinToString()}。" }
        val note = if (change.isNull("note")) null else change.requiredText("note")
        require((note?.length ?: 0) <= 300) { "来源备注最长 300 字。" }
        val diffs = mutableListOf<String>()
        fun diff(field: String, from: Any?, to: Any?) {
            if (from == to) return
            val was = if (adding) "" else "${from ?: "空"} → "
            diffs += "${label(field)} $was${to ?: "清除"}"
        }
        normalized.forEach { (field, value) -> diff(field, old?.params?.get(field), value) }
        (case.allObjectives + FIELD_RETENTION).forEach { diff(it, old?.objectives?.get(it), values[it]) }
        if (note != null) diffs += "备注 $note"
        require(diffs.isNotEmpty()) { "试验 #$run 没有变化。" }
        val source = if (old == null) "手工录入（AI 协助）" else "${old.measurementSource} · 手工修订（AI 协助）"
        rows[run] = FormulationSample(run, normalized, values, source + (note?.let { " · $it" } ?: ""))
        lines += "${if (adding) "新增" else "修改"} #$run · ${diffs.joinToString("，")}"
    }
    require(rows.isNotEmpty()) { "至少保留一条试验。" }
    return TrialPlan(dataset.copy(rows = rows.values.toList()), lines.joinToString("\n"), changed.toList())
}

private fun JSONObject.objectOrEmpty(key: String): JSONObject =
    if (!has(key)) JSONObject() else requireNotNull(optJSONObject(key)) { "$key 须为对象。" }

private suspend fun pairs(workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
    val before = workspace.getCalibration(false, null).pairs
    val updated = before.toMutableList()
    val operation = args.requiredText("operation")
    fun PhysicalPair.describe() = "$surface · 商用 $referenceAngleDeg° · LeafDrop $leafdropAngleDeg° $notes"
    val summary = if (operation == "reset") {
        args.requireKeys(setOf("operation"))
        updated.clear()
        updated.addAll(ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS)
        "将全部 ${before.size} 条配对替换为 ${updated.size} 条内置示例，无法撤销。"
    } else {
        val pairId = requireNotNull(args.integer("pair_id")) { "请指定配对序号。" }
        require(pairId in 1..before.size) { "配对序号不存在。" }
        val index = pairId - 1
        val old = before[index]
        when (operation) {
            "delete" -> {
                args.requireKeys(setOf("operation", "pair_id"))
                updated.removeAt(index)
                "删除 #$pairId · ${old.describe()}"
            }
            "update" -> {
                val new = PhysicalPair(if (args.has("surface")) args.requiredText("surface") else old.surface,
                    if (args.has("reference_angle_deg")) args.requiredAngle("reference_angle_deg") else old.referenceAngleDeg,
                    if (args.has("leafdrop_angle_deg")) args.requiredAngle("leafdrop_angle_deg") else old.leafdropAngleDeg,
                    if (args.isNull("notes")) old.notes else args.optString("notes").trim())
                updated[index] = new
                "修改 #$pairId · ${old.describe()}\n改为 ${new.describe()}"
            }
            else -> error("未知标定操作。")
        }
    }
    require(before != updated) { "标定记录没有变化。" }
    return pending(call, id, PendingActionType.EDIT_PHYSICAL_PAIR, "修改实体标定对照", summary) {
        require(workspace.getCalibration(false, null).pairs == before) { "标定记录已变化，请重新确认。" }
        val stats = workspace.replacePairs(before, updated)
        result(json("physicalStatistics" to stats.toJson()), "已保存标定对照，现有 ${updated.size} 条")
    }
}

private suspend fun refit(workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
    val snapshot = workspace.getOverview()
    val demo = args.optNonBlank("demo")
    require(demo == null || demo in demos) { "未知示例。" }
    require(demo != null || snapshot.measurementSource?.isNotBlank() == true) { "请先提供图像或选择示例。" }
    val base = if (demo != null) FitSettings() else snapshot.fit
    val fit = FitSettings(
        args.optNonBlank("fit_method")?.let { FitMethod.valueOf(it.uppercase()) } ?: base.method,
        args.optNonBlank("polarity")?.let { DropletPolarity.valueOf(it.uppercase()) } ?: base.polarity,
        args.number("baseline_y_px", -30.0..30.0)?.toFloat() ?: base.baselineY,
        args.number("baseline_tilt_deg", -10.0..10.0)?.toFloat() ?: base.baselineTilt,
    )
    val input = demo?.let { "用${demos.getValue(it)}替换当前输入" } ?: "重新分析 ${snapshot.measurementSource}"
    val details = "$input\n${fit.method.label} · ${fit.polarity.label}\n基线偏移 ${fit.baselineY} px、${fit.baselineTilt}°"
    return pending(call, id, PendingActionType.REFIT, "重新拟合拍测", details) {
        val current = workspace.getOverview()
        require(snapshot.measurement === current.measurement && snapshot.fit == current.fit &&
            snapshot.measurementSource == current.measurementSource) { "拍测已变化，请重新确认。" }
        val updated = workspace.refit(snapshot, fit, demo)
        result(updated.measurementJson("summary", Page(0, 1)), "已完成拟合并更新拍测页")
    }
}

private suspend fun export(workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
    val kind = AgentExport.valueOf(args.requiredText("kind").uppercase())
    val before = workspace.getOverview()
    val calibration = workspace.getCalibration(false, null)
    val data = checkNotNull(before.dataset) { "案例仍在加载。" }
    when (kind) {
        AgentExport.WETTING, AgentExport.ANNOTATED -> requireNotNull(before.measurement) { "请先拍测。" }
        AgentExport.RECOMMENDATIONS -> require(!before.optimizer.result?.recommendations.isNullOrEmpty()) { "请先寻优。" }
        else -> Unit
    }
    return pending(call, id, PendingActionType.EXPORT, "另存为${kind.label}",
        "当前案例 · ${data.case.title}\n确认后在系统窗口选择保存位置。") {
        val now = workspace.getOverview()
        require(now.dataset === data && when (kind) {
            AgentExport.WETTING, AgentExport.ANNOTATED -> now.measurement === before.measurement && now.sequence === before.sequence
            AgentExport.RECOMMENDATIONS -> now.optimizer.result === before.optimizer.result
            AgentExport.COMPREHENSIVE_HTML, AgentExport.COMPREHENSIVE_CSV ->
                now.optimizer.result === before.optimizer.result && now.benchmark == before.benchmark
            AgentExport.CALIBRATION_HTML, AgentExport.CALIBRATION_CSV -> workspace.getCalibration(false, null) == calibration
            else -> true
        }) { "待导出的数据已变化，请重新确认。" }
        if (workspace.saveExport(kind)) result(json("kind" to kind.name, "save_state" to "saved"), "已保存${kind.label}")
        else pickerCancelled()
    }
}

private fun pickerCancelled() = ToolOutcome.Result(
    json("status" to "rejected_by_user", "message" to "用户取消了文件选择。"), "已取消文件选择", false,
)

private suspend fun importFile(workspace: AgentWorkspacePort, call: WireToolCall, id: String, args: JSONObject): ToolOutcome.Awaiting {
    val kind = AgentInput.valueOf(args.requiredText("kind").uppercase())
    val before = workspace.getOverview()
    val data = before.selectDataset(args)
    require(data === before.dataset) { "请先切换至导入目标案例。" }
    val preview = if (kind == AgentInput.CSV) {
        "将用所选 CSV 覆盖「${data.case.title}」现有的 ${data.rows.size} 条试验，无法撤销。请核对文件。"
    } else {
        "将用所选${kind.label}替换当前拍测。原文件留在设备，仅向模型返回测量数据。"
    }
    return pending(call, id, PendingActionType.IMPORT, "选择并导入${kind.label}", preview) {
        val now = workspace.getOverview()
        require(now.dataset === data && (kind == AgentInput.CSV || now.measurement === before.measurement && now.fit == before.fit)) {
            "输入已变化，请重新确认。"
        }
        val updated = workspace.importFile(kind, before) ?: return@pending pickerCancelled()
        if (kind == AgentInput.CSV) result(updated.toJson(), "已导入 ${updated.dataset?.rows?.size} 条试验")
        else result(updated.measurementJson("summary", Page(0, 1)), "已导入并分析${kind.label}")
    }
}
