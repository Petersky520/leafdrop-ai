package com.leafdrop.ai.ui.charts

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leafdrop.ai.core.Adjuvant
import com.leafdrop.ai.core.AdjuvantRecommendation
import com.leafdrop.ai.core.BenchmarkResult
import com.leafdrop.ai.core.CalibrationResult
import com.leafdrop.ai.core.ECO_TIERS
import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.core.OptimizationResult
import com.leafdrop.ai.core.PairStatistics
import com.leafdrop.ai.core.PhysicalPair
import com.leafdrop.ai.core.PredictionSurface
import com.leafdrop.ai.core.SequenceResult
import com.leafdrop.ai.ui.theme.LeafAmber as Amber
import com.leafdrop.ai.ui.theme.LeafDanger as Red
import com.leafdrop.ai.ui.theme.LeafInk as Ink
import com.leafdrop.ai.ui.theme.LeafMuted as Muted
import com.leafdrop.ai.ui.theme.LeafPrimary as Emerald
import com.leafdrop.ai.ui.theme.LeafSurface as PlotBackground
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt

private val Grid = Color(0xFFDEEAE6)
private val Blue = Color(0xFF2563A6)
private val Orange = Color(0xFFC25409)
private val Purple = Color(0xFF783A99)
private val Observed = Color(0xFF788F8B)

private data class XY(val x: Double, val y: Double)

private data class Axis(val low: Double, val high: Double) {
    fun fraction(value: Double): Float {
        val span = high - low
        val fraction = if (span.isFinite()) (value - low) / span
        else (value / 2 - low / 2) / (high / 2 - low / 2)
        return fraction.toFloat()
    }

    fun ticks(integers: Boolean): List<Double> = List(5) { index ->
        val fraction = index / 4.0
        low * (1 - fraction) + high * fraction
    }.let { values ->
        if (integers) values.map { Math.rint(it) }.filter { it in low..high }.distinct()
        else values.distinct()
    }

    companion object {
        fun fit(values: List<Double>, padding: Double = 0.07): Axis {
            val finite = values.filter(Double::isFinite)
            val minimum = finite.minOrNull() ?: 0.0
            val maximum = finite.maxOrNull() ?: 1.0
            val span = maximum - minimum
            val margin = when {
                minimum == maximum -> maxOf(abs(minimum) * 0.08, 0.5)
                span.isFinite() -> span * padding
                else -> 0.0
            }
            return Axis(
                (minimum - margin).coerceAtLeast(-Double.MAX_VALUE),
                (maximum + margin).coerceAtMost(Double.MAX_VALUE),
            )
        }
    }
}

private data class Plot(val rect: Rect, val xAxis: Axis, val yAxis: Axis) {
    fun x(value: Double) = rect.left + rect.width * xAxis.fraction(value)
    fun y(value: Double) = rect.bottom - rect.height * yAxis.fraction(value)
    fun point(value: XY) = Offset(x(value.x), y(value.y))
}

private enum class Icon { POINT, LINE, DIAMOND, DASHED, CROSS, BAND, UNCERTAINTY }

private data class Legend(val label: String, val color: Color, val icon: Icon)

@Composable
fun DynamicWettingChart(result: SequenceResult?, modifier: Modifier = Modifier) {
    if (result == null) {
        EmptyChart("动态润湿曲线将在分析图像序列后显示。", modifier)
        return
    }
    val samples = remember(result) { result.frames.sortedBy { it.tS }.map { XY(it.tS, it.thetaAvg) } }
    val start = samples.first().x
    val k = result.kDecaySInv
    val thetaInf = result.thetaInfDeg
    val fit = remember(result) {
        if (k == null || thetaInf == null) emptyList()
        else List(65) { index ->
            val elapsed = (samples.last().x - start) * (index / 64.0)
            XY(start + elapsed, thetaInf + (result.theta0Deg - thetaInf) * exp(-k * elapsed))
        }
    }
    val delta = result.deltaTheta30s?.let {
        "Δθ₃₀s ${formatted(it, 2)}° · ${result.deltaTheta30sSource.orEmpty()}"
    }
    val legend = buildList {
        add(Legend("实测", Emerald, Icon.POINT))
        if (fit.isNotEmpty()) add(Legend("指数衰减拟合", Blue, Icon.LINE))
    }
    ScientificPlot(
        "时间 t (s)", "接触角 θ (°)", Axis.fit(samples.map { it.x }),
        Axis.fit((samples + fit).map { it.y }), "动态润湿曲线，${samples.size} 帧。${delta.orEmpty()}",
        modifier, legend = legend, note = delta,
    ) { plot ->
        polyline(fit.map(plot::point), Blue)
        samples.forEach { dot(plot.point(it), Emerald) }
    }
}

