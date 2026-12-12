package com.leafdrop.ai.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leafdrop.ai.*
import com.leafdrop.ai.core.FeatureSpec
import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.core.OptimizationResult
import com.leafdrop.ai.ui.charts.FeatureImportanceChart
import com.leafdrop.ai.ui.charts.ParetoFrontChart
import com.leafdrop.ai.ui.charts.ResponseSurfaceHeatmap
import com.leafdrop.ai.ui.theme.LeafMuted
import com.leafdrop.ai.ui.theme.LeafPrimaryDark
import kotlin.math.roundToInt

@Composable
fun OptimizerScreen(state: LeafDropState, vm: LeafDropViewModel) {
    PageHeading("配方多目标寻优", "同时比较润湿、制剂性能和生态成本。")
    val dataset = state.dataset
    if (dataset == null) {
        InlineLoading("恢复配方数据")
        return
    }
    val config = state.optimizer
    val running = Work.OPTIMIZER in state.busy
    val ready = dataset.rows.size >= 2 && !running && Work.DATA !in state.busy && config.targets.size >= 2
    val labels = dataset.case.fieldLabels
    val category = dataset.case.featureSpecs.filterIsInstance<FeatureSpec.Categorical>().first()
    var showExcluded by rememberSaveable(dataset.caseKey) { mutableStateOf(false) }
    var chart by rememberSaveable(dataset.caseKey) { mutableIntStateOf(0) }

    SectionCard("目标与候选约束") {
        val objectives = listOf(ANGLE, dataset.case.primaryRetentionCol, ECO_COST)
        objectives.forEach { target ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = target in config.targets,
                    onCheckedChange = if (target == ANGLE) null else { flag ->
                        vm.updateOptimizer {
                            val selected = if (flag) it.targets + target else it.targets - target
                            it.copy(
                                targets = objectives.filter { objective -> objective in selected },
                                surfaceTarget = it.surfaceTarget.takeIf { objective -> objective in selected } ?: ANGLE,
                            )
                        }
                    },
                    enabled = !running && target != ANGLE,
                )
                Text(
                    (if (dataset.case.objectiveDirections.getValue(target)) "最大化 " else "最小化 ") + labels.getValue(target),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        ChoiceButton(
            "采集函数", if (running) emptyList() else listOf("ehvi_mc", "parego"), config.acquisition,
            { acquisition -> vm.updateOptimizer { it.copy(acquisition = acquisition) } },
        ) { if (it == "ehvi_mc") "EHVI-MC" else "ParEGO" }
        Text("每批推荐 ${config.batchSize} 组", style = MaterialTheme.typography.labelLarge)
        Slider(
            config.batchSize.toFloat(), { size -> vm.updateOptimizer { it.copy(batchSize = size.roundToInt()) } },
            valueRange = 1f..5f, steps = 3, enabled = !running,
        )
        ToggleRow("自动禁选高生态风险对照（NP-10/OP-10 等）", config.autoExcludeHighRisk,
            { flag -> vm.updateOptimizer { it.copy(autoExcludeHighRisk = flag) } }, enabled = !running)
        ToggleRow("允许有机硅助剂", config.allowSilicone,
            { flag -> vm.updateOptimizer { it.copy(allowSilicone = flag) } }, enabled = !running)
        OutlinedButton(onClick = { showExcluded = true }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
            Text("手动排除材料 · ${config.manualExcluded.size} 项")
        }
        if (dataset.rows.size < 2) Text("至少需要 2 组试验。", color = MaterialTheme.colorScheme.error)
        Button(onClick = vm::runOptimization, enabled = ready, modifier = Modifier.fillMaxWidth().testTag("run-optimization")) {
            Text("运行多目标贝叶斯优化")
        }
        if (running) InlineLoading("拟合高斯过程并评估候选配方")
    }

    SectionCard("优化可视化") {
        SecondaryTabRow(selectedTabIndex = chart) {
            listOf("Pareto 前沿", "2D 响应面", "特征重要性").forEachIndexed { index, title ->
                Tab(selected = chart == index, onClick = { chart = index }, text = { Text(title) })
            }
        }
        when (chart) {
            0 -> {
                ParetoFrontChart(dataset, config.result, ANGLE, dataset.case.primaryRetentionCol)
                if (config.targets.size == 3) Text("三目标前沿投影到接触角与主性能目标。", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
            }
            1 -> {
                val names = dataset.case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>().map { it.name }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceButton("X 因子", if (running) emptyList() else names - config.surfaceY, config.surfaceX,
                        { vm.updateSurface(it, config.surfaceY, config.surfaceTarget) }, Modifier.weight(1f)) { labels.getValue(it) }
                    ChoiceButton("Y 因子", if (running) emptyList() else names - config.surfaceX, config.surfaceY,
                        { vm.updateSurface(config.surfaceX, it, config.surfaceTarget) }, Modifier.weight(1f)) { labels.getValue(it) }
                }
                ChoiceButton("预测目标", if (running) emptyList() else config.targets, config.surfaceTarget,
                    { vm.updateSurface(config.surfaceX, config.surfaceY, it) }) { labels.getValue(it) }
                if (Work.SURFACE in state.busy) InlineLoading("计算 25 × 25 预测网格")
                ResponseSurfaceHeatmap(config.surface, dataset, config.surfaceX, config.surfaceY, config.surfaceTarget)
                if (config.surface != null) Text("其余因子固定为本批首条推荐的参数。", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
            }
            else -> {
                val importance = config.result?.featureImportance.orEmpty()
                ChoiceButton("目标", if (running) emptyList() else config.targets, config.surfaceTarget,
                    { vm.updateSurface(config.surfaceX, config.surfaceY, it) }) { labels.getValue(it) }
                FeatureImportanceChart(importance[config.surfaceTarget].orEmpty(), labels)
            }
        }
    }

    config.result?.let {
        Recommendations(it, dataset)
        ExportButton("导出/分享建议 CSV", ExportKind.RECOMMENDATIONS, vm, Work.EXPORT !in state.busy)
    }

    if (showExcluded) {
        var selected by remember { mutableStateOf(config.manualExcluded) }
        AlertDialog(
            onDismissRequest = { showExcluded = false },
            title = { Text("手动排除材料") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    category.choices.forEach { key ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(key in selected, { flag -> selected = if (flag) selected + key else selected - key })
                            Text(materialName(key))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = {
                vm.updateOptimizer { it.copy(manualExcluded = selected) }
                showExcluded = false
            }) { Text("应用") } },
            dismissButton = { TextButton(onClick = { showExcluded = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun Recommendations(result: OptimizationResult, dataset: FormulationDataset) {
    result.recommendations.forEachIndexed { index, recommendation ->
        SectionCard("推荐配方 ${index + 1}") {
            StatusLabel("Pareto 提升概率 ${(recommendation.improvesPareto * 100).fmt(1)}%")
            recommendation.params.forEach { (field, value) ->
                val parameter = if (value is Number) value.toDouble().fmt(4).trimEnd('0').trimEnd('.') else materialName(value.toString())
                KeyValue(dataset.case.fieldLabels[field] ?: field, parameter)
            }
            HorizontalDivider()
            recommendation.predMean.forEach { (field, mean) ->
                KeyValue(dataset.case.fieldLabels[field] ?: field, "${mean.fmt(2)} ± ${recommendation.predStd.getValue(field).fmt(2)}")
            }
            Text("预测均值 ± 1σ", style = MaterialTheme.typography.labelSmall, color = LeafMuted)
        }
    }
}

@Composable
private fun KeyValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = LeafPrimaryDark)
    }
}
