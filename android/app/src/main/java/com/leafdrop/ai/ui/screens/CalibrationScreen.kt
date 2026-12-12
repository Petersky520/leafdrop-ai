package com.leafdrop.ai.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.leafdrop.ai.ExportKind
import com.leafdrop.ai.LeafDropState
import com.leafdrop.ai.LeafDropViewModel
import com.leafdrop.ai.Work
import com.leafdrop.ai.core.FitMethod
import com.leafdrop.ai.core.PhysicalPair
import com.leafdrop.ai.ui.charts.BlandAltmanChart
import com.leafdrop.ai.ui.charts.GeometricCalibrationChart
import com.leafdrop.ai.ui.charts.PhysicalRegressionChart
import com.leafdrop.ai.ui.theme.LeafAmberBg
import com.leafdrop.ai.ui.theme.LeafContainer
import com.leafdrop.ai.ui.theme.LeafDanger
import com.leafdrop.ai.ui.theme.LeafMuted
import com.leafdrop.ai.ui.theme.LeafPrimaryDark

@Composable
fun CalibrationScreen(state: LeafDropState, vm: LeafDropViewModel) {
    val calibration = state.calibration
    val running = Work.CALIBRATION in state.busy
    SectionCard("第一层 · 软件几何靶标标定", "5 个标准接触角 × 3 个基线倾角。验收要求 MAE < 1.0° 且最大绝对误差 < 2.0°。") {
        ChoiceButton("拟合方法", FitMethod.entries, calibration.method, vm::selectCalibrationMethod,
            modifier = Modifier.fillMaxWidth(), text = { it.label })
        Button(onClick = vm::runCalibration, enabled = !running, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "正在标定 15 组靶标" else "运行 15 组靶标标定")
        }
        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
        calibration.result?.let { result ->
            StatusLabel(
                if (result.passed) "PASS (<1.0°)" else "需复核",
                tint = if (result.passed) LeafPrimaryDark else LeafDanger,
                background = if (result.passed) LeafContainer else LeafAmberBg,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricCard("MAE", "${result.maeDeg.fmt()}°", modifier = Modifier.weight(1f))
                MetricCard("RMSE", "${result.rmseDeg.fmt()}°", modifier = Modifier.weight(1f))
                MetricCard("最大误差", "${result.maxErrorDeg.fmt()}°", modifier = Modifier.weight(1f))
            }
            GeometricCalibrationChart(result)
            ExpandableSection("查看 ${result.records.size} 组靶标明细") {
                for (record in result.records) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("靶标 ${record.trueAngleDeg.fmt(0)}° · 倾角 ${record.tiltDeg.signedAngle(0)}", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "实测 ${record.measuredAngleDeg.fmt()}° · 误差 ${record.errorDeg.signedAngle()}" +
                                " · 实测倾角 ${record.measuredTiltDeg.signedAngle()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = LeafMuted,
                        )
                        Text(
                            "圆拟合 ${record.thetaCircle.fmt()}° · 高宽法 ${record.thetaHeightWidth.fmt()}°" +
                                " · 多项式 ${record.thetaPolyAvg.fmt()}°",
                            style = MaterialTheme.typography.bodySmall,
                            color = LeafMuted,
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    val pairs = calibration.pairs
    val stats = calibration.statistics
    val pairBusy = Work.PAIRS in state.busy || Work.RESTORE in state.busy
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    SectionCard("第二层 · 实体表面与商用仪器对照", "每组录入同一表面的商用仪器与 LeafDrop 接触角。") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { editing = NEW_PAIR }, enabled = !pairBusy, modifier = Modifier.weight(1f)) {
                Text("添加对照")
            }
            OutlinedButton(onClick = vm::resetPairs, enabled = !pairBusy, modifier = Modifier.weight(1f)) {
                Text("重置 6 组示例")
            }
        }
        if (pairBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (pairs.isEmpty()) {
            Text("暂无对照，请添加一组实体表面或载入示例。", color = LeafMuted)
        }
        for ((index, pair) in pairs.withIndex()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.weight(1f).clickable(enabled = !pairBusy, onClickLabel = "编辑 ${pair.surface}") {
                        editing = index
                    }.padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(pair.surface, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "商用 ${pair.referenceAngleDeg.fmt()}° · LeafDrop ${pair.leafdropAngleDeg.fmt()}°",
                        color = LeafMuted, style = MaterialTheme.typography.bodySmall,
                    )
                    if (pair.notes.isNotBlank()) {
                        Text(pair.notes, color = LeafMuted, style = MaterialTheme.typography.bodySmall)
                    }
                }
                IconButton(onClick = { vm.removePair(index) }, enabled = !pairBusy) {
                    Icon(Icons.Filled.Delete, contentDescription = "删除 ${pair.surface}", tint = if (pairBusy) LeafMuted else LeafDanger)
                }
            }
            HorizontalDivider()
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MetricCard("配对数", stats.nPairs.toString(), modifier = Modifier.weight(1f))
            MetricCard("MAE", stats.maeDeg.angle(), modifier = Modifier.weight(1f))
            MetricCard("RMSE", stats.rmseDeg.angle(), modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MetricCard("回归 R²", stats.r2.shown(3), modifier = Modifier.weight(1f))
            MetricCard("Bias 平均差", stats.biasDeg?.signedAngle() ?: "—", modifier = Modifier.weight(1f))
        }
        MetricCard(
            "±1.96σ 一致性界限",
            if (stats.loaLowerDeg == null || stats.loaUpperDeg == null) "—"
            else "${stats.loaLowerDeg.angle()} 至 ${stats.loaUpperDeg.angle()}",
            modifier = Modifier.fillMaxWidth(),
        )
        Text("线性回归", style = MaterialTheme.typography.titleSmall)
        PhysicalRegressionChart(pairs, stats)
        Text("Bland–Altman 一致性", style = MaterialTheme.typography.titleSmall)
        BlandAltmanChart(pairs, stats)
        val canExport = Work.EXPORT !in state.busy && !pairBusy
        ExportButton("分享标定验证 HTML 报告", ExportKind.CALIBRATION_HTML, vm, enabled = canExport, document = false)
        ExportButton("分享标定 CSV", ExportKind.CALIBRATION_CSV, vm, enabled = canExport, document = false)
    }

    editing?.let { index ->
        PairEditDialog(
            pair = pairs.getOrNull(index),
            onDismiss = { editing = null },
            onSave = { name, reference, measured, notes ->
                vm.savePair(index.takeUnless { it == NEW_PAIR }, name, reference, measured, notes)
                editing = null
            },
        )
    }
}