@Composable
fun ParetoFrontChart(
    dataset: FormulationDataset,
    result: OptimizationResult?,
    xObjective: String = "contact_angle_deg",
    yObjective: String = dataset.case.primaryRetentionCol,
    modifier: Modifier = Modifier,
) {
    val historical = remember(dataset, xObjective, yObjective) {
        dataset.rows.mapIndexedNotNull { index, sample ->
            sample.objectives.point(xObjective, yObjective)?.let { index to it }
        }
    }
    val front = remember(historical, result) {
        historical.filter { (index, _) -> result?.paretoMask?.getOrNull(index) == true }
            .map { it.second }.sortedWith(compareBy(XY::x, XY::y))
    }
    val recommendations = remember(result, xObjective, yObjective) {
        result?.recommendations.orEmpty().mapNotNull { recommendation ->
            val center = recommendation.predMean.point(xObjective, yObjective) ?: return@mapNotNull null
            val spread = recommendation.predStd.point(xObjective, yObjective) ?: return@mapNotNull null
            center to spread
        }
    }
    if (historical.isEmpty() && recommendations.isEmpty()) {
        EmptyChart("当前目标没有可展示的历史试验或建议。", modifier)
        return
    }
    val xAxis = Axis.fit(historical.map { it.second.x } + recommendations.flatMap { (xy, sd) ->
        listOf(xy.x - sd.x, xy.x + sd.x)
    })
    val yAxis = Axis.fit(historical.map { it.second.y } + recommendations.flatMap { (xy, sd) ->
        listOf(xy.y - sd.y, xy.y + sd.y)
    })
    ScientificPlot(
        dataset.label(xObjective), dataset.label(yObjective), xAxis, yAxis,
        "Pareto 前沿，${historical.size} 个历史点，${front.size} 个前沿点，${recommendations.size} 项建议。",
        modifier, legend = buildList {
            add(Legend("历史试验", Observed, Icon.POINT))
            if (front.isNotEmpty()) add(Legend("历史 Pareto 前沿", Emerald, Icon.DIAMOND))
            if (recommendations.isNotEmpty()) add(Legend("AI 建议 ±1σ", Amber, Icon.UNCERTAINTY))
        },
    ) { plot ->
        historical.forEach { (_, xy) -> dot(plot.point(xy), Observed, 3.dp) }
        polyline(front.map(plot::point), Emerald)
        front.forEach { diamond(plot.point(it), Emerald, 4.5.dp.toPx()) }
        recommendations.forEach { (center, spread) ->
            val xy = plot.point(center)
            val left = plot.x(center.x - spread.x)
            val right = plot.x(center.x + spread.x)
            val upper = plot.y(center.y + spread.y)
            val lower = plot.y(center.y - spread.y)
            val cap = 3.5.dp.toPx()
            val stroke = 1.5.dp.toPx()
            drawLine(Amber, Offset(left, xy.y), Offset(right, xy.y), stroke)
            drawLine(Amber, Offset(xy.x, upper), Offset(xy.x, lower), stroke)
            listOf(left, right).forEach { x ->
                drawLine(Amber, Offset(x, xy.y - cap), Offset(x, xy.y + cap), stroke)
            }
            listOf(upper, lower).forEach { y ->
                drawLine(Amber, Offset(xy.x - cap, y), Offset(xy.x + cap, y), stroke)
            }
            dot(xy, Amber, 4.5.dp)
        }
    }
}

