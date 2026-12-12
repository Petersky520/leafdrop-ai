package com.leafdrop.ai

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.leafdrop.ai.agent.*
import com.leafdrop.ai.core.*
import com.leafdrop.ai.data.AgentConfigStore
import com.leafdrop.ai.data.LocalRepository
import com.leafdrop.ai.data.exportDatasetCsvIncludingFieldRetention
import com.leafdrop.ai.data.exportDualCalibrationCsv
import com.leafdrop.ai.vision.bitmapToPngBytes
import com.leafdrop.ai.vision.decodeUriToRgbImage
import com.leafdrop.ai.vision.extractVideoFrames
import com.leafdrop.ai.vision.renderAnnotatedBitmap
import com.leafdrop.ai.vision.rgbImageToBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

const val ANGLE = "contact_angle_deg"
const val ECO_COST = "eco_cost_index"
private const val FIELD_RETENTION = "field_retention_pct"
private const val DEFAULT_CASE = "wheat_wax_nanoemulsion"

enum class VisionMode { IMAGE_AND_DEMO, CAMERA }

data class VisionState(
    val mode: VisionMode = VisionMode.IMAGE_AND_DEMO,
    val photoMode: PhotoMode = PhotoMode.AUTO,
    val polarity: DropletPolarity = DropletPolarity.BACKLIGHT_DARK_DROP,
    val method: FitMethod = FitMethod.ELLIPSE,
    val baselineY: Float = 0f,
    val baselineTilt: Float = 0f,
    val source: String = "",
    val original: Bitmap? = null,
    val annotated: Bitmap? = null,
    val result: ContactAngleResult? = null,
    val sequence: SequenceResult? = null,
    val progress: String? = null,
) {
    val hasManualBaselineOffset: Boolean get() = baselineY != 0f || baselineTilt != 0f

    fun resetAutoBaseline(): VisionState = copy(baselineY = 0f, baselineTilt = 0f)
}

data class CalibrationState(
    val method: FitMethod = FitMethod.ELLIPSE,
    val result: CalibrationResult? = null,
    val pairs: List<PhysicalPair> = ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS,
    val statistics: PairStatistics = ContactAngleEngine.computePairStatistics(pairs),
)

enum class Work { RESTORE, DATA, VISION, OPTIMIZER, SURFACE, BENCHMARK, LEDGER, ADJUVANT, CALIBRATION, PAIRS, EXPORT, AGENT }

data class LeafDropState(
    val activeCaseKey: String = DEFAULT_CASE,
    val datasets: Map<String, FormulationDataset> = emptyMap(),
    val customCases: Set<String> = emptySet(),
    val vision: VisionState = VisionState(),
    val optimizer: OptimizerState = OptimizerState(),
    val adjuvant: AdjuvantState = AdjuvantState(),
    val benchmark: BenchmarkState = BenchmarkState(),
    val calibration: CalibrationState = CalibrationState(),
    val agent: AgentUiState = AgentUiState(),
    val busy: Set<Work> = setOf(Work.RESTORE),
) {
    val dataset: FormulationDataset? get() = datasets[activeCaseKey]
    val hasCustomOrAppendedData: Boolean get() = activeCaseKey in customCases
}

enum class ExportKind(val fileName: String, val mimeType: String) {
    DATASET("leafdrop-formulations.csv", "text/csv"),
    TEMPLATE("leafdrop-template.csv", "text/csv"),
    ANNOTATED("leafdrop-contact-angle.png", "image/png"),
    WETTING("leafdrop-wetting.html", "text/html"),
    RECOMMENDATIONS("leafdrop-recommendations.csv", "text/csv"),
    COMPREHENSIVE_HTML("leafdrop-summary.html", "text/html"),
    COMPREHENSIVE_CSV("leafdrop-summary.csv", "text/csv"),
    CALIBRATION_HTML("leafdrop-calibration.html", "text/html"),
    CALIBRATION_CSV("leafdrop-calibration.csv", "text/csv"),
    AGENT_REPORT_MD("leafdrop-ai-analysis.md", "text/markdown"),
}

enum class ExportDestination { SHARE, DOCUMENT, GALLERY }

sealed interface LeafDropEvent {
    data class Message(val text: String) : LeafDropEvent
    data class Share(val intent: Intent) : LeafDropEvent
    data class OpenAgentFile(val kind: AgentInput) : LeafDropEvent
    data class CreateDocument(val kind: ExportKind) : LeafDropEvent
}

private data class VisionInput(
    val label: String,
    val representative: RgbImage,
    val frames: List<RgbImage> = emptyList(),
    val timestamps: List<Double> = emptyList(),
    val cameraPitchDeg: Double? = null,
)

class LeafDropViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = LocalRepository(application)
    private val agentConfigStore = AgentConfigStore(application)
    private val llmClient = LlmClient()
    val spray = com.leafdrop.ai.ui.screens.SprayController(viewModelScope)
    private val agentOrchestrator = AgentOrchestrator(AgentWorkspace(), llmClient)
    private val mutableState = MutableStateFlow(LeafDropState())
    val state = mutableState.asStateFlow()
    private val eventChannel = Channel<LeafDropEvent>(Channel.BUFFERED)
    val events = eventChannel.receiveAsFlow()
    private val activeCaseWriteMutex = Mutex()

    private var visionInput: VisionInput? = null
    private var fittedOptimizer: MultiObjectiveBayesianOptimizer? = null
    private var pendingDocument: ByteArray? = null
    private var agentPicker: CompletableDeferred<Uri?>? = null
    private var surfaceJob: Job? = null
    private var ledgerJob: Job? = null
    private var adjuvantJob: Job? = null
    private var agentJob: Job? = null

    init {
        work(Work.RESTORE, "恢复本地数据") {
            val agentConfig = withContext(Dispatchers.IO) { agentConfigStore.loadConfig(::message) }
            updateAgent { it.copy(config = agentConfig) }
            val customCases = mutableSetOf<String>()
            val (datasets, savedCaseKey, pairs) = withContext(Dispatchers.IO) {
                val savedCaseKey = try {
                    repository.loadActiveCaseKey()
                } catch (error: Exception) {
                    reportFailure("恢复激活案例", error)
                    null
                }
                val datasets = BUILTIN_CASES.keys.associateWith { key ->
                    repository.loadCustomDataset(key, ::message)?.also { customCases.add(key) }
                        ?: loadBuiltinDataset(key)
                }
                Triple(datasets, savedCaseKey, repository.loadPhysicalPairs(::message))
            }
            val stats = withContext(Dispatchers.Default) { ContactAngleEngine.computePairStatistics(pairs) }
            mutableState.update {
                it.copy(
                    datasets = datasets,
                    customCases = customCases,
                    calibration = it.calibration.copy(pairs = pairs, statistics = stats),
                )
            }
            activateDataset(datasets.getValue(savedCaseKey ?: DEFAULT_CASE))
            updateAdjuvant { it }
        }
        loadDemo("control_hydrophobic")
    }

    fun message(text: String) {
        eventChannel.trySend(LeafDropEvent.Message(redactSecret(text, state.value.agent.config.apiKey)))
    }

    private fun mark(work: Work, active: Boolean) {
        mutableState.update { it.copy(busy = if (active) it.busy + work else it.busy - work) }
    }

    private fun reportFailure(action: String, error: Exception) {
        if (error is CancellationException) throw error
        message("$action：${error.localizedMessage ?: "操作失败，请重试。"}")
    }

    private fun work(kind: Work, action: String, task: suspend () -> Unit) {
        if (kind in state.value.busy && kind != Work.RESTORE) return
        mark(kind, true)
        viewModelScope.launch {
            try {
                task()
            } catch (error: Exception) {
                reportFailure(action, error)
            } finally {
                mark(kind, false)
            }
        }
    }

    fun setVisionMode(mode: VisionMode) {
        mutableState.update { it.copy(vision = it.vision.copy(mode = mode)) }
    }

    fun loadDemo(key: String) = loadVision("生成示例", useDefaultFit = true) {
        demoInput(key)
    }

    private suspend fun demoInput(key: String) = withContext(Dispatchers.Default) {
        val demo = ContactAngleEngine.generateDemoDroplet(key)
        VisionInput("合成示例 · ${demo.title}", demo.image ?: demo.frames.first(), demo.frames, demo.timestampsS)
    }

    fun setPhotoMode(mode: PhotoMode) {
        mutableState.update { it.copy(vision = it.vision.copy(photoMode = mode)) }
    }

    fun sprayExample() = loadVision("分析雾滴示例", single = true, sprayDemo = true) {
        VisionInput("合成示例 · 叶面雾滴", com.leafdrop.ai.ui.screens.exampleLeaf())
    }

    fun openImage(uri: Uri) = loadVision("读取图片", single = true) { mediaInput(uri, video = false) }
    fun openVideo(uri: Uri) = loadVision("导入视频") { mediaInput(uri, video = true, showProgress = true) }

    private suspend fun mediaInput(uri: Uri, video: Boolean, showProgress: Boolean = false) = withContext(Dispatchers.IO) {
        if (video) {
            val (images, times) = extractVideoFrames(getApplication(), uri) { count, total ->
                if (showProgress) mutableState.update { it.copy(vision = it.vision.copy(progress = "抽取视频帧 $count / $total")) }
            }
            VisionInput("导入视频", images.first(), images, times)
        } else VisionInput("相册图片", decodeUriToRgbImage(getApplication(), uri))
    }

    fun acceptPhoto(image: RgbImage, cameraPitchDeg: Double? = null) = loadVision("分析相机照片", single = true) {
        VisionInput("相机实拍", image, cameraPitchDeg = cameraPitchDeg)
    }

    fun acceptSequence(images: List<RgbImage>, times: List<Double>, cameraPitchDeg: Double? = null) = loadVision("分析相机连拍") {
        VisionInput("相机定时连拍", images.first(), images, times, cameraPitchDeg)
    }

    private fun loadVision(action: String, useDefaultFit: Boolean = false, single: Boolean = false,
                           sprayDemo: Boolean = false, source: suspend () -> VisionInput) {
        if (Work.VISION in state.value.busy || spray.busy) return
        val mode = if (sprayDemo) PhotoMode.AUTO else state.value.vision.photoMode
        spray.clearPhoto()
        visionInput = null
        mutableState.update {
            val settings = if (useDefaultFit) VisionState() else it.vision
            it.copy(vision = settings.copy(
                mode = VisionMode.IMAGE_AND_DEMO, source = "", original = null, annotated = null,
                result = null, sequence = null, progress = action,
            ))
        }
        mark(Work.VISION, true)
        viewModelScope.launch {
            try {
                val input = source()
                if (single && mode.useSpray(input.representative)) {
                    mutableState.update { it.copy(vision = it.vision.copy(progress = "正在统计叶面雾滴",source = input.label)) }
                    spray.analyze(input.representative, sprayDemo)
                } else {
                    visionInput = input
                    analyzeVision(input)
                }
            } catch (error: Exception) {
                reportFailure(action, error)
            } catch (_: OutOfMemoryError) {
                message("内存不足，请裁剪后重新选择图片。")
            } finally {
                mark(Work.VISION, false)
                mutableState.update { it.copy(vision = it.vision.copy(progress = null)) }
            }
        }
    }

    fun updateVision(change: (VisionState) -> VisionState) {
        if (Work.VISION in state.value.busy) return
        mutableState.update { it.copy(vision = change(it.vision)) }
        val input = visionInput ?: return
        work(Work.VISION, "重新拟合") {
            mutableState.update { it.copy(vision = it.vision.copy(progress = "重新拟合", result = null, annotated = null, sequence = null)) }
            try {
                analyzeVision(input)
            } finally {
                mutableState.update { it.copy(vision = it.vision.copy(progress = null)) }
            }
        }
    }

    fun resetAutoBaseline() = updateVision(VisionState::resetAutoBaseline)

    private suspend fun analyzeVision(input: VisionInput, replacement: VisionState? = null) {
        // A requested refit commits the new image and all its results together only after success.
        val options = replacement ?: state.value.vision
        val original = options.original ?: withContext(Dispatchers.Default) { rgbImageToBitmap(input.representative) }
        val initial = options.copy(original = original, source = input.label, progress = "拟合液滴轮廓")
        if (replacement == null) mutableState.update { it.copy(vision = initial) }
        val (result, annotated) = withContext(Dispatchers.Default) {
            val measurement = ContactAngleEngine.measureContactAngle(
                input.representative, polarity = options.polarity, method = options.method,
                baselineYOffsetPx = options.baselineY.toDouble(), baselineTiltOffsetDeg = options.baselineTilt.toDouble(),
                cameraPitchDeg = input.cameraPitchDeg,
            )
            measurement to renderAnnotatedBitmap(measurement)
        }
        val fitted = initial.copy(result = result, annotated = annotated, sequence = null, progress = null)
        val sequence = if (input.frames.isNotEmpty()) {
            if (replacement == null) mutableState.update {
                it.copy(vision = fitted.copy(progress = "拟合 ${input.frames.size} 帧动态润湿曲线"))
            }
            withContext(Dispatchers.Default) {
                ContactAngleEngine.analyzeImageSequence(
                    input.frames, input.timestamps, polarity = options.polarity, method = options.method,
                    baselineYOffsetPx = options.baselineY.toDouble(), baselineTiltOffsetDeg = options.baselineTilt.toDouble(),
                    cameraPitchDeg = input.cameraPitchDeg,
                )
            }
        } else null
        currentCoroutineContext().ensureActive()
        spray.clearPhoto()
        visionInput = input
        mutableState.update { it.copy(vision = fitted.copy(sequence = sequence)) }
    }

    fun selectCase(key: String) {
        if (Work.DATA in state.value.busy || Work.RESTORE in state.value.busy || key == state.value.activeCaseKey) return
        val dataset = state.value.datasets[key] ?: return
        activateDataset(dataset)
        viewModelScope.launch { persistActiveCaseKey(dataset.caseKey) }
    }

    private suspend fun persistActiveCaseKey(caseKey: String) {
        try {
            activeCaseWriteMutex.withLock {
                withContext(Dispatchers.IO) { repository.saveActiveCaseKey(caseKey) }
            }
        } catch (error: Exception) {
            reportFailure("保存激活案例", error)
        }
    }

    private fun activateDataset(dataset: FormulationDataset) {
        clearOptimizerModel()
        val axes = dataset.case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>()
        val budget = minOf(16, dataset.rows.size)
        val baseline = dataset.rows.maxByOrNull { it.objectives.getValue(ANGLE) }
        val optimized = dataset.rows.minByOrNull { it.objectives.getValue(ANGLE) }
        mutableState.update {
            val benchmark = it.benchmark.copy(
                budget = budget, result = null, ledger = null, ledgerError = null, baselineRun = baseline?.runId, optimizedRun = optimized?.runId,
            )
            it.copy(
                activeCaseKey = dataset.caseKey,
                optimizer = OptimizerState(
                    targets = listOf(ANGLE, dataset.case.primaryRetentionCol),
                    surfaceX = axes.first().name, surfaceY = axes[1].name,
                ),
                benchmark = benchmark.copy(inputs = ledgerInputsFromRows(benchmark.inputs, baseline, optimized)),
            )
        }
        scheduleLedger()
    }

    private fun updateDataset(dataset: FormulationDataset, custom: Boolean, resetConfiguration: Boolean) {
        mutableState.update {
            it.copy(
                datasets = it.datasets + (dataset.caseKey to dataset),
                customCases = if (custom) it.customCases + dataset.caseKey else it.customCases - dataset.caseKey,
            )
        }
        if (resetConfiguration) {
            activateDataset(dataset)
        } else {
            clearOptimizerModel()
            mutableState.update {
                it.copy(optimizer = it.optimizer.copy(result = null, surface = null), benchmark = it.benchmark.copy(result = null))
            }
        }
    }

    fun importDataset(uri: Uri) = work(Work.DATA, "导入配方表") {
        // A pending picker result can arrive while a recreated ViewModel is restoring its datasets.
        state.first { Work.RESTORE !in it.busy }
        val dataset = withContext(Dispatchers.IO) { repository.importDataset(uri) }
        updateDataset(dataset, custom = true, resetConfiguration = true)
        persistActiveCaseKey(dataset.caseKey)
        message("已导入 ${dataset.rows.size} 组试验")
    }

    fun resetDataset() = work(Work.DATA, "还原案例") {
        val key = state.value.activeCaseKey
        val dataset = withContext(Dispatchers.IO) { repository.resetDataset(key) }
        updateDataset(dataset, custom = false, resetConfiguration = true)
        message("已还原当前案例")
    }

    fun appendMeasurement(params: Map<String, Any>, retention: Double?) {
        val snapshot = state.value
        val dataset = snapshot.dataset ?: return
        val measured = snapshot.vision.result ?: return
        if (measured.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK) {
            message("顶视图仅提供铺展尺寸，配方表需要侧视接触角。")
            return
        }
        work(Work.DATA, "追加测量") {
            val (_, row) = appendMeasurementToDataset(dataset, snapshot.vision, measured, params, retention)
            message("已追加试验 #${row.runId}，寻优与回测已同步数据")
        }
    }

    private suspend fun appendMeasurementToDataset(
        dataset: FormulationDataset, vision: VisionState, measured: ContactAngleResult,
        params: Map<String, Any>, retention: Double?,
    ): Pair<FormulationDataset, FormulationSample> {
        require(measured.perspectiveMode != CapturePerspectiveMode.TOP_DOWN_FALLBACK) {
            "顶视图仅提供铺展尺寸，配方表需要侧视接触角。"
        }
        val updated = withContext(Dispatchers.Default) {
            val data = appendMeasuredSample(dataset, params, measured.thetaAvg, retention)
            val row = data.rows.last()
            data.copy(rows = data.rows.dropLast(1) + row.copy(measurementSource = "${vision.source} · ${row.measurementSource}"))
        }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { repository.saveDataset(updated) }
            updateDataset(updated, custom = true, resetConfiguration = false)
        }
        return updated to updated.rows.last()
    }

    fun updateOptimizer(change: (OptimizerState) -> OptimizerState) {
        if (Work.OPTIMIZER in state.value.busy) return
        clearOptimizerModel()
        mutableState.update { it.copy(optimizer = change(it.optimizer).copy(result = null, surface = null)) }
    }

    private fun clearOptimizerModel() {
        fittedOptimizer = null
        surfaceJob?.cancel()
        mark(Work.SURFACE, false)
    }

    fun runOptimization() {
        val snapshot = state.value
        val dataset = snapshot.dataset ?: return
        val config = snapshot.optimizer
        work(Work.OPTIMIZER, "运行配方寻优") {
            val (model, result) = fitOptimization(dataset, config)
            if (state.value.dataset !== dataset) return@work
            fittedOptimizer = model
            mutableState.update { it.copy(optimizer = it.optimizer.copy(result = result, surface = null)) }
            scheduleSurface()
        }
    }

    private suspend fun fitOptimization(dataset: FormulationDataset, config: OptimizerState) = withContext(Dispatchers.Default) {
        require(dataset.rows.size >= 2) { "至少需要两组历史试验。" }
        require(config.targets.size >= 2) { "请在接触角之外再选一个目标。" }
        val model = MultiObjectiveBayesianOptimizer(
            dataset.case.featureSpecs, config.targets,
            config.targets.map { dataset.case.objectiveDirections.getValue(it) }, config.acquisition,
        )
        model to model.suggest(dataset, config.batchSize, config.autoExcludeHighRisk, config.allowSilicone, config.manualExcluded)
    }

    fun updateSurface(x: String, y: String, target: String) {
        mutableState.update { it.copy(optimizer = it.optimizer.copy(surfaceX = x, surfaceY = y, surfaceTarget = target, surface = null)) }
        scheduleSurface()
    }

    private fun scheduleSurface() {
        val model = fittedOptimizer ?: return
        val options = state.value.optimizer
        surfaceJob?.cancel()
        mark(Work.SURFACE, true)
        surfaceJob = viewModelScope.launch {
            try {
                val fixed = options.result?.recommendations?.firstOrNull()?.params.orEmpty()
                val surface = withContext(Dispatchers.Default) {
                    model.predictSurface(options.surfaceX, options.surfaceY, fixed, options.surfaceTarget, 25)
                }
                mutableState.update { it.copy(optimizer = it.optimizer.copy(surface = surface)) }
            } catch (error: Exception) {
                reportFailure("绘制响应面", error)
            } finally {
                if (currentCoroutineContext().isActive) mark(Work.SURFACE, false)
            }
        }
    }

    fun updateAdjuvant(change: (AdjuvantState) -> AdjuvantState) {
        mutableState.update { it.copy(adjuvant = change(it.adjuvant)) }
        val options = state.value.adjuvant
        adjuvantJob?.cancel()
        mark(Work.ADJUVANT, true)
        adjuvantJob = viewModelScope.launch {
            try {
                val recommendations = withContext(Dispatchers.Default) {
                    recommendGreenAdjuvants(options.crop, options.maxEcoScore.toDouble(), options.allowSilicone, options.category, options.replaceKey)
                }
                mutableState.update { it.copy(adjuvant = it.adjuvant.copy(recommendations = recommendations)) }
            } catch (error: Exception) {
                reportFailure("筛选助剂", error)
            } finally {
                if (currentCoroutineContext().isActive) mark(Work.ADJUVANT, false)
            }
        }
    }

    fun searchAdjuvant(query: String) {
        mutableState.update { it.copy(adjuvant = it.adjuvant.copy(query = query)) }
    }

    fun configureBenchmark(seeds: Int, budget: Int) {
        if (Work.BENCHMARK in state.value.busy) return
        mutableState.update { it.copy(benchmark = it.benchmark.copy(seeds = seeds, budget = budget, result = null)) }
    }

    fun runBacktest() {
        val snapshot = state.value
        val dataset = snapshot.dataset ?: return
        val config = snapshot.benchmark
        work(Work.BENCHMARK, "运行四策略回测") {
            val result = calculateBacktest(dataset, config.seeds, config.budget)
            if (state.value.dataset === dataset &&
                state.value.benchmark.seeds == config.seeds && state.value.benchmark.budget == config.budget
            ) {
                mutableState.update { it.copy(benchmark = it.benchmark.copy(result = result)) }
            }
        }
    }

    private suspend fun calculateBacktest(dataset: FormulationDataset, seeds: Int, budget: Int) =
        withContext(Dispatchers.Default) {
            val case = dataset.case
            runBenchmark(dataset, case.objectiveCols, case.maximize, nInit = minOf(4, budget),
                nBudget = budget, nSeeds = seeds, retentionCol = case.primaryRetentionCol)
        }

    fun updateLedger(field: LedgerField, value: String) {
        mutableState.update { it.copy(benchmark = it.benchmark.copy(inputs = it.benchmark.inputs + (field to value))) }
        scheduleLedger()
    }

    fun selectLedgerRun(baseline: Boolean, id: Long) {
        val row = state.value.dataset?.rows?.find { it.runId == id } ?: return
        mutableState.update {
            val benchmark = it.benchmark
            it.copy(benchmark = benchmark.copy(
                baselineRun = if (baseline) id else benchmark.baselineRun,
                optimizedRun = if (baseline) benchmark.optimizedRun else id,
                inputs = ledgerInputsFromRows(benchmark.inputs, row.takeIf { baseline }, row.takeUnless { baseline }),
            ))
        }
        scheduleLedger()
    }

    private fun ledgerInputsFromRows(
        inputs: Map<LedgerField, String>,
        baseline: FormulationSample?,
        optimized: FormulationSample?,
    ): Map<LedgerField, String> = inputs.toMutableMap().apply {
        listOf(LedgerField.BASE_RETENTION to baseline, LedgerField.OPT_RETENTION to optimized).forEach { (field, row) ->
            row?.objectives?.get(FIELD_RETENTION)?.takeIf { it > 0 && it <= 100 }?.let { put(field, it.toString()) }
        }
    }

    private fun scheduleLedger() {
        ledgerJob?.cancel()
        val inputs = state.value.benchmark.inputs
        mark(Work.LEDGER, true)
        ledgerJob = viewModelScope.launch {
            try {
                delay(170)
                val ledger = calculateLedger(inputs)
                mutableState.update { it.copy(benchmark = it.benchmark.copy(ledger = ledger, ledgerError = null)) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.update { it.copy(benchmark = it.benchmark.copy(ledger = null, ledgerError = error.message)) }
            } finally {
                if (currentCoroutineContext().isActive) mark(Work.LEDGER, false)
            }
        }
    }

    private fun calculateLedger(inputs: Map<LedgerField, String>): FieldLedgerResult {
        fun number(field: LedgerField): Double = inputs.getValue(field).trim().toDoubleOrNull()
            ?: error("请输入有效的${field.label}。")
        return fieldReductionLedger(
            number(LedgerField.AREA),
            inputs.getValue(LedgerField.SPRAYS).trim().toIntOrNull() ?: error("年施药次数须为整数。"),
            number(LedgerField.BASE_AI), number(LedgerField.BASE_RETENTION), number(LedgerField.OPT_RETENTION),
            number(LedgerField.PRICE), number(LedgerField.BASE_COST), number(LedgerField.OPT_COST),
        )
    }

    fun selectCalibrationMethod(method: FitMethod) {
        if (Work.CALIBRATION in state.value.busy) return
        mutableState.update { it.copy(calibration = it.calibration.copy(method = method, result = null)) }
    }

    fun runCalibration() {
        val method = state.value.calibration.method
        work(Work.CALIBRATION, "运行几何靶标标定") {
            calculateCalibration(method)
        }
    }

    private suspend fun calculateCalibration(method: FitMethod) {
        val result = withContext(Dispatchers.Default) { ContactAngleEngine.runBenchmarkCalibration(method = method) }
        mutableState.update { it.copy(calibration = it.calibration.copy(method = method, result = result)) }
    }

    fun savePair(index: Int?, name: String, reference: String, measured: String, notes: String) {
        changePairs { pairs ->
            val pair = PhysicalPair(
                name.trim(), reference.trim().toDoubleOrNull() ?: error("请输入有效的商用仪器接触角。"),
                measured.trim().toDoubleOrNull() ?: error("请输入有效的 LeafDrop 接触角。"), notes.trim(),
            )
            if (index == null) pairs + pair else pairs.toMutableList().apply { set(index, pair) }
        }
    }

    fun removePair(index: Int) = changePairs { it.toMutableList().apply { removeAt(index) } }
    fun resetPairs() = changePairs { ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS }

    private fun changePairs(change: (List<PhysicalPair>) -> List<PhysicalPair>) {
        if (Work.RESTORE in state.value.busy) return
        work(Work.PAIRS, "保存实体表面对照") {
            persistPairs(change)
        }
    }

    private suspend fun persistPairs(change: (List<PhysicalPair>) -> List<PhysicalPair>): PairStatistics {
        val previous = state.value.calibration.pairs
        val (pairs, statistics) = withContext(Dispatchers.Default) {
            val pairs = change(previous)
            pairs to ContactAngleEngine.computePairStatistics(pairs)
        }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { repository.savePhysicalPairs(pairs) }
            mutableState.update { it.copy(calibration = it.calibration.copy(pairs = pairs, statistics = statistics)) }
        }
        return statistics
    }

    private fun updateAgent(change: (AgentUiState) -> AgentUiState) {
        mutableState.update { it.copy(agent = change(it.agent)) }
    }

    fun saveAgentConfig(config: AgentConfig, onSaved: () -> Unit = {}) {
        val snapshot = state.value
        if (snapshot.agent.running || snapshot.agent.testingConnection || snapshot.agent.savingConfig || Work.RESTORE in snapshot.busy) return
        val clean = config.copy(baseUrl = config.baseUrl.trim(), apiKey = config.apiKey.trim(), model = config.model.trim())
        updateAgent { it.copy(savingConfig = true, connectionStatus = null) }
        viewModelScope.launch {
            var ok = false
            try {
                withContext(Dispatchers.IO) { agentConfigStore.saveConfig(clean) }
                if (state.value.agent.config != clean) agentOrchestrator.clear()
                updateAgent { it.copy(config = clean, savingConfig = false, connectionStatus = null) }
                message("AI 助手配置已保存")
                ok = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                updateAgent { it.copy(savingConfig = false, connectionStatus = (error.message ?: "设置保存失败。").redacted(config.apiKey)) }
            }
            if (ok) onSaved()
        }
    }

    fun testAgentConnection(draft: AgentConfig) {
        val agent = state.value.agent
        if (agent.testingConnection || agent.savingConfig) return
        updateAgent { it.copy(testingConnection = true, connectionStatus = null) }
        viewModelScope.launch {
            try {
                val result = llmClient.testConnection(draft)
                updateAgent { it.copy(connectionStatus = result) }
            } finally {
                updateAgent { it.copy(testingConnection = false) }
            }
        }
    }

    fun resetAgentConnectionStatus() {
        val agent = state.value.agent
        if (!agent.testingConnection && !agent.savingConfig) updateAgent { it.copy(connectionStatus = null) }
    }

    fun sendAgentMessage(prompt: String) {
        val snapshot = state.value
        val agent = snapshot.agent
        if (agent.running || agent.savingConfig || Work.RESTORE in snapshot.busy || prompt.isBlank()) return
        try {
            validateConfig(agent.config)
        } catch (error: IllegalArgumentException) {
            message((error.message ?: "请检查 API 设置。").redacted(agent.config.apiKey))
            return
        }
        val user = ChatMessage(UUID.randomUUID().toString(), ChatRole.USER, prompt.trim().redacted(agent.config.apiKey),
            timestampMs = System.currentTimeMillis())
        updateAgent { it.copy(messages = it.messages + user, running = true, statusText = "正在准备分析") }
        mark(Work.AGENT, true)
        launchAgent { status -> agentOrchestrator.sendMessage(agent.config, prompt, status) }
    }

    fun resolveAgentConfirmation(approved: Boolean, confirmationId: String? = state.value.agent.pendingConfirmation?.id) {
        if (confirmationId == null || state.value.agent.pendingConfirmation?.id != confirmationId) return
        updateAgent { it.copy(pendingConfirmation = null, statusText = if (approved) "正在重新校验" else "已拒绝，正在继续分析") }
        launchAgent { status -> agentOrchestrator.resolveConfirmation(approved, status) }
    }

    fun stopAgent() {
        if (!state.value.agent.running) return
        val job = agentJob
        if (job?.isActive == true) {
            updateAgent { it.copy(statusText = "正在停止") }
            job.cancel()
        } else {
            agentOrchestrator.cancelTurn()
            finishAgent(status = "分析已停止")
        }
    }

    fun clearAgentChat() {
        if (state.value.agent.running) return
        agentOrchestrator.clear()
        updateAgent { it.copy(messages = emptyList(), pendingConfirmation = null, statusText = null) }
    }

    private fun launchAgent(task: suspend ((String) -> Unit) -> AgentTurnResult) {
        agentJob = viewModelScope.launch {
            try {
                when (val result = task { status -> updateAgent { it.copy(statusText = status) } }) {
                    is AgentTurnResult.AwaitingConfirmation -> updateAgent {
                        it.copy(pendingConfirmation = result.confirmation, statusText = "等待操作确认")
                    }
                    is AgentTurnResult.Completed -> finishAgent(message = result.message)
                }
            } catch (error: CancellationException) {
                agentOrchestrator.cancelTurn()
                finishAgent(status = "分析已停止")
                throw error
            } catch (error: Exception) {
                agentOrchestrator.cancelTurn()
                val safe = (error.message ?: "分析失败，请重试。").redacted(state.value.agent.config.apiKey)
                finishAgent(message = ChatMessage(UUID.randomUUID().toString(), ChatRole.ASSISTANT, "",
                    error = safe, timestampMs = System.currentTimeMillis()))
            }
        }
    }

    private fun finishAgent(message: ChatMessage? = null, status: String? = null) {
        updateAgent {
            it.copy(messages = if (message == null) it.messages else it.messages + message,
                pendingConfirmation = null, running = false, statusText = status)
        }
        mark(Work.AGENT, false)
    }

    private suspend fun <T> agentWork(kind: Work, task: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val snapshot = state.value
        check(Work.RESTORE !in snapshot.busy && kind !in snapshot.busy) { "工作区正在处理相关数据，请稍后重试。" }
        mark(kind, true)
        return try {
            task()
        } finally {
            mark(kind, false)
        }
    }

    private inner class AgentWorkspace : AgentWorkspacePort {
        override suspend fun sprayReport(): String = spray.report()
        override suspend fun getOverview(): OverviewSnapshot {
            val current = state.value
            return OverviewSnapshot(current.dataset, current.vision.source, current.vision.result, current.vision.sequence,
                current.optimizer.result != null, current.benchmark.result != null, current.calibration.result != null,
                datasets = current.datasets, customCases = current.customCases,
                fit = with(current.vision) { FitSettings(method, polarity, baselineY, baselineTilt) },
                optimizer = current.optimizer, benchmark = current.benchmark, adjuvant = current.adjuvant,
                cameraPitchDeg = visionInput?.cameraPitchDeg, busy = (current.busy - Work.AGENT).map { it.name }.toSet())
        }

        override suspend fun getDataset(): FormulationDataset? = state.value.dataset

        override suspend fun runOptimization(
            includeEcoCost: Boolean, acquisition: String, batchSize: Int, autoExcludeHighRisk: Boolean,
            allowSilicone: Boolean, manualExcluded: Set<String>, includePrimary: Boolean,
        ): Pair<FormulationDataset, OptimizationResult> = agentWork(Work.OPTIMIZER) {
            val dataset = requireAgentDataset()
            val snapshot = state.value.optimizer
            val targets = listOfNotNull(ANGLE, dataset.case.primaryRetentionCol.takeIf { includePrimary }, ECO_COST.takeIf { includeEcoCost })
            val config = snapshot.copy(targets = targets, acquisition = acquisition, batchSize = batchSize,
                autoExcludeHighRisk = autoExcludeHighRisk, allowSilicone = allowSilicone, manualExcluded = manualExcluded)
            val (model, result) = fitOptimization(dataset, config)
            check(state.value.dataset === dataset) { "激活案例或数据已变化，请重新寻优。" }
            clearOptimizerModel()
            fittedOptimizer = model
            mutableState.update {
                val current = it.optimizer
                it.copy(optimizer = config.copy(surfaceX = current.surfaceX, surfaceY = current.surfaceY,
                    surfaceTarget = current.surfaceTarget.takeIf(targets::contains) ?: ANGLE,
                    surface = null, result = result))
            }
            scheduleSurface()
            dataset to result
        }

        override suspend fun runBacktest(nSeeds: Int, nBudget: Int): Pair<FormulationDataset, BenchmarkResult> =
            agentWork(Work.BENCHMARK) {
                val dataset = requireAgentDataset()
                val result = calculateBacktest(dataset, nSeeds, nBudget)
                check(state.value.dataset === dataset) { "激活案例或数据已变化，请重新回测。" }
                mutableState.update { it.copy(benchmark = it.benchmark.copy(seeds = nSeeds, budget = nBudget, result = result)) }
                dataset to result
            }

        override suspend fun computeFieldLedger(
            baselineRunId: Long?, optimizedRunId: Long?, areaMu: Double?, spraysPerYear: Int?, baselineAiGPerMu: Double?,
            baselineRetentionPct: Double?, optimizedRetentionPct: Double?, aiPriceCnyPerKg: Double?,
            baselineAdjuvantCostPerMu: Double?, optimizedAdjuvantCostPerMu: Double?,
        ): FieldLedgerResult {
            val dataset = state.value.dataset
            val benchmark = state.value.benchmark
            fun row(id: Long?) = id?.let {
                requireNotNull(dataset?.rows?.find { row -> row.runId == id }) { "当前案例无试验 #$id。" }
            }
            val baseline = row(baselineRunId)
            val optimized = row(optimizedRunId)
            val inputs = ledgerInputsFromRows(benchmark.inputs, baseline, optimized).toMutableMap()
            val overrides = mapOf(
                LedgerField.AREA to areaMu, LedgerField.SPRAYS to spraysPerYear, LedgerField.BASE_AI to baselineAiGPerMu,
                LedgerField.BASE_RETENTION to baselineRetentionPct, LedgerField.OPT_RETENTION to optimizedRetentionPct,
                LedgerField.PRICE to aiPriceCnyPerKg, LedgerField.BASE_COST to baselineAdjuvantCostPerMu,
                LedgerField.OPT_COST to optimizedAdjuvantCostPerMu,
            )
            overrides.forEach { (field, value) -> if (value != null) inputs[field] = value.toString() }
            val result = calculateLedger(inputs)
            ledgerJob?.cancel()
            mutableState.update {
                it.copy(benchmark = it.benchmark.copy(inputs = inputs, ledger = result, ledgerError = null,
                    baselineRun = baselineRunId ?: benchmark.baselineRun, optimizedRun = optimizedRunId ?: benchmark.optimizedRun))
            }
            mark(Work.LEDGER, false)
            return result
        }

        override suspend fun getCalibration(runGeometric: Boolean, fitMethod: FitMethod?): CalibrationSnapshot {
            val calibration = state.value.calibration
            val targetMethod = fitMethod ?: calibration.method
            if (runGeometric) agentWork(Work.CALIBRATION) { calculateCalibration(targetMethod) }
            val latest = state.value.calibration
            return CalibrationSnapshot(
                targetMethod,
                latest.result.takeIf { latest.method == targetMethod },
                latest.pairs,
                latest.statistics,
            )
        }

        override suspend fun saveTrials(expected: FormulationDataset, updated: FormulationDataset, reset: Boolean) =
            agentWork(Work.DATA) {
                val key = expected.caseKey
                check(updated.caseKey == key && state.value.datasets[key] === expected) { "配方表已变化，请重新确认。" }
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    val saved = withContext(Dispatchers.IO) {
                        if (reset) repository.resetDataset(key) else updated.also(repository::saveDataset)
                    }
                    if (state.value.activeCaseKey != key) {
                        mutableState.update { state ->
                            state.copy(datasets = state.datasets + (key to saved),
                                customCases = if (reset) state.customCases - key else state.customCases + key)
                        }
                    } else if (reset) {
                        updateDataset(saved, custom = false, resetConfiguration = true)
                    } else {
                        updateDataset(saved, custom = true, resetConfiguration = false)
                        mutableState.update { state ->
                            state.copy(benchmark = state.benchmark.afterTrialChanges(expected, saved))
                        }
                        scheduleLedger()
                    }
                }
            }

        override suspend fun replacePairs(expected: List<PhysicalPair>, updated: List<PhysicalPair>): PairStatistics =
            agentWork(Work.PAIRS) {
                persistPairs { previous ->
                    check(previous == expected) { "标定记录已变化，请重新确认。" }
                    updated
                }
            }

        override suspend fun refit(expected: OverviewSnapshot, fit: FitSettings, demo: String?): OverviewSnapshot {
            agentWork(Work.VISION) {
                val current = state.value.vision
                check(current.result === expected.measurement) { "拍测已变化，请重新确认。" }
                val input = if (demo != null) demoInput(demo) else checkNotNull(visionInput) { "没有可分析的图像。" }
                analyzeVision(input, VisionState(polarity = fit.polarity, method = fit.method, baselineY = fit.baselineY,
                    baselineTilt = fit.baselineTilt, original = current.original.takeIf { demo == null }))
            }
            return getOverview()
        }

        override suspend fun changeAdjuvants(options: AdjuvantState): AdjuvantState {
            updateAdjuvant { options }
            adjuvantJob?.join()
            val latest = state.value.adjuvant
            check(latest.copy(recommendations = options.recommendations) == options) { "助剂筛选已变化，请重新读取。" }
            return latest
        }

        override suspend fun changeSurface(x: String, y: String, target: String): OptimizerState {
            check(fittedOptimizer != null && Work.OPTIMIZER !in state.value.busy) { "请先完成寻优。" }
            updateSurface(x, y, target)
            surfaceJob?.join()
            val latest = state.value.optimizer
            check(latest.surfaceX == x && latest.surfaceY == y && latest.surfaceTarget == target && latest.surface != null) {
                "响应面计算失败或设置已变化，请重试。"
            }
            return latest
        }

        override suspend fun importFile(kind: AgentInput, expected: OverviewSnapshot): OverviewSnapshot? {
            val data = checkNotNull(expected.dataset)
            val uri = pickAgentFile(LeafDropEvent.OpenAgentFile(kind)) ?: return null
            check(state.value.dataset === data) { "激活案例已变化，请重新导入。" }
            if (kind == AgentInput.CSV) {
                agentWork(Work.DATA) {
                    val imported = withContext(Dispatchers.IO) { repository.readDataset(uri, data.caseKey) }
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { repository.saveDataset(imported) }
                        updateDataset(imported, custom = true, resetConfiguration = true)
                    }
                }
            } else {
                agentWork(Work.VISION) {
                    val now = getOverview()
                    check(now.measurement === expected.measurement && now.fit == expected.fit) { "拍测设置已变化，请重新导入。" }
                    val input = mediaInput(uri, kind == AgentInput.VIDEO)
                    val fit = expected.fit
                    analyzeVision(input, VisionState(polarity = fit.polarity, method = fit.method,
                        baselineY = fit.baselineY, baselineTilt = fit.baselineTilt))
                }
            }
            return getOverview()
        }

        override suspend fun saveExport(kind: AgentExport): Boolean = agentWork(Work.EXPORT) {
            val snapshot = state.value
            val type = ExportKind.valueOf(kind.name)
            val bytes = withContext(Dispatchers.Default) { exportBytes(type, snapshot) }
            val uri = pickAgentFile(LeafDropEvent.CreateDocument(type)) ?: return@agentWork false
            withContext(Dispatchers.IO) { repository.writeDocument(uri, bytes) }
            true
        }

        override suspend fun executeSwitchCase(caseKey: String): FormulationDataset = agentWork(Work.DATA) {
            require(caseKey in BUILTIN_CASES && caseKey != state.value.activeCaseKey) { "目标案例无效或已激活。" }
            val dataset = checkNotNull(state.value.datasets[caseKey]) { "目标案例仍在加载。" }
            activeCaseWriteMutex.withLock {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { repository.saveActiveCaseKey(caseKey) }
                    activateDataset(dataset)
                }
            }
            dataset
        }

        override suspend fun executeAppendMeasurement(
            params: Map<String, Any>, measuredRetention: Double?,
        ): Pair<FormulationDataset, FormulationSample> = agentWork(Work.DATA) {
            val dataset = requireAgentDataset()
            val vision = state.value.vision
            check(Work.VISION !in state.value.busy) { "拍测仍在处理，请重新发起确认。" }
            val measured = checkNotNull(vision.result) { "当前没有拍测结果。" }
            appendMeasurementToDataset(dataset, vision, measured, params, measuredRetention)
        }

        override suspend fun executeAddPhysicalPair(
            surface: String, referenceAngleDeg: Double, leafdropAngleDeg: Double, notes: String,
        ): Pair<PhysicalPair, PairStatistics> = agentWork(Work.PAIRS) {
            val pair = PhysicalPair(surface, referenceAngleDeg, leafdropAngleDeg, notes)
            pair to persistPairs { it + pair }
        }

        private fun requireAgentDataset() = checkNotNull(state.value.dataset) { "配方数据仍在加载。" }
    }

    fun export(kind: ExportKind, destination: ExportDestination) {
        val snapshot = state.value
        work(Work.EXPORT, "导出文件") {
            val bytes = withContext(Dispatchers.Default) { exportBytes(kind, snapshot) }
            when (destination) {
                ExportDestination.SHARE -> {
                    val intent = withContext(Dispatchers.IO) { repository.createShareIntent(kind.fileName, kind.mimeType, bytes) }
                    eventChannel.send(LeafDropEvent.Share(intent))
                }
                ExportDestination.DOCUMENT -> requestDocument(kind, bytes)
                ExportDestination.GALLERY -> {
                    val fileName = "LeafDrop_${System.currentTimeMillis()}.png"
                    withContext(Dispatchers.IO) { repository.saveAnnotatedImageToGallery(fileName, bytes) }
                    message("标注图已保存到 Pictures/LeafDropAI")
                }
            }
        }
    }

    private suspend fun pickAgentFile(event: LeafDropEvent): Uri? {
        check(pendingDocument == null && agentPicker == null) { "请先完成上一次文件选择。" }
        val picker = CompletableDeferred<Uri?>()
        agentPicker = picker
        try {
            updateAgent { it.copy(statusText = "等待选择文件") }
            eventChannel.send(event)
            return picker.await()
        } finally {
            agentPicker = null
            updateAgent { it.copy(statusText = "正在处理文件") }
        }
    }

    fun completeAgentFile(uri: Uri?) {
        agentPicker?.complete(uri)
    }

    private fun requestDocument(kind: ExportKind, bytes: ByteArray) {
        check(pendingDocument == null && agentPicker == null) { "请先完成上一次另存为。" }
        pendingDocument = bytes
        if (!eventChannel.trySend(LeafDropEvent.CreateDocument(kind)).isSuccess) {
            pendingDocument = null
            error("无法打开另存为窗口。")
        }
    }

    fun completeDocument(uri: Uri?) {
        if (agentPicker != null) return completeAgentFile(uri)
        val bytes = pendingDocument
        pendingDocument = null
        if (uri == null || bytes == null) return
        work(Work.EXPORT, "保存文件") {
            withContext(Dispatchers.IO) { repository.writeDocument(uri, bytes) }
            message("文件已保存")
        }
    }

    private fun exportBytes(kind: ExportKind, snapshot: LeafDropState): ByteArray {
        fun sourceDataset() = checkNotNull(snapshot.dataset) { "配方数据仍在加载。" }
        fun recommendations() = snapshot.optimizer.result?.recommendations.orEmpty()
        val vision = snapshot.vision
        val calibration = snapshot.calibration
        val benchmark = snapshot.benchmark
        if (kind == ExportKind.ANNOTATED) return bitmapToPngBytes(checkNotNull(vision.annotated))
        val text = when (kind) {
            ExportKind.DATASET -> exportDatasetCsvIncludingFieldRetention(sourceDataset())
            ExportKind.TEMPLATE -> generateCsvTemplate(sourceDataset().caseKey).lineSequence().first() + "\r\n"
            ExportKind.ANNOTATED -> error("PNG 以二进制导出")
            ExportKind.WETTING -> exportWettingReportHtml(
                checkNotNull(vision.result), originalPngBytes = bitmapToPngBytes(checkNotNull(vision.original)),
                annotatedPngBytes = bitmapToPngBytes(checkNotNull(vision.annotated)),
                sequenceFrames = vision.sequence?.frames, notes = vision.source,
            )
            ExportKind.RECOMMENDATIONS -> exportRecommendationsCsv(recommendations())
            ExportKind.COMPREHENSIVE_HTML -> sourceDataset().let {
                exportComprehensiveReportHtml(it.case.title, it.case.dataDisclaimer, it.rows.size, recommendations(), benchmark.result, benchmark.ledger)
            }
            ExportKind.COMPREHENSIVE_CSV -> sourceDataset().let {
                exportComprehensiveSummaryCsv(it.case.title, it.case.dataDisclaimer, it.rows.size, benchmark.result, benchmark.ledger)
            }
            ExportKind.CALIBRATION_HTML -> exportCalibrationReportHtml(calibration.result, calibration.statistics, calibration.pairs)
            ExportKind.CALIBRATION_CSV -> exportDualCalibrationCsv(calibration.result, calibration.pairs)
            ExportKind.AGENT_REPORT_MD -> exportAgentMarkdown(snapshot.agent.messages, snapshot.agent.config, snapshot.dataset)
        }
        return text.toByteArray(Charsets.UTF_8)
    }
}
