package com.leafdrop.ai.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.leafdrop.ai.*
import com.leafdrop.ai.camera.GoniometerCamera
import com.leafdrop.ai.core.*
import com.leafdrop.ai.ui.charts.DynamicWettingChart
import com.leafdrop.ai.ui.theme.*
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MeasureScreen(state: LeafDropState, vm: LeafDropViewModel, onSprayAgent: () -> Unit) {
    val vision = state.vision
    val isTopDown = vision.result?.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK
    val busy = Work.VISION in state.busy || vm.spray.busy
    val exporting = Work.EXPORT in state.busy
    val chooseImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::openImage) }
    val chooseVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::openVideo) }
    val context = LocalContext.current
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.export(ExportKind.ANNOTATED, ExportDestination.GALLERY)
        else vm.message("相册写入权限未开启，可使用分享保存标注图。")
    }

    PageHeading("叶面拍测", "单拍或选图自动识别。俯拍绿叶看覆盖，侧拍单滴测角度。")
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        VisionMode.entries.forEachIndexed { index, mode ->
            val imageMode = mode == VisionMode.IMAGE_AND_DEMO
            SegmentedButton(
                selected = mode == vision.mode,
                onClick = { vm.setVisionMode(mode) },
                shape = SegmentedButtonDefaults.itemShape(index, VisionMode.entries.size),
                enabled = !busy,
                modifier = Modifier.testTag(if (imageMode) "image-mode" else "camera-mode"),
            ) { Text(if (imageMode) "图片/示例" else "实时相机") }
        }
    }

    if (vision.mode == VisionMode.IMAGE_AND_DEMO) {
        var choosing by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick={choosing=true},enabled=!busy,modifier=Modifier.testTag("photo-mode")) {
                Text("单拍与选图 · ${vision.photoMode.title}  ▾")
            }
            DropdownMenu(expanded=choosing,onDismissRequest={choosing=false}) {
                PhotoMode.entries.forEach { option ->
                    DropdownMenuItem(text={Text(option.title)},onClick={vm.setPhotoMode(option);choosing=false})
                }
            }
        }
    }
    if (vision.mode == VisionMode.CAMERA) {
        GoniometerCamera(
            onImageCaptured = vm::acceptPhoto,
            onSequenceCaptured = vm::acceptSequence,
            onSwitchToImages = { vm.setVisionMode(VisionMode.IMAGE_AND_DEMO) },
            onError = vm::message,
            modifier = Modifier.fillMaxWidth(),
        )
        return
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilledTonalButton(onClick = { chooseImage.launch(arrayOf("image/*")) }, enabled = !busy) {
                Icon(Icons.Default.PhotoLibrary, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("相册选图")
            }
            FilledTonalButton(onClick = { chooseVideo.launch(arrayOf("video/*")) }, enabled = !busy) {
                Icon(Icons.Default.Videocam, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("导入视频")
            }
            OutlinedButton(onClick=vm::sprayExample, enabled=!busy, modifier=Modifier.testTag("spray-demo")) {
                Text("雾滴示例")
            }
            if (vm.spray.current == null) listOf(
                "对照示例 · 108°" to "control_hydrophobic",
                "优化示例 · 38°" to "optimized_wetting",
                "动态示例 · 8 帧" to "dynamic_spreading",
                "斜拍示例 · 35°" to "tilted_auto_level",
            ).forEach { (label, key) ->
                OutlinedButton(onClick = { vm.loadDemo(key) }, enabled = !busy) { Text(label) }
            }
        }
    }

    vision.progress?.let { InlineLoading(it) }
    if (vm.spray.current != null) {
        SprayResults(vm.spray,onSprayAgent)
        return
    }
    if (vision.result != null || vision.hasManualBaselineOffset) {
        BaselineStatus(vision.result, vision.hasManualBaselineOffset)
    }
    vision.result?.let { MeasurementMetrics(it, vision.source) }
    if (vision.original != null) {
        MeasurementImage(vision)
        SectionCard(if (isTopDown) "图像参数" else "拟合参数") {
            ChoiceButton("液滴极性", DropletPolarity.entries, vision.polarity, { polarity ->
                vm.updateVision { it.copy(polarity = polarity) }
            }) { it.label }
            if (!isTopDown) {
                ChoiceButton("拟合方法", FitMethod.entries, vision.method, { method ->
                    vm.updateVision { it.copy(method = method) }
                }) { it.label }
                vision.result?.let { result ->
                    if (result.perspectiveMode == CapturePerspectiveMode.OBLIQUE_CORRECTED) {
                        Text("图像表观拟合", style = MaterialTheme.typography.labelMedium, color = LeafMuted)
                    }
                    val comparisons = listOf(
                        "椭圆" to result.thetaEllipseAvg, "Taubin 圆" to result.thetaCircle,
                        "高宽" to result.thetaHeightWidth, "局部多项式" to result.thetaPolyAvg,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        comparisons.forEach { (label, angle) -> StatusLabel("$label ${angle.fmt(1)}°") }
                    }
                }
            }
            if (!isTopDown || vision.hasManualBaselineOffset) {
                ExpandableSection("高级手动微调（通常无需调整）") {
                    if (!isTopDown) {
                        BaselineSlider("基线高度偏移", vision.baselineY, -30f..30f, "px", !busy) { shift ->
                            vm.updateVision { it.copy(baselineY = shift) }
                        }
                        BaselineSlider("基线倾角偏移", vision.baselineTilt, -10f..10f, "°", !busy) { shift ->
                            vm.updateVision { it.copy(baselineTilt = shift) }
                        }
                    }
                    OutlinedButton(onClick = vm::resetAutoBaseline, enabled = !busy && vision.hasManualBaselineOffset) {
                        Text("恢复全自动基线")
                    }
                }
            }
            vision.result?.warnings?.forEach { Text(it, color = LeafAmber, style = MaterialTheme.typography.bodySmall) }
        }
    }

    vision.sequence?.let { sequence ->
        val includesTopDown = sequence.frames.any { it.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK }
        SectionCard("动态润湿", "${sequence.frames.size} 帧") {
            if (includesTopDown) {
                Text("序列包含顶视参考帧，动态接触角拟合需要完整的侧视序列。", style = MaterialTheme.typography.bodySmall)
            } else {
                DynamicWettingChart(sequence)
            }
            sequence.deltaTheta30s?.let { StatusLabel("Δθ₃₀ₛ ${it.fmt(2)}° · ${sequence.deltaTheta30sSource.orEmpty()}") }
            ExpandableSection("查看每帧测量") {
                Text("帧号 · 时间     平均角 · 左角 / 右角", style = MaterialTheme.typography.labelMedium, color = LeafMuted)
                sequence.frames.forEach { frame ->
                    val angles = if (frame.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK) "顶视参考"
                    else "${frame.thetaAvg.fmt(2)}° · ${frame.thetaLeft.fmt(2)}° / ${frame.thetaRight.fmt(2)}°"
                    Text("${frame.frameIndex + 1} · ${frame.tS.fmt(2)} s     $angles", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    if (vision.result != null && vision.annotated != null) {
        state.dataset?.let { dataset ->
            if (isTopDown) {
                Text("顶视图仅提供铺展尺寸，配方表需要侧视接触角。", color = LeafMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                key(dataset.caseKey, dataset.case.featureSpecs) {
                    MeasurementWriteback(dataset, vision.result, busy || Work.DATA in state.busy, vm)
                }
            }
        }
        SectionCard("保存与分享") {
            Button(
                onClick = {
                    if (Build.VERSION.SDK_INT >= 29 || ContextCompat.checkSelfPermission(
                            context, Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        ) == PackageManager.PERMISSION_GRANTED
                    ) vm.export(ExportKind.ANNOTATED, ExportDestination.GALLERY)
                    else storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                },
                enabled = !exporting && !busy, modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.SaveAlt, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("保存标注图到相册")
            }
            ExportButton("分享标注图 PNG", ExportKind.ANNOTATED, vm, !exporting && !busy, document = false)
            ExportButton("分享检测报告 HTML", ExportKind.WETTING, vm, !exporting && !busy)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BaselineStatus(result: ContactAngleResult?, hasManualOffset: Boolean) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (result != null) {
            val confidence = "${result.baselineConfidence.label}度"
            if (result.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK) {
                StatusLabel("${result.perspectiveMode.label} · $confidence", tint = LeafAmber)
            } else {
                val rotation = String.format(Locale.ROOT, "%+.1f°", result.orientationCorrectionDeg)
                StatusLabel("已自动纠偏 $rotation · $confidence")
                if (result.perspectiveMode == CapturePerspectiveMode.OBLIQUE_CORRECTED) {
                    StatusLabel("俯拍 ${abs(result.estimatedPitchDeg).fmt(1)}° 自动透视校正")
                }
            }
        }
        if (hasManualOffset) StatusLabel("当前已叠加手动微调", tint = LeafAmber)
    }
}

@Composable
private fun MeasurementMetrics(result: ContactAngleResult, source: String) {
    val isTopDown = result.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK
    Card(
        modifier = Modifier.fillMaxWidth().testTag("measurement-result"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = LeafPrimaryDark, contentColor = Color.White),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    if (isTopDown) "顶视参考（无侧视夹角）" else "平均接触角",
                    style = MaterialTheme.typography.labelLarge, color = Color(0xFFBDEDE2),
                )
                val value = if (isTopDown) "${result.baseWidthPx.fmt(1)} px" else "${result.thetaAvg.fmt(1)}°"
                Text(value, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                if (isTopDown) {
                    val radius = result.baseWidthPx / 2.0
                    Text(
                        "等效铺展直径 · 覆盖 ${(PI * radius * radius).fmt(0)} px²",
                        style = MaterialTheme.typography.labelMedium, color = Color(0xFFDCF8EF),
                    )
                }
                Text(source, style = MaterialTheme.typography.labelMedium, color = Color(0xFFDCF8EF))
            }
            Icon(Icons.Default.CameraAlt, null, Modifier.size(32.dp), tint = Color(0xFF90D7C2))
        }
    }
    if (isTopDown) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MetricCard("左右角 L / R", "${result.thetaLeft.fmt(1)}° / ${result.thetaRight.fmt(1)}°",
            "Δθ ${result.thetaAsymmetry.fmt(2)}°", Modifier.weight(1.45f))
        MetricCard("叶面倾角", "${result.baselineTiltDeg.fmt(2)}°", modifier = Modifier.weight(1f))
    }
    MetricCard("润湿等级 · 铺展因子 β", result.wettingGrade, "β = ${result.spreadingFactor.fmt(3)}", Modifier.fillMaxWidth())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MeasurementImage(vision: VisionState) {
    var showAnnotated by rememberSaveable(vision.source) { mutableStateOf(true) }
    SectionCard("液滴图像") {
        if (vision.annotated != null) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(!showAnnotated, { showAnnotated = false }, SegmentedButtonDefaults.itemShape(0, 2)) {
                    Text("原图")
                }
                SegmentedButton(showAnnotated, { showAnnotated = true }, SegmentedButtonDefaults.itemShape(1, 2)) {
                    Text("校正标注图")
                }
            }
        }
        val annotated = vision.annotated?.takeIf { showAnnotated }
        val bitmap = annotated ?: vision.original ?: return@SectionCard
        val image = remember(bitmap) { bitmap.asImageBitmap() }
        Image(
            bitmap = image,
            contentDescription = when {
                annotated == null -> "原始液滴图像"
                vision.result?.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK -> "顶视标注图，显示液滴轮廓"
                else -> "校正标注图，显示基线、轮廓和左右切线"
            },
            modifier = Modifier.fillMaxWidth().heightIn(max = 330.dp)
                .aspectRatio((image.width.toFloat() / image.height).coerceIn(.65f, 3f))
                .clip(RoundedCornerShape(10.dp)).background(LeafSurface),
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
private fun BaselineSlider(
    label: String, current: Float, range: ClosedFloatingPointRange<Float>, unit: String,
    enabled: Boolean, commit: (Float) -> Unit,
) {
    var preview by remember(current) { mutableFloatStateOf(current) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text("${preview.toDouble().fmt(1)} $unit", style = MaterialTheme.typography.labelMedium)
    }
    Slider(preview, { preview = it }, onValueChangeFinished = { if (preview != current) commit(preview) },
        valueRange = range, enabled = enabled)
}

@Composable
private fun MeasurementWriteback(dataset: FormulationDataset, result: ContactAngleResult, busy: Boolean, vm: LeafDropViewModel) {
    val specs = dataset.case.featureSpecs
    val defaults = remember(dataset.case) {
        specs.associate { spec ->
            spec.name to when (spec) {
                is FeatureSpec.Categorical -> spec.choices.firstOrNull { !isHighRiskAdjuvant(it) } ?: spec.choices.first()
                is FeatureSpec.Continuous -> ((spec.low + (spec.high - spec.low) / 2)).fmt(3).trimEnd('0').trimEnd('.')
            }
        }
    }
    var values by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.mapSaver(
        save = { it }, restore = { saved -> saved.mapValues { it.value.toString() }.toMutableMap() },
    )) { mutableStateOf(defaults.toMutableMap()) }
    var withRetention by rememberSaveable { mutableStateOf(false) }
    var retention by rememberSaveable { mutableStateOf("") }
    val target = dataset.case.fieldLabels.getValue(dataset.case.primaryRetentionCol)
    val sourceIsDemo = vm.state.value.vision.source.startsWith("合成示例")
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = LeafContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("干湿闭环 · 回写配方表", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(if (sourceIsDemo) "当前为合成示例，追加时会保留示例来源。" else "将 ${result.thetaAvg.fmt(2)}° 写入当前案例，未填写的目标将按模型估算。",
                style = MaterialTheme.typography.bodySmall, color = LeafMuted)
            ExpandableSection("填写配方参数并追加") {
                specs.forEach { spec ->
                    val label = dataset.case.fieldLabels.getValue(spec.name)
                    val value = values.getValue(spec.name)
                    fun set(input: String) { values = values.toMutableMap().apply { put(spec.name, input) } }
                    when (spec) {
                        is FeatureSpec.Categorical -> ChoiceButton(label, spec.choices, value, ::set, text = ::materialName)
                        is FeatureSpec.Continuous -> NumberInput(label, value, ::set, Modifier.fillMaxWidth())
                    }
                }
                ToggleRow("同时录入实测$target", withRetention, { withRetention = it })
                if (withRetention) NumberInput(target, retention, { retention = it }, Modifier.fillMaxWidth())
                Button(
                    onClick = {
                        val measured = if (withRetention) retention.trim().toDoubleOrNull() else null
                        if (withRetention && measured == null) vm.message("请输入有效的实测$target。")
                        else vm.appendMeasurement(values, measured)
                    },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("append-measurement"),
                ) { Text("将实测接触角追加至当前配方表") }
            }
        }
    }
}