@Composable
fun ResponseSurfaceHeatmap(
    surface: PredictionSurface?,
    dataset: FormulationDataset,
    xFactor: String,
    yFactor: String,
    target: String,
    modifier: Modifier = Modifier,
) {
    if (surface == null) {
        EmptyChart("运行寻优后可查看预测响应面。", modifier)
        return
    }
    val zValues = remember(surface) { surface.z.flatten() }
    val minimum = zValues.min()
    val maximum = zValues.max()
    val zAxis = Axis(minimum, maximum)
    val historical = remember(dataset, xFactor, yFactor) {
        dataset.rows.mapNotNull { sample ->
            val x = (sample.params[xFactor] as? Number)?.toDouble() ?: return@mapNotNull null
            val y = (sample.params[yFactor] as? Number)?.toDouble() ?: return@mapNotNull null
            XY(x, y)
        }
    }
    val xOrder = remember(surface) { surface.x.indices.sortedBy { surface.x[it] } }
    val yOrder = remember(surface) { surface.y.indices.sortedBy { surface.y[it] } }
    val xAxis = remember(surface) { gridAxis(surface.x) }
    val yAxis = remember(surface) { gridAxis(surface.y) }
    val xEdges = remember(surface) { gridEdges(xOrder.map { surface.x[it] }, xAxis) }
    val yEdges = remember(surface) { gridEdges(yOrder.map { surface.y[it] }, yAxis) }
    Column(modifier.fillMaxWidth()) {
        ScientificPlot(
            dataset.label(xFactor), dataset.label(yFactor), xAxis, yAxis,
            "${dataset.label(target)}响应面，${surface.x.size}×${surface.y.size} 网格。",
            legend = listOf(Legend("历史实测", Ink, Icon.POINT)),
        ) { plot ->
            yOrder.forEachIndexed { rowIndex, originalRow ->
                val top = plot.y(yEdges[rowIndex + 1])
                val bottom = plot.y(yEdges[rowIndex])
                xOrder.forEachIndexed { column, originalColumn ->
                    val value = surface.z[originalRow][originalColumn]
                    val left = plot.x(xEdges[column])
                    val right = plot.x(xEdges[column + 1])
                    val fraction = if (minimum == maximum) 0.5f else zAxis.fraction(value)
                    drawRect(palette(fraction), Offset(left, top), Size(right - left + 0.5f, bottom - top + 0.5f))
                }
            }
            historical.forEach { point ->
                val offset = plot.point(point)
                drawCircle(Color.White, 3.6.dp.toPx(), offset)
                drawCircle(Ink, 2.2.dp.toPx(), offset)
            }
        }
        ColorScale(dataset.label(target), minimum, maximum)
    }
}

@Composable
fun FeatureImportanceChart(
    importance: Map<String, Double>,
    labels: Map<String, String> = emptyMap(),
    modifier: Modifier = Modifier,
) {
    val scores = remember(importance) {
        val valid = importance.filterValues { it.isFinite() && it >= 0 }
        val maximum = valid.values.maxOrNull() ?: 0.0
        val total = if (maximum > 0) valid.values.sumOf { it / maximum } else 1.0
        valid.entries.sortedByDescending { it.value }.map { (name, score) ->
            name to if (maximum > 0) (score / maximum) / total else 0.0
        }
    }
    if (scores.isEmpty()) {
        EmptyChart("运行寻优后可查看特征重要性。", modifier)
        return
    }
    Canvas(modifier.fillMaxWidth().height((scores.size * 30 + 12).dp).semantics {
        contentDescription = scores.joinToString("，", "特征重要性：") { (name, value) ->
            "${labels[name] ?: name} ${formatted(100 * value, 1)}%"
        }
    }) {
        val labelWidth = size.width * 0.37f
        val numberWidth = 58.dp.toPx()
        val barWidth = (size.width - labelWidth - numberWidth - 8.dp.toPx()).coerceAtLeast(1f)
        val paint = chartPaint()
        val barHeight = 12.dp.toPx()
        val radius = CornerRadius(barHeight / 2)
        scores.forEachIndexed { index, (name, score) ->
            val centerY = (21 + index * 30).dp.toPx()
            val bar = Offset(labelWidth, centerY - barHeight / 2)
            label(labels[name] ?: name, 2.dp.toPx(), centerY + paint.textSize * 0.34f, paint,
                color = Ink, maxWidth = labelWidth - 10.dp.toPx())
            drawRoundRect(Grid, bar, Size(barWidth, barHeight), radius)
            if (score > 0) drawRoundRect(Emerald, bar, Size(barWidth * score.toFloat(), barHeight), radius)
            label("${formatted(100 * score, 1)}%", size.width - 3.dp.toPx(), centerY + paint.textSize * 0.34f,
                paint, Paint.Align.RIGHT, Ink)
        }
    }
}

