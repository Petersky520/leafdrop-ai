package com.leafdrop.ai

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.AutoGraph
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Biotech
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.SsidChart
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.leafdrop.ai.core.BUILTIN_CASES
import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.ui.screens.*
import com.leafdrop.ai.ui.theme.*
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF064E46.toInt()),
            navigationBarStyle = SystemBarStyle.light(0xFFF5FAF8.toInt(), 0xFF064E46.toInt()),
        )
        setContent { LeafDropTheme { LeafDropApp() } }
    }
}

private enum class Page(val label: String, val tag: String, val icon: ImageVector) {
    MEASURE("拍测", "nav-measure", Icons.Default.PhotoCamera),
    OPTIMIZER("寻优", "nav-optimizer", Icons.Default.AutoGraph),
    ADJUVANT("助剂", "nav-adjuvant", Icons.Default.Science),
    BENCHMARK("回测", "nav-benchmark", Icons.Default.SsidChart),
    CALIBRATION("标定", "nav-calibration", Icons.Default.Biotech),
}

private val caseLabels = mapOf(
    "wheat_wax_nanoemulsion" to "小麦 ME",
    "apple_leaf_microcapsule" to "苹果/甘蓝 CS",
    "botanical_ew_formulation" to "植物源 EW",
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun LeafDropApp(vm: LeafDropViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.MEASURE) }
    var showData by rememberSaveable { mutableStateOf(false) }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var showAgent by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    val agentSnackbar = remember { SnackbarHostState() }
    val visibleSnackbar by rememberUpdatedState(if (showAgent) agentSnackbar else snackbar)
    val context = LocalContext.current
    val createPng = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png"), vm::completeDocument)
    val createCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv"), vm::completeDocument)
    val createHtml = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html"), vm::completeDocument)
    val createMarkdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown"), vm::completeDocument)
    val agentInput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), vm::completeAgentFile)
    val openCsv = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importDataset)
    }
    LaunchedEffect(vm, context) {
        vm.events.collect { event ->
            when (event) {
                is LeafDropEvent.Message -> launch { visibleSnackbar.showSnackbar(event.text) }
                is LeafDropEvent.Share -> try {
                    context.startActivity(event.intent)
                } catch (error: android.content.ActivityNotFoundException) {
                    launch { visibleSnackbar.showSnackbar("没有可接收此文件的应用。") }
                }
                is LeafDropEvent.OpenAgentFile -> try {
                    agentInput.launch(event.kind.mimeTypes.toTypedArray())
                } catch (error: android.content.ActivityNotFoundException) {
                    vm.completeAgentFile(null)
                    launch { visibleSnackbar.showSnackbar("设备没有可用的文件选择器。") }
                }
                is LeafDropEvent.CreateDocument -> try {
                    when (event.kind.mimeType) {
                        "image/png" -> createPng.launch(event.kind.fileName)
                        "text/csv" -> createCsv.launch(event.kind.fileName)
                        "text/markdown" -> createMarkdown.launch(event.kind.fileName)
                        else -> createHtml.launch(event.kind.fileName)
                    }
                } catch (error: android.content.ActivityNotFoundException) {
                    vm.completeDocument(null)
                    launch { visibleSnackbar.showSnackbar("设备没有可用的文件保存界面。") }
                }
            }
        }
    }

    // Use the activity window for chat so the IME and the page share a single set of insets.
    // The tab's SaveableStateProvider retains its scroll position while the assistant is open.
    if (showAgent) {
        AgentScreen(state, vm, agentSnackbar) { showAgent = false }
        return
    }

    Scaffold(
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        snackbarHost = { if (!showData && !showAgent) SnackbarHost(snackbar) },
        topBar = {
            AppBar(state, onData = { showData = true }, onAgent = { showAgent = true }, onGuide = { showGuide = true })
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White, tonalElevation = 1.dp) {
                Page.entries.forEach { item ->
                    NavigationBarItem(
                        selected = item == page,
                        onClick = {
                            if (item != Page.MEASURE) vm.setVisionMode(VisionMode.IMAGE_AND_DEMO)
                            page = item
                        },
                        modifier = Modifier.testTag(item.tag).semantics { contentDescription = item.label },
                        icon = { Icon(item.icon, contentDescription = null) },
                        label = { Text(item.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = LeafPrimaryDark, selectedTextColor = LeafPrimaryDark,
                            indicatorColor = LeafContainer, unselectedIconColor = LeafMuted, unselectedTextColor = LeafMuted,
                        ),
                    )
                }
            }
        },
    ) { contentPadding ->
        pages.SaveableStateProvider(page.name) {
            Column(
                Modifier.fillMaxSize().padding(contentPadding).imePadding()
                    .verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 15.dp, end = 16.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (page) {
                    Page.MEASURE -> MeasureScreen(state, vm) {
                        showAgent = true
                        vm.sendAgentMessage(com.leafdrop.ai.agent.SPRAY_REQUEST)
                    }
                    Page.OPTIMIZER -> OptimizerScreen(state, vm)
                    Page.ADJUVANT -> AdjuvantScreen(state, vm)
                    Page.BENCHMARK -> BenchmarkScreen(state, vm)
                    Page.CALIBRATION -> CalibrationScreen(state, vm)
                }
            }
        }
    }

    if (showData) {
        ModalBottomSheet(onDismissRequest = { showData = false }, containerColor = LeafSurface) {
            Box {
                DatasetWarehouse(state, vm, onImport = {
                    openCsv.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))
                })
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
            }
        }
    }
    if (showGuide) GuideDialog { showGuide = false }
}

