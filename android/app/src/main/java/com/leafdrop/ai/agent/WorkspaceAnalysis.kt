package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun caseSchema() = schema("string", "案例键，默认当前案例", BUILTIN_CASES.keys.toList())
internal fun offsetSchema() = schema("integer", "从 0 开始的偏移量，续查用 next_offset")
internal fun limitSchema() = schema("integer", "每页 1–40 条")
internal fun JSONObject.requireKeys(allowed: Collection<String>) {
    val extra = keys().asSequence().filterNot(allowed::contains).toList()
    require(extra.isEmpty()) { "未知字段：${extra.joinToString()}。" }
}

internal data class Page(val offset: Int, val limit: Int) {
    init {
        require(offset >= 0 && limit in 1..40) { "offset 须非负，limit 须为 1–40。" }
    }

    fun next(size: Int) = if (size - offset > limit) offset + limit else null
    fun <T> slice(rows: List<T>): List<T> = rows.subList(offset.coerceAtMost(rows.size), next(rows.size) ?: rows.size)
}

internal fun JSONObject.page(default: Int = 10) = Page(integer("offset") ?: 0, integer("limit") ?: default)

internal fun OverviewSnapshot.selectDataset(args: JSONObject): FormulationDataset {
    val key = args.optNonBlank("case_key") ?: return checkNotNull(dataset) { "配方数据仍在加载。" }
    return requireNotNull(datasets[key]) { "未找到案例 $key。" }
}

internal val analysisSpecs = listOf(
    spec("analyze_formulations", "按案例统计全量试验的指标和最佳记录。默认比较所有案例；指定案例可按材料或来源分组。",
        "case_key" to caseSchema(), "group_by" to schema("string", "分组", listOf("case", "material", "source")),
        "offset" to offsetSchema(), "limit" to limitSchema()),
    spec("inspect_measurement", "雾滴照片与投影覆盖率使用 section=spray，侧视拍测用 summary、frames 或 contour。",
        "section" to schema("string", "默认 summary", listOf("summary", "frames", "contour", "spray")),
        "offset" to offsetSchema(), "limit" to limitSchema()),
    spec("read_analysis", "读页面设置和缓存，无需重算。materials 为完整台账含高风险对照，curves 为回测曲线，traces 为逐种子试验编号。",
        "section" to schema("string", "查看内容", listOf("optimizer", "surface", "backtest", "curves", "traces",
            "ledger", "adjuvants", "materials")),
        "offset" to offsetSchema(), "limit" to limitSchema(), required = listOf("section")),
    spec("set_adjuvant_filters", "按要求修改助剂页筛选并重新推荐，未传值保持不变。",
        "crop" to schema("string", "作物键", CROP_WETTABILITY_PROFILES.keys.toList()),
        "category" to schema("string", "材料类别，all 清除", ADJUVANT_CATEGORIES + "all"),
        "replace_key" to schema("string", "高风险材料别名，none 清除"),
        "keyword" to schema("string", "台账搜索文本，空串清除"),
        "max_eco_score" to schema("number", "生态分上限 0–10"),
        "allow_silicone" to schema("boolean", "允许有机硅")),
    spec("calculate_surface", "用当前寻优模型计算并更新响应面，返回最低和最高预测点。",
        "x" to schema("string", "连续因子键"), "y" to schema("string", "另一连续因子键"),
        "target" to schema("string", "已拟合的目标键"), required = listOf("x", "y", "target")),
)

internal suspend fun analyzeWorkspace(workspace: AgentWorkspacePort, name: String, args: JSONObject): ToolOutcome.Result {
    val snapshot = workspace.getOverview()
    val page = args.page()
    return when (name) {
        "set_adjuvant_filters" -> {
            val options = snapshot.adjuvant
            val crop = args.optNonBlank("crop") ?: options.crop
            require(crop in CROP_WETTABILITY_PROFILES) { "未知作物场景。" }
            val category = (args.optNonBlank("category") ?: options.category)?.takeUnless { it == "all" }
            require(category == null || category in ADJUVANT_CATEGORIES) { "未知材料类别。" }
            val replace = (args.optNonBlank("replace_key") ?: options.replaceKey)?.takeUnless { it == "none" }
            require(replace == null || isHighRiskAdjuvant(replace)) { "替换对象须为高风险对照。" }
            val updated = workspace.changeAdjuvants(options.copy(crop = crop, category = category,
                maxEcoScore = args.number("max_eco_score", 0.0..10.0)?.toFloat() ?: options.maxEcoScore,
                query = if (args.isNull("keyword")) options.query else args.optString("keyword").trim(),
                replaceKey = getAdjuvant(replace)?.key, allowSilicone = args.boolean("allow_silicone", options.allowSilicone)))
            result(updated.toJson(), "已更新助剂筛选，推荐 ${updated.recommendations.size} 项")
        }
        "calculate_surface" -> {
            val x = args.requiredText("x")
            val y = args.requiredText("y")
            val target = args.requiredText("target")
            val axes = snapshot.dataset?.case?.featureSpecs?.filterIsInstance<FeatureSpec.Continuous>()?.map { it.name }.orEmpty()
            require(x != y && x in axes && y in axes && target in snapshot.optimizer.targets) { "请选择两个不同的连续因子和已拟合的目标。" }
            val updated = workspace.changeSurface(x, y, target)
            result(updated.surfaceJson(null), "已更新预测响应面")
        }
        else -> withContext(Dispatchers.Default) {
            when (name) {
                "analyze_formulations" -> result(snapshot.analyze(args, page), "已汇总配方试验")
                "inspect_measurement" -> result(snapshot.measurementJson(args.optNonBlank("section") ?: "summary", page), "已读取拍测详情")
                else -> result(snapshot.cached(args.requiredText("section"), page), "已读取页面数据")
            }
        }
    }
}