@Composable
fun AdjuvantScatterChart(
    adjuvants: List<Adjuvant>,
    replacement: Adjuvant? = null,
    recommendations: List<AdjuvantRecommendation> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val targets = recommendations.asSequence()
        .map { it.adjuvant }
        .filter { it.ecoToxicityTier == ECO_TIERS.first() && it.key != replacement?.key }
        .distinctBy { it.key }.take(3).toList()
    val materials = (adjuvants + listOfNotNull(replacement) + targets).distinctBy { it.key }
    if (materials.isEmpty()) {
        EmptyChart("当前条件下没有可展示的材料。", modifier)
        return
    }
    val xAxis = Axis.fit(materials.map { it.hlb })
    val yAxis = Axis.fit(materials.map { it.surfaceTensionMnM })
    ScientificPlot(
        "亲水亲油平衡值 HLB", "表面张力 (mN/m)", xAxis, yAxis,
        "助剂生态风险散点图，${materials.size} 种材料。${replacement?.let { "待替换 ${it.nameZh}" }.orEmpty()}",
        modifier, legend = buildList {
            ECO_TIERS.forEach { add(Legend(it, riskColor(it), Icon.POINT)) }
            if (replacement != null) add(Legend("待替换对照", Orange, Icon.CROSS))
            if (replacement != null && targets.isNotEmpty()) add(Legend("绿色替代方向", Emerald, Icon.DASHED))
        },
        height = 278.dp,
    ) { plot ->
        if (replacement != null) {
            targets.forEach { target -> arrow(plot.point(replacement.xy()), plot.point(target.xy()), Emerald) }
        }
        materials.filter { it.key != replacement?.key }.forEach { material ->
            dot(plot.point(material.xy()), riskColor(material.ecoToxicityTier), 3.6.dp)
        }
        replacement?.let { cross(plot.point(it.xy()), Orange, 7.dp.toPx()) }
    }
}

@Composable
fun BenchmarkConvergenceChart(result: BenchmarkResult?, modifier: Modifier = Modifier) {
    if (result == null || result.curves.values.all { it.isEmpty() }) {
        EmptyChart("运行四策略回测后可查看收敛曲线。", modifier)
        return
    }
    val stepAxis = Axis.fit(result.curves.values.flatten().map { it.step.toDouble() }, padding = 0.0)
    val names = result.curves.keys.toList()
    val colors = listOf(Emerald, Blue, Amber, Purple)
    val legend = names.mapIndexed { index, name -> Legend(name, colors[index % colors.size], Icon.LINE) }
    Column(modifier.fillMaxWidth()) {
        for (showHv in listOf(true, false)) {
            val plotValues = remember(result, showHv) {
                result.curves.values.map { curve ->
                    curve.sortedBy { it.step }.map { point ->
                        val mean = if (showHv) point.hvMean else point.minAngleMean
                        val sigma = if (showHv) point.hvStd else point.minAngleStd
                        Triple(point.step.toDouble(), mean, sigma)
                    }
                }
            }
            val target = result.targetHypervolume.takeIf { showHv }
            val yAxis = Axis.fit(plotValues.flatten().flatMap { (_, mean, sigma) ->
                listOf(mean - sigma, mean + sigma)
            } + listOfNotNull(target))
            val metric = if (showHv) "支配超体积 HV" else "最低接触角 (°)"
            ScientificPlot(
                "已用试验次数", metric, stepAxis, yAxis, "$metric，四策略均值与 ±1σ 区间。",
                legend = if (showHv) legend + Legend("达标线", Muted, Icon.DASHED) else legend,
                note = "阴影表示均值 ±1σ",
                wholeXTicks = true, height = 285.dp,
            ) { plot ->
                plotValues.forEachIndexed { index, values ->
                    val color = colors[index % colors.size]
                    if (values.size > 1) {
                        val boundary = values.map { (x, mean, sigma) -> plot.point(XY(x, mean + sigma)) } +
                            values.asReversed().map { (x, mean, sigma) -> plot.point(XY(x, mean - sigma)) }
                        drawPath(path(boundary, close = true), color.copy(alpha = 0.15f))
                    }
                }
                target?.let { horizontal(plot, it, Muted, dashed = true) }
                plotValues.forEachIndexed { index, values ->
                    val color = colors[index % colors.size]
                    val means = values.map { (x, mean, _) -> plot.point(XY(x, mean)) }
                    polyline(means, color)
                    if (means.size == 1) dot(means.single(), color)
                }
            }
        }
    }
}

@Composable
fun CalibrationCharts(
    calibration: CalibrationResult?,
    physicalPairs: List<PhysicalPair>,
    statistics: PairStatistics,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        GeometricCalibrationChart(calibration)
        PhysicalRegressionChart(physicalPairs, statistics)
        BlandAltmanChart(physicalPairs, statistics)
    }
}