@Composable
private fun AppBar(state: LeafDropState, onData: () -> Unit, onAgent: () -> Unit, onGuide: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(LeafPrimaryDark).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(start = 16.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "LeafDrop AI", Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge, maxLines = 1, softWrap = false,
            )
            TextButton(onClick = onAgent, contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("open-agent")) {
                Icon(Icons.Default.AutoAwesome, null, Modifier.size(17.dp), tint = Color.White)
                Spacer(Modifier.width(4.dp))
                Text("AI 助手", color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
            }
            TextButton(onClick = onGuide, contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("open-guide")) {
                Icon(Icons.AutoMirrored.Filled.HelpOutline, null, Modifier.size(17.dp), tint = Color.White)
                Spacer(Modifier.width(4.dp))
                Text("指南", color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
            }
        }
        val case = caseLabels.getValue(state.activeCaseKey)
        Surface(
            onClick = onData,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp).testTag("dataset-warehouse"),
            shape = MaterialTheme.shapes.large, color = Color(0xFF1A6057), contentColor = Color.White,
        ) {
            Row(
                Modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Default.Storage, null, Modifier.size(16.dp))
                Text(
                    "$case · ${state.dataset?.rows?.size ?: "…"}组${if (state.hasCustomOrAppendedData) " •" else ""}",
                    Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("切换 / 导入", style = MaterialTheme.typography.labelSmall, color = Color(0xFFBDEDE2),
                    maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun DatasetWarehouse(state: LeafDropState, vm: LeafDropViewModel, onImport: () -> Unit) {
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    val dataset = state.dataset
    val busy = Work.RESTORE in state.busy || Work.DATA in state.busy
    val canExport = dataset != null && !busy && Work.EXPORT !in state.busy
    Column(
        Modifier.fillMaxWidth().fillMaxHeight(.87f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageHeading("配方数据仓库")
        ChoiceButton("激活案例", if (busy) emptyList() else BUILTIN_CASES.keys.toList(), state.activeCaseKey, vm::selectCase) {
            caseLabels.getValue(it)
        }
        dataset?.let {
            Text(it.case.title, style = MaterialTheme.typography.titleSmall)
            StatusLabel("${it.rows.size} 组试验 · ${if (state.hasCustomOrAppendedData) "含本地更改" else "内置案例"}")
            Text(it.case.dataDisclaimer, color = LeafMuted, style = MaterialTheme.typography.bodySmall)
            if (state.hasCustomOrAppendedData) {
                Text("查看下方来源列，可区分导入、示例、实测及估算目标。", color = LeafMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (busy) InlineLoading("正在读写本地配方数据")
        Button(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("import-dataset")) {
            Text("导入配方 CSV")
        }
        ExportButton("导出当前配方表 CSV", ExportKind.DATASET, vm, canExport)
        ExportButton("导出空白规范模板 CSV", ExportKind.TEMPLATE, vm, canExport)
        if (dataset != null) {
            ExpandableSection("预览当前配方表 · 前 ${minOf(dataset.rows.size, 50)} 条") { DatasetPreview(dataset) }
        }
        OutlinedButton(
            onClick = { confirmReset = true }, enabled = !busy && state.hasCustomOrAppendedData,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("还原为出厂内置案例") }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("还原当前案例？") },
            text = { Text("将丢弃当前案例的全部本地更改。") },
            confirmButton = { TextButton(onClick = { vm.resetDataset(); confirmReset = false }) { Text("确认还原") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun DatasetPreview(dataset: FormulationDataset) {
    val case = dataset.case
    val optionalFields = listOf("field_retention_pct").filter { field -> dataset.rows.any { field in it.objectives } }
    val columns = case.featureCols + case.allObjectives + optionalFields
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.background(LeafContainer).padding(vertical = 6.dp)) {
            DatasetCell("试验", 64, true)
            columns.forEach { DatasetCell(case.fieldLabels[it] ?: "田间滞留率 (%)", 148, true) }
            DatasetCell("数据来源", 260, true)
        }
        dataset.rows.take(50).forEach { row ->
            Row(Modifier.padding(vertical = 3.dp)) {
                DatasetCell("#${row.runId}", 64)
                columns.forEach { field ->
                    val value = row.params[field] ?: row.objectives[field]
                    DatasetCell(when (value) {
                        is Number -> value.toDouble().fmt(3).trimEnd('0').trimEnd('.')
                        null -> "—"
                        else -> materialName(value.toString())
                    }, 148)
                }
                DatasetCell(row.measurementSource, 260)
            }
        }
    }
}

@Composable
private fun DatasetCell(text: String, width: Int, heading: Boolean = false) {
    Text(
        text, Modifier.width(width.dp).padding(horizontal = 7.dp),
        style = if (heading) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
        maxLines = if (heading) 2 else 3, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun GuideDialog(close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("便携硬件 SOP & 核心公式手册") },
        text = {
            Column(Modifier.heightIn(max = 530.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                GuideBlock(
                    "50–150 元 DIY 清单",
                    "复用手机。手机夹/小三脚架 15–35 元，夹式微距镜头 10–30 元，LED 背光板与扩散片 10–25 元，微量进样针及吸头 10–45 元，载玻片与叶片夹 5–15 元。",
                )
                GuideBlock(
                    "拍照 3 要 3 不要",
                    "要取侧视、要均匀背光、要固定滴量和读数时刻。不要俯拍、不要用闪光灯、不要截断基线或接触点。调平底座并固定叶片，可用 5 µL 作同批统一滴量。动态采集从落滴接触叶面时开始。",
                )
                GuideBlock("① 静态接触角", "基线 y = ax + b，倾角 φ = arctan(a)。旋转校正后提取亚像素轮廓，以椭圆、Taubin 圆、高宽或局部多项式估计接触角。高宽法 θ = 2 arctan(2h/w)。")
                GuideBlock("② 动态润湿", "θ(t) = θ∞ + (θ₀ − θ∞)e^(−kt)。30 秒降幅优先用实测插值。铺展因子 β = w/(6V/π)^(1/3)，V 为球冠估算体积。")
                GuideBlock("③ 多目标贝叶斯优化", "高斯过程给出 μ 和 σ。EHVI-MC 用采样估计 Pareto 超体积的期望增量，ParEGO 用随机加权标量目标计算期望改善。回测四策略共用初始点。")
                GuideBlock("④ 闭环估算与等效减施", "Cassie–Baxter 估算润湿分数 f = (1 + cosθ)/(1 + cosθᵧ)。等效沉积 D = A₀r₀ = A₁r₁，减施比例为 1 − r₀/r₁。")
                GuideBlock("⑤ 双层标定", "几何靶标对比已知角度。实体配对差 d = LeafDrop − 对照，MAE = mean(|d|)，RMSE = √mean(d²)，一致性界限为 Bias ± 1.96σ。")
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } },
    )
}

@Composable
private fun GuideBlock(title: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontWeight = FontWeight.Bold, color = LeafPrimaryDark)
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}