private fun OverviewSnapshot.analyze(args: JSONObject, page: Page): JSONObject {
    val group = args.optNonBlank("group_by") ?: "case"
    require(group in listOf("case", "material", "source")) { "未知分组。" }
    val selected = if (group == "case" && args.isNull("case_key")) datasets.values else listOf(selectDataset(args))
    return json("groups" to selected.map { data ->
        val case = data.case
        val groups = data.rows.groupBy {
            when (group) {
                "material" -> it.params.getValue(case.categoricalCol).toString()
                "source" -> it.measurementSource
                else -> case.key
            }
        }
        val fields = case.allObjectives + FIELD_RETENTION
        json("case_key" to case.key, "title" to case.title, "primary" to case.primaryRetentionCol,
            "units" to case.fieldLabels.filterKeys { it in fields }, "total" to data.rows.size,
            "next_offset" to page.next(groups.size), "groups" to page.slice(groups.entries.toList()).map { (key, rows) ->
                val best = rows.minBy { it.objectives.getValue(ANGLE) }
                val strongest = rows.maxBy { it.objectives.getValue(case.primaryRetentionCol) }
                json("group" to key, "count" to rows.size, "stats" to stats(rows, fields),
                    "best_wetting_id" to best.runId, "best_wetting_source" to best.measurementSource,
                    "best_primary_id" to strongest.runId, "best_primary_source" to strongest.measurementSource,
                    "builtin_count" to rows.count { it.measurementSource.startsWith("内置演示") },
                    "high_risk_count" to rows.count { isHighRiskAdjuvant(it.params[case.categoricalCol] as? String) })
            })
    })
}

private fun Point2D.xy() = listOf(x, y)

internal fun OverviewSnapshot.measurementJson(section: String, page: Page): JSONObject {
    val response = json("source" to measurementSource, "fit_method" to fit.method.name, "polarity" to fit.polarity.name,
        "baseline_y_px" to fit.baselineY, "baseline_tilt_deg" to fit.baselineTilt, "camera_pitch_deg" to cameraPitchDeg)
    val m = checkNotNull(measurement) { "没有拍测结果，请先拍照或加载示例。" }
    val frames = sequence?.frames.orEmpty()
    val side = m.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK
    response.put("mode", m.perspectiveMode.name).put("frame_count", frames.size)
    when (section) {
        "summary" -> {
            response.put("measurement", toJson().optJSONObject("measurement"))
            response.put("geometry", json("width_px" to m.baseWidthPx, "height_px" to m.dropHeightPx,
                "aspect_ratio" to m.aspectRatio, "contour_count" to m.contourPoints.size,
                "image_size_px" to listOf(m.originalImage.width, m.originalImage.height),
                "rotated_size_px" to listOf(m.rotatedImage.width, m.rotatedImage.height)))
            if (side) {
                response.put("fit", json("baseline" to m.baselineMethodNote, "y_px" to m.baselineYPx,
                    "contacts" to listOf(m.leftContactPx.xy(), m.rightContactPx.xy()),
                    "tangents" to listOf(m.leftTangent.xy(), m.rightTangent.xy()),
                    "apparent_deg" to m.apparentThetaAvg, "circle_deg" to m.thetaCircle,
                    "height_width_deg" to m.thetaHeightWidth, "order" to "left, right, average",
                    "ellipse_deg" to listOf(m.thetaEllipseLeft, m.thetaEllipseRight, m.thetaEllipseAvg),
                    "polynomial_deg" to listOf(m.thetaPolyLeft, m.thetaPolyRight, m.thetaPolyAvg)))
                if (sequence != null && frames.none { it.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK }) {
                    response.put("dynamic", json("theta0_deg" to sequence.theta0Deg, "thetaInf_deg" to sequence.thetaInfDeg,
                        "delta30_source" to sequence.deltaTheta30sSource))
                }
            }
        }
        "frames" -> {
            response.put("frames", json("rows" to page.slice(frames).map { f ->
                val usable = f.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK
                json("frame" to f.frameIndex, "t_s" to f.tS, "mode" to f.perspectiveMode.name,
                    "width_px" to f.baseWidthPx, "height_px" to f.dropHeightPx,
                    "angle_deg" to f.thetaAvg.takeIf { usable }, "left" to f.thetaLeft.takeIf { usable },
                    "right" to f.thetaRight.takeIf { usable }, "asymmetry" to f.thetaAsymmetry.takeIf { usable },
                    "tilt_deg" to f.baselineTiltDeg.takeIf { usable }, "grade" to f.wettingGrade.takeIf { usable },
                    "spreading" to f.spreadingFactor.takeIf { usable })
            }, "next_offset" to page.next(frames.size)))
        }
        "contour" -> response.put("contour", json("xy_px" to page.slice(m.contourPoints).map { it.xy() },
            "next_offset" to page.next(m.contourPoints.size)))
        else -> error("未识别的拍测数据类型。")
    }
    return response
}