@Composable
fun GeometricCalibrationChart(result: CalibrationResult?, modifier: Modifier = Modifier) {
    if (result == null) {
        EmptyChart("运行几何靶标标定后可查看误差曲线。", modifier)
        return
    }
    val colors = mapOf(0.0 to Emerald, 3.0 to Blue, -3.0 to Amber)
    val series = remember(result) {
        result.records.groupBy { if (it.tiltDeg == 0.0) 0.0 else it.tiltDeg }
            .mapValues { (_, records) -> records.sortedBy { it.trueAngleDeg }.map { XY(it.trueAngleDeg, it.errorDeg) } }
    }
    ScientificPlot(
        "靶标接触角 (°)", "测量误差 (°)", Axis.fit(result.records.map { it.trueAngleDeg }),
        Axis.fit(result.records.map { it.errorDeg } + listOf(-2.0, 2.0)),
        "几何靶标测量误差，允许误差范围 ±2°。", modifier,
        legend = series.keys.map { tilt ->
            val prefix = if (tilt > 0) "+" else ""
            Legend("倾角 $prefix${formatted(tilt, 1)}°", colors[tilt] ?: Purple, Icon.LINE)
        } + Legend("±2° 允许误差带", Color(0xFFCCEBDD), Icon.BAND),
    ) { plot ->
        drawRect(Color(0xFFDCF2E8), Offset(plot.rect.left, plot.y(2.0)),
            Size(plot.rect.width, plot.y(-2.0) - plot.y(2.0)))
        horizontal(plot, 0.0, Muted, dashed = true)
        series.forEach { (tilt, points) ->
            val color = colors[tilt] ?: Purple
            val pixels = points.map(plot::point)
            polyline(pixels, color)
            pixels.forEach { dot(it, color, 3.dp) }
        }
    }
}

@Composable
fun PhysicalRegressionChart(pairs: List<PhysicalPair>, statistics: PairStatistics, modifier: Modifier = Modifier) {
    if (pairs.isEmpty()) {
        EmptyChart("添加实体对照后可查看回归图。", modifier)
        return
    }
    val axis = Axis.fit(pairs.flatMap { listOf(it.referenceAngleDeg, it.leafdropAngleDeg) })
    val slope = statistics.regressionSlope
    val intercept = statistics.regressionIntercept
    val note = statistics.r2?.let { "R² = ${formatted(it, 3)}" } ?: "R² 暂不可计算"
    ScientificPlot(
        "商用仪器 (°)", "LeafDrop AI (°)", axis, axis,
        "实体表面对照线性回归，${pairs.size} 组。$note", modifier,
        legend = buildList {
            add(Legend("实测配对", Emerald, Icon.POINT))
            add(Legend("y = x", Muted, Icon.DASHED))
            if (slope != null && intercept != null) add(Legend("线性回归", Blue, Icon.LINE))
        }, note = note,
    ) { plot ->
        drawLine(Muted, plot.point(XY(axis.low, axis.low)), plot.point(XY(axis.high, axis.high)),
            1.4.dp.toPx(), pathEffect = dashes())
        if (slope != null && intercept != null) {
            val startY = slope * axis.low + intercept
            val endY = slope * axis.high + intercept
            if (startY.isFinite() && endY.isFinite()) {
                polyline(listOf(plot.point(XY(axis.low, startY)), plot.point(XY(axis.high, endY))), Blue)
            }
        }
        pairs.forEach { dot(plot.point(XY(it.referenceAngleDeg, it.leafdropAngleDeg)), Emerald) }
    }
}