private const val NEW_PAIR = -1

@Composable
private fun PairEditDialog(
    pair: PhysicalPair?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(pair?.surface.orEmpty()) }
    var reference by rememberSaveable { mutableStateOf(pair?.referenceAngleDeg?.toString().orEmpty()) }
    var measured by rememberSaveable { mutableStateOf(pair?.leafdropAngleDeg?.toString().orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(pair?.notes.orEmpty()) }
    val validReference = reference.trim().toDoubleOrNull()?.let { it in 0.0..180.0 } == true
    val validMeasured = measured.trim().toDoubleOrNull()?.let { it in 0.0..180.0 } == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (pair == null) "添加实体对照" else "编辑实体对照") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("表面或样品名称") }, singleLine = true)
                OutlinedTextField(
                    reference, { reference = it }, label = { Text("商用仪器接触角 (°)") }, singleLine = true,
                    isError = reference.isNotBlank() && !validReference,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(
                    measured, { measured = it }, label = { Text("LeafDrop 接触角 (°)") }, singleLine = true,
                    isError = measured.isNotBlank() && !validMeasured,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Text("接触角范围为 0° 至 180°。", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
                OutlinedTextField(notes, { notes = it }, label = { Text("备注") }, minLines = 2, maxLines = 4)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name, reference, measured, notes) },
                enabled = name.isNotBlank() && validReference && validMeasured,
            ) { Text("保存对照") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun Double?.angle(): String = this?.let { "${it.fmt()}°" } ?: "—"

private fun Double.signedAngle(digits: Int = 2): String = (if (this > 0) "+" else "") + "${fmt(digits)}°"