private fun OverviewSnapshot.cached(section: String, page: Page): JSONObject {
    val data = checkNotNull(dataset) { "配方数据仍在加载。" }
    val report = benchmark.result
    val values = when (section) {
        "optimizer" -> with(optimizer) {
            val ids = result?.paretoMask?.mapIndexedNotNull { i, inFront -> data.rows[i].runId.takeIf { inFront } }.orEmpty()
            json("targets" to targets, "acquisition" to acquisition, "batch_size" to batchSize,
                "auto_exclude_high_risk" to autoExcludeHighRisk, "allow_silicone" to allowSilicone,
                "excluded" to manualExcluded, "result" to result?.toJson(data.case, acquisition),
                "hypervolume" to result?.hypervolume, "reference_point" to result?.referencePoint,
                "pareto_run_ids" to page.slice(ids), "next_offset" to page.next(ids.size))
        }
        "surface" -> optimizer.surfaceJson(page)
        "backtest" -> json("n_seeds" to benchmark.seeds, "n_budget" to benchmark.budget, "result" to report?.toJson(data.caseKey))
        "curves" -> {
            checkNotNull(report) { "请先运行回测。" }
            json("columns" to listOf("step", "hv_mean", "hv_std", "angle_mean", "angle_std", "primary_mean", "primary_std"),
                "curves" to report.curves.mapValues { (_, points) -> page.slice(points).map { p ->
                    listOf(p.step, p.hvMean, p.hvStd, p.minAngleMean, p.minAngleStd, p.bestRetentionMean, p.bestRetentionStd)
                } }, "next_offset" to page.next(report.curves.values.first().size))
        }
        "traces" -> {
            checkNotNull(report) { "请先运行回测。" }
            fun ids(indices: List<Int>) = indices.map { data.rows[it].runId }
            json("seeds" to page.slice(report.traces.entries.toList()).map { (seed, paths) ->
                json("seed" to seed, "initial_ids" to ids(report.initialIndices.getValue(seed)),
                    "run_ids" to paths.mapValues { ids(it.value) })
            }, "next_offset" to page.next(report.traces.size))
        }
        "ledger" -> with(benchmark) {
            json("inputs" to inputs.mapKeys { it.key.label }, "baseline_run_id" to baselineRun,
                "optimized_run_id" to optimizedRun, "error" to ledgerError, "result" to ledger?.takeUnless { "LEDGER" in busy }?.toJson())
        }
        "adjuvants" -> adjuvant.toJson()
        "materials" -> json("materials" to page.slice(ADJUVANT_DB.values.toList()).map { it.toJson() },
            "count" to ADJUVANT_DB.size, "next_offset" to page.next(ADJUVANT_DB.size))
        else -> error("未知分析页。")
    }
    return values.put("case_key", data.caseKey).put("section", section).put("busy", org.json.JSONArray(busy.toList()))
}

private fun AdjuvantState.toJson() = json("crop" to crop, "category" to category, "keyword" to query,
    "max_eco_score" to maxEcoScore, "allow_silicone" to allowSilicone, "replace_key" to replaceKey,
    "recommendations" to recommendations.map {
        json("key" to it.adjuvant.key, "name" to it.adjuvant.nameZh, "reason" to it.reason,
            "score" to it.suitabilityScore, "eco_reduction" to it.ecoScoreReduction, "tension_diff" to it.tensionDiffMnM)
    })

private fun OptimizerState.surfaceJson(page: Page?): JSONObject {
    val grid = checkNotNull(surface) { "响应面尚未生成，请先寻优或等待计算完成。" }
    val indices = grid.y.indices.flatMap { y -> grid.x.indices.map { x -> x to y } }
    fun value(p: Pair<Int, Int>) = grid.z[p.second][p.first]
    fun point(p: Pair<Int, Int>) = json("x" to grid.x[p.first], "y" to grid.y[p.second], "prediction" to value(p))
    return json("x" to surfaceX, "y" to surfaceY, "target" to surfaceTarget,
        "fixed" to result?.recommendations?.firstOrNull()?.params?.minus(setOf(surfaceX, surfaceY)),
        "min" to point(indices.minBy(::value)), "max" to point(indices.maxBy(::value)),
        "grid_x" to grid.x, "grid_y" to page?.slice(grid.y), "z_rows" to page?.slice(grid.z),
        "next_offset" to page?.next(grid.y.size))
}