@Composable
fun BlandAltmanChart(pairs: List<PhysicalPair>, statistics: PairStatistics, modifier: Modifier = Modifier) {
    if (pairs.isEmpty()) {
        EmptyChart("添加实体对照后可查看 Bland–Altman 一致性图。", modifier)
        return
    }
    val points = pairs.map { pair ->
        XY((pair.leafdropAngleDeg + pair.referenceAngleDeg) / 2, pair.leafdropAngleDeg - pair.referenceAngleDeg)
    }
    val limits = listOfNotNull(statistics.loaLowerDeg, statistics.loaUpperDeg)
    val bias = statistics.biasDeg
    val note = bias?.let { "Bias ${formatted(it, 2)}°" }?.let {
        if (limits.size == 2) "$it · 一致性界限 ${formatted(limits.first(), 2)}° 至 ${formatted(limits.last(), 2)}°"
        else it
    }
    ScientificPlot(
        "配对均值 (°)", "LeafDrop − 商用 (°)", Axis.fit(points.map { it.x }),
        Axis.fit(points.map { it.y } + listOfNotNull(bias) + limits + 0.0),
        "Bland–Altman 一致性图。${note.orEmpty()}", modifier,
        legend = buildList {
            add(Legend("实测配对", Emerald, Icon.POINT))
            if (bias != null) add(Legend("Bias 均值", Blue, Icon.LINE))
            if (limits.isNotEmpty()) add(Legend("Bias ±1.96σ", Amber, Icon.DASHED))
        }, note = note,
    ) { plot ->
        limits.forEach { horizontal(plot, it, Amber, dashed = true) }
        bias?.let { horizontal(plot, it, Blue) }
        points.forEach { dot(plot.point(it), Emerald) }
    }
}

