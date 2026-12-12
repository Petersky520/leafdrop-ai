package com.leafdrop.ai.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.leafdrop.ai.ANGLE
import com.leafdrop.ai.ExportKind
import com.leafdrop.ai.LeafDropState
import com.leafdrop.ai.LeafDropViewModel
import com.leafdrop.ai.agent.LedgerField
import com.leafdrop.ai.Work
import com.leafdrop.ai.core.BenchmarkSummary
import com.leafdrop.ai.core.FieldLedgerResult
import com.leafdrop.ai.core.FormulationSample
import com.leafdrop.ai.core.STRATEGIES
import com.leafdrop.ai.ui.charts.BenchmarkConvergenceChart
import com.leafdrop.ai.ui.theme.LeafContainer
import com.leafdrop.ai.ui.theme.LeafDanger
import com.leafdrop.ai.ui.theme.LeafMuted
import com.leafdrop.ai.ui.theme.LeafPrimaryDark
import kotlin.math.roundToInt

@Composable
fun BenchmarkScreen(state: LeafDropState, vm: LeafDropViewModel) {
    val benchmark = state.benchmark
    val dataset = state.dataset
    val poolSize = dataset?.rows?.size ?: 0
    val running = Work.BENCHMARK in state.busy
    SectionCard("四策略无泄露回测", "四种策略共享同一组起始试验，逐轮揭晓已选试验的目标值。") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (seeds in listOf(4, 8)) {
                FilterChip(
                    selected = benchmark.seeds == seeds,
                    enabled = !running,
                    onClick = { vm.configureBenchmark(seeds, benchmark.budget) },
                    label = { Text("$seeds 种子") },
                )
            }
        }
        if (poolSize >= 2) {
            Text("试验预算 ${benchmark.budget} 组 · 可用样本 $poolSize 组", color = LeafMuted)
            if (poolSize > 4) {
                Slider(
                    value = benchmark.budget.toFloat().coerceIn(4f, poolSize.toFloat()),
                    onValueChange = { value -> vm.configureBenchmark(benchmark.seeds, value.roundToInt()) },
                    enabled = !running,
                    valueRange = 4f..poolSize.toFloat(),
                )
            }
        } else {
            Text("运行回测至少需要两组配方试验。", color = LeafMuted)
        }
        Button(onClick = vm::runBacktest, enabled = poolSize >= 2 && !running, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "正在运行四策略回测" else "运行四策略回测")
        }
        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
        val result = benchmark.result
        if (result != null) {
            val ai = result.summary.getValue(STRATEGIES.first())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricCard("节省试验次数", ai.experimentReductionPct.asPercent(), modifier = Modifier.weight(1f))
                MetricCard("接触角降幅", ai.angleReductionPct.asPercent(), modifier = Modifier.weight(1f))
                MetricCard("超体积提升", ai.hypervolumeGainPct.asPercent(), modifier = Modifier.weight(1f))
            }
            Text(
                "以上指标相对随机筛选计算。LeafDrop MOBO 达标率 ${ai.reachRatePct.fmt(1)}%，" +
                    "达标线为全池超体积的 ${(100 * result.targetFraction).fmt(0)}%。" +
                    "未达标种子按预算 + 1 轮计入平均轮次。",
                color = LeafMuted,
                style = MaterialTheme.typography.bodySmall,
            )
            BenchmarkConvergenceChart(result)
            val retention = dataset?.case?.fieldLabels?.get(result.retentionCol) ?: "滞留量或包封率"
            for ((strategy, summary) in result.summary) {
                StrategyCard(strategy, summary, retention)
            }
        }
    }

    SectionCard("田间农药减施增效生态经济账本", "以相同的叶面有效沉积量折算施药量和年净收益。") {
        val rows = dataset?.rows.orEmpty()
        rows.firstOrNull()?.let { first ->
            ChoiceButton(
                "基准试验", rows, rows.find { it.runId == benchmark.baselineRun } ?: first,
                { vm.selectLedgerRun(baseline = true, id = it.runId) }, modifier = Modifier.fillMaxWidth(),
                text = ::ledgerRunLabel,
            )
            ChoiceButton(
                "优化试验", rows, rows.find { it.runId == benchmark.optimizedRun } ?: first,
                { vm.selectLedgerRun(baseline = false, id = it.runId) }, modifier = Modifier.fillMaxWidth(),
                text = ::ledgerRunLabel,
            )
            Text("选行时若含田间实测滞留率会自动填入，其他情况可直接填写下方百分比。", color = LeafMuted,
                style = MaterialTheme.typography.bodySmall)
        }
        for (fields in LedgerField.entries.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (field in fields) {
                    NumberInput(
                        label = field.label,
                        value = benchmark.inputs.getValue(field),
                        onChange = { vm.updateLedger(field, it) },
                        modifier = Modifier.weight(1f),
                        integer = field == LedgerField.SPRAYS,
                    )
                }
            }
        }
        if (Work.LEDGER in state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        benchmark.ledgerError?.let { Text(it, color = LeafDanger, style = MaterialTheme.typography.bodySmall) }
        benchmark.ledger?.let { ledger ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricCard("等效减施比例", ledger.reductionRatioPct.asPercent(), modifier = Modifier.weight(1f))
                MetricCard("总年净收益", ledger.totalAnnualNetSavingsWan.fmt(), "万元", Modifier.weight(1f))
                MetricCard("万亩年环境减排", ledger.annualEnvLossReductionKgPer10kMu.fmt(), "kg", Modifier.weight(1f))
            }
            ExpandableSection("查看 20 项测算明细") {
                for ((label, value) in ledgerDetails(ledger)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = LeafMuted)
                        Text(value, textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider()
                Text("用量 × 滞留率 = 叶面有效沉积量", color = LeafPrimaryDark, style = MaterialTheme.typography.titleSmall)
                Text(ledger.assumptions, color = LeafMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    SectionCard("综合导出") {
        val canExport = dataset != null && Work.EXPORT !in state.busy
        ExportButton("导出综合报告 (HTML)", ExportKind.COMPREHENSIVE_HTML, vm, enabled = canExport)
        ExportButton("导出综合汇总 (CSV)", ExportKind.COMPREHENSIVE_CSV, vm, enabled = canExport)
    }
}

@Composable
private fun StrategyCard(strategy: String, summary: BenchmarkSummary, retentionLabel: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = LeafContainer,
        contentColor = LeafPrimaryDark,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(strategy, style = MaterialTheme.typography.titleSmall)
            Text(
                "达标率 ${summary.reachRatePct.fmt(1)}% · 达标种子平均 ${summary.meanRoundsToTarget.shown(1)} 轮" +
                    " · 全部种子平均 ${summary.censoredMeanRounds.fmt(1)} 轮",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "终点 HV ${summary.finalHvMean.fmt(3)} · 最低接触角 ${summary.finalMinAngleMean.fmt(1)}°" +
                    " · 最佳$retentionLabel ${summary.finalBestRetentionMean.fmt()}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun ledgerRunLabel(row: FormulationSample): String = buildString {
    append("#${row.runId} · θ ${row.objectives.getValue(ANGLE).fmt(1)}°")
    row.objectives["field_retention_pct"]?.let { append(" · 田间滞留 ${it.fmt(1)}%") }
}

private fun Double?.asPercent(): String = this?.let { "${it.fmt(1)}%" } ?: "—"

private fun ledgerDetails(result: FieldLedgerResult): List<Pair<String, String>> = with(result) {
    listOf(
        "种植面积 (亩)" to areaMu.fmt(),
        "年施药次数" to spraysPerYear.toString(),
        "基准用量 (g/亩·次)" to baselineAiGPerMu.fmt(),
        "基准田间滞留率 (%)" to baselineRetentionPct.fmt(),
        "优化田间滞留率 (%)" to optimizedRetentionPct.fmt(),
        "原药单价 (元/kg)" to aiPriceCnyPerKg.fmt(),
        "基准助剂成本 (元/亩·次)" to baselineAdjuvantCostPerMu.fmt(),
        "优化助剂成本 (元/亩·次)" to optimizedAdjuvantCostPerMu.fmt(),
        "基准与优化滞留率之比" to retentionRatio.fmt(4),
        "等效减施率" to reductionRatio.fmt(4),
        "等效减施率 (%)" to reductionRatioPct.fmt(),
        "基准年用药量 (g/亩)" to baselineAnnualAiGPerMu.fmt(),
        "优化后单次用药量 (g/亩)" to optimizedAiGPerMu.fmt(),
        "年省药量 (g/亩)" to annualAiSavedGPerMu.fmt(),
        "年省药总量 (kg)" to annualAiSavedTotalKg.fmt(),
        "年省药成本 (元/亩)" to aiCostSavedCnyPerMu.fmt(),
        "年助剂成本差额 (元/亩)" to adjuvantDeltaCnyPerMu.fmt(),
        "年净收益 (元/亩)" to netSavingsCnyPerMu.fmt(),
        "总年净收益 (万元)" to totalAnnualNetSavingsWan.fmt(),
        "万亩年环境减排 (kg)" to annualEnvLossReductionKgPer10kMu.fmt(),
    )
}