@Composable
private fun ScientificPlot(
    xLabel: String,
    yLabel: String,
    xAxis: Axis,
    yAxis: Axis,
    description: String,
    modifier: Modifier = Modifier,
    legend: List<Legend> = emptyList(),
    note: String? = null,
    wholeXTicks: Boolean = false,
    height: Dp = 257.dp,
    data: DrawScope.(Plot) -> Unit,
) {
    Canvas(modifier.fillMaxWidth().height(height).semantics { contentDescription = description }) {
        val paint = chartPaint()
        val legendX = 16.dp.toPx()
        val legendWidth = (size.width - 2 * legendX).coerceAtLeast(1f)
        val markerSpace = 21.dp.toPx()
        val itemGap = 14.dp.toPx()
        val legendRows = mutableListOf<MutableList<Pair<Legend, Float>>>()
        var legendUsed = 0f
        legend.forEach { entry ->
            val width = (paint.measureText(entry.label) + markerSpace + itemGap).coerceAtMost(legendWidth)
            if (legendRows.isEmpty() || legendUsed + width > legendWidth) {
                legendRows.add(mutableListOf())
                legendUsed = 0f
            }
            legendRows.last().add(entry to legendUsed)
            legendUsed += width
        }
        val rowHeight = maxOf(paint.textSize * 1.35f, 16.dp.toPx())
        val chartBottom = size.height - 46.dp.toPx() - rowHeight * (legendRows.size + if (note == null) 0 else 1)
        val xTicks = xAxis.ticks(wholeXTicks)
        val xTickText = xTicks.map { if (wholeXTicks) formatted(it, 0) else axisText(it, xAxis) }
        val yTicks = yAxis.ticks(integers = false)
        val yTickText = yTicks.map { axisText(it, yAxis) }
        val left = (yTickText.maxOfOrNull(paint::measureText) ?: 0f) + 28.dp.toPx()
        val right = size.width - maxOf(20.dp.toPx(), (xTickText.maxOfOrNull(paint::measureText) ?: 0f) / 2 + 3.dp.toPx())
        val top = 14.dp.toPx()
        if (right - left < 24.dp.toPx() || chartBottom - top < 26.dp.toPx()) return@Canvas
        val rect = Rect(left, top, right, chartBottom)
        val plot = Plot(rect, xAxis, yAxis)
        drawRect(PlotBackground, rect.topLeft, rect.size)
        xTicks.zip(xTickText).forEach { (value, tickText) ->
            val x = plot.x(value)
            drawLine(Grid, Offset(x, top), Offset(x, rect.bottom), 1.dp.toPx())
            label(tickText, x, rect.bottom + 15.dp.toPx(), paint, Paint.Align.CENTER,
                maxWidth = rect.width / maxOf(2, xTicks.size - 1))
        }
        yTicks.zip(yTickText).forEach { (value, text) ->
            val y = plot.y(value)
            drawLine(Grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
            label(text, left - 6.dp.toPx(), y + paint.textSize * 0.34f, paint, Paint.Align.RIGHT)
        }
        clipRect(rect.left, rect.top, rect.right, rect.bottom) { data(plot) }
        drawLine(Muted, Offset(left, top), rect.bottomLeft, 1.dp.toPx())
        drawLine(Muted, rect.bottomLeft, rect.bottomRight, 1.dp.toPx())
        label(xLabel, rect.center.x, rect.bottom + 34.dp.toPx(), paint, Paint.Align.CENTER, Ink, rect.width)
        val native = drawContext.canvas.nativeCanvas
        native.save()
        val axisLabelX = 12.dp.toPx()
        native.rotate(-90f, axisLabelX, rect.center.y)
        label(yLabel, axisLabelX, rect.center.y, paint, Paint.Align.CENTER, Ink, rect.height)
        native.restore()
        var baseline = rect.bottom + 44.dp.toPx() + rowHeight * 0.63f
        legendRows.forEach { row ->
            row.forEach { (entry, offset) ->
                val x = legendX + offset
                legendIcon(entry, Offset(x + 6.dp.toPx(), baseline - paint.textSize * 0.33f))
                label(entry.label, x + markerSpace, baseline, paint,
                    maxWidth = (legendWidth - offset - markerSpace).coerceAtLeast(1f))
            }
            baseline += rowHeight
        }
        note?.let { label(it, legendX, baseline, paint, color = Ink, maxWidth = legendWidth) }
    }
}

@Composable
private fun EmptyChart(message: String, modifier: Modifier) {
    Text(message, modifier = modifier.fillMaxWidth(), color = Muted)
}

@Composable
private fun ColorScale(title: String, minimum: Double, maximum: Double) {
    val axis = Axis(minimum, maximum)
    Canvas(Modifier.fillMaxWidth().height(62.dp).semantics {
        contentDescription = "$title，最低 ${axisText(minimum, axis)}，最高 ${axisText(maximum, axis)}。"
    }) {
        val paint = chartPaint()
        val margin = 22.dp.toPx()
        val width = size.width - margin * 2
        if (width <= 0f) return@Canvas
        val center = size.width / 2
        label("预测 · $title", center, 12.dp.toPx(), paint, Paint.Align.CENTER, Ink, width)
        val gradientTop = 20.dp.toPx()
        val gradientHeight = 12.dp.toPx()
        if (minimum == maximum) {
            drawRect(palette(0.5f), Offset(margin, gradientTop), Size(width, gradientHeight))
            label(axisText(minimum, axis), center, 47.dp.toPx(), paint, Paint.Align.CENTER)
        } else {
            val step = width / 56
            repeat(56) { index ->
                drawRect(palette(index / 55f), Offset(margin + index * step, gradientTop),
                    Size(step + if (index == 55) 0f else 0.5f, gradientHeight))
            }
            label(axisText(minimum, axis), margin, 47.dp.toPx(), paint)
            label(axisText(minimum / 2 + maximum / 2, axis), center, 47.dp.toPx(), paint, Paint.Align.CENTER)
            label(axisText(maximum, axis), size.width - margin, 47.dp.toPx(), paint, Paint.Align.RIGHT)
        }
    }
}

private fun gridAxis(values: List<Double>): Axis = Axis.fit(values, padding = 0.5 / maxOf(1, values.size - 1))

private fun gridEdges(values: List<Double>, axis: Axis): List<Double> {
    if (values.first() == values.last()) {
        return List(values.size + 1) { index ->
            val fraction = index.toDouble() / values.size
            axis.low * (1 - fraction) + axis.high * fraction
        }
    }
    return listOf(axis.low) + values.zipWithNext { first, second -> first / 2 + second / 2 } + axis.high
}

private fun palette(value: Float): Color {
    val fraction = value.coerceIn(0f, 1f)
    return if (fraction <= 0.5f) lerp(Color(0xFF31336F), Color(0xFF1B8A85), fraction * 2)
    else lerp(Color(0xFF1B8A85), Color(0xFFF3DB59), (fraction - 0.5f) * 2)
}

private fun Map<String, Double>.point(x: String, y: String): XY? {
    val first = this[x] ?: return null
    val second = this[y] ?: return null
    return XY(first, second)
}

private fun FormulationDataset.label(field: String) = case.fieldLabels[field] ?: field

private fun Adjuvant.xy() = XY(hlb, surfaceTensionMnM)

private fun riskColor(tier: String) = when (tier) {
    ECO_TIERS[0] -> Emerald
    ECO_TIERS[1] -> Amber
    else -> Red
}

private fun axisText(value: Double, axis: Axis): String {
    val step = (axis.high - axis.low) / 4
    val magnitude = abs(value)
    if (magnitude >= 10000 || (magnitude > 0 && magnitude < 0.001 && step < 0.01)) {
        return DecimalFormat("0.##E0", DecimalFormatSymbols(Locale.US)).format(value)
    }
    val places = if (step.isFinite() && step > 0) (1 - floor(log10(step)).toInt()).coerceIn(0, 5) else 2
    return formatted(value, places)
}

private fun formatted(value: Double, places: Int): String {
    val pattern = if (places == 0) "0" else "0." + "#".repeat(places)
    return DecimalFormat(pattern, DecimalFormatSymbols(Locale.US)).format(value).let { if (it == "-0") "0" else it }
}

private fun DrawScope.chartPaint() = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = 11.sp.toPx()
    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    fontFeatureSettings = "tnum"
}

private fun DrawScope.label(
    text: String,
    x: Float,
    y: Float,
    paint: TextPaint,
    align: Paint.Align = Paint.Align.LEFT,
    color: Color = Muted,
    maxWidth: Float = Float.POSITIVE_INFINITY,
) {
    paint.textAlign = align
    paint.color = color.toArgb()
    val display = if (maxWidth.isFinite() && paint.measureText(text) > maxWidth) {
        TextUtils.ellipsize(text, paint, maxWidth.coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
    } else text
    drawContext.canvas.nativeCanvas.drawText(display, x, y, paint)
}

private fun DrawScope.dashes() = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))

private fun path(points: List<Offset>, close: Boolean = false): Path = Path().apply {
    points.firstOrNull()?.let { moveTo(it.x, it.y) }
    points.drop(1).forEach { lineTo(it.x, it.y) }
    if (close) close()
}

private fun DrawScope.polyline(points: List<Offset>, color: Color) {
    if (points.size > 1) drawPath(path(points), color, style = Stroke(2.dp.toPx()))
}

private fun DrawScope.horizontal(plot: Plot, value: Double, color: Color, dashed: Boolean = false) {
    val y = plot.y(value)
    drawLine(color, Offset(plot.rect.left, y), Offset(plot.rect.right, y), 1.5.dp.toPx(),
        pathEffect = if (dashed) dashes() else null)
}

private fun DrawScope.dot(center: Offset, color: Color, radius: Dp = 4.dp) {
    drawCircle(color, radius.toPx(), center)
}

private fun DrawScope.diamond(center: Offset, color: Color, radius: Float) {
    drawPath(path(listOf(center + Offset(0f, -radius), center + Offset(radius, 0f),
        center + Offset(0f, radius), center + Offset(-radius, 0f)), close = true), color)
}

private fun DrawScope.cross(center: Offset, color: Color, radius: Float) {
    val diagonal = Offset(radius, radius)
    val other = Offset(radius, -radius)
    drawLine(color, center - diagonal, center + diagonal, 2.4.dp.toPx())
    drawLine(color, center - other, center + other, 2.4.dp.toPx())
}

private fun DrawScope.arrow(from: Offset, to: Offset, color: Color) {
    val delta = to - from
    val distance = hypot(delta.x, delta.y)
    if (distance < 1.dp.toPx()) return
    val direction = delta / distance
    val perpendicular = Offset(-direction.y, direction.x)
    val start = from + direction * minOf(7.dp.toPx(), distance / 4)
    val tip = to - direction * minOf(5.dp.toPx(), distance / 5)
    val wing = tip - direction * minOf(7.dp.toPx(), distance / 2)
    val stroke = 1.6.dp.toPx()
    drawLine(color, start, tip, stroke, pathEffect = dashes())
    drawLine(color, tip, wing + perpendicular * 3.2.dp.toPx(), stroke)
    drawLine(color, tip, wing - perpendicular * 3.2.dp.toPx(), stroke)
}

private fun DrawScope.legendIcon(entry: Legend, center: Offset) {
    val width = 7.dp.toPx()
    val start = center - Offset(width, 0f)
    val end = center + Offset(width, 0f)
    when (entry.icon) {
        Icon.POINT -> dot(center, entry.color, 3.dp)
        Icon.DIAMOND -> diamond(center, entry.color, 4.dp.toPx())
        Icon.CROSS -> cross(center, entry.color, 3.5.dp.toPx())
        Icon.LINE -> drawLine(entry.color, start, end, 2.dp.toPx())
        Icon.DASHED -> drawLine(entry.color, start, end, 2.dp.toPx(), pathEffect = dashes())
        Icon.BAND -> drawRect(entry.color, center - Offset(width, 3.5.dp.toPx()),
            Size(width * 2, 7.dp.toPx()))
        Icon.UNCERTAINTY -> {
            drawLine(entry.color, start, end, 1.4.dp.toPx())
            dot(center, entry.color, 3.dp)
        }
    }
}
